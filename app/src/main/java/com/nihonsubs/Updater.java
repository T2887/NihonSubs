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
            else if (line.regionMatches(true, 0, "MODEL_URL=", 0, 10)) { /* 旧字段，MainActivity 自己解析 */ }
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
            boolean canResume = pm != null && url.equals(pm.getProperty("url"))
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
