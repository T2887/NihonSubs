//! 安卓端字幕流水线的小工具：把 ASR 输出翻译成中文并写成 SRT。
//!
//! 用法（在手机上）：
//!     asmr_mobile <asr输出.txt> <out.srt> [--port 18081] [--no-translate] [--seg-sec 20]
//!
//! 支持两种输入格式，自动识别：
//!
//! 1) sherpa-onnx-offline 的多文件输出（推荐，长音频用这个）：
//!        seg_0000.wav
//!        ----
//!        {"text": "…", "timestamps": [...], "tokens": [...]}
//!        seg_0001.wav
//!        ----
//!        {...}
//!    每段的时间戳是段内相对时间，用文件名里的序号 × seg_sec 换成绝对时间；
//!    再按 token 之间的时间空隙断句（否则 20 秒一段会变成一条巨型字幕）。
//!
//! 2) sherpa-onnx-vad-with-offline-asr 的输出（每段一行）：
//!        172.382 -- 174.156: この前一緒に見ました
//!
//! 翻译走 127.0.0.1 上已经起好的 llama-server（Hy-MT2-1.8B），
//! 只用纯 std 的 TcpStream 手写一个最小 HTTP/1.1 POST，不引 reqwest / ureq
//! —— 手机上没有 TLS 需求，也不想为这点功能塞进一堆依赖。

use serde_json::{json, Value};
use std::collections::BTreeSet;
use std::env;
use std::fs;
use std::io::{Read, Write};
use std::net::TcpStream;
use std::process::{exit, Command};
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::OnceLock;
use std::time::{Duration, Instant};

/// 与 PC 端 `light_translate.py` 的 SYSTEM 完全一致。
const SYSTEM: &str = "你是日译中字幕翻译。把用户给的日语翻译成简体中文，口语化、句子短促，\
只输出中文，不要保留日文，不要解释，译文必须是一行、不要换行。\n\
示例：\n\
日语：今日はいい天気ですね\n中文：今天天气真不错呢\n\
日语：ちょっと待ってください\n中文：请稍等一下\n\
日语：そろそろ帰りましょうか\n中文：差不多该回去了吧\n\n术语统一用：肉棒、小穴、高潮、精液、射精、口交、乳交、摩擦、抽插、乳头、耳朵、屁股、按摩\n\n拟声词（ぺろ/ちゅ/れろ/咕啾类）要译成对应的中文音效词（如 舔弄声、啾、咕啾、咻、噗嗤），\n不要译成「好可爱」「舒服」这类评价词；同一个拟声词在不同句子可以有不同的中文写法，\n不要每句都用同一个词。";

/// 句末停顿超过这个秒数就断句。
const GAP_SPLIT: f64 = 0.55;
/// 最后一句的尾巴时长（token 时间戳只标起点，没有终点）。
const TAIL: f64 = 0.45;

struct Seg {
    start: f64,
    end: f64,
    text: String,
}

/// 一个识别车道的完整解析结果。win_of 与 segs 一一对应，记每条字幕属于哪个窗口，
/// 融合时靠它判定"这个窗口 zipformer 是不是哑窗"。
struct Lane {
    segs: Vec<Seg>,
    win_of: Vec<u64>,
}

/// 哑窗阈值：窗口里 zipformer 识别出的最长一句 ≤ 这个长度的字，就认定该窗口是
/// 哑窗（只吐了"あっ/うん/はあ"之类冷启动感叹词，后半段漏了）。实测 3_舔耳朵 素材
/// 里正常窗最低 7 字（k24），所有哑窗都是 2 字；取 4 有安全裕量。
const DUMB_WIN_MAX: usize = 4;

fn is_punct(ch: char) -> bool {
    matches!(ch, '。' | '！' | '？' | '!' | '?' | '、' | '…' | '，' | ',')
}

/// 解析 `start -- end: text`；不以数字开头的行视为上一句的续行。
fn parse_vad(path: &str, raw: &str) -> Vec<Seg> {
    let mut out: Vec<Seg> = Vec::new();
    for line in raw.lines() {
        let t = line.trim();
        if t.is_empty() {
            continue;
        }
        // 形如 "12.345 -- 67.890: 文本"
        let dash = match t.find("--") {
            Some(p) => p,
            None => {
                if let Some(last) = out.last_mut() {
                    if !last.text.is_empty() {
                        last.text.push(' ');
                    }
                    last.text.push_str(t);
                }
                continue;
            }
        };
        let start = t[..dash].trim().parse::<f64>().ok();
        let rest = t[dash + 2..].trim();
        let (end, text) = match rest.find(':') {
            Some(p) => {
                let e = rest[..p].trim().parse::<f64>().ok();
                (e, rest[p + 1..].trim().to_string())
            }
            None => continue,
        };
        match (start, end) {
            (Some(s), Some(e)) if e > s => out.push(Seg { start: s, end: e, text }),
            _ => continue,
        }
    }
    let _ = path;
    out
}

/// 从 `seg_0007.wav` 里取出 7。取不到返回 None。
fn seg_index(line: &str) -> Option<u64> {
    let name = line.rsplit('/').next().unwrap_or(line);
    let digits: String = name.chars().filter(|c| c.is_ascii_digit()).collect();
    if digits.is_empty() {
        return None;
    }
    digits.parse::<u64>().ok()
}

/// 解析 sherpa-onnx-offline 的多文件输出，顺便按时间空隙断句。
///
/// 注意：sherpa 把文件名标题打到 stderr、JSON 打到 stdout，所以文件名到不了这里。
/// 改用 run.sh 在每批前写入的 `#SEG_OFFSET <已处理段数>` 标记来换算绝对时间；
/// 没有标记时（比如单独手动调用）退回「按 JSON 出现顺序 × seg_sec」。
///
/// run.sh 现在是**逐窗口交叉切段**：窗口 k = 真实音频 [k*seg_sec - lead, k*seg_sec + seg_sec + lead]，
/// 两侧各留 lead 秒余量，只认段内 lead <= ts < lead + seg_sec 的 token，
/// 即真实 [k*seg_sec, (k+1)*seg_sec)——相邻窗口的归属区间首尾相接且互不重叠。
/// 所以：真实 = offset + local，offset = k*seg_sec - lead，floor / ceil 都只跟 lead 有关。
/// 上界必须有：窗口 k 的音频比它该管的区间还多出 lead 秒，不砍掉就会和窗口 k+1 重复输出
/// （实测：不加时会得到「…私とお姉ちゃんは」+「姉ちゃんはちゃんと家の仕事を…」这种重复）。
fn parse_sherpa(path: &str, raw: &str, seg_sec: f64, lead: f64) -> Lane {
    let _ = path;
    let mut out: Vec<Seg> = Vec::new();
    // 每条段属于哪个窗口（与 out 一一对应）。窗口接缝处的叠字只能靠它定位：
    // 用「两条时间挨得近」之类的时间阈值猜接缝并不可靠。
    let mut win_of: Vec<u64> = Vec::new();
    // 这两项在每个 JSON 行开头按段号算好再读，所以不给初值（给了也是死赋值）。
    let mut offset: f64;
    // 本段里 floor <= ts < ceil 的 token 才归本段：floor 之前是留给模型补上下文的
    // 余量（第 0 段那段是 run.sh 用 adelay 垫出来的真静音），
    // ceil 之后是留给下一窗口的余量，本段不该重复报（否则两个窗口会各报一遍同一句话）。
    let mut floor: f64;
    let mut ceil: f64;
    let mut json_seen = 0u64;

    for line in raw.lines() {
        let t = line.trim();
        if t.is_empty() || t == "----" {
            continue;
        }

        // run.sh 写的批次标记
        if let Some(rest) = t.strip_prefix("#SEG_OFFSET") {
            if let Ok(n) = rest.trim().parse::<u64>() {
                // offset 在下面每个 JSON 行统一按 json_seen 重算，这里只记段号
                json_seen = n;
            }
            continue;
        }

        // 万一有文件名标题行（某些调用方式会写进 stdout），也能用
        if t.ends_with(".wav") || t.ends_with(".WAV") {
            if let Some(n) = seg_index(t) {
                json_seen = n;
            }
            continue;
        }

        if !t.starts_with('{') {
            continue;
        }

        // 按出现顺序推进。run.sh 逐窗口切段，窗口 i 的段内 0 秒对应真实音频的
        // i*seg_sec - lead 秒，所以整个偏移量恒为 -lead。
        let idx = json_seen;
        offset = idx as f64 * seg_sec - lead;
        // 段内 ts < lead 的 token 属于前置区，一律丢掉：那是留给模型的上下文。
        // 从第 1 段起它是上一段窗口的真实音频（会由上一段归口），第 0 段则
        // 是 run.sh 用 adelay 垫出来的真静音——顺手把「开头凭空吐字」的幻觉也压掉了。
        // 同理段内 ts >= lead + seg_sec 的 token 属于本窗口多出来的尾，归下一段管。
        floor = lead;
        ceil = lead + seg_sec;
        json_seen += 1;

        let v: Value = match serde_json::from_str(t) {
            Ok(v) => v,
            Err(_) => continue,
        };

        let text = v["text"].as_str().unwrap_or("").trim().to_string();
        if text.is_empty() {
            continue;
        }

        let ts: Vec<f64> = v["timestamps"]
            .as_array()
            .map(|a| a.iter().filter_map(|x| x.as_f64()).collect())
            .unwrap_or_default();
        let tokens: Vec<String> = v["tokens"]
            .as_array()
            .map(|a| {
                a.iter()
                    .map(|x| x.as_str().unwrap_or("").to_string())
                    .collect()
            })
            .unwrap_or_default();

        // token 与时间戳对不上就整段当一条，至少不丢内容
        if tokens.len() < 2 || tokens.len() != ts.len() {
            let last = ts.last().copied().unwrap_or(seg_sec);
            let first = ts.first().copied().unwrap_or(0.0);
            // 整条落在本窗口该管的区间之外（比如全在前置区里，即第 0 段的静音垫）
            // ——没有本段该报的内容，别造一条空字幕
            if last < floor || first >= ceil {
                continue;
            }
            let end = last + TAIL;
            win_of.push(idx);
            out.push(Seg {
                start: offset + floor,
                end: (offset + end).max(offset + floor + 0.5),
                text,
            });
            continue;
        }

        let mut cur = String::new();
        let mut cur_start = 0.0f64;
        let mut prev_ts = 0.0f64;
        // 是否已经有保留下来的 token（前置区的 token 会被跳过，所以不能拿 i 判断）
        let mut has_prev = false;
        let mut prev_punct = false;

        for i in 0..tokens.len() {
            if ts[i] < floor || ts[i] >= ceil {
                continue;
            }
            let gap = if has_prev { ts[i] - prev_ts } else { 0.0 };
            // 切点两侧都是数字字就别切（见 is_numeral 的注释）
            let num_cut = has_prev
                && cur.chars().last().map(is_numeral).unwrap_or(false)
                && tokens[i].chars().next().map(is_numeral).unwrap_or(false);

            if has_prev && (gap > GAP_SPLIT || prev_punct) && !num_cut {
                let piece = cur.trim().to_string();
                if !piece.is_empty() {
                    win_of.push(idx);
                    out.push(Seg {
                        start: offset + cur_start,
                        end: offset + ts[i],
                        text: piece,
                    });
                }
                cur.clear();
            }

            // 一段话的第一个字（含刚被切开之后的第一字）决定这条字幕的起点
            if cur.is_empty() {
                cur_start = ts[i];
            }
            cur.push_str(&tokens[i]);
            prev_ts = ts[i];
            has_prev = true;
            prev_punct = tokens[i].chars().last().map(is_punct).unwrap_or(false);
        }

        let piece = cur.trim().to_string();
        if !piece.is_empty() {
            let end = prev_ts + TAIL;
            win_of.push(idx);
            out.push(Seg {
                start: offset + cur_start,
                end: offset + end,
                text: piece,
            });
        }
    }

    trim_seams(&mut out, &win_of);
    Lane { segs: out, win_of }
}

