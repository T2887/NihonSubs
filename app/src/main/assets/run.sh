#!/system/bin/sh
# 手机端一键字幕：媒体文件 -> 16k wav -> 切段 + SenseVoice -> gemma-4-E2B 翻译 -> SRT+LRC
#
# 用法（在手机上）：
#     sh run.sh <输入文件> [输出.srt]（产物：<同名>.chs.srt 与 <同名>.chs.lrc，
#     由 ASMR_FMT=srt|lrc|both 决定留哪份，默认 both）
#
# 依赖（可执行文件在 nativeLibraryDir 里，改名成 libXXX.so 才能 exec）：
#     libffmpeg.so  libsherpaoffline.so  libasmrmobile.so  libllamaserver.so
#     + libonnxruntime.so / libsherpa-onnx-c-api.so / libsherpa-onnx-cxx-api.so
#     + 模型 model.int8.onnx / gemma.gguf，数据文件 tokens.txt
#
# 为什么按 20 秒切段再识别（重要，别再改回整段 VAD）：
#   ASMR 音声里有大量喘息、耳语、环境音，Silero VAD 把它们全判成语音，
#   整段 VAD 会「一直不断句」。实测 1.5 小时素材无论阈值 0.5/0.6/0.7、
#   min-silence 0.1/0.2、max-speech 5/10，都只切出 45~55 段，
#   字幕直接漏掉大段内容。切成固定 20 秒小段后，每段都有输出，不再漏。
#   多文件一次交给 sherpa-onnx-offline，模型只加载一次（省 1.6s × 段数）。
#
# 其他实测约束：
#   · 只绑 4 个大核（taskset 0F0）—— 全 8 核会把小核拖进来，慢 27 倍
#   · llama-server 没起会自动起一次，起过就不再起
#   · 中间 wav、切段目录、识别文本用完即删（手机上空间宝贵）

# 可执行文件在 nativeLibraryDir（APK 安装后才有 exec 权限）；数据文件在工作目录
D="${ASMR_LIB:-$(cd "$(dirname "$0")" && pwd)}"
W="${ASMR_WORK:-$D}"
LLAMA_DIR="$W"
BIN_FFMPEG="$D/libffmpeg.so"
BIN_SHERPA="$D/libsherpaoffline.so"
BIN_MT="$D/libasmrmobile.so"
BIN_LLAMA="$D/libllamaserver.so"
PORT=18081
SEG_SEC=20

# ── 段首前置与重叠窗口（LEAD / 窗口长度）───────────────────────
# ★ 为什么需要前置（实测，别删）：
#   日语 zipformer-ja 是 RNN-T，在没有任何上文的「冷启动」段里会整句丢失段首。
#   20 秒硬切的 90 秒素材实测 4/5 段中招：_t02 丢「私とお姉」、_t03 丢
#   「との続きを楽しみにしています」、_t04 丢「毎日ご主人様のこと考えていますよ」。
#   把同一段前面补 1.5 秒**真实音频**后全部找回，RTF 不变（0.068 对 0.065）。
#   是缺上文，不是模型缺陷、也不是硬切不好。冷启动不可靠区约 1.0~1.5 秒。
#
# ★ 为什么不能「整段垫一次静音再照原样硬切」（试过，被真机 A/B 否掉，别改回去）：
#   那样只等于把切点整体前移 1.5 秒，**只有第 0 段真的拿到了前置**，
#   第 1 段以后段首依旧是零上下文冷启动，只是把丢词的位置从 40 秒挪到了 60 秒。
#   实测：旧方案丢「お姉」（40 秒边界），垫静音方案丢「アニメか」（60 秒边界）。
#   对照实验（同素材同模型）：real[38.5,60] 认出「私とお姉ちゃんは…」，
#   real[40,60] 的开头却是「ちゃんは…」——丢掉的就是没有前置的那 1.5 秒。
#
# 做法：**逐窗口取 23 秒**，每个窗口两侧都留 1.5 秒余量，谁也不截断谁：
#   窗口 0 = 1.5s 静音 ++ 真实 [0, 21.5]        长度 23.0s
#   窗口 k = 真实 [20k-1.5, 20k+21.5]           长度 23.0s（k>=1）
#   归属：窗口 k 只认 local ts >= 1.5 的 token，即真实 [20k, 20k+20]。
#   开头那 1.5 秒余量是给模型补上下文；结尾那 1.5 秒余量是保证压在边界上的
#   那个字**在窗口里是完整的**（不然会被切成半个字，实测就会丢词）。
#   归属区间首尾相接且互不重叠：[0,20)、[20,40)、[40,60)…
#   换算：真实 = local + (k*SEG_SEC - LEAD)，也就是 asmr_mobile 的 offset；
#   被丢掉的 local < LEAD 恒等于 1.5 秒（第 0 段丢掉的只是垫出来的静音）。
# ★ 下面第 4 步跑 asmr_mobile 时要把它作为 --lead 传回去，两处必须同值；
#   改这里记得同步改；LEAD_MS 恒等于 LEAD_SEC*1000。
# 代价实测：-ss/-t 逐窗口切，0.08 秒/窗口；1.5 小时素材约 270 个窗口 ≈ 22 秒。
LEAD_MS=1500
LEAD_SEC=1.5
# 窗口长度（秒）。mksh 不做浮点，所以用 LEAD_MS 推整数：20 + 2*1500/1000 = 23
LEAD_WIN=$((SEG_SEC + 2 * LEAD_MS / 1000))
# 一个「切满」窗口的字节数：23s × 16000Hz × 2B = 736000，加 78 字节 WAV 头。
# 小于它就说明切到了文件末尾（该窗口即最后一段）；小到 0.1 秒以下则是空窗口。
FULL_WIN=735000

