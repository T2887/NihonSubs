package com.nihonsubs;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.SystemClock;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.BufferedReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 更新链路的公共实现（2026-12-03 新增）。
 *
 * 三件事，互相独立：
 *   ① 断点续传下载（.part + Range/If-Range，参考 SubtitleEditforAndroid 的 ResumableModelDownload）
 *   ② 环境包热更新（几百 KB 的 run.sh 补丁，校验后用 sh -n 预演再原子换入）
 *   ③ APK 应用内安装（自己起一个只读 ContentProvider，交给系统安装器）
 *
 * 为什么不用 OkHttp：本工程是手工 aapt2+d8 打包，没有任何第三方依赖，
 * 加依赖就得改构建链；HttpURLConnection 足够，Range/If-Range 都是标准头。
 */
public final class Updater {

    public interface Log { void log(String line); }

    private Updater() {}

    // ── 清单 ─────────────────────────────────────────────

    /** latest.txt 解析结果。老客户端只认 VERSION/APK/NOTE/MODEL_*，新键对它们是无害的多余行。 */
    static final class Manifest {
        String version, apkUrl, apkSha, note, assetsVer, assetsUrl, assetsSha;
        long apkSize = -1L;

        // ── 模型包（分卷直链）──────────────────────────────
        // 命名与 MainActivity 里的网盘字段区分开：
        //   MODEL_URL / MODEL_CODE   → 人工下载用的网盘页 + 提取码
        //   MODEL_ZIP*               → App 内自动下载的分卷直链
        /** 模型版本号，如 1.6；空表示发布方没提供，App 就不做模型自动更新。 */
        String modelZipVer, modelZipUrl, modelZipSha;
        /** 拼接后整包字节数；-1 表示清单里没写。 */
        long modelZipSize = -1L;
        /** 分卷数（仅用于日志/提示；真实卷数靠探测到「这一卷不存在」为止）。 */
        int modelZipParts;
    }