/// 抹掉窗口接缝处的叠字。
///
/// 每个窗口都会一路报到自己的上界，下一个窗口又从同一个时刻重新开报，于是压在接缝上的
/// 一两个字可能被两边各报一次 —— 实测得到过「…私とお姉」+「姉ちゃんはちゃんと家の仕事を…」
/// 和「…だって毎日ご主」+「ご主人様のこと考えていますよ」这种叠字。
/// （上界必须砍，不然窗口 k 会把窗口 k+1 该管的那 1.5 秒整句再报一遍，重复得更厉害，
///   所以这里是在「砍干净」之后补救接缝，而不是把上界放开。）
///
/// 只处理真正的窗口接缝（相邻两条分别属于不同窗口），并且要求两条在时间上确实挨着，
/// 免得跨过「某个窗口什么都没识别出来」的缺口去误裁。
fn trim_seams(out: &mut Vec<Seg>, win_of: &[u64]) {
    // 最多往回吃几个字。接缝上的重复基本是 1~2 个字，留点余量。
    const MAX: usize = 6;
    // 接缝落在词中间、两半需要并回去时的上限（并起来的时长 / 字数）。
    // 上界比 merge_segs 的 6.5s 宽：接缝处是被硬切开的一句，本来就比正常一句长。
    const SEAM_MERGE_MAX_S: f64 = 9.0;
    const SEAM_MERGE_MAX_CHARS: usize = 40;
    let mut drop: Vec<usize> = Vec::new();
    for j in 1..out.len() {
        if win_of[j] == win_of[j - 1] {
            continue; // 同一个窗口内部，不是接缝
        }
        if out[j].start - out[j - 1].end >= 0.6 {
            continue; // 两条之间隔着一段没识别出来的音频，不是接缝
        }
        let a: Vec<char> = out[j - 1].text.chars().collect();
        let b: Vec<char> = out[j].text.chars().collect();
        let n = MAX.min(a.len()).min(b.len());
        // 取最长的「前一条后缀 == 后一条前缀」重合长度
        let mut k = 0usize;
        for m in 1..=n {
            if a[a.len() - m..] == b[..m] {
                k = m;
            }
        }
        let rest: String = b[k..].iter().collect();
        // 接缝上两条挨着、并起来还不算长，就并成一条。切点是按秒硬切的，落在词中间时
        // 两半各自都不成句：窗口 k 只报出「…私とお姉」，窗口 k+1 接着报「ちゃんはちゃんと家の仕事を…」。
        // 分开交给翻译就会被当成两句 —— 实测这一例把孤立的「ちゃんは」译成了人名「小千」，
        // 而两半拼起来（「…私とお姉ちゃんはちゃんと家の仕事を…」）本来就是完整的一句。
        // 并起来超过 SEAM_MERGE_MAX_S 说明接缝上本来就是两个长句，那就只抹掉重合的字。
        if out[j].end - out[j - 1].start <= SEAM_MERGE_MAX_S
            && a.len() + b.len() - k <= SEAM_MERGE_MAX_CHARS
        {
            out[j - 1].text.push_str(&rest);
            out[j - 1].end = out[j].end;
            drop.push(j);
            continue;
        }
        if k == 0 {
            continue; // 没有重合的字要抹，两条各自留着
        }
        if rest.trim().is_empty() {
            // 整条都只是重复：连这条字幕一起删掉
            drop.push(j);
        } else {
            out[j].text = rest;
        }
    }
    if !drop.is_empty() {
        let mut keep: Vec<Seg> = Vec::with_capacity(out.len());
        for (i, s) in out.drain(..).enumerate() {
            if !drop.contains(&i) {
                keep.push(s);
            }
        }
        *out = keep;
    }
}

/// 扫描一条车道（zipformer 主），找出所有"哑窗"窗口号。
///
/// 哑窗 = 该窗口最多只有一条 ≤ DUMB_WIN_MAX 个字的段（冷启动只吐了"あっ/うん"），
/// 或整个窗口没有段（空窗）。这些窗口的音频里其实可能有内容，只是 zipformer 漏了，
/// 需要外部（run.sh）对这些窗口补跑一次 SenseVoice。
///
/// 返回需补窗口号列表（升序、去重）。
/// 一个窗口里所有段的最长文本长度。窗口索引从 0 开始的连续递增序列，
/// 但 parse_sherpa 只给实际有内容的窗口建了段——窗口之间可能有整窗空白。
fn window_max_chars(lane: &Lane, win: u64) -> usize {
    let mut mx = 0usize;
    for (i, s) in lane.segs.iter().enumerate() {
        if lane.win_of[i] == win {
            mx = mx.max(s.text.chars().count());
        }
    }
    mx
}

/// 找出主车道（zipformer）里所有"哑窗/空窗"窗口号。
///
/// 判定：该窗口内部**所有段合起来的最长一句** ≤ DUMB_WIN_MAX 个字（哑窗，
/// 冷启动只吐了"あっ/うん"之类），或该窗口完全没有段（空窗）。
/// 这些窗口需要外部（run.sh）对它们补跑一次 SenseVoice。
///
/// 按窗口聚合判断，而不是按单条段——一个长句断句后会有多个 2~4 字的碎片，
/// 只看单条会把正常长句窗口误判成哑窗。
/// total_win：总窗口数（含无段窗口），用于补齐尾部空窗。
fn find_dumb_windows(lane: &Lane, total_win: usize) -> Vec<u64> {
    // 收集有段出现的窗口集合
    let mut seen: BTreeSet<u64> = BTreeSet::new();
    for &w in &lane.win_of {
        seen.insert(w);
    }
    let mut need: Vec<u64> = Vec::new();
    for w in 0..total_win as u64 {
        let is_empty = !seen.contains(&w);
        let is_dumb = !is_empty && window_max_chars(lane, w) <= DUMB_WIN_MAX;
        if is_empty || is_dumb {
            need.push(w);
        }
    }
    need
}