# ── 挑大核（不能硬编码 taskset 0F0）─────────────────────────────
# 0F0 只适合「4 小核在 cpu0-3、4 大核在 cpu4-7」这种布局（天玑 1000+ 就是）。
# 换到 1+3+4（X3 + A715 + A510）、2+2+4、或者 CPU 编号顺序不同的机器上，
# 0F0 可能正好绑到小核上 —— 实测小核跑 llama 比大核慢 27 倍。
# 所以按 cpufreq 的最高频率排序，动态取前 4 个核；读不到频率就不绑核。
pick_big_cores() {
    want=$1
    tmp="$W/_cpu_$$.txt"
    : > "$tmp"
    for c in /sys/devices/system/cpu/cpu[0-9]*; do
        n=${c##*/cpu}
        case "$n" in ''|*[!0-9]*) continue ;; esac
        f=$(cat "$c/cpufreq/cpuinfo_max_freq" 2>/dev/null)
        case "$f" in ''|*[!0-9]*) f=0 ;; esac
        echo "$f $n" >> "$tmp"
    done
    total=$(wc -l < "$tmp" | tr -d ' ')
    case "$total" in ''|*[!0-9]*) total=0 ;; esac
    mask=0
    n_sel=0
    if [ "$total" -gt 0 ]; then
        # 频率降序取前 want 个（sort -rn 在 toybox/busybox 都有）
        for n in $(sort -rn "$tmp" | head -n "$want" | awk '{print $2}'); do
            mask=$((mask | (1 << n)))
            n_sel=$((n_sel + 1))
        done
    fi
    rm -f "$tmp"
    echo "$mask $n_sel"
}

BIG=$(pick_big_cores 4)
CPU_MASK=${BIG%% *}
# 模型计算线程数固定压到 2（2026-11-10）：实测 4 线程连跑多窗会触发
# boot.reason=kernel_panic,oom 内核重启（7.6GB 内存被 zipformer+系统驻留+SwapCached 顶穿）。
# 2 线程单窗即可正常跑（RTF≈0.076），速度损失可接受但稳定得多。不要改回 4。
THREADS=2
case "$THREADS" in ''|*[!0-9]*|0) THREADS=2 ;; esac
[ "$THREADS" -gt 2 ] && THREADS=2
# 翻译进程单独给 4 线程（2026-12-03 换 E2B 后定）：E2B 的 prompt 有 230+ token，
# 批量翻 8 句时 prompt eval 占大头。实测同机同句 -t 4 是 27.33 ms/token，
# -t 2 约 43 ms/token（E2B 那次 6 句测试）；llama-server 不是每线程一份 KV，
# 4 线程不会像 zipformer 那样把内存顶穿。识别仍用上面的 2 线程，别混用。
LLAMA_THREADS=4
case "$LLAMA_THREADS" in ''|*[!0-9]*|0) LLAMA_THREADS=4 ;; esac
[ "$LLAMA_THREADS" -gt 4 ] && LLAMA_THREADS=4
if [ "$CPU_MASK" = "0" ]; then
    TASKSET=""
else
    # toybox 的 taskset 只认纯十六进制（不带 0x），实测 `taskset 0xf0` 报 bad mask
    TASKSET="taskset $(printf '%X' "$CPU_MASK")"
fi

# 推理进程降一级 nice：2 线程绑大核已经避免了抢满 CPU，但系统进程（system_server）
# 还需要预留余量——2026-11-11 实测整机 ANR 是系统侧先倒，留点余量能少犯。
NICE="nice -n 10"
command -v nice > /dev/null 2>&1 || NICE=""

# 每批窗口数（2026-11-11 实测，别随手改大）：libsherpaoffline.so 的内存是**按批累积**的，
# 单进程峰值实测 1 段 461 MB / 3 段 835 MB / 6 段 1410 MB（约每段 +190 MB，不释放）。
# 24 段一批时真机跑到过 2.5~4.1 GB，把 7.6 GB 机器顶穿（SwapFree 归 0、kswapd0 96%、
# iow 528%、整机 ANR）。取 4 段一批（约 1.0 GB 峰值），代价只是模型多加载几次。
# 可用 ASMR_BATCH 覆盖（上限 8）。
BATCH="${ASMR_BATCH:-4}"
case "$BATCH" in ''|*[!0-9]*|0) BATCH=4 ;; esac
[ "$BATCH" -gt 8 ] && BATCH=8

IN="$1"
if [ -z "$IN" ]; then
    echo "用法: sh $0 <输入媒体文件> [输出.srt]"
    exit 2
fi
if [ ! -f "$IN" ]; then
    echo "[错误] 找不到文件: $IN"
    exit 2
fi

BASE=$(basename "$IN")
STEM=${BASE%.*}
# 输出名一律从输入文件的真实文件名推导。
# 曾经由 App 拼好路径传进来，结果队列里存着旧路径（例如视频改名后仍留着带 @ 的名字），
# 生成的字幕和磁盘上的视频名对不上，播放器就找不到同名字幕 → 只能手选。
OUTDIR="$2"
SUF="${ASMR_SUFFIX:-.chs}"
if [ -n "$OUTDIR" ] && [ "${OUTDIR%.srt}" != "$OUTDIR" ]; then
    OUT="$OUTDIR"                                   # 兼容旧调用：第二参数直接给 .srt
elif [ -n "$OUTDIR" ]; then
    OUT="$OUTDIR/$STEM$SUF.srt"                     # 只给目录，名字自己算
else
    OUT="$(dirname "$IN")/$STEM$SUF.srt"
fi

# 语言：zh = 译成中文（默认）；ja = 只写日文字幕（加 --no-translate，跳过翻译服务）
case "${ASMR_LANG:-zh}" in
    ja|jp|japanese) LANG_JA=1 ;;
    *)              LANG_JA=0 ;;
esac
MT_FLAG=""
[ "$LANG_JA" = "1" ] && MT_FLAG="--no-translate"

WAV="$W/_asmr_$$.wav"
TXT="$W/_asmr_$$.txt"
SEGDIR="$W/_seg_$$"
# 融合车道：zipformer 主输出、SenseVoice 补输出、待补窗口列表
ZIP_TXT="$W/_asmr_$$_zip.txt"
SV_TXT="$W/_asmr_$$_sv.txt"
DUMB_LIST="$W/_asmr_$$_dumb.txt"
# 翻译阶段的「字幕内容实时预览」：native 层每翻一句追加一行
PREVIEW="$W/_mt_preview"
SV_PROG="$W/_sv_progress"
t_start=$(date +%s)