    static Manifest parse(String raw) {
        if (raw == null) return null;
        Manifest m = new Manifest();
        for (String line : raw.split("\r?\n")) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.regionMatches(true, 0, "VERSION=", 0, 8)) m.version = line.substring(8).trim();
            else if (line.regionMatches(true, 0, "APK=", 0, 4)) m.apkUrl = line.substring(4).trim();
            else if (line.regionMatches(true, 0, "APK_SIZE=", 0, 9)) m.apkSize = parseLong(line.substring(9).trim());
            else if (line.regionMatches(true, 0, "APK_SHA256=", 0, 11)) m.apkSha = line.substring(11).trim();
            else if (line.regionMatches(true, 0, "NOTE=", 0, 5)) m.note = line.substring(5).trim();
            else if (line.regionMatches(true, 0, "ASSETS_VER=", 0, 11)) m.assetsVer = line.substring(11).trim();
            else if (line.regionMatches(true, 0, "ASSETS_URL=", 0, 11)) m.assetsUrl = line.substring(11).trim();
            else if (line.regionMatches(true, 0, "ASSETS_SHA256=", 0, 14)) m.assetsSha = line.substring(14).trim();
            else if (line.regionMatches(true, 0, "MODEL_ZIP_SHA256=", 0, 17)) m.modelZipSha = line.substring(17).trim();
            else if (line.regionMatches(true, 0, "MODEL_ZIP_SIZE=", 0, 15)) m.modelZipSize = parseLong(line.substring(15).trim());
            else if (line.regionMatches(true, 0, "MODEL_ZIP_PARTS=", 0, 16)) m.modelZipParts = (int) parseLong(line.substring(16).trim());
            else if (line.regionMatches(true, 0, "MODEL_ZIP_VER=", 0, 14)) m.modelZipVer = line.substring(14).trim();
            else if (line.regionMatches(true, 0, "MODEL_ZIP=", 0, 10)) m.modelZipUrl = line.substring(10).trim();
            else if (m.version == null && !line.contains("=")) m.version = line;
            else if (m.apkUrl == null && line.startsWith("http")) m.apkUrl = line;
        }
        return m.version == null ? null : m;
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s); } catch (Exception e) { return -1L; }
    }

    /** 环境包版本比较：v23 < v24，字符串不同即视为新版本（同版本不重复下）。 */
    static boolean assetsNewer(String remote, String local) {
        if (remote == null || remote.isEmpty()) return false;
        return !remote.equals(local);
    }

    // ── ① 断点续传下载 ────────────────────────────────────

    /**
     * 下到 dest。返回 null 表示成功，否则返回给用户看的中文错误。
     * 半成品留在 dest.part，元信息在 dest.part.meta（url / 校验器 / 总长），
     * 下次进来带 Range + If-Range 接着下 —— 手机断网、熄屏、切基站都能续。
     */
    static String download(String url, File dest, String sha256Hex, long expectSize, Log log) {
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        File part = new File(parent, dest.getName() + ".part");
        File meta = new File(parent, dest.getName() + ".part.meta");
        String lastErr = "下载失败";
        for (int attempt = 1; attempt <= 6; attempt++) {
            Properties pm = readMeta(meta);
            // 换源续传：同一个文件在所有镜像上字节完全相同（PC 端也是这么做的 —— curl -C - 不管源），
            // 所以这里**不要求 meta 里的 url 与本轮 url 相同**，只要求手里有强校验器 + 残片长度合理。
            // 万一是不同内容拼错了，末尾的 sha256 会拦下来。
            boolean canResume = pm != null
                    && pm.getProperty("validator") != null
                    && part.isFile() && part.length() > 0L
                    && (!pm.containsKey("total") || parseLong(pm.getProperty("total")) < 0
                        || part.length() <= parseLong(pm.getProperty("total")));
            long offset = canResume ? part.length() : 0L;
            boolean alreadyComplete = false;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(true);
                // 字节范围指的是「存储表示」，开了 gzip 会让 Range 对不上
                c.setRequestProperty("Accept-Encoding", "identity");
                if (canResume) {
                    c.setRequestProperty("Range", "bytes=" + offset + "-");
                    String v = pm.getProperty("validator");
                    c.setRequestProperty("If-Range", v);
                }
                int code = c.getResponseCode();
                String contentRange = c.getHeaderField("Content-Range");
                if (code == 416 && canResume) {
                    long total = parseUnsatisfiedTotal(contentRange);
                    if (total > 0 && total == offset) {
                        // 服务端说「这个偏移已经是末尾」= 上次其实已经下完，只差校验/换名
                        log.log("已下载完成，直接校验");
                        alreadyComplete = true;
                    } else {
                        part.delete(); meta.delete(); canResume = false; offset = 0L;
                        continue;
                    }
                } else if (code != 200 && code != 206) {
                    throw new IOException("HTTP " + code);
                }
                long total = alreadyComplete ? offset : -1L;
                boolean append = code == 206 && canResume;
                if (code == 206) {
                    long[] range = parseContentRange(contentRange);
                    if (range == null || range[0] != offset) { part.delete(); continue; }
                    total = range[2];
                } else {
                    long len = c.getContentLengthLong();
                    if (len > 0) total = len;
                }
                if (code == 200 && canResume) {
                    // 服务端不支持续传（或校验器变了）：从头来，截断旧数据
                    part.delete();
                    offset = 0L;
                    append = false;
                }
                if (!append && code == 206) { /* 服务端给了 206 但不是续传，按缺口重来 */ }
                Properties np = new Properties();
                np.setProperty("url", url);
                String validator = strongValidator(c.getHeaderField("ETag"), c.getHeaderField("Last-Modified"));
                if (validator != null) np.setProperty("validator", validator);
                np.setProperty("total", Long.toString(total));
                writeMeta(meta, np);

                long done = offset, lastReport = 0L;
                byte[] buf = new byte[1 << 20];
                if (!alreadyComplete) {
                    try (OutputStream out = new FileOutputStream(part, append);
                         InputStream in = c.getInputStream()) {
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            done += n;
                            long now = SystemClock.elapsedRealtime();
                            if (now - lastReport > 1500L) {
                                lastReport = now;
                                log.log("已下载 " + mb(done) + (total > 0 ? " / " + mb(total) : "")
                                        + (append ? "（续传）" : ""));
                            }
                        }
                        out.flush();
                    }
                }
                if (total > 0 && part.length() < total) {
                    lastErr = "连接中断，已保留进度";
                    sleep(1000L * attempt);
                    continue;   // 下一轮续传
                }
                if (expectSize > 0 && part.length() != expectSize) {
                    part.delete(); meta.delete();
                    return "文件大小不符（得到 " + part.length() + "，应为 " + expectSize + "）";
                }
                if (sha256Hex != null && !sha256Hex.isEmpty()) {
                    String got = sha256(part);
                    if (!got.equalsIgnoreCase(sha256Hex)) {
                        part.delete(); meta.delete();
                        return "校验失败（sha256 对不上，文件可能被改动或下载残缺）";
                    }
                }
                if (dest.exists() && !dest.delete()) return "无法覆盖旧文件：" + dest.getName();
                if (!part.renameTo(dest)) return "无法把临时文件改名为 " + dest.getName();
                meta.delete();
                return null;
            } catch (Exception e) {
                lastErr = e.getMessage() == null ? e.toString() : e.getMessage();
                if (!canResume) { part.delete(); meta.delete(); }
                sleep(1200L * attempt);
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return lastErr;
    }

    /** 小文件（脚本补丁只有十几 KB）用 KB 显示，否则进度会一直停在「0.0 MB / 0.0 MB」。 */
    private static String mb(long bytes) {
        if (bytes < 1048576L) return String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    /** ETag 必须是强校验器（带引号）才能配 If-Range；弱 ETag 退回 Last-Modified。 */
    private static String strongValidator(String etag, String lastModified) {
        if (etag != null) {
            String t = etag.trim();
            if (!t.startsWith("W/") && t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) return t;
        }
        if (lastModified != null && !lastModified.trim().isEmpty()) return lastModified.trim();
        return null;
    }

    private static Properties readMeta(File f) {
        if (!f.isFile()) return null;
        Properties p = new Properties();
        try (InputStream in = new FileInputStream(f)) { p.load(in); return p; }
        catch (Exception e) { return null; }
    }

    private static void writeMeta(File f, Properties p) {
        try (OutputStream os = new FileOutputStream(f)) { p.store(os, null); } catch (Exception ignored) { }
    }

    private static long parseUnsatisfiedTotal(String contentRange) {
        // bytes */12345
        if (contentRange == null) return -1L;
        String t = contentRange.trim();
        int i = t.lastIndexOf('/');
        if (i < 0) return -1L;
        return parseLong(t.substring(i + 1).trim());
    }

    /** 返回 [start, end, total]，格式不对返回 null。 */
    private static long[] parseContentRange(String contentRange) {
        if (contentRange == null) return null;
        String t = contentRange.trim();
        if (!t.toLowerCase(Locale.ROOT).startsWith("bytes ")) return null;
        t = t.substring(6).trim();
        int dash = t.indexOf('-');
        int slash = t.indexOf('/');
        if (dash <= 0 || slash < 0 || slash < dash) return null;
        long start = parseLong(t.substring(0, dash).trim());
        long end = parseLong(t.substring(dash + 1, slash).trim());
        long total = parseLong(t.substring(slash + 1).trim());
        if (start < 0 || end < start) return null;
        return new long[]{start, end, total};
    }

    // ── ①b 模型包分卷下载（主文件 + -N.bin，镜像优先）────────────

    /** 取消回调：返回 true 表示用户已经点了取消。 */
    interface Cancel { boolean cancelled(); }

    /**
     * 国内加速镜像，**顺序是 PC 端实测出来的**（见 _proto_egui/src/updater.rs 的
     * candidate_urls 注释）：gh-proxy.com 最稳；ghfast.top 次之；ghproxy.net
     * 实测会下到 1.3 MB 就断流。直连 GitHub 放最后兜底 —— 国内慢，但总比全失败强。
     */
    private static final String[] MIRRORS = {
            "https://gh-proxy.com/",
            "https://ghfast.top/",
            "https://ghproxy.net/",
    };

    /**
     * 从主地址派生候选地址：URL 里含 `https://github.com/` 时，把这一段依次拼上
     * 各个加速前缀，最后再把直连 GitHub 放进列表兜底。不是 GitHub 的地址
     * （网盘、自建服务器、内网测试服）不派生，原样返回。
     */
    static List<String> mirrorCandidates(String primary) {
        List<String> out = new ArrayList<>();
        if (primary == null) return out;
        String p = primary.trim();
        if (p.isEmpty()) return out;
        int i = p.indexOf("https://github.com/");
        if (i < 0) {
            out.add(p);           // 网盘 / 自建服务器 / 内网测试服：没有镜像概念
            return out;
        }
        String raw = p.substring(i);
        // 镜像在前、直连最后：国内直连 GitHub 慢到不可用，只有镜像全挂才轮到它
        for (String host : MIRRORS) {
            String u = host + raw;
            if (!out.contains(u)) out.add(u);
        }
        if (!out.contains(raw)) out.add(raw);
        return out;
    }

    /** 从地址里取主机名，日志用（完整 URL 太长，一行放不下）。 */
    private static String hostOf(String url) {
        try {
            String h = new java.net.URL(url).getHost();
            return h == null ? url : h;
        } catch (Exception e) {
            return url;
        }
    }

    /**
     * 换源下载：按 mirrorCandidates 的顺序一个个试，任一个成功即返回 null。
     * 照抄 PC 端 download_blocking 的做法 —— **主分卷也走镜像**，
     * 只有全部镜像都失败才直连 GitHub。全部失败时把所有源的错误拼起来返回。
     */
    static String downloadAny(String primaryUrl, File dest, long expectSize, Log log) {
        List<String> cands = mirrorCandidates(primaryUrl);
        if (cands.isEmpty()) return "没有可用的下载地址";
        StringBuilder errs = new StringBuilder();
        for (String u : cands) {
            log.log("下载源：" + hostOf(u));
            String e = download(u, dest, null, expectSize, log);
            if (e == null) return null;
            if (errs.length() > 0) errs.append("；");
            errs.append(hostOf(u)).append(" 失败：").append(e);
        }
        return "已试过 " + cands.size() + " 个源。" + errs;
    }

    /** HEAD 拿长度；拿不到（404 / 超时 / 无 Content-Length）返回 -1。 */
    private static long headLength(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(12000);
            c.setRequestMethod("HEAD");
            c.setInstanceFollowRedirects(true);
            if (c.getResponseCode() != 200) return -1L;
            long len = c.getContentLengthLong();
            return len > 0L ? len : -1L;
        } catch (Exception e) {
            return -1L;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * 下载**分卷**模型包并拼成一个完整的 zip。返回 null 表示成功。
     *
     * 为什么要分卷：GitHub Release 单文件上限 2 GB，模型包约 3.9 GB 放不进去。
     * 做法照抄 PC 端（_proto_egui/src/updater.rs 的 model_parts / download_split）：
     * 主文件之外再切 `-1.bin`、`-2.bin`…，卷地址 = 主地址去掉 `.zip` 再拼 `-N.bin`。
     * 卷数不在清单里写死 —— 探测到 HEAD 404 就认为到头了（PC 端同样处理）。
     *
     * 换源续传：同一个分卷在**所有镜像上字节完全相同**，所以某一卷在 A 镜像断了，
     * 下一轮会依次试 A、B、C，已下的偏移接着走（download() 内的 .part + Range 逻辑）。
     *
     * @param primaryUrl 主分卷地址，如 https://github.com/T2887/.../asmr-models_v1.6.zip
     * @param destZip    拼接产物（会被覆盖）
     * @param totalSize  期望总字节数，<=0 不校验
     * @param sha256Hex  拼接后整包的 sha256，空则不校验
     */
    static String downloadSplitParts(String primaryUrl, File destZip, long totalSize,
                                     String sha256Hex, Log log, Cancel cancel) {
        File parent = destZip.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return "无法创建下载目录";
        File partsDir = new File(parent, destZip.getName() + ".parts");
        if (!partsDir.isDirectory() && !partsDir.mkdirs()) return "无法创建分卷目录";

        // ① 主分卷（也走镜像优先：这一卷就是整个包最大的一块）
        File first = new File(partsDir, "00.bin");
        String err = downloadAny(primaryUrl, first, -1L, log);
        if (err != null) return "主分卷下载失败：" + err;

        // ② 后续 .bin 分卷：探测到拿不到长度就认为分卷到头
        String base = primaryUrl.trim();
        if (base.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            base = base.substring(0, base.length() - 4);
        }
        List<File> got = new ArrayList<>();
        got.add(first);
        for (int i = 1; i <= 8; i++) {
            if (cancel != null && cancel.cancelled()) return "已取消";
            String partUrl = base + "-" + i + ".bin";
            String chosen = null;
            long len = -1L;
            for (String cand : mirrorCandidates(partUrl)) {
                long l = headLength(cand);
                if (l > 1024L) { chosen = cand; len = l; break; }
            }
            if (chosen == null) break;          // 这一卷不存在 → 分卷到头
            File p = new File(partsDir, String.format(Locale.ROOT, "%02d.bin", i));
            log.log("第 " + i + " 卷：" + mb(len));
            // 从探测到的那个源开始，挂了再依次试其它镜像（downloadAny 会重排顺序）
            String e2 = downloadAny(chosen, p, len, log);
            if (e2 != null) return "第 " + i + " 卷下载失败：" + e2;
            got.add(p);
        }

        // ③ 按顺序拼成一个文件
        log.log("共 " + got.size() + " 个分卷，开始拼接 …");
        try (OutputStream out = new FileOutputStream(destZip, false)) {
            byte[] buf = new byte[1 << 20];
            for (File p : got) {
                try (InputStream in = new FileInputStream(p)) {
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
            out.flush();
        } catch (Exception e) {
            return "拼接分卷失败：" + e;
        }

        // ④ 体积 + 哈希双校验：镜像断流时 curl 侧可能是「正常结束」，只有校验能发现
        long size = destZip.length();
        if (totalSize > 1024L && size != totalSize) {
            destZip.delete();
            return "拼接后 " + size + " 字节，与清单 " + totalSize + " 不符";
        }
        if (sha256Hex != null && !sha256Hex.isEmpty()) {
            String got2 = sha256(destZip);
            if (!got2.equalsIgnoreCase(sha256Hex)) {
                destZip.delete();
                return "校验失败（sha256 对不上，分卷可能被改动或残缺）";
            }
        }
        deleteTree(partsDir);
        log.log("模型包就绪：" + mb(size));
        return null;
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    // ── ② 环境包热更新 ────────────────────────────────────

    /** 允许热更新的文件白名单：脚本 + 两个小数据文件，模型与大二进制一律不走这条路。 */
    private static final String[] PATCH_ALLOWED = {"run.sh", "tokens.txt", "silero_vad.onnx"};

    /**
     * 用补丁包覆盖 bin/ 里的运行文件。返回 null 表示已更新。
     * 顺序刻意做成「先全部解到 .new，全部校验通过，再逐个换入」——
     * 免得换到一半失败，留下新脚本配旧 tokens 的半残状态。
     */
    static String applyEnvPatch(File zip, File bin, String ver, Log log) {
        if (ver == null || ver.isEmpty()) return "缺少补丁版本号";
        Map<String, File> staged = new LinkedHashMap<>();
        try (ZipFile z = new ZipFile(zip)) {
            for (Enumeration<? extends ZipEntry> en = z.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                int slash = name.lastIndexOf('/');
                String base = slash >= 0 ? name.substring(slash + 1) : name;
                if (!isPatchAllowed(base)) continue;
                File t = new File(bin, "." + base + ".new");
                try (InputStream in = z.getInputStream(e); OutputStream os = new FileOutputStream(t)) {
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                }
                if (t.length() == 0L) {
                    cleanupStaged(staged);
                    t.delete();
                    return "补丁里的 " + base + " 是空文件";
                }
                if (base.equals("run.sh") && !shellSyntaxOk(t)) {
                    cleanupStaged(staged);
                    t.delete();
                    return "run.sh 没通过 sh -n 语法检查，已放弃这次更新";
                }
                staged.put(base, t);
            }
            if (!staged.containsKey("run.sh")) return "补丁包里没有 run.sh";
            // 全部校验通过，开始换入
            for (Map.Entry<String, File> ent : staged.entrySet()) {
                String name = ent.getKey();
                File dst = new File(bin, name);
                File bak = new File(bin, name + ".bak-hot");
                if (dst.isFile()) {
                    bak.delete();
                    if (!dst.renameTo(bak)) return "无法备份旧 " + name;
                }
                if (!ent.getValue().renameTo(dst)) {
                    if (bak.isFile()) bak.renameTo(dst);   // 回滚
                    cleanupStaged(staged);
                    return "无法写入新 " + name;
                }
                dst.setReadable(true, false);
                dst.setExecutable(true, false);
            }
            // 戳记：记录已热更新的环境版本，供 UI 与后续比较
            File marker = new File(bin, ".assets_hot_" + ver);
            try (OutputStream os = new FileOutputStream(marker)) {
                os.write((ver + "\n").getBytes("UTF-8"));
            }
            log.log("环境包已更新到 " + ver + "（" + staged.size() + " 个文件），下次开跑即生效");
            return null;
        } catch (Exception e) {
            cleanupStaged(staged);
            return "应用补丁失败：" + e;
        } finally {
            zip.delete();
        }
    }

    private static boolean isPatchAllowed(String base) {
        for (String a : PATCH_ALLOWED) if (a.equals(base)) return true;
        return false;
    }

    private static void cleanupStaged(Map<String, File> staged) {
        for (File f : staged.values()) f.delete();
    }

    /** 用设备上的 sh 做语法预演，避免把一个写坏的脚本换进去导致整条流水线跑不起来。 */
    private static boolean shellSyntaxOk(File script) {
        Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/sh", "-n", script.getAbsolutePath())
                    .redirectErrorStream(true).start();
            final StringBuilder out = new StringBuilder();
            final InputStream in = p.getInputStream();
            Thread drain = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(in))) {
                    String line;
                    while ((line = r.readLine()) != null) out.append(line).append('\n');
                } catch (Exception ignored) { }
            });
            drain.setDaemon(true);
            drain.start();
            int code = p.waitFor();
            if (code != 0) return false;
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (p != null) p.destroy();
        }
    }

    // ── ③ APK 安装 ───────────────────────────────────────

    /** 自己的只读 ContentProvider 暴露的 authority（见 AndroidManifest 的 ApkProvider）。 */
    static final String APK_AUTHORITY = "com.nihonsubs.apk";

    /** 已经拿到 APK 文件后调用：拉起系统安装器。返回 null 表示已拉起。 */
    static String startInstall(Activity act, File apk) {
        try {
            Uri uri = Uri.parse("content://" + APK_AUTHORITY + "/" + apk.getName());
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
            return null;
        } catch (Exception e) {
            return "无法打开安装器：" + e.getMessage();
        }
    }

    /** 装了 9 及以上都要用户先允许「安装未知应用」。 */
    static boolean canInstall(Activity act) {
        try {
            return act.getPackageManager().canRequestPackageInstalls();
        } catch (Exception e) {
            return true;   // 老系统没有这个限制
        }
    }

    // ── 校验 ─────────────────────────────────────────────

    static String sha256(File f) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new FileInputStream(f)) {
                byte[] b = new byte[1 << 20];
                int n;
                while ((n = in.read(b)) > 0) md.update(b, 0, n);
            }
            StringBuilder sb = new StringBuilder(64);
            for (byte x : md.digest()) sb.append(String.format(Locale.ROOT, "%02x", x));
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** 扫 bin/ 下已热更新的环境版本（取数字最大者），没有就返回 v0。 */
    static String hotAssetsVersion(File bin) {
        File[] fs = bin.listFiles();
        String best = null;
        long bestNum = -1L;
        if (fs != null) {
            for (File f : fs) {
                String n = f.getName();
                if (!n.startsWith(".assets_hot_")) continue;
                String v = n.substring(".assets_hot_".length());
                long num = parseLong(v.replaceAll("[^0-9]", ""));
                if (num >= bestNum) { bestNum = num; best = v; }
            }
        }
        return best == null ? "" : best;
    }
}