/// 把补车道（SenseVoice）的段并进主车道（zipformer）。
///
/// 策略（zipformer 主、SV 补漏）：
///   主车道正常的窗口全部保留；主车道哑窗窗口的段被丢弃，改用补车道同一窗口的段填充。
///   补车道只被要求对"哑窗"识别，所以它的段天然都落在主车道需要补的地方。
///   用窗口号对齐两车道的段（不是时间戳），因为两套时间戳是同源硬切的 seg_*.wav。
///
/// keep_sv_for_mask：为调试/校验传入一个"被替换掉的哑窗号集合"（返回它）。
/// 这里是纯融合：返回 (融合段, 被替换的哑窗号)。
fn fuse_lanes(main: Lane, fill: Lane, total_win: usize) -> (Vec<Seg>, Vec<u64>) {
    // 1. 主车道所有段默认保留，但哑窗/空窗窗口的段要被替换
    let replaced = find_dumb_windows(&main, total_win);
    let replaced_set: BTreeSet<u64> = replaced.iter().copied().collect();

    // 2. 主车道：剔掉哑窗/空窗窗口的段（那些窗口交给补车道）
    let mut out: Vec<Seg> = Vec::new();
    for (i, s) in main.segs.into_iter().enumerate() {
        let w = main.win_of[i];
        if !replaced_set.contains(&w) {
            out.push(s);
        }
    }

    // 3. 补车道：只把"被替换窗口"的段填进来（同一窗口号对齐）
    for (i, s) in fill.segs.into_iter().enumerate() {
        let w = fill.win_of[i];
        if replaced_set.contains(&w) {
            out.push(s);
        }
    }

    // 4. 融合后时间排序 + 碎片合并（merge_segs 会在翻译前减少碎片）
    out.sort_by(|a, b| a.start.partial_cmp(&b.start).unwrap_or(std::cmp::Ordering::Equal));
    let mut segs = merge_segs(out);
    let mut last_end = 0.0f64;
    for s in segs.iter_mut() {
        if s.start < last_end {
            s.start = last_end;
        }
        if s.end <= s.start {
            s.end = s.start + 1.0;
        }
        last_end = s.end;
    }
    (segs, replaced)
}

/// 强句末标点：以这些结尾基本可确定一句话说完了，不该再往外并。
/// 与 is_punct 不同 —— 那个含逗号顿号，是用来「断句」的，这里要的是「结句」。
fn is_hard_punct(ch: char) -> bool {
    matches!(ch, '。' | '！' | '？' | '!' | '?')
}

/// 数字串里的字（含日期单位）。
///
/// 断句切在这种字中间会把一个数劈成两条 —— 实测官方素材第一句
/// 「このお話は千九百七十二年六月十三日に…」，模型在「百|七」处报了 0.56s 的间隔
/// （> GAP_SPLIT=0.55），于是切成「千九百七」+「十二年六月十三日…」，
/// 翻出来是「话题是1900年」+「七十二年六月十三日」两条都错的字幕。
fn is_numeral(ch: char) -> bool {
    matches!(
        ch,
        '〇' | '零'
            | '一'
            | '二'
            | '三'
            | '四'
            | '五'
            | '六'
            | '七'
            | '八'
            | '九'
            | '十'
            | '百'
            | '千'
            | '万'
            | '億'
            | '兆'
            | '年'
            | '月'
            | '日'
    )
}