cleanup() {
    # WAV 可能等于用户自己交进来的 .wav，别把他的原文件删了
    if [ -n "$WAV" ] && [ "$WAV" != "$IN" ]; then rm -f "$WAV"; fi
    rm -f "$TXT" "$ZIP_TXT" "$SV_TXT" "$DUMB_LIST"
    rm -rf "$SEGDIR"
    # 进度 / 错误输出也是这一趟的临时文件，一起收掉，
    # 否则 App 私有目录里会越堆越多（分段音频能到几百 MB）。
    rm -f "$W/_asr_progress" "$W/_mt_progress" "$W/_sv_progress" "$W/asr.err" "$PREVIEW"
}

# 无论正常结束、报错退出还是被 SIGTERM（App 点「停止」）都要清干净；
# 只有 kill -9 才拦不住 —— 那种情况由 App 下次启动时的 cleanWorkFiles() 兜底。
trap 'cleanup' EXIT INT TERM HUP

# 找模型目录：gemma.gguf（翻译模型，gemma-4-E2B ASMR 微调版）必需；识别车道可选 zipformer 和 SenseVoice 两套。
#   · <dir>/zipformer-ja/{...}  = zipformer 主车道
#   · <dir>/model.int8.onnx    = SenseVoice 补车道
# 识别策略（zipformer 主、SV 补漏）：
#   两套都在 → 先 zipformer 全片，对它的"哑窗/空窗"再单独补跑 SenseVoice，融合后翻译。
#   只有 zipformer → 单车道（识别可能漏句，无法补）。
#   只有 SenseVoice → 单车道回退（覆盖最广，和图内默认一致）。
# 识别模型放子目录是为了和 SenseVoice 的 tokens.txt 隔离：$W 本身就在候选列表里，
# 而 SenseVoice 的 tokens 固定叫 $W/tokens.txt、zipformer 的也叫 tokens.txt，同名会互相覆盖。
MODEL_DIR=""
ASR_NAME=""
ZIP_DIR=""
ZIP_READY=0
SV_DIR=""
SV_READY=0
SV_TOKENS=""
# 第一优先：App 传进来的私有目录（/data/user/0/com.nihonsubs/files/models）。
# 2026-11-11 加固：模型别放 /sdcard（FUSE），llama mmap 1.1 GB 模型时缺页会把系统拖垮。
for d in $ASMR_MODEL "$W/models" "$W" \
         /sdcard/Android/data/com.nihonsubs/files/models \
         /storage/emulated/0/Android/data/com.nihonsubs/files/models \
         /storage/emulated/0/Download/asmr-models; do
    [ -f "$d/gemma.gguf" ] || continue
    [ -n "$MODEL_DIR" ] || MODEL_DIR="$d"
    if [ -f "$d/zipformer-ja/encoder.int8.onnx" ] && [ -f "$d/zipformer-ja/decoder.onnx" ] && \
       [ -f "$d/zipformer-ja/joiner.onnx" ] && [ -f "$d/zipformer-ja/tokens.txt" ] && [ "$ZIP_READY" -eq 0 ]; then
        ZIP_DIR="$d/zipformer-ja"; ZIP_READY=1
        [ -n "$ASR_NAME" ] && ASR_NAME="$ASR_NAME + zipformer-ja"
    fi
    if [ -f "$d/model.int8.onnx" ] && [ "$SV_READY" -eq 0 ]; then
        SV_DIR="$d"; SV_READY=1
        if [ -f "$d/tokens.txt" ]; then SV_TOKENS="$d/tokens.txt"
        elif [ -f "$W/tokens.txt" ]; then SV_TOKENS="$W/tokens.txt"; fi
        [ -n "$ASR_NAME" ] && ASR_NAME="$ASR_NAME + SenseVoice"
    fi
done
if [ -z "$MODEL_DIR" ]; then
    echo "[错误] 找不到模型（必须有 gemma.gguf）"
    echo "[错误] 请用 App 里的「导入模型」按钮选 asmr-models.zip"
    exit 1
fi
# 识别模式由 App 的「识别模式」按钮决定（ASMR_ASR）：
#   fusion（默认）= zipformer 主 + SenseVoice 补漏：覆盖广、更准，速度略慢
#   zip           = 只用 zipformer：认得更准，安静段/纯音效段可能漏句
#   sv            = 只用 SenseVoice：快、覆盖广，长难句容易错
case "${ASMR_ASR:-fusion}" in
    zip|zipformer) ASR_WANT="zip" ;;
    sv|sensevoice) ASR_WANT="sv" ;;
    *)             ASR_WANT="fusion" ;;
esac
if [ "$ASR_WANT" = "zip" ] && [ "$ZIP_READY" -ne 1 ]; then
    echo "[警告] 选了 zipformer 单模，但没装 zipformer-ja/ 那 4 个文件，按可用车道跑"
    ASR_WANT="auto"
fi
if [ "$ASR_WANT" = "sv" ] && { [ "$SV_READY" -ne 1 ] || [ -z "$SV_TOKENS" ]; }; then
    echo "[警告] 选了 SenseVoice 单模，但没装 model.int8.onnx + tokens.txt，按可用车道跑"
    ASR_WANT="auto"
fi
if [ "$ASR_WANT" = "fusion" ] && { [ "$ZIP_READY" -ne 1 ] || [ "$SV_READY" -ne 1 ] || [ -z "$SV_TOKENS" ]; }; then
    echo "[提示] 融合模式缺其中一个模型，改按现有机型单车道识别"
    ASR_WANT="auto"
fi

if [ "$ASR_WANT" = "zip" ]; then
    ASR_KIND="zipformer"
    ASR_NAME="zipformer-ja（精准）"
elif [ "$ASR_WANT" = "sv" ]; then
    ASR_KIND="sensevoice"
    ASR_NAME="SenseVoice（快、覆盖广）"
