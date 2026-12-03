package com.nihonsubs;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 字幕校对（轻量版）
 *
 * 交互取自 SubtitleEditforAndroid 的「点行即播 + 就地改」，但砍掉它的波形编辑器
 * （那套占它三成代码量），只留单页列表；「整理」按钮用的是 PC 端
 * e_字幕整理.py 第 5 步的时间轴规则：
 *   目标时长 = 0.90 秒/字 + 0.8 秒（慢语速上限，PC 实测 p90 = 0.89 秒/字）
 *   保底时长 = 0.30 秒/字 + 0.6 秒（避免一闪就没）
 *   相邻不重叠、不小于 0.5 秒
 * 词表替换照 PC 的词表.txt 格式（错→对，一行一条），放在字幕同目录即可生效。
 */
public class ReviewActivity extends Activity {

    /** 一次渲染多少行（整片 89 分钟能有几千条，全建出来会卡）。 */
    private static final int CHUNK = 60;

    static class Row {
        long start;
        long end;
        String text;
        String orig;
        String ja;
    }

    private final List<Row> rows = new ArrayList<>();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private File srtFile;
    /** 试听用：源视频/音频的绝对路径或 content:// URI，可为空（只能改字，不能播）。 */
    private String mediaRef;
    private MediaPlayer player;
    private int playingIdx = -1;

    private LinearLayout listBox;
    private TextView countView;
    private TextView playHint;
    private ScrollView scroll;
    private int rendered = 0;

    private static final int INK   = MainActivity.INK;
    private static final int INK2  = MainActivity.INK2;
    private static final int INK3  = MainActivity.INK3;
    private static final int CARD  = MainActivity.CARD;
    private static final int CARD_LINE = MainActivity.CARD_LINE;
    private static final int SUNK  = MainActivity.SUNK;
    private static final int ACCENT = MainActivity.ACCENT;
    private static final int ACCENT_SOFT = MainActivity.ACCENT_SOFT;
    private static final int ACCENT_INK = MainActivity.ACCENT_INK;
    private static final int ACCENT_DEEP = MainActivity.ACCENT_DEEP;
    private static final int BG = MainActivity.BG;
    private static final int WARN = MainActivity.WARN;

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private GradientDrawable round(int fill, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            d.setStroke((int) dp(strokeDp), strokeColor);
        }
        return d;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Window w = getWindow();
        w.setStatusBarColor(BG);
        w.setNavigationBarColor(BG);

        String path = getIntent().getStringExtra("srt");
        mediaRef = getIntent().getStringExtra("media");
        if (path == null) {
            finish();
            return;
        }
        srtFile = new File(path);
        if (!srtFile.isFile()) {
            Toast.makeText(this, "字幕文件不存在", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        loadSrt(srtFile);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);

        // 可滚动主体（底部给固定动作条留高度，和主界面同一套骨架）
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setPadding(0, 0, 0, (int) dp(84));
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding((int) dp(14), (int) dp(6), (int) dp(14), (int) dp(6));
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ── 顶栏：返回 + 标题 + 副标题（照主界面 header）──
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, (int) dp(10), 0, (int) dp(16));