/// 把断句断碎的相邻条重新并回去。
///
/// 为什么要这一步：SenseVoice 的 token 时间戳在 ASMR 素材上抖动很大，
/// GAP_SPLIT=0.55 会把「感冒？还是说翘课了？」切成「风」+「还是偷懒呢」这种碎片。
/// 实测同一段素材安卓出 48 条（字数中位 4）、PC 全量模式只 14 条（字数中位 13）。
/// 碎片既难读，又让翻译多跑几倍请求（短句没上下文，译文更容易怪）。
/// 合并放在翻译**之前**：一次改动同时改善质量和速度。
///
/// 合并条件（全部满足才并，宁可保守）：
///   · 间隔 <= GAP_MERGE_S（贴着说下来的）
///   · 并完总时长 <= MERGE_MAX_DUR（不造巨型字幕）
///   · 并完字数 <= MERGE_MAX_CHARS
///   · 前一条不是强句末标点结尾；或前一条短到明显是被切下来的半句
fn merge_segs(segs: Vec<Seg>) -> Vec<Seg> {
    const GAP_MERGE_S: f64 = 0.30;
    const MERGE_MAX_DUR: f64 = 6.5;
    const MERGE_MAX_CHARS: usize = 40;
    const SHORT_CHARS: usize = 6;
    const MIN_SHOW_S: f64 = 1.0;

    let mut out: Vec<Seg> = Vec::with_capacity(segs.len());
    for s in segs {
        let mut merged = false;
        if let Some(prev) = out.last_mut() {
            let gap = s.start - prev.end;
            let new_dur = s.end - prev.start;
            let prev_chars = prev.text.chars().count();
            let new_chars = prev_chars + s.text.chars().count();
            let prev_hard = prev
                .text
                .chars()
                .last()
                .map(is_hard_punct)
                .unwrap_or(false);
            let ok = gap <= GAP_MERGE_S
                && new_dur <= MERGE_MAX_DUR
                && new_chars <= MERGE_MAX_CHARS
                && (!prev_hard || prev_chars <= SHORT_CHARS);
            if ok {
                prev.text.push_str(&s.text);
                prev.end = s.end;
                merged = true;
            }
        }
        if !merged {
            out.push(s);
        }
    }

    // 最短显示时长：太短的条来不及读，只在不撞下一条的前提下往后撑。
    for i in 0..out.len() {
        if out[i].end - out[i].start >= MIN_SHOW_S {
            continue;
        }
        let want = out[i].start + MIN_SHOW_S;
        out[i].end = if i + 1 < out.len() {
            want.min(out[i + 1].start)
        } else {
            want
        };
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn seg(start: f64, end: f64, text: &str) -> Seg {
        Seg { start, end, text: text.to_string() }
    }
    fn lane(segs: Vec<Seg>, wins: Vec<u64>) -> Lane {
        Lane { segs, win_of: wins }
    }

    #[test]
    fn dumb_windows_picks_empty_and_short() {
        // 模拟 zipformer：窗0 有长句，窗1 空(无段)，窗2 只有感叹词，窗3 正常长句
        // 窗1 在 Lane 里完全没有段（空窗）
        let l = lane(
            vec![
                seg(0.0, 10.0, "ご主人様がいないと寂しい"),
                seg(41.0, 45.0, "うん"),             // 窗2 哑
                seg(43.6, 44.0, "あっ"),             // 窗2 哑(碎片)
                seg(60.0, 70.0, "ちゃんと家の仕事をします"),
            ],
            vec![0, 2, 2, 3],
        );
        // total_win=4 → 窗1 空、窗2 哑
        let need = find_dumb_windows(&l, 4);
        assert_eq!(need, vec![1, 2]);
    }

    #[test]
    fn fused_keeps_main_and_fills_blank() {
        // main: 窗0 长句(保留)、窗1 空、窗2 哑(仅感叹词)、窗3 长句
        let main = lane(
            vec![
                seg(0.0, 10.0, "ご主人様がいないと寂しい"),
                seg(41.0, 45.0, "うん"),
                seg(60.0, 70.0, "ちゃんと家の仕事をします"),
            ],
            vec![0, 2, 3],
        );
        // fill: 只对哑窗/空窗识别 → 窗1 完整句、窗2 完整句
        let fill = lane(
            vec![
                seg(20.0, 30.0, "私とお姉ちゃんはちゃんと"),
                seg(41.0, 48.0, "お姉ちゃんもいっしょに待ってます"),
            ],
            vec![1, 2],
        );
        let (out, replaced) = fuse_lanes(main, fill, 4);
        // 替换窗 = [1,2]
        assert_eq!(replaced, vec![1, 2]);
        let all = out.iter().map(|s| s.text.as_str()).collect::<Vec<_>>();
        // 窗0、窗3 的主车道段 + 窗1、窗2 的补车道段
        assert!(all.contains(&"ご主人様がいないと寂しい"));
        assert!(all.contains(&"ちゃんと家の仕事をします"));
        assert!(all.contains(&"私とお姉ちゃんはちゃんと"));
        assert!(all.contains(&"お姉ちゃんもいっしょに待ってます"));
        // 被替换的哑窗感叹词"うん"应消失
        assert!(!all.contains(&"うん"));
    }

    #[test]
    fn fused_no_backfill_keeps_single_lane() {
        let l = lane(vec![seg(0.0, 5.0, "あいさつです")], vec![0]);
        // 无补车道时直接拿 segs 就是主车道
        let (out, replaced) = fuse_lanes(l, lane(vec![], vec![]), 1);
        assert_eq!(replaced, Vec::<u64>::new());
        assert_eq!(out.len(), 1);
        assert_eq!(out[0].text, "あいさつです");
    }

    #[test]
    fn trim_runaway_cuts_loops() {
        let loop1 = "啊啊~ 要高潮了~ 要高潮了~ 要高潮了~ 要高潮了~ 要高潮了~ 要高潮了~ 要高潮了~ 要高潮了~";
        assert!(trim_runaway(loop1).chars().count() < 30);
        let loop2 = "咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻咻";
        assert!(trim_runaway(loop2).chars().count() < 40);
        let ok = "搞混了的话就会变成四十、五十摄氏度，那样就很危险了，一定要注意温度才行";
        assert_eq!(trim_runaway(ok), ok);
        assert_eq!(trim_runaway("好可爱"), "好可爱");
    }
}

fn fmt_ts(sec: f64) -> String {
    let total_ms = (sec.max(0.0) * 1000.0).round() as u64;
    let h = total_ms / 3_600_000;
    let m = (total_ms / 60_000) % 60;
    let s = (total_ms / 1000) % 60;
    let ms = total_ms % 1000;
    format!("{h:02}:{m:02}:{s:02},{ms:03}")
}

/// LRC 时间戳：[mm:ss.xx]（分钟:秒.百分秒）。LRC 给音乐播放器逐行同步歌词。
fn fmt_lrc_ts(sec: f64) -> String {
    let total_ms = (sec.max(0.0) * 1000.0).round() as u64;
    let m = total_ms / 60_000;
    let s = (total_ms % 60_000) / 1000;
    let cs = (total_ms % 1000) / 10;
    format!("{m:02}:{s:02}.{cs:02}")
}

/// 从 SRT 输出路径推导 LRC 路径：语言后缀跟着 SRT 走。
///   xxx.chs.srt -> xxx.chs.lrc（中文）
///   xxx.ja.srt  -> xxx.ja.lrc （仅日文）
///   xxx.srt     -> xxx.chs.lrc（老版本默认中文）
fn lrc_out_path(srt_path: &str) -> String {
    if let Some(stem) = srt_path.strip_suffix(".ja.srt") {
        format!("{stem}.ja.lrc")
    } else if let Some(stem) = srt_path.strip_suffix(".chs.srt") {
        format!("{stem}.chs.lrc")
    } else if let Some(stem) = srt_path.strip_suffix(".srt") {
        format!("{stem}.chs.lrc")
    } else {
        format!("{srt_path}.lrc")
    }
}

/// whisper 在静音/纯音效段反复吐训练集里的 YouTube 结尾语。
///
/// PC 版同款拦截在 `d_语音识别.py` 的 `_TAIL_HALLUC`。安卓这边原来是空白：
/// `trim_runaway` 只管「同一个片段重复 N 次」，管不了「整条就是一句套话」，
/// 于是 30 秒一窗、一句「感谢您的视听」能安安稳稳写进字幕。
///
/// 判据是子串命中，不区分大小写，长度不设限——这类句子本来就没有正当用途。
fn is_tail_halluc(s: &str) -> bool {
    const PAT: [&str; 22] = [
        "感谢您的视听",
        "感谢您的收看",
        "感谢您的观看",
        "感谢您的收听",
        "感谢收看",
        "感谢观看",
        "感谢收听",
        "谢谢观看",
        "谢谢收看",
        "请订阅",
        "订阅频道",
        "订阅我的频道",
        "点赞订阅",
        "记得订阅",
        "字幕由",
        "字幕提供",
        "amara.org",
        "subtitles by",
        "thanks for watching",
        "ご視聴ありがとうございました",
        "チャンネル登録",
        "最后请记得订阅",
    ];
    let low = s.to_lowercase();
    PAT.iter().any(|p| low.contains(&p.to_lowercase()))
}

/// LoRA 偶发复读（实测 200 句里有 2 句：「要高潮了~ 要高潮了~ …」「咻咻咻…」到 320 token 上限）。
/// 两步兜底：①2~8 字片段连续重复 ≥4 次就截到第一次出现；②超长（>80 字）回退到最后一个标点。
/// 正常字幕很少超过 40 字，所以先按长度门槛短路，避免误伤「哈哈哈」这类正常重复。
fn trim_runaway(s: &str) -> String {
    let ch: Vec<char> = s.chars().collect();
    if ch.len() <= 40 {
        return s.to_string();
    }
    let n = ch.len();
    // ★ 2026-11-26 对齐 PC 版 collapse_repeats 的判据：
    //   单元 2~12 字、重复 ≥5 次、【且占正文 ≥50%】才折。
    //
    //   为什么要加「占比」这一条：原来只判「重复 ≥4 次」，会把 ASMR 的真实
    //   表演折掉——「老师 喜欢 喜欢 喜欢 喜欢 喜欢」是台词不是刷屏，人工字幕
    //   同位置也是「老師，喜歡，喜歡，喜歡…」。加了占比条件后，只有整条字幕
    //   一半以上都在重复同一个东西才动手（PC 实测 06 素材那条
    //   「小穴 高潮×54」112 字 → 折成 15 字，正常句子逐字不动）。
    for w in 2..=12usize {
        let mut i = 0usize;
        while i + w * 5 <= n {
            let mut reps = 1usize;
            while i + w * (reps + 1) <= n && ch[i + w * reps..i + w * (reps + 1)] == ch[i..i + w] {
                reps += 1;
            }
            if reps >= 5 && w * reps * 2 >= n {
                let head: String = ch[..i + w].iter().collect();
                return format!("{}…", head.trim_end());
            }
            i += 1;
        }
    }
    if ch.len() > 80 {
        let head: String = ch[..80].iter().collect();
        if let Some(pos) = head.rfind(['。', '！', '？', '，', '、', '~', ' ']) {
            if pos >= 8 {
                return head[..pos].trim_end().to_string();
            }
        }
        return head.trim_end().to_string();
    }
    s.to_string()
}

// ── 拟声词/专名 译前归一（移植自 PC v1.5 的 app/ono_fix.py）───────────────
//
// 为什么需要：小模型不认识生僻拟声词，输出会瞎猜——
//   「コリコリコリ」→「揉搓揉搓揉搓」（应为 咯吱咯吱）
//   「パクパク」    →「想舔舔」      （应为 一张一合）
//   「ホームス君」  →「家里的君」    （应为 霍姆斯君）
// 送进模型之前先换成中文，模型只要组句，不必认识它。
// PC 侧 199 条金标准贪心解码 A/B：硬错误 26 条(13.1%) → 20 条(10.1%)，零额外耗时。
//
// 安全约束（必须保留）：假名基根要**连续重复 ≥2 次**才替换，否则
// 「かり(借り)」「ぱん(パン/面包)」「こり(懲り)」「いく(行く)」这类普通词会被误伤。
// 关闭开关：环境变量 ASMR_ONO_FIX=0。
const ONO_ROOTS: &[(&str, &str)] = &[
    // 撸 / 摩擦
    ("しこ", "撸啊撸"), ("シコ", "撸啊撸"),
    ("ぬる", "滑溜溜"), ("ヌル", "滑溜溜"),
    ("とろ", "黏糊糊"), ("トロ", "黏糊糊"),
    ("どろ", "黏稠"), ("ドロ", "黏稠"),
    ("すり", "蹭啊蹭"), ("スリ", "蹭啊蹭"),
    ("ぐり", "揉压"), ("グリ", "揉压"),
    ("カリ", "用力刮磨"),
    // 舔 / 吸
    ("れろ", "舔啊舔"), ("レロ", "舔啊舔"),
    ("ぺろ", "舔啊舔"), ("ペロ", "舔啊舔"),
    ("ちゅぱ", "啵啵"), ("チュパ", "啵啵"),
    ("じゅる", "吸溜吸溜"), ("ジュル", "吸溜吸溜"),
    ("ぐちゅ", "咕啾咕啾"), ("グチュ", "咕啾咕啾"),
    // 射精
    ("びゅる", "噗噜噗噜"), ("ビュル", "噗噜噗噜"),
    ("びゅく", "噗嗤噗嗤"), ("ビュク", "噗嗤噗嗤"),
    ("ぴゅ", "咻咻"), ("ピュ", "咻咻"),
    // 撞击
    ("ぱん", "啪啪"), ("パン", "啪啪"),
    ("ずぽ", "噗滋噗滋"), ("ズポ", "噗滋噗滋"),
    // 身体反应
    ("びく", "猛地一颤"), ("ビク", "猛地一颤"),
    ("がち", "硬邦邦"), ("ガチ", "硬邦邦"),
    ("かち", "硬邦邦"), ("カチ", "硬邦邦"),
    ("ぞく", "酥麻"), ("ゾク", "酥麻"),
    ("どき", "心跳加速"), ("ドキ", "心跳加速"),
    ("むら", "心痒痒"), ("ムラ", "心痒痒"),
    ("こり", "咯吱咯吱"), ("コリ", "咯吱咯吱"),
    ("いく", "要去了"), ("イク", "要去了"),
    // 其它
    ("ぱく", "一张一合"), ("パク", "一张一合"),
    ("わん", "狗狗"), ("ワン", "狗狗"),
];

// 专名 / 术语：出现一次就换
const ONO_NAME: &[(&str, &str)] = &[
    ("ホームス", "霍姆斯"),
    ("オナホ", "飞机杯"),
    ("オナサポ", "自慰支援"),
    ("ザーメン", "精液"),
    ("メスコピ", "雌性复制体"),
    ("ドスケベ", "超色情"),
];

fn ono_enabled() -> bool {
    static ON: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *ON.get_or_init(|| std::env::var("ASMR_ONO_FIX").map(|v| v != "0").unwrap_or(true))
}

/// 把一句日语里的拟声词/专名换成中文。返回 (归一后文本, 是否命中)。
///
/// 必须**整串**替换而不是逐词 replace：PC 第一版用 str.replace，
/// `コリコリコリ` 被替成「咯吱咯吱コリ」，留了残渣。
fn ono_fix(text: &str) -> (String, bool) {
    if !ono_enabled() {
        return (text.to_string(), false);
    }
    let mut out = String::with_capacity(text.len() + 8);
    let mut hit = false;
    let mut i = 0usize;
    'outer: while i < text.len() {
        let rest = &text[i..];

        // 专名：取能匹配上的最长词（防止短词吃掉长词的前缀）
        let mut best_name: Option<(usize, &str)> = None;
        for (k, zh) in ONO_NAME {
            if rest.starts_with(k) && best_name.map_or(true, |(bl, _)| k.len() > bl) {
                best_name = Some((k.len(), zh));
            }
        }
        if let Some((len, zh)) = best_name {
            out.push_str(zh);
            i += len;
            hit = true;
            continue 'outer;
        }

        // 基根：只有「连续重复 ≥2 次」才替换，取最长基根
        let mut best: Option<(usize, usize, &str)> = None;
        for (k, zh) in ONO_ROOTS {
            if !rest.starts_with(k) {
                continue;
            }
            let mut reps = 1usize;
            let mut j = k.len();
            while rest[j..].starts_with(k) {
                reps += 1;
                j += k.len();
            }
            if reps >= 2 && best.map_or(true, |(bl, _, _)| k.len() > bl) {
                best = Some((k.len(), reps, zh));
            }
        }
        match best {
            Some((root_len, reps, zh)) => {
                out.push_str(zh);
                i += root_len * reps;
                hit = true;
            }
            None => {
                let ch = rest.chars().next().unwrap();
                out.push(ch);
                i += ch.len_utf8();
            }
        }
    }
    (out, hit)
}