elif [ "$ZIP_READY" -eq 1 ] && [ "$SV_READY" -eq 1 ] && [ -n "$SV_TOKENS" ]; then
    ASR_KIND="fused"
    ASR_NAME="融合：zipformer 主 + SenseVoice 补漏"
elif [ "$ZIP_READY" -eq 1 ]; then
    ASR_KIND="zipformer"
    [ -n "$ASR_NAME" ] || ASR_NAME="日语 zipformer-ja"
elif [ "$SV_READY" -eq 1 ]; then
    ASR_KIND="sensevoice"
    [ -n "$ASR_NAME" ] || ASR_NAME="SenseVoice int8"
else
    echo "[错误] 没有任何识别模型（需要 zipformer-ja/ 或 model.int8.onnx + tokens.txt）"
    echo "[错误] 请用 App 里的「导入模型」按钮选 asmr-models.zip"
    exit 1
fi

case "$IN" in
    *.wav|*.WAV)
        # App 已经用系统 MediaCodec 解好了（16kHz/单声道/16bit），这里直接用
        WAV="$IN"
        echo "[1/4] 提取音频（系统解码，已由 App 完成）"
        echo "      -> $(ls -l "$WAV" | awk '{print $5}') 字节"
        ;;
    *)
        echo "[1/4] 提取音频（ffmpeg 兜底）..."
        "$BIN_FFMPEG" -y -hide_banner -loglevel error -i "$IN" -ar 16000 -ac 1 -c:a pcm_s16le "$WAV" || {
            echo "[错误] ffmpeg 提取失败"
            cleanup
            exit 1
        }
        echo "      -> $(ls -l "$WAV" | awk '{print $5}') 字节"
        ;;
esac

# 翻译服务：没起就起一个（用 -t 4 绑大核）
#
# ★ 进程名的坑（实测踩到，别再改回 pidof llama-server）：
#   可执行文件为了能在 Android 10+ 拿到 exec 权限，改名成了 libllamaserver.so。
#   于是内核里的 comm 是 "libllamaserver."（15 字符截断），cmdline basename 是
#   libllamaserver.so —— 两者都不等于 "llama-server"。
#   实测 pidof llama-server 恒为空 → 旧代码「已有进程就复用」从来没生效过：
#   每个文件都会再 nohup 起一个，新进程 bind 18081 失败退出，
#   白加载一次 1.1GB 模型（30~90 秒），而真正在服务的是上一个老进程。
#   所以判活必须用 llama_pid()，别用 pidof llama-server。
#
# --metrics：打开 /metrics 端点（Prometheus 文本），进度卡的「运行状态」行靠它取实时 tok/s。
# _llama.pid：写**当前真正活着并在服务**的 pid，App 读 /proc/<pid>/stat 算占用几个核。

llama_pid() {
    p=$(pidof libllamaserver.so 2>/dev/null)
    [ -z "$p" ] && p=$(pidof llama-server 2>/dev/null)
    # 多个实例时取第一个（最早起来的那个）
    echo $p | awk '{print $1}'
}

# 端口是否已被占用（LISTEN）。
#   为什么要单独判端口：残留的 llama-server 可能属于**别的 uid**（比如我们手工 root 跑过），
#   app 身份下 pidof 完全看不到它，但端口照样占着 → 新进程 bind 失败、0.03 秒就退出，
#   llama.log 里只留一行 "couldn't bind HTTP server socket"，然后整个翻译阶段等满 120 秒作废。
#   ss/netstat 在 Android 上未必有，/proc/net/tcp 一定有。
port_listening() {
    h=$(printf '%04X' "$PORT" 2>/dev/null)
    [ -z "$h" ] && return 1
    for f in /proc/net/tcp /proc/net/tcp6; do
        [ -r "$f" ] || continue
        if awk -v p=":$h" '$4 == "0A" && index($2, p) == length($2) - length(p) + 1 { f = 1 } END { exit !f }' "$f" 2>/dev/null; then
            return 0
        fi
    done
    return 1
}

has_metrics() {
    command -v curl > /dev/null 2>&1 || return 1
    curl -s -m 2 "http://127.0.0.1:$PORT/metrics" 2>/dev/null | grep -q prompt_tokens_total
}

# 就绪判据：有 curl 就用 /health（模型没加载完之前根本不监听，判据硬）；
# 没 curl 就退回「grep 日志里的 listening on」—— 不能直接 return 0，
# 那样等待循环会 0 秒 break，服务还没加载完就开始识别。
# 必须是 200 才算就绪：
#   · 连接失败 → curl 退出码非 0，http_code 为空
#   · 模型还在加载 → 有的版本会先 bind 端口再返回 503，此时 curl 退出码仍是 0，
#     所以**不能只看退出码**（实测出现过「等了 1s 就报就绪」的假就绪）
server_alive() {
    # 2026-11-26：日志判据优先。
    #   实测（K30U / Android 12 / run-as 身份）curl 明明在 /system/bin/curl，
    #   但 `curl -w '%{http_code}'` 在 adb shell 的 2 KB 行缓冲下拿回来是空串，
    #   于是 `!= 200` 恒成立 —— 服务早就 listening（日志里有），run.sh 却等满
    #   120 秒报「翻译服务没就绪」，整段翻译作废。
    #   日志里有 "listening on" 就说明模型已加载完、端口已 bind，判据比 curl 硬。
    #
    # ★ 2026-12-03 修「假就绪」（换 E2B 后第一次真机跑全 [未译] 的根因）：
    #   llama.cpp 的 HTTP socket 在 init_listener 阶段就 bind+listen 了，
    #   要等模型加载完才打印 "listening on"、才开始应答 /health。
    #   旧代码第一句是 `if port_listening; then return 0` —— 于是起服务才 1 秒
    #   就报「服务就绪（等了 1s）」，而 3.4 GB 的 E2B 还要再读 8 秒；
    #   [4/4] 立刻发请求，全部连接被拒 / 无应答 → 4/4 条写成 [未译]，
    #   整段只花 5 秒，llama.log 里一条请求记录都没有。
    #   ⇒ 就绪判据只认「日志里 listening on」或「/health 200」，
    #     **绝不能**只凭端口在 LISTEN。
    if grep -q "listening on http" "$LLAMA_DIR/llama.log" 2>/dev/null; then
        return 0
    fi
    if command -v curl > /dev/null 2>&1; then
        [ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 "http://127.0.0.1:$PORT/health" 2>/dev/null)" = "200" ]
    else
        return 1
    fi
}