        TextView back = narrowPill("返回");
        back.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams((int) dp(64), (int) dp(32));
        blp.rightMargin = (int) dp(12);
        header.addView(back, blp);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = label("字幕校对", INK, 18f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLetterSpacing(0.01f);
        titles.addView(title);
        countView = label("", INK3, 11.5f);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = (int) dp(3);
        titles.addView(countView, subLp);
        header.addView(titles);
        header.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        content.addView(header);
        enterAnim(header, 0);

        // ── 卡片：字幕列表（跟主界面卡片完全同一套外观）──
        LinearLayout listCard = (LinearLayout) card();
        cardTitle(listCard, "字幕列表", "整理", this::confirmTidy);

        playHint = label(mediaRef == null
                ? "没有关联的视频，只能改文字（点左侧时间戳不播放）"
                : "点左侧时间戳试听该句，点文本框直接改译", INK3, 11f);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = (int) dp(6);
        listCard.addView(playHint, hlp);

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        listCard.addView(listBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        content.addView(listCard);
        enterAnim(listCard, 1);

        // ── 底部固定动作条：保存（和主界面「开始处理」同款主按钮）──
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(BG);
        bar.setPadding((int) dp(14), (int) dp(8), (int) dp(14), (int) dp(12));
        bar.setElevation(dp(6));

        TextView save = pill("保存", true, 46);
        save.setOnClickListener(v -> saveSrt());
        bar.addView(save, new LinearLayout.LayoutParams(
                0, (int) dp(46), 1f));

        FrameLayout.LayoutParams blp2 = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp2.gravity = Gravity.BOTTOM;
        root.addView(bar, blp2);

        setContentView(root);
        countView.setText(rows.size() + " 条 · " + srtFile.getName());

        renderChunk();
    }


    // ── SRT 读写 ─────────────────────────────────────────
    private void loadSrt(File f) {
        rows.clear();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), "UTF-8"))) {
            String line;
            long curStart = -1, curEnd = -1;
            StringBuilder text = new StringBuilder();
            while ((line = r.readLine()) != null) {
                String t = line.trim();
                if (t.isEmpty()) {
                    if (curStart >= 0 && text.length() > 0) {
                        Row row = new Row();
                        row.start = curStart;
                        row.end = curEnd;
                        row.text = text.toString().trim();
                        row.orig = row.text;
                        rows.add(row);
                    }
                    curStart = -1;
                    curEnd = -1;
                    text.setLength(0);
                    continue;
                }
                int arrow = t.indexOf("-->");
                if (arrow > 0) {
                    curStart = parseTime(t.substring(0, arrow).trim());
                    String right = t.substring(arrow + 3).trim();
                    int sp = right.indexOf(' ');
                    curEnd = parseTime(sp > 0 ? right.substring(0, sp) : right);
                    continue;
                }
                if (curStart < 0 && curEnd < 0 && isDigits(t)) {
                    continue; // 序号行
                }
                if (curStart >= 0) {
                    if (text.length() > 0) {
                        text.append(' ');
                    }
                    text.append(t);
                }
            }
            if (curStart >= 0 && text.length() > 0) {
                Row row = new Row();
                row.start = curStart;
                row.end = curEnd;
                row.text = text.toString().trim();
                row.orig = row.text;
                rows.add(row);
            }
        } catch (Exception e) {
            Toast.makeText(this, "读取失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
        // 同目录若有 .ja.srt（日文原字幕），只读来作对照显示
        String name = f.getName();
        String jaName = name.endsWith(".srt")
                ? name.substring(0, name.length() - 4) + ".ja.srt" : null;
        File parent = f.getParentFile();
        if (jaName != null && parent != null) {
            File ja = new File(parent, jaName);
            if (ja.isFile()) {
                List<Row> j = new ArrayList<>();
                loadSrtOnly(ja, j);
                for (int i = 0; i < Math.min(j.size(), rows.size()); i++) {
                    if (Math.abs(j.get(i).start - rows.get(i).start) < 800) {
                        rows.get(i).ja = j.get(i).text;
                    }
                }
            }
        }
        if (countView != null) {
            countView.setText(rows.size() + " 条　" + f.getName());
        }
    }

    /** 只解析文本与时间（给对照字幕用）。 */
    private void loadSrtOnly(File f, List<Row> out) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), "UTF-8"))) {
            String line;
            long curStart = -1, curEnd = -1;
            StringBuilder text = new StringBuilder();
            while ((line = r.readLine()) != null) {
                String t = line.trim();
                if (t.isEmpty()) {
                    if (curStart >= 0 && text.length() > 0) {
                        Row row = new Row();
                        row.start = curStart;
                        row.end = curEnd;
                        row.text = text.toString().trim();
                        out.add(row);
                    }
                    curStart = -1;
                    curEnd = -1;
                    text.setLength(0);
                    continue;
                }
                int arrow = t.indexOf("-->");
                if (arrow > 0) {
                    curStart = parseTime(t.substring(0, arrow).trim());
                    String right = t.substring(arrow + 3).trim();
                    int sp = right.indexOf(' ');
                    curEnd = parseTime(sp > 0 ? right.substring(0, sp) : right);
                    continue;
                }
                if (curStart >= 0) {
                    if (text.length() > 0) {
                        text.append(' ');
                    }
                    text.append(t);
                }
            }
            if (curStart >= 0 && text.length() > 0) {
                Row row = new Row();
                row.start = curStart;
                row.end = curEnd;
                row.text = text.toString().trim();
                out.add(row);
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean isDigits(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** "00:00:01,200" 或 "0:01.2" 都能解，返回毫秒。 */
    static long parseTime(String s) {
        s = s.replace(',', '.').trim();
        String[] parts = s.split(":");
        try {
            if (parts.length == 3) {
                long h = Long.parseLong(parts[0].trim());
                long m = Long.parseLong(parts[1].trim());
                double sec = Double.parseDouble(parts[2].trim());
                return h * 3600000L + m * 60000L + (long) Math.round(sec * 1000);
            }
            if (parts.length == 2) {
                long m = Long.parseLong(parts[0].trim());
                double sec = Double.parseDouble(parts[1].trim());
                return m * 60000L + (long) Math.round(sec * 1000);
            }
            if (parts.length == 1) {
                return (long) Math.round(Double.parseDouble(parts[0].trim()) * 1000);
            }
        } catch (Exception ignored) {
        }
        return 0;
    }

    static String fmtTime(long ms) {
        if (ms < 0) {
            ms = 0;
        }
        long h = ms / 3600000L;
        long m = (ms / 60000L) % 60;
        long s = (ms / 1000L) % 60;
        long msec = ms % 1000L;
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, msec);
    }

    static String fmtShort(long ms) {
        long m = ms / 60000L;
        long s = (ms / 1000L) % 60;
        return String.format(Locale.US, "%d:%02d", m, s);
    }

    private void saveSrt() {
        if (srtFile == null) {
            return;
        }
        File bak = new File(srtFile.getParentFile(), srtFile.getName() + ".bak-"
                + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()));
        try {
            copyFile(srtFile, bak);
        } catch (Exception e) {
            Toast.makeText(this, "备份失败，已取消保存", Toast.LENGTH_LONG).show();
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            sb.append(i + 1).append('\n');
            sb.append(fmtTime(r.start)).append(" --> ").append(fmtTime(r.end)).append('\n');
            sb.append(r.text).append("\n\n");
        }
        try (OutputStreamWriter w = new OutputStreamWriter(
                new FileOutputStream(srtFile), "UTF-8")) {
            w.write(sb.toString());
            w.flush();
        } catch (Exception e) {
            Toast.makeText(this, "写盘失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(this, "已保存 " + rows.size() + " 条（备份 "
                + bak.getName() + "）", Toast.LENGTH_LONG).show();
        setResult(RESULT_OK, new Intent().putExtra("srt", srtFile.getAbsolutePath()));
    }

    private static void copyFile(File src, File dst) throws Exception {
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
    }

    // ── 列表渲染 ─────────────────────────────────────────
    private void renderChunk() {
        int to = Math.min(rows.size(), rendered + CHUNK);
        for (int i = rendered; i < to; i++) {
            listBox.addView(buildRow(i));
        }
        rendered = to;
        if (rendered < rows.size()) {
            TextView more = pill("加载更多（还有 " + (rows.size() - rendered) + " 条）", false, 40);
            more.setOnClickListener(v -> {
                listBox.removeView(more);
                renderChunk();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, (int) dp(40));
            lp.topMargin = (int) dp(8);
            listBox.addView(more, lp);
        }
    }

    private View buildRow(final int idx) {
        final Row row = rows.get(idx);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setPadding(0, (int) dp(7), 0, (int) dp(7));

        TextView chip = new TextView(this);
        chip.setText(fmtShort(row.start));
        chip.setTextColor(ACCENT_INK);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        chip.setTypeface(Typeface.DEFAULT_BOLD);
        chip.setGravity(Gravity.CENTER);
        chip.setBackground(round(ACCENT_SOFT, 8, 0, 0));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                (int) dp(56), (int) dp(30));
        clp.rightMargin = (int) dp(9);
        clp.topMargin = (int) dp(2);
        box.addView(chip, clp);
        chip.setOnClickListener(v -> playRow(idx));

        LinearLayout stack = new LinearLayout(this);
        stack.setOrientation(LinearLayout.VERTICAL);
        if (row.ja != null && !row.ja.isEmpty()) {
            TextView ja = new TextView(this);
            ja.setText(row.ja);
            ja.setTextColor(INK3);
            ja.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
            ja.setPadding(0, 0, 0, (int) dp(2));
            stack.addView(ja);
        }

        final EditText ed = new EditText(this);
        ed.setText(row.text);
        ed.setTextColor(INK);
        ed.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        ed.setBackground(round(SUNK, 10, CARD_LINE, 1));
        ed.setPadding((int) dp(10), (int) dp(7), (int) dp(10), (int) dp(7));
        ed.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        ed.setMinLines(1);
        ed.setMaxLines(3);
        ed.setOnFocusChangeListener((v, has) -> {
            ed.setBackground(round(has ? 0xFFFFFFFF : SUNK, 10,
                    has ? ACCENT : CARD_LINE, has ? 1.5f : 1));
        });
        ed.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b2, int c) {
            }

            public void onTextChanged(CharSequence s, int a, int b2, int c) {
            }

            public void afterTextChanged(Editable s) {
                row.text = s.toString().trim();
            }
        });
        stack.addView(ed, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(stack, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 行底细分隔线
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.addView(box);
        View div = new View(this);
        div.setBackgroundColor(0x14000000);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) dp(0.7f));
        dlp.leftMargin = (int) dp(65);
        wrap.addView(div, dlp);
        return wrap;
    }

    // ── 试听 ─────────────────────────────────────────────
    private void playRow(int idx) {
        if (mediaRef == null) {
            Toast.makeText(this, "这个字幕没有关联视频，无法试听", Toast.LENGTH_SHORT).show();
            return;
        }
        Row row = rows.get(idx);
        long from = Math.max(0, row.start - 300);
        long dur = Math.max(1200, Math.min(row.end - row.start + 400, 6000));
        stopPlayer();
        try {
            player = new MediaPlayer();
            if (mediaRef.startsWith("content://")) {
                player.setDataSource(this, Uri.parse(mediaRef));
            } else {
                player.setDataSource(mediaRef);
            }
            player.prepare();
            player.seekTo((int) from);
            player.start();
            playingIdx = idx;
            ui.postDelayed(this::stopPlayer, dur + 150);
        } catch (Exception e) {
            Toast.makeText(this, "播放失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
            stopPlayer();
        }
    }

    private void stopPlayer() {
        playingIdx = -1;
        if (player != null) {
            try {
                player.stop();
            } catch (Exception ignored) {
            }
            try {
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }
    }

    // ── 整理 ─────────────────────────────────────────────
    private void confirmTidy() {
        new AlertDialog.Builder(this)
                .setTitle("整理时间轴")
                .setMessage("按 PC 端规则重算每条字幕的结束时间：\n"
                        + "· 目标时长 = 0.90 秒/字 + 0.8 秒\n"
                        + "· 保底时长 = 0.30 秒/字 + 0.6 秒\n"
                        + "· 相邻不重叠、最短 0.5 秒\n"
                        + "同时套用字幕同目录的 词表.txt（错→对，一行一条）。\n\n"
                        + "只改结束时间和错字，不动文字内容与开始时间。")
                .setPositiveButton("开始整理", (d, w) -> tidy())
                .setNegativeButton("取消", null)
                .show();
    }

    private void tidy() {
        Map<String, String> words = loadWordList();
        int changed = 0;
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            String t = r.text;
            if (!words.isEmpty()) {
                String nt = t;
                for (Map.Entry<String, String> e : words.entrySet()) {
                    nt = nt.replace(e.getKey(), e.getValue());
                }
                if (!nt.equals(t)) {
                    t = nt;
                    changed++;
                }
            }
            r.text = t;
            int n = Math.max(1, countChars(t));
            long target = (long) (0.90 * n * 1000 + 800);
            long floor = (long) (0.30 * n * 1000 + 600);
            long dur = r.end - r.start;
            if (dur < floor) {
                r.end = r.start + floor;
            } else if (dur > target) {
                r.end = r.start + target;
            }
            if (r.end - r.start < 500) {
                r.end = r.start + 500;
            }
            if (i + 1 < rows.size() && r.end > rows.get(i + 1).start - 30) {
                r.end = Math.max(r.start + 300, rows.get(i + 1).start - 30);
            }
        }
        // 重建可见行，把改动反映到界面上
        listBox.removeAllViews();
        rendered = 0;
        renderChunk();
        Toast.makeText(this, "整理完成" + (changed > 0 ? "（词表替换 " + changed + " 条）"
                : "（未找到词表，只调了时间轴）"), Toast.LENGTH_LONG).show();
    }

    private static int countChars(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\n' && c != '\t') {
                n++;
            }
        }
        return n;
    }

    /** 词表.txt：一行一条「错→对」；也接受 = 或 Tab 分隔。 */
    private Map<String, String> loadWordList() {
        Map<String, String> m = new LinkedHashMap<>();
        File f = new File(srtFile.getParentFile(), "词表.txt");
        if (!f.isFile()) {
            return m;
        }
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), "UTF-8"))) {
            String line;
            while ((line = r.readLine()) != null) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#")) {
                    continue;
                }
                String[] pair = null;
                if (t.contains("→")) {
                    pair = t.split("→", 2);
                } else if (t.contains("=")) {
                    pair = t.split("=", 2);
                } else if (t.contains("\t")) {
                    pair = t.split("\t", 2);
                }
                if (pair != null && pair.length == 2) {
                    String a = pair[0].trim();
                    String b2 = pair[1].trim();
                    if (!a.isEmpty()) {
                        m.put(a, b2);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return m;
    }

    // ── 与主界面完全一致的外观辅助（card / cardTitle / label / pill / narrowPill）──
    private View card() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(round(CARD, 14, CARD_LINE, 1));
        box.setPadding((int) dp(14), (int) dp(12), (int) dp(14), (int) dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = (int) dp(10);
        box.setLayoutParams(lp);
        box.setElevation(dp(1.5f));
        return box;
    }

    /** 卡片标题：左侧竖条 + 标题文字，右侧可选动作按钮（照主界面 cardTitle）。 */
    private void cardTitle(LinearLayout card, String title, String action, Runnable onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        View bar = new View(this);
        bar.setBackground(round(ACCENT, 1.5f, 0, 0));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams((int) dp(3), (int) dp(14));
        blp.rightMargin = (int) dp(8);
        row.addView(bar, blp);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(INK);
        t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(t);
        if (action != null) {
            // 占位 View 必须给固定高度：WRAP_CONTENT 在 AT_MOST 测量下会被撑到整张卡片高度
            row.addView(new View(this), new LinearLayout.LayoutParams(
                    0, (int) dp(1), 1f));
            TextView ab = narrowPill(action);
            ab.setOnClickListener(v -> onClick.run());
            row.addView(ab);
        }

        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = (int) dp(8);
        card.addView(row, rlp);
    }

    private TextView label(String text, int color, float sizeSp) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextColor(color);
        v.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeSp);
        return v;
    }

    /** 卡片入场动效：透明度 + 上移，按索引交错（主界面同款）。 */
    private void enterAnim(View v, int index) {
        v.setAlpha(0f);
        v.setTranslationY(dp(18));
        v.animate().alpha(1f).translationY(0f)
                .setStartDelay(60L * index)
                .setDuration(320)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    /** 普通文字按钮（按下缩放到 0.96 + 水波纹），参数与主界面 pill 一致。 */
    private TextView pill(String text, boolean primary, float heightDp) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setGravity(Gravity.CENTER);
        b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(primary ? 0xFFFFFFFF : INK2);
        b.setBackground(new RippleDrawable(
                ColorStateList.valueOf(primary ? 0x40FFFFFF : 0x20000000),
                round(primary ? ACCENT_DEEP : CARD, 22, primary ? 0 : CARD_LINE, 1),
                null));
        b.setPadding((int) dp(18), 0, (int) dp(18), 0);
        b.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, (int) dp(heightDp)));
        b.setClickable(true);
        b.setFocusable(true);
        b.setOnTouchListener((view, e) -> {
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start();
                    break;
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    view.animate().scaleX(1f).scaleY(1f).setDuration(120)
                            .setInterpolator(new DecelerateInterpolator()).start();
                    break;
            }
            return false;
        });
        return b;
    }

    /** 卡片右上角的小按钮（主界面 narrowPill 同款）。 */
    private TextView narrowPill(String text) {
        TextView b = pill(text, false, 44);
        b.setSingleLine(true);
        b.setEllipsize(null);
        b.setPadding((int) dp(8), 0, (int) dp(8), 0);
        b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        return b;
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopPlayer();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopPlayer();
    }
}