/// 走 /v1/chat/completions 做单句翻译。
///
/// ★ 为什么不用 /completion 手拼模板（2026-12-03 设备端 A/B 实测，同一台 K30U）：
///   · chat 接口会把 SYSTEM 那段 229 token 的前缀缓存住，之后每句只算 17 token
///     （prompt 0.58~0.89 s），稳态 1.36~1.79 秒/句；
///   · 同样内容改用 /completion 手拼，每次全量重算（prompt 276 token / 7.3 s），
///     慢 6 倍；而且 gemma 在裸补全下无视「[序号] 译文」格式，4 句只回 1 行。
///   模板由 llama-server 用 gguf 内嵌的 jinja 套上。PC 端「gemma 必须手拼模板」
///   的结论只对 PC 那套 HTTP 用法成立，安卓这边实测 chat 接口输出正常。
fn chat_once(port: u16, jp: &str, temp: f64) -> Result<String, String> {
    let body = json!({
        "messages": [
            {"role": "system", "content": SYSTEM},
            {"role": "user", "content": jp}
        ],
        "temperature": temp,
        "max_tokens": 320,
        // gemma 的回合结束符 + 旧 Hy-MT2 的标记一起放（多余的 stop 不会有害）
        "stop": ["<turn|>", "<|turn>", "<|br>", "＜|br＞", "<|hy_", "＜｜"],
        "stream": false
    })
    .to_string();

    let mut sock = TcpStream::connect(("127.0.0.1", port))
        .map_err(|e| format!("连不上 llama-server(127.0.0.1:{port}): {e}"))?;
    // 单句稳态 1.4~1.8 s；180 秒兜住冷启动第一句（3.4 GB 权重首次读盘）
    sock.set_read_timeout(Some(Duration::from_secs(180))).ok();
    sock.set_nodelay(true).ok();

    let req = format!(
        "POST /v1/chat/completions HTTP/1.1\r\n\
         Host: 127.0.0.1:{port}\r\n\
         Content-Type: application/json\r\n\
         Content-Length: {}\r\n\
         Connection: close\r\n\r\n{}",
        body.as_bytes().len(),
        body
    );
    sock.write_all(req.as_bytes())
        .map_err(|e| format!("发送失败: {e}"))?;
    sock.flush().ok();

    let mut raw = Vec::new();
    sock.read_to_end(&mut raw)
        .map_err(|e| format!("读取失败: {e}"))?;
    let pos = raw
        .windows(4)
        .position(|w| w == b"\r\n\r\n")
        .ok_or_else(|| "响应里没有头部结束标记".to_string())?;
    let payload = &raw[pos + 4..];
    let v: Value = serde_json::from_slice(payload).map_err(|e| {
        format!(
            "JSON 解析失败: {e}（原始前 120 字节: {:?}）",
            String::from_utf8_lossy(&payload[..payload.len().min(120)])
        )
    })?;
    v["choices"][0]["message"]["content"]
        .as_str()
        .map(|s| s.to_string())
        .ok_or_else(|| {
            format!(
                "响应里没有 choices[0].message.content: {:?}",
                String::from_utf8_lossy(payload)
                    .chars()
                    .take(160)
                    .collect::<String>()
            )
        })
}

/// 译文清洗 / 质量闸的失败分类。
enum ZhErr {
    /// 整条是结尾套话幻觉，调用方要丢掉这条字幕（见 is_tail_halluc）
    Tail,
    /// 空 / 残留假名 / 异常过长 —— 可以重试
    Bad(String),
}

fn has_kana(s: &str) -> bool {
    s.chars().any(|c| {
        matches!(c,
            '\u{3040}'..='\u{309F}'   // 平假名
            | '\u{30A0}'..='\u{30FF}' // 片假名
            | '\u{31F0}'..='\u{31FF}')
    })
}

/// 按日文原文补译文缺失的符号（PC 版 light_translate.py 的 `_keep_marks` 同义）。
///
/// 只补不删、只补到句尾、不往句子中间插：
///   · 「…」按原文计数补（原文 2 个译文 1 个，就再补 1 个）
///   · 「♡」「♥」「♪」原文有、译文没有，补一个到句尾
///
/// 为什么不能交给模型：prompt 里硬写「保留省略号」能把输出里的占比从 8% 顶到
/// 20%，但参考译文里只占 11%，加多了；♡ 和 ♪ 则完全出不来（0~1%）。
fn keep_marks(jp: &str, zh: &str) -> String {
    if zh.is_empty() {
        return zh.to_string();
    }
    let src_ell = jp.matches('…').count();
    let dst_ell = zh.matches('…').count();
    let mut out = zh.to_string();
    // 省略号：只补差额，且剥掉句尾已有的标点再补（避免「好的。…」）
    if src_ell > dst_ell {
        let need = src_ell - dst_ell;
        let trimmed = out.trim_end_matches(['。', '，', '．', '！', '？', '!', '?', '、', '~', '〜']);
        out = format!("{}{}", trimmed, "…".repeat(need));
    }
    // 爱心/音符：原文有、译文没有才补一个
    for ch in ['♡', '♥', '♪'] {
        if jp.contains(ch) && !zh.contains(ch) {
            out = format!("{}{}", out.trim_end(), ch);
        }
    }
    out
}