start_llama() {
    cd "$LLAMA_DIR" || exit 1
    # 端口已有人在监听就别再起一个（起了也会 bind 失败静默退出，见 port_listening 注释）
    if port_listening; then
        echo "      -> 端口 $PORT 已有翻译服务在跑，直接复用"
        return 0
    fi
    rm -f "$LLAMA_DIR/llama.log"
    # 内存闸（2026-12-03 换 E2B 后新增）：3.4 GB 权重峰值 RSS 3.55 GB，
    # 可用内存不够时 mmap 缺页会把整机拖死（kswapd0 100%、ANR），比慢一点严重得多。
    # 识别进程刚退出时内核回收有延迟，所以先等最多 90 秒，不立刻判死。
    avail_kb() { awk '/MemAvailable/{print $2}' /proc/meminfo 2>/dev/null; }
    need_kb=2900000
    j=0
    while [ $j -lt 90 ]; do
        av=$(avail_kb)
        [ -n "$av" ] && [ "$av" -ge "$need_kb" ] && break
        [ $((j % 15)) -eq 0 ] && echo "      -> 等内存回收到 2.8 GB（当前 $(( ${av:-0} / 1024 )) MB）"
        sleep 1
        j=$((j + 1))
    done
    av=$(avail_kb)
    if [ -n "$av" ] && [ "$av" -lt "$need_kb" ]; then
        echo "      -> [警告] 可用内存只有 $(( av / 1024 )) MB（建议 2.8 GB 以上），继续但可能会卡"
    fi
    # 2026-12-03 换模型：Hy-MT2(1.1 GB) + v12a LoRA → gemma-4-E2B ASMR 微调版（3.4 GB，LoRA 已合并进权重）。
    #   为什么换：
    #     · 质量 —— PC 端同一批句子上 E2B 对我方旧模型 75 胜 / 93 平 / 31 负；
    #     · 维护 —— 只留一条翻译代码路径，只发一个模型文件（用户少下 1.1 GB）。
    #   代价：权重 3.4 GB + 4 KB 上下文 KV，常驻 RSS 实测 3.55 GB（K30U），
    #   所以「识别跑完再起翻译」这条比之前更关键（见下面 ★ 注释）。
    #
    # 不挂 --lora：该 gguf 的 LoRA 已合并，再挂会重复加权。
    # 不带 DRY：DRY 参数是给 Hy-MT2 那套退化模式调的，E2B 上没测过，先不带（宁缺勿错）。
    # -c 4096：Rust 侧一次批量翻 8 句，实测 prompt 389 token + 输出 97 token，余量够。
    nohup $NICE $TASKSET "$BIN_LLAMA" --model "$MODEL_DIR/gemma.gguf" \
        --host 127.0.0.1 --port $PORT -c 4096 -np 1 \
        --no-webui --metrics -t $LLAMA_THREADS \
        > "$LLAMA_DIR/llama.log" 2>&1 < /dev/null &
    # 就绪判据：端口能应答 /health。
    # 不用「grep 日志里的 listening on」—— 那要留日志且不能压 verbosity；
    # /health 在模型加载完之前根本不会监听，判据更硬。
    i=0
    # 180 秒：3.4 GB 模型从闪存冷读 + 首次 mmap 缺页比 1.1 GB 慢得多
    while [ $i -lt 180 ]; do
        if server_alive; then break; fi
        sleep 1
        i=$((i + 1))
    done
    if ! server_alive; then
        # 不能硬往下跑：识别照样出结果，但 [4/4] 每一句翻译都会连不上服务，
        # Rust 侧失败会回退成「原文写进 SRT」，用户拿到的是一堆没翻译的日文字幕。
        echo "[错误] 翻译服务 180 秒内没就绪，中止（日志尾部）："
        tail -5 "$LLAMA_DIR/llama.log" 2>/dev/null
        cleanup
        exit 1
    fi
    echo "      -> 服务就绪（等了 ${i}s）"
}

# ★ 翻译服务推迟到「识别全部做完」之后再起（2026-11-11 实测，别改回识别前起）：
#   llama-server 常驻 RSS ≈ 3.55 GB（3.4 GB 模型 + 4096 上下文 KV，E2B 实测峰值），
#   而识别阶段 libsherpaoffline.so 自己的峰值就有 0.5~1.4 GB。
#   两者叠加就把 7.6 GB 顶穿（实测 MemAvailable 归 0、swap 用尽、kswapd0 96%、整机 ANR）。
#   识别阶段让翻译服务完全不在内存里，是这次最重要的加固。
# 云端模式下只预热、不阻塞：翻译走云端 API，Rust 侧连续失败到阈值会自己切回本地，
# 那时本地模型若还没加载完，Rust 会先等端口（wait_local_up）。所以这里不能等 180 秒。
start_llama_bg() {
    cd "$LLAMA_DIR" || return 1
    if port_listening; then
        echo "      -> 端口 $PORT 已有翻译服务在跑，直接复用"
        return 0
    fi
    rm -f "$LLAMA_DIR/llama.log"
    nohup $NICE $TASKSET "$BIN_LLAMA" --model "$MODEL_DIR/gemma.gguf" \
        --host 127.0.0.1 --port $PORT -c 4096 -np 1 \
        --no-webui --metrics -t $LLAMA_THREADS \
        > "$LLAMA_DIR/llama.log" 2>&1 < /dev/null &
    echo "      -> 本地模型后台加载中（不阻塞，云端失败时接管）"
}