/// 把模型吐出的原文清洗成能进 SRT 的一条中文。
///
/// 换 E2B 后这一步比原来重要：gemma 是通用模型（不是 LoRA 微调过的字幕模型），
/// 更容易出现「原样抄日文」「把批量的下一句也串进来」「写成长篇」这三种退化。
fn finish_zh(jp: &str, raw: &str) -> Result<String, ZhErr> {
    // SRT 一条字幕不能带换行，多行会被播放器当成两条
    let mut out = raw.trim().replace('\n', " ").replace('\r', "");
    // 模板 token 的漏网全角变体：日译中字幕里「<」之后绝不会是正文，整段切掉
    if let Some(p) = out.find(['<', '＜']) {
        out.truncate(p);
        out = out.trim_end().to_string();
    }
    if out.is_empty() {
        return Err(ZhErr::Bad("模型返回空".to_string()));
    }
    if is_tail_halluc(&out) {
        return Err(ZhErr::Tail);
    }
    out = trim_runaway(&out);
    if has_kana(&out) {
        return Err(ZhErr::Bad("译文残留假名（模型原样抄了日文）".to_string()));
    }
    // 日译中的正常长度是原文的 0.5~0.9 倍；超过 2.2 倍基本是复读或串行
    let jl = jp.chars().count() as f64;
    let zl = out.chars().count() as f64;
    if zl > jl * 2.2 + 10.0 {
        return Err(ZhErr::Bad(format!("译文异常过长（{zl} 字 / 原文 {jl} 字）")));
    }
    Ok(keep_marks(jp, &out))
}

/// 云端翻译的提示词（照 PC 端 light_translate.py 的 CLOUD_SYSTEM_ASMR）。
/// 面向通用大模型写：短句、口语、拟声词音效化、忠实性描写而不是省略回避。
const CLOUD_SYSTEM: &str = "你是成人向音声作品的字幕译员，把日语翻译成简体中文。\n\
只输出一行译文，不要序号、不要引号、不要解释、不要保留日文。\n\
口语化，不要翻译腔；保留原句的情绪和语气；句子要短。\n\
拟声词（ぺろ/ちゅ/れろ 等）译成对应的中文音效词，如 舔弄声、啾、咕啾、咻、噗嗤，\n\
不要译成「好可爱」「舒服」这类评价词。\n\
性描写要忠实译出，不要淡化、不要用省略号回避。\n\
句末不加句号。";

struct CloudCfg {
    url: String,
    key: String,
    model: String,
    maxfail: u32,
}

/// 云端配置只读一次（run.sh 通过环境变量传进来，App 设置里填的）。
fn cloud_cfg() -> Option<&'static CloudCfg> {
    static CFG: OnceLock<Option<CloudCfg>> = OnceLock::new();
    CFG.get_or_init(|| {
        let url = env::var("ASMR_CLOUD_URL").unwrap_or_default().trim().to_string();
        let key = env::var("ASMR_CLOUD_KEY").unwrap_or_default().trim().to_string();
        if url.is_empty() || key.is_empty() {
            return None;
        }
        // 端点允许只填域名或 /v1，这里补全成 /v1/chat/completions（同 PC 端 _chat_url）
        let url = if url.ends_with("/chat/completions") {
            url
        } else if url.ends_with("/v1") {
            format!("{url}/chat/completions")
        } else {
            format!("{}/v1/chat/completions", url.trim_end_matches('/'))
        };
        let model = env::var("ASMR_CLOUD_MODEL")
            .unwrap_or_else(|_| "deepseek-chat".to_string())
            .trim()
            .to_string();
        let maxfail = env::var("ASMR_CLOUD_MAXFAIL")
            .ok()
            .and_then(|v| v.trim().parse::<u32>().ok())
            .filter(|v| *v > 0)
            .unwrap_or(3);
        Some(CloudCfg { url, key, model, maxfail })
    })
    .as_ref()
}

static CLOUD_FAILS: AtomicU32 = AtomicU32::new(0);
static CLOUD_OFF: AtomicU32 = AtomicU32::new(0);

fn cloud_active() -> bool {
    cloud_cfg().is_some() && CLOUD_OFF.load(Ordering::SeqCst) == 0
}

/// 累计失败；到阈值就永久切本地（PC 端 _note_remote_fail 同样语义）。
fn cloud_note_fail(msg: &str) {
    let n = CLOUD_FAILS.fetch_add(1, Ordering::SeqCst) + 1;
    let max = cloud_cfg().map(|c| c.maxfail).unwrap_or(3);
    eprintln!("[云端] 第 {n}/{max} 次失败：{msg}");
    if n >= max {
        CLOUD_OFF.store(1, Ordering::SeqCst);
        eprintln!("[云端] 连续失败，切换到本地模型继续…");
    }
}

/// 走 curl 打云端（设备自带 /system/bin/curl，不引 TLS 依赖）。
/// 请求体/响应都落 ASMR_WORK（App 私有 bin 目录），避免 /tmp 权限问题。
fn cloud_chat(jp: &str, temp: f64) -> Result<String, String> {
    let cfg = cloud_cfg().ok_or_else(|| "云端未配置".to_string())?;
    let dir = env::var("ASMR_WORK")
        .unwrap_or_else(|_| env::temp_dir().to_string_lossy().into_owned());
    let req_path = format!("{dir}/_cloud_req.json");
    let resp_path = format!("{dir}/_cloud_resp.json");
    let body = json!({
        "model": cfg.model,
        "messages": [
            {"role": "system", "content": CLOUD_SYSTEM},
            {"role": "user", "content": jp}
        ],
        "temperature": temp,
        "max_tokens": 512,
        // 云端多数是「思考型」模型：不关思考会把 max_tokens 全烧在 reasoning_content 上，
        // content 回来是个半截或空串。北辰 API（api.beichenapi.com）实测
        // {"thinking":{"type":"disabled"}} 生效：completion_tokens_details.reasoning_tokens 消失、
        // finish_reason=stop、content 直接是译文。不认这个字段的服务端只会忽略它。
        "thinking": {"type": "disabled"},
        "stream": false
    })
    .to_string();
    fs::write(&req_path, &body).map_err(|e| format!("写云端请求体失败: {e}"))?;
    let _ = fs::remove_file(&resp_path);

    let out = Command::new("/system/bin/curl")
        .arg("-sS")
        .arg("-m")
        .arg("90")
        .arg("-o")
        .arg(&resp_path)
        .arg("-w")
        .arg("%{http_code}")
        .arg("-H")
        .arg("Content-Type: application/json")
        .arg("-H")
        .arg(format!("Authorization: Bearer {}", cfg.key))
        .arg("--data-binary")
        .arg(format!("@{req_path}"))
        .arg(&cfg.url)
        .output()
        .map_err(|e| format!("起 curl 失败: {e}"))?;

    let code = String::from_utf8_lossy(&out.stdout).trim().to_string();
    let raw = fs::read_to_string(&resp_path).unwrap_or_default();
    if code != "200" {
        let snippet: String = raw.chars().take(160).collect();
        let err = String::from_utf8_lossy(&out.stderr).trim().to_string();
        return Err(format!(
            "HTTP {code}{}{snippet}",
            if err.is_empty() { " ".to_string() } else { format!("（{err}）") }
        ));
    }
    let v: Value = serde_json::from_str(&raw).map_err(|e| format!("云端响应不是 JSON: {e}"))?;
    let txt = v["choices"][0]["message"]["content"]
        .as_str()
        .unwrap_or("")
        .trim()
        .to_string();
    if txt.is_empty() {
        // 思考型模型的典型症状：max_tokens 被 reasoning_content 吃光，content 是空串。
        // 说清楚是哪一种，别让用户只看到「空内容」去猜。
        let rc = v["choices"][0]["message"]["reasoning_content"]
            .as_str()
            .unwrap_or("");
        let fin = v["choices"][0]["finish_reason"].as_str().unwrap_or("");
        if !rc.trim().is_empty() {
            return Err(format!(
                "云端只返回了思考内容（finish_reason={fin}，思考 {} 字），content 为空：                 该模型是思考型，需服务端支持 thinking:disabled 或换非思考模型",
                rc.chars().count()
            ));
        }
        return Err(format!("云端返回空内容（finish_reason={fin}）"));
    }
    Ok(txt)
}

/// 探一次 /health：模型真正可服务才返回 true。
///
/// ★ 为什么不能只看 TCP 端口（2026-12-03 真机实测踩到的坑）：
///   llama-server 加载权重时端口**已经**在 LISTEN，此时请求会返回
///   HTTP 200 + {"error":{"message":"Loading model",...}}。
///   原来 wait_local_up 只做 TcpStream::connect 判活，端口一通就立刻返回，
///   于是降级后头几句全打在「还在加载」上，3 次重试 400/800ms 内根本等不到
///   模型就绪 → 整片字幕被写成 [未译]。实测日志：
///     [云端] 连续失败，切换到本地模型继续…
///     [1] 翻译失败（已重试 3 次）: 响应里没有 choices[0].message.content:
///         "{\"error\":{\"message\":\"Loading model\",\"type\":\"unavailable_error\",\"code\":503}}"
fn health_ok(port: u16) -> bool {
    let addr = format!("127.0.0.1:{port}");
    let mut sock = match TcpStream::connect(&addr) {
        Ok(s) => s,
        Err(_) => return false,
    };
    sock.set_read_timeout(Some(Duration::from_secs(3))).ok();
    let req = format!(
        "GET /health HTTP/1.1\r\nHost: {addr}\r\nConnection: close\r\n\r\n"
    );
    if sock.write_all(req.as_bytes()).is_err() {
        return false;
    }
    sock.flush().ok();
    let mut raw = Vec::new();
    if sock.read_to_end(&mut raw).is_err() {
        return false;
    }
    let text = String::from_utf8_lossy(&raw);
    // 只有 body 里出现 "ok" 且不含 Loading model 才算真就绪
    text.contains("\"status\":\"ok\"") && !text.contains("Loading model")
}

/// 云端刚降级时本地服务可能还在加载：等到 /health 真的 ok（最多 secs 秒）。
fn wait_local_up(port: u16, secs: u64) {
    for i in 0..secs {
        if health_ok(port) {
            if i > 0 {
                eprintln!("[云端] 本地模型已就绪（等了 {i}s）");
            }
            return;
        }
        if i == 0 {
            eprintln!("[云端] 等本地模型加载完成（端口通了不代表能翻译，要看 /health）…");
        }
        std::thread::sleep(Duration::from_secs(1));
    }
    eprintln!("[云端] 等了 {secs}s 本地模型仍未就绪，继续尝试");
}

/// 单句翻译：chat 接口 + 质量闸。
fn translate_one(port: u16, jp: &str, temp: f64) -> Result<String, String> {
    let raw = chat_once(port, jp, temp)?;
    match finish_zh(jp, &raw) {
        Ok(z) => Ok(z),
        Err(ZhErr::Tail) => Err(ERR_TAIL.to_string()),
        Err(ZhErr::Bad(e)) => Err(e),
    }
}

/// 尾部套话的哨兵错误：translate_retry 见到它**不重试**，直接原样上抛。
const ERR_TAIL: &str = "__TAIL_HALLUC__";

fn translate_retry(port: u16, jp: &str) -> Result<String, String> {
    let mut last = String::from("未知错误");
    // 云端一旦降级，后面所有句子都走本地；第一次本地请求前先确认端口能连。
    let mut local_checked = false;
    let max_cloud = cloud_cfg().map(|c| c.maxfail).unwrap_or(3);
    let mut cloud_tries = 0u32;
    let mut attempt = 0u32;
    let mut guard = 0u32;
    // ★ 云端失败不占本地重试次数（2026-12-03 设备实测 bug，已修）：
    //   原来云端和本地共用 attempt < 3 的同一个预算。云端连挂 3 次就把预算烧光，
    //   第 3 次失败时虽然已经置 CLOUD_OFF（本该切本地），但循环也就此结束，
    //   这一句直接上抛 Err → 字幕里落一条 [未译]。
    //   实测证据（ja30x.mp4，端点填 127.0.0.1:1 强制拒连）：
    //     [云端] 第 3/3 次失败 → [云端] 连续失败，切换到本地模型继续…
    //     [1] 翻译失败（已重试 3 次）: HTTP 000（curl: (7) …Connection refused）
    //     → 4 条字幕全是 [未译] 日文原文。
    //   现在云端有独立预算（max_cloud，用完即转本地），本地仍然有自己的 3 次。
    while guard < 32 {
        guard += 1;
        let temp = if attempt == 0 { 0.1 } else { 0.3 };
        if cloud_active() && cloud_tries < max_cloud {
            cloud_tries += 1;
            let r: Result<String, String> = match cloud_chat(jp, temp) {
                Ok(t) => {
                    CLOUD_FAILS.store(0, Ordering::SeqCst);
                    finish_zh(jp, &t).map_err(|e| match e {
                        ZhErr::Tail => ERR_TAIL.to_string(),
                        ZhErr::Bad(m) => m,
                    })
                }
                Err(e) => {
                    cloud_note_fail(&e);
                    Err(e)
                }
            };
            match r {
                Ok(t) if !t.trim().is_empty() => return Ok(t),
                Ok(_) => last = "模型返回空".to_string(),
                Err(e) => last = e,
            }
            // 云端这一轮不计入 attempt：下一轮云端预算若已用尽，就从 attempt=0 走本地。
            continue;
        }
        if !local_checked {
            local_checked = true;
            if cloud_cfg().is_some() {
                wait_local_up(port, 180);
            }
        } else if last.contains("Loading model") {
            // 模型还在加载（llama-server 此时端口已开，响应是 503 Loading model）：
            // 不消耗重试次数，等就绪再来一次。
            wait_local_up(port, 180);
        }
        match translate_one(port, jp, temp) {
            Ok(t) if !t.trim().is_empty() => return Ok(t),
            Ok(_) => last = "模型返回空".to_string(),
            Err(e) => last = e,
        }
        attempt += 1;
        if attempt >= 3 {
            break;
        }
        std::thread::sleep(Duration::from_millis(400 * attempt as u64));
    }
    Err(last)
}