ensure_translator() {
if [ "$LANG_JA" != "1" ] && [ -n "$ASMR_CLOUD_URL" ] && [ -n "$ASMR_CLOUD_KEY" ]; then
    echo "[3/4] 云端翻译模式（模型 $ASMR_CLOUD_MODEL）：本地模型后台预热"
    start_llama_bg
    LP=$(llama_pid)
    [ -n "$LP" ] && echo "$LP" > "$LLAMA_DIR/_llama.pid"
    return 0
fi
# 仅日文字幕模式：完全不启动翻译服务（省 2 GB 内存，也省掉整段翻译时间）
if [ "$LANG_JA" = "1" ]; then
    # 上一轮任务留下的翻译服务如果还驻留着，这里顺手关掉：
    # 仅日文本来就不需要它，白占 2.2 GB 会让手机边用边紧张（实测反馈过一次整机卡死）
    OLD=$(llama_pid)
    if [ -n "$OLD" ]; then
        kill "$OLD" 2>/dev/null
        k=0
        while [ $k -lt 10 ]; do kill -0 "$OLD" 2>/dev/null || break; sleep 1; k=$((k + 1)); done
        kill -9 "$OLD" 2>/dev/null
        rm -f "$LLAMA_DIR/_llama.pid"
        echo "      -> 已释放上一轮驻留的翻译服务（仅日文不需要它）"
    fi
    echo "[3/4] 仅日文模式：跳过翻译服务"
    return 0
fi
LP=$(llama_pid)
if [ -z "$LP" ] && port_listening; then
    # pidof 看不到的残留服务（比如手工 root 跑过的那次），端口占着就复用它。
    # 但端口占着 ≠ 服务能应答（见 server_alive 的「假就绪」注释），先等它就绪。
    echo "[3/4] 端口 $PORT 已有翻译服务（进程不可见），等它就绪..."
    k=0
    while [ $k -lt 120 ]; do
        server_alive && break
        sleep 1
        k=$((k + 1))
    done
    if ! server_alive; then
        echo "[错误] 端口 $PORT 被占用，但 120 秒内没有就绪（可能是别的程序或卡死的旧服务）"
        cleanup
        exit 1
    fi
    echo "      -> 已就绪（等了 ${k}s）"
elif [ -n "$LP" ] && server_alive; then
    if has_metrics; then
        echo "[3/4] 翻译服务已在运行（复用，省一次模型加载）"
    elif command -v curl > /dev/null 2>&1; then
        # 老版本起的进程不带 --metrics，App 读不到 tok/s，重启一次
        echo "[3/4] 旧翻译服务不带 metrics，重启中..."
        kill $LP 2>/dev/null
        # 必须等旧进程真的退出再启动，否则新进程 bind 18081 失败就静默退出，
        # 而 _llama.pid 会指向这个已经死掉的新进程（实测踩过）。
        k=0
        while [ $k -lt 15 ]; do
            kill -0 $LP 2>/dev/null || break
            sleep 1
            k=$((k + 1))
        done
        kill -9 $LP 2>/dev/null
        sleep 1
        start_llama
    else
        echo "[3/4] 翻译服务已在运行（无 curl，无法确认 metrics）"
    fi
else
    echo "[3/4] 启动翻译服务（gemma-4-E2B，约 3.6 GB 内存）..."
    start_llama
fi

LP=$(llama_pid)
if [ -n "$LP" ]; then
    echo "$LP" > "$LLAMA_DIR/_llama.pid"
else
    rm -f "$LLAMA_DIR/_llama.pid"
fi
}

echo "[2/4] 语音识别（${SEG_SEC} 秒一段 + 前后各 ${LEAD_SEC}s 余量 + ${ASR_NAME}）..."
cd "$W" || exit 1
mkdir -p "$SEGDIR" || {
    echo "[错误] 建不了临时目录 $SEGDIR"
    cleanup
    exit 1
}
# 逐窗口取 LEAD_WIN 秒（详见文件头「段首前置与重叠窗口」）。
# 每个窗口一条 ffmpeg、只出一个文件，所以不用 -f segment、也不用先垫出一整份静音文件。
# 窗口 0 用 adelay 在小段前面补 LEAD_MS 静音；k>=1 直接把起点提前 LEAD_MS。
# ★ -ss/-t 都必须放在 -i 前面（输入侧 seek + 截断），这是实测最快的写法（0.08s/窗口）。
# ★ 文件名必须零填充：后面 set -- "$SEGDIR"/seg_*.wav 是按字典序排的，
#   不补零的话 seg_10.wav 会排到 seg_2.wav 前面，绝对时间就全乱了。
T0_MS=$((SEG_SEC * 1000 + LEAD_MS))
T0="$((T0_MS / 1000)).$(printf '%03d' $((T0_MS % 1000)))"
K=0
while :; do
    F=$(printf '%s/seg_%04d.wav' "$SEGDIR" $K)
    if [ $K -eq 0 ]; then
        "$BIN_FFMPEG" -y -hide_banner -loglevel error \
            -t "$T0" -i "$WAV" -af "adelay=${LEAD_MS}:all=1" \
            -ar 16000 -ac 1 -c:a pcm_s16le "$F" || {
            echo "[错误] 切段失败（窗口 $K）"
            cleanup
            exit 1
        }
    else
        SS_MS=$((K * SEG_SEC * 1000 - LEAD_MS))
        SS="$((SS_MS / 1000)).$(printf '%03d' $((SS_MS % 1000)))"
        "$BIN_FFMPEG" -y -hide_banner -loglevel error \
            -ss "$SS" -t $LEAD_WIN -i "$WAV" \
            -ar 16000 -ac 1 -c:a pcm_s16le "$F" || {
            echo "[错误] 切段失败（窗口 $K，-ss $SS）"
            cleanup
            exit 1
        }
    fi
    SZ=$(wc -c < "$F" 2>/dev/null | tr -d ' ')
    case "$SZ" in ''|*[!0-9]*) SZ=0 ;; esac
    if [ "$SZ" -lt 3200 ]; then
        # 只剩前置区、没有本窗口该管的音频：空窗口，删掉收工
        rm -f "$F"
        break
    fi
    K=$((K + 1))
    if [ "$SZ" -lt "$FULL_WIN" ]; then
        # 已切到文件末尾：本窗口就是最后一段，保留后收工
        break
    fi