fn main() {
    let args: Vec<String> = env::args().skip(1).collect();
    if args.len() < 2 {
        eprintln!(
            "用法: asmr_mobile <asr输出.txt> <out.srt> [--port 18081] [--no-translate] [--seg-sec 20] [--lead 1.5] [--backfill SV输出.txt] [--total-win N]"
        );
        exit(2);
    }
    let input = args[0].clone();
    let output = args[1].clone();
    let mut port: u16 = 18081;
    let mut do_translate = true;
    // 可选补车道（SenseVoice）输出文件：给了就走"zipformer 主 + SV 补漏"的融合，
    // 不给就退回原来的单车道。
    let mut backfill: Option<String> = None;
    // 总窗口数：run.sh 切出的窗口数（含空窗）。融合时用它在 time 轴上把结尾空窗补齐。
    // 不传时从主车道解析结果里推最大窗口 + 1。
    let mut total_win: usize = 0;
    let mut seg_sec: f64 = 20.0;
    // run.sh 逐窗口切段时每段归属区两侧各留了 lead 秒余量，绝对时间要整体左移这么多，
    // 段内 ts < lead 的前置区也要丢掉。默认 0 是为了「手动单独调用本程序」时行为不变；
    // run.sh 会显式传 --lead。
    let mut lead: f64 = 0.0;
    // A/B 用：--no-merge 关掉碎片合并，同一个二进制内对比，避免两次编译引入偏差
    let do_merge = !std::env::var("ASMR_NO_MERGE").is_ok_and(|v| v == "1");
    // --scan <file>：只扫描主车道，把"哑窗/空窗"窗口号（每行一个）写到 file 后退出。
    // 供 run.sh 读列表去对这些窗口单独补跑 SenseVoice。不翻译、不写 SRT。
    let mut scan_out: Option<String> = None;
    let mut i = 2;
    while i < args.len() {
        match args[i].as_str() {
            "--port" if i + 1 < args.len() => {
                port = args[i + 1].parse().unwrap_or(18081);
                i += 2;
            }
            "--seg-sec" if i + 1 < args.len() => {
                seg_sec = args[i + 1].parse().unwrap_or(20.0);
                i += 2;
            }
            "--lead" if i + 1 < args.len() => {
                lead = args[i + 1].parse().unwrap_or(0.0);
                i += 2;
            }
            "--no-translate" => {
                do_translate = false;
                i += 1;
            }
            "--backfill" if i + 1 < args.len() => {
                backfill = Some(args[i + 1].clone());
                i += 2;
            }
            "--total-win" if i + 1 < args.len() => {
                total_win = args[i + 1].parse().unwrap_or(0);
                i += 2;
            }
            "--scan" if i + 1 < args.len() => {
                scan_out = Some(args[i + 1].clone());
                i += 2;
            }
            other => {
                eprintln!("未知参数: {other}");
                exit(2);
            }
        }
    }
    if seg_sec <= 0.0 {
        seg_sec = 20.0;
    }
    if !lead.is_finite() || lead < 0.0 {
        lead = 0.0;
    }

    let raw = match fs::read_to_string(&input) {
        Ok(r) => r,
        Err(e) => {
            eprintln!("[错误] 读不到 {input}: {e}");
            exit(1);
        }
    };

    // 有 JSON 行就走多文件格式，否则退回 vad-asr 的 `a -- b: text`
    let is_json = raw
        .lines()
        .any(|l| l.trim_start().starts_with("{\"text\"") || l.trim_start().starts_with("{"));

    // 融合模式：main=(zipformer 主)、backfill=(SenseVoice 补)。否则单车道。
    // asmr_mobile 只负责"解析+融合+翻译+写字幕"，识别本身在 run.sh 完成：
    // run.sh 先跑全片 zipformer 得 main，再用 --scan 定位哑窗，只对哑窗单独跑
    // SenseVoice 得 backfill。两个文件的 JSON 格式同构（text/timestamps/tokens）。
    let mut segs: Vec<Seg>;
    if is_json {
        let main_lane = parse_sherpa(&input, &raw, seg_sec, lead);
        // --scan：只输出哑窗/空窗列表，不翻译不写 SRT。
        if let Some(scan_path) = &scan_out {
            let tw = if total_win > 0 {
                total_win
            } else {
                main_lane.win_of.iter().max().map(|m| (*m + 1) as usize).unwrap_or(0)
            };
            let need = find_dumb_windows(&main_lane, tw);
            let body = need.iter().map(|n| n.to_string()).collect::<Vec<_>>().join("
");
            if let Err(e) = fs::write(scan_path, body + "
") {
                eprintln!("[错误] 写 {scan_path} 失败: {e}");
                exit(1);
            }
            eprintln!(
                "扫描完成：{} 个哑窗/空窗（总窗 {}，主 {} 段）-> {}",
                need.len(),
                tw,
                main_lane.segs.len(),
                scan_path
            );
            exit(0);
        }
        if let Some(sv_path) = &backfill {
            let sv_raw = match fs::read_to_string(sv_path) {
                Ok(r) => r,
                Err(e) => {
                    eprintln!("[错误] 读不到补车道 {sv_path}: {e}");
                    exit(1);
                }
            };
            let sv_lane = parse_sherpa(sv_path, &sv_raw, seg_sec, lead);
            // 总窗口数：优先 --total-win，其次从主车道最大窗口推（+1 含尾部空窗）。
            let tw = if total_win > 0 {
                total_win
            } else {
                main_lane.win_of.iter().max().map(|m| (*m + 1) as usize).unwrap_or(0)
            };
            eprintln!("融合模式：主 {} 段，补 {} 段，总窗 {}，哑窗/空窗替换 …",
                main_lane.segs.len(), sv_lane.segs.len(), tw);
            let (mu, rw) = fuse_lanes(main_lane, sv_lane, tw);
            segs = mu;
            if !rw.is_empty() {
                eprintln!("补漏替换了 {} 个窗口：{:?}", rw.len(), rw);
            }
        } else {
            segs = main_lane.segs;
        }
    } else {
        segs = parse_vad(&input, &raw);
    }

    if segs.is_empty() {
        eprintln!("[错误] {input} 里没有解析到任何分段");
        exit(1);
    }

    // 时间轴兜底：保证单调递增、后一条不早于前一条结束
    segs.sort_by(|a, b| a.start.partial_cmp(&b.start).unwrap_or(std::cmp::Ordering::Equal));
    let mut last_end = 0.0f64;
    for s in segs.iter_mut() {
        if s.start < last_end {
            s.start = last_end;
        }
        if s.end <= s.start {
            s.end = s.start + 1.0;
        }
        last_end = s.end;
    }

    // 断句 → 合并碎片（放在翻译之前，理由见 merge_segs 注释）
    let before = segs.len();
    if do_merge {
        segs = merge_segs(segs);
    }
    if do_merge && before != segs.len() {
        eprintln!(
            "碎片合并：{} 段 -> {} 段（并掉 {} 条，翻译请求随之减少）",
            before,
            segs.len(),
            before - segs.len()
        );
    }

    eprintln!(
        "解析到 {} 段（{}，合并{}），开始{}…",
        segs.len(),
        if is_json { "sherpa 多文件" } else { "vad-asr" },
        if do_merge { "开" } else { "关" },
        if do_translate { "翻译" } else { "写字幕" }
    );

    let t0 = Instant::now();
    let mut srt = String::new();
    let mut lrc = String::new();
    let mut failed = 0usize;
    // 拟声词/专名归一的命中段数（只用于收尾日志，方便验证是否真的生效）
    let mut ono_hits = 0usize;
    // App 侧「共 N 段 / 第 k 段」与进度条靠这个文件：每处理完一段覆盖写一次
    // 格式："<已处理> <总数>"。没设环境变量就不写（命令行手跑时无副作用）。
    let prog_path = std::env::var("ASMR_PROGRESS").ok();
    // App 侧「字幕内容实时预览」：每翻完一句就往这个文件追加一行，
    // 格式 "<start>\t<end>\t<原文>\t<译文>"。最终 srt/lrc 仍在循环结束后一次落盘，
    // 所以这个文件是翻译阶段唯一能让 App 看到内容的东西。
    // 结尾套话丢弃计数（见 is_tail_halluc）
    let mut dropped_tail = 0usize;
    let mut prev_file = std::env::var("ASMR_PREVIEW")
        .ok()
        .and_then(|p| fs::OpenOptions::new().create(true).append(true).open(p).ok());
    let total = segs.len();
    for i in 0..total {
        let s = &segs[i];
        // 送模型前把拟声词/专名换成中文（见 ono_fix）
        let (ja, hit) = ono_fix(&s.text);
        if hit {
            ono_hits += 1;
        }
        let zh = if !do_translate {
            s.text.clone()
        } else {
            match translate_retry(port, &ja) {
                Ok(t) => t,
                // 结尾套话幻觉：这条不写字幕。见 is_tail_halluc 的注释。
                Err(e) if e == ERR_TAIL => {
                    dropped_tail += 1;
                    eprintln!("  [{}] 结尾套话幻觉，丢弃这条: {}", i + 1, s.text);
                    continue;
                }
                Err(e) => {
                    failed += 1;
                    eprintln!("  [{}] 翻译失败（已重试 3 次）: {e}", i + 1);
                    // 留原文但加标记：以前静默塞日文，用户根本不知道哪几条没翻译
                    format!("[未译] {}", s.text)
                }
            }
        };
        if i < 200 || i % 20 == 0 {
            eprintln!("[{:>7.2}s -> {:>7.2}s] {}", s.start, s.end, zh);
        }
        if let Some(p) = &prog_path {
            let _ = fs::write(p, format!("{} {}\n", i + 1, total));
        }
        if let Some(f) = prev_file.as_mut() {
            let _ = writeln!(
                f,
                "{:.2}\t{:.2}\t{}\t{}",
                s.start,
                s.end,
                s.text.replace('\t', " "),
                zh.replace('\t', " ")
            );
        }
        srt.push_str(&format!(
            "{}\n{} --> {}\n{}\n\n",
            i + 1,
            fmt_ts(s.start),
            fmt_ts(s.end),
            zh
        ));
        // LRC 逐行同步歌词（给音乐播放器）：[mm:ss.xx]中文
        lrc.push_str(&format!("[{}]{}\n", fmt_lrc_ts(s.start), zh));
    }

    if let Err(e) = fs::write(&output, srt) {
        eprintln!("[错误] 写 {output} 失败: {e}");
        exit(1);
    }
    // 顺带写一份 LRC 逐行同步歌词（给音乐播放器），和 SRT 同一条目同时间轴。
    let out_lrc = lrc_out_path(&output);
    if let Err(e) = fs::write(&out_lrc, &lrc) {
        eprintln!("[错误] 写 {out_lrc} 失败: {e}");
        exit(1);
    }
    let el = t0.elapsed().as_secs_f64();
    eprintln!(
        "完成：{} 段，失败 {}，耗时 {:.1} 秒（{:.2} 秒/句）-> {}",
        segs.len(),
        failed,
        el,
        el / segs.len() as f64,
        output
    );
    if ono_hits > 0 {
        eprintln!(
            "拟声词/专名归一命中 {} / {} 段（送模型前已替换成中文）",
            ono_hits, total
        );
    }
    if dropped_tail > 0 {
        eprintln!("其中 {} 条是结尾套话幻觉，已丢弃（见 is_tail_halluc）", dropped_tail);
    }
    if failed > 0 {
        eprintln!(
            "注意：{} / {} 条翻译失败（已在字幕里标 [未译]，可重跑该文件）",
            failed,
            segs.len()
        );
    }
    if failed > 0 && failed == segs.len() {
        exit(1);
    }



}

#[cfg(test)]
mod ono_tests {
    use super::*;

    #[test]
    fn roots_need_two_repeats() {
        // 普通词：かり(借り) / パン(面包) / いく(行く) / こり(懲り) 单次出现不许动
        assert_eq!(ono_fix("かり").0, "かり");
        assert_eq!(ono_fix("パン").0, "パン");
        assert_eq!(ono_fix("いく").0, "いく");
        assert_eq!(ono_fix("こり").0, "こり");
    }

    #[test]
    fn roots_replace_whole_run() {
        assert_eq!(ono_fix("コリコリ").0, "咯吱咯吱");
        // 整串替换：三个基根也只输出一次中文，不留「コリ」残渣
        assert_eq!(ono_fix("コリコリコリ").0, "咯吱咯吱");
        assert_eq!(ono_fix("ぱんぱん").0, "啪啪");
        assert_eq!(ono_fix("あ、コリコリコリって").0, "あ、咯吱咯吱って");
    }

    #[test]
    fn names_replace_once() {
        assert_eq!(ono_fix("ホームス君").0, "霍姆斯君");
        assert_eq!(ono_fix("オナホ").0, "飞机杯");
    }

    #[test]
    fn plain_text_untouched() {
        let s = "今日はいい天気ですね。";
        assert_eq!(ono_fix(s).0, s);
        assert!(!ono_fix(s).1);
    }
}