done
NSEG=$K
if [ "$NSEG" -eq 0 ]; then
    echo "[错误] 没切出任何分段"
    cleanup
    exit 1
fi
echo "      -> 切成 $NSEG 段（每段 ${SEG_SEC}s，前后各留 ${LEAD_SEC}s 余量）"

# ── 识别车道统一函数：把一批 wav 用指定车道识别，JSON 追加到 $1 ──
#   $1 = 输出文件；$2 = 车道（zipformer|sensevoice）；$3.. = wav（必须在调用前写好批次标记）
#   一次把 276 个 wav 全塞进去会被 OOM killer 杀掉（实测日志出现 "Killed"），
#   所以按 $BATCH（默认 6）段一批，模型每批重载一次（约 1.7s），换来内存平稳。
recognize() {
    local dest="$1" kind="$2"; shift 2
    local chunk="" k=0 IDX=0 TOTAL=$#
    : > "$dest"
    # 进度文件：App 靠它显示「识别 x/y 段 + 速度 + 剩余时间」（不写就没有数）
    echo "0 $TOTAL" > "$W/_asr_progress"
    # 补车道进度只在融合模式写，开跑先清上一趟的残留，免得 App 误显示
    rm -f "$SV_PROG"
    while [ $# -gt 0 ]; do
        chunk="$chunk $1"
        shift
        k=$((k + 1))
        if [ $k -ge $BATCH ] || [ $# -eq 0 ]; then
            # 段号按"文件个数"累计（不是按 JSON 行数）的批次标记：某个 wav 没语音就
            # 不出 JSON 行，asmr_mobile 得靠这个标记知道"下一条 JSON 属于文件 IDX"，
            # 否则空窗之后的句子段号会错位一格。
            echo "#SEG_OFFSET $IDX" >> "$dest"
            if [ "$kind" = "zipformer" ]; then
                LD_LIBRARY_PATH="$D" $NICE $TASKSET "$BIN_SHERPA" \
                    --model-type=transducer \
                    --tokens="$ZIP_DIR/tokens.txt" \
                    --encoder="$ZIP_DIR/encoder.int8.onnx" \
                    --decoder="$ZIP_DIR/decoder.onnx" \
                    --joiner="$ZIP_DIR/joiner.onnx" \
                    --num-threads=$THREADS \
                    $chunk >> "$dest" 2>> "$W/asr.err"
            else
                LD_LIBRARY_PATH="$D" $NICE $TASKSET "$BIN_SHERPA" \
                    --sense-voice-model="$SV_DIR/model.int8.onnx" \
                    --tokens="$SV_TOKENS" \
                    --sense-voice-language=ja \
                    --num-threads=$THREADS \
                    $chunk >> "$dest" 2>> "$W/asr.err"
            fi
            IDX=$((IDX + k))
            echo "$IDX $TOTAL" > "$W/_asr_progress"
            chunk=""
            k=0
        fi
    done
}

# ── 翻译进程包装：云端降级要让人看见 ───────────────────────────
# 原来三处都写成 "$BIN_MT" ... 2>&1 | tail -3，只留最后 3 行；
# 云端连挂时最关键的「[云端] 第 1/3 次失败：…」「连续失败，切换到本地」全被吞掉，
# 用户只看到字幕里一堆 [未译]，不知道该去改 Key。这里落一份全文再挑行回显。
mt_run() {
    _mtout="$W/_mt.out"
    : > "$_mtout"
    "$@" >> "$_mtout" 2>&1
    tail -3 "$_mtout"
    if grep -q '\[云端\] 连续失败' "$_mtout"; then
        _why=$(grep '\[云端\] 第 1/' "$_mtout" | head -1 | sed 's/^\[云端\] *//')
        echo "     -> 云端不可用：$_why"
        echo "     -> 已切本地模型继续（要看全部日志：$W/_mt.out）"
    fi
    if grep -q '翻译失败' "$_mtout"; then
        echo "     -> 本机模型也失败，请查看 $W/_mt.out"
    fi
}

# ── 融合：zipformer 全片主车道 + 哑窗/空窗 SenseVoice 补车道 ──
if [ "$ASR_KIND" = "fused" ]; then
    : > "$W/asr.err"
    echo "[2/4b] 主车道识别（zipformer 全片）..."
    recognize "$ZIP_TXT" zipformer "$SEGDIR"/seg_*.wav
    echo "      -> 主车道 $(grep -c '"text"' "$ZIP_TXT" 2>/dev/null) 段"
    ZSEGS=$(grep -c '"text"' "$ZIP_TXT" 2>/dev/null)
    case "$ZSEGS" in ''|*[!0-9]*) ZSEGS=0 ;; esac
    if [ "$ZSEGS" -eq 0 ]; then
        echo "[错误] 主车道没识别出任何语音"
        if [ -s "$W/asr.err" ]; then echo "     识别器输出："; tail -5 "$W/asr.err"; fi
        cleanup
        exit 1
    fi

    # scan：asmr_mobile 扫出哑窗/空窗窗口号（每行一个），供补车道精准补漏
    "$BIN_MT" "$ZIP_TXT" /dev/null --port $PORT --seg-sec $SEG_SEC --lead $LEAD_SEC \
        --scan "$DUMB_LIST" --total-win $NSEG 2>&1 | tail -2

    if [ -s "$DUMB_LIST" ]; then
        SV_TOTAL=$(wc -l < "$DUMB_LIST" | tr -d ' ')
        echo "      -> 补车道对 $SV_TOTAL 个哑窗/空窗补跑 SenseVoice..."
        : > "$SV_TXT"
        # 补车道是一窗一进程，主车道的 _asr_progress 早已写满，
        # 不另写进度文件的话 App 在补漏那几分钟里数字完全不动（用户反馈）。
        SV_IDX=0
        echo "0 $SV_TOTAL" > "$SV_PROG"
        while read -r WN; do
            SV_IDX=$((SV_IDX + 1))
            echo "$SV_IDX $SV_TOTAL" > "$SV_PROG"
            case "$WN" in ''|*[!0-9]*) continue ;; esac
            F=$(printf '%s/seg_%04d.wav' "$SEGDIR" $WN)
            [ -f "$F" ] || continue
            # 单窗单标记：段号 = 哑窗号，绝对时间才正确
            echo "#SEG_OFFSET $WN" >> "$SV_TXT"
            LD_LIBRARY_PATH="$D" $NICE $TASKSET "$BIN_SHERPA" \
                --sense-voice-model="$SV_DIR/model.int8.onnx" \
                --tokens="$SV_TOKENS" \
                --sense-voice-language=ja \
                --num-threads=$THREADS \
                "$F" >> "$SV_TXT" 2>> "$W/asr.err"
        done < "$DUMB_LIST"
        echo "      -> 补车道 $(grep -c '"text"' "$SV_TXT" 2>/dev/null) 段"
        echo "      -> 识别阶段完成，现在才把翻译服务（约 2 GB）装进内存"
        ensure_translator
        rm -f "$W/_mt_progress"; : > "$PREVIEW"
        echo "[4/4] 融合翻译并写字幕（zipformer 保留 + SenseVoice 补漏）..."
        ASMR_PROGRESS="$W/_mt_progress" ASMR_PREVIEW="$PREVIEW" \
        mt_run "$BIN_MT" "$ZIP_TXT" "$OUT" --port $PORT --seg-sec $SEG_SEC --lead $LEAD_SEC $MT_FLAG \
            --backfill "$SV_TXT" --total-win $NSEG
    else
        # 无哑窗/空窗：zipformer 结果即最终（省 SenseVoice 全片）
        echo "      -> 无哑窗/空窗，直接采用 zipformer 主车道"
        ensure_translator
        rm -f "$W/_mt_progress"; : > "$PREVIEW"
        echo "[4/4] 翻译并写字幕..."
        ASMR_PROGRESS="$W/_mt_progress" ASMR_PREVIEW="$PREVIEW" \
        mt_run "$BIN_MT" "$ZIP_TXT" "$OUT" --port $PORT --seg-sec $SEG_SEC --lead $LEAD_SEC $MT_FLAG
    fi
else
    # ── 单车道（zipformer 或 SenseVoice）──
    : > "$W/asr.err"
    recognize "$TXT" "$ASR_KIND" "$SEGDIR"/seg_*.wav
    SEGS=$(grep -c '"text"' "$TXT" 2>/dev/null)
    case "$SEGS" in ''|*[!0-9]*) SEGS=0 ;; esac
    echo "      -> 识别到 $SEGS 段"
    if [ "$SEGS" -eq 0 ]; then
        echo "[错误] 没识别出任何语音"
        if [ -s "$W/asr.err" ]; then echo "     识别器输出："; tail -5 "$W/asr.err"; fi
        cleanup
        exit 1
    fi
    ensure_translator
    rm -f "$W/_mt_progress"; : > "$PREVIEW"
    echo "[4/4] 翻译并写字幕..."
    ASMR_PROGRESS="$W/_mt_progress" ASMR_PREVIEW="$PREVIEW" \
    mt_run "$BIN_MT" "$TXT" "$OUT" --port $PORT --seg-sec $SEG_SEC --lead $LEAD_SEC $MT_FLAG
fi

# ── 软字幕：把 srt 当字幕轨封进 mkv ──────────────────────────────
# -c copy：音视频原样拷贝，不重编码，89 分钟的片子也就几十秒。
# 这个 ffmpeg 构建没有 mov_text 编码器，mp4 容器装不了字幕轨，所以只能出 mkv。
SOFT_OUT=""
if [ "${ASMR_SOFTSUB:-0}" = "1" ] && [ -f "$OUT" ]; then
    MKV="${OUT%.srt}.mkv"
    echo "[软字幕] 封装带字幕的文件（不重编码）：${MKV##*/} ..."
    "$BIN_FFMPEG" -y -hide_banner -loglevel error \
        -i "$IN" -f srt -i "$OUT" \
        -map 0:v? -map 0:a? -map 1:s -c copy \
        -metadata:s:s:0 language=chi "$MKV" || true
    if [ -f "$MKV" ]; then
        echo "      -> 已生成：${MKV##*/}（字幕可在播放器里开关）"
        SOFT_OUT=" + ${MKV##*/}"
        # 记一笔，App 跑完整个队列后据此询问是否删除源文件
        echo "$IN|$MKV" >> "$W/_soft_list"
    else
        echo "      -> [警告] 软字幕封装失败，外挂字幕仍然可用"
    fi
fi

# 输出格式：srt / lrc / both（App 里「输出格式」选，默认两个都要）。
# native 层两种都写（不想再编一次库），这里按选择把不要的那份删掉。
if [ -n "$SOFT_OUT" ]; then
    # 软字幕模式：字幕已经嵌进 mkv，就不再单独留 .srt / .lrc 了（用户明确要求）
    rm -f "$OUT" "${OUT%.srt}.lrc"
    DONE_OUT="${MKV##*/}"
else
    case "${ASMR_FMT:-both}" in
        srt) rm -f "${OUT%.srt}.lrc"; DONE_OUT="$OUT" ;;
        lrc) rm -f "$OUT";          DONE_OUT="${OUT%.srt}.lrc" ;;
        *)   DONE_OUT="$OUT + ${OUT%.srt}.lrc" ;;
    esac
fi

rm -rf "$SEGDIR" "$ZIP_TXT" "$SV_TXT" "$DUMB_LIST"

# ★ 这里必须走 cleanup 的判断：.wav 输入时 WAV="$IN"，就是用户交进来的原始文件。
#   旧代码这里直接 rm -f "$WAV"，等于**处理完就把用户的源文件删了**（实测踩过：
#   asmr01.wav 跑完字幕后从 input 目录消失）。cleanup() 里一直有这个防护，
#   只是成功路径没调用它。
if [ -n "$WAV" ] && [ "$WAV" != "$IN" ]; then rm -f "$WAV"; fi
rm -f "$TXT"
t_end=$(date +%s)
echo "==== 完成：$DONE_OUT（总耗时 $((t_end - t_start)) 秒）===="