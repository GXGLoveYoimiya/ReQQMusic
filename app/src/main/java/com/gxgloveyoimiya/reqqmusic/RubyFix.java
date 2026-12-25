package com.gxgloveyoimiya.reqqmusic;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 注音纠错：用户在 QQ音乐 的“选择歌词”页（长按歌词进入）选一句，点“注音纠错”，
 * 在这一句里点选一个或几个相邻的汉字，输入读音保存。改过的读音永久保存在本机，
 * 以后给这一句标注音时（歌词页、播放控件）都按用户改的读音标。
 *
 * 保存位置：QQ音乐 自己的 files 目录（主进程和播放进程都能读）。每行：句子 \t 开始 \t 结束 \t 汉字 \t 读音 \t 歌名
 * 按句子原文对应：同一句歌词只在这首歌里出现，句子一样就算同一处。
 */
final class RubyFix {
    private RubyFix() {}

    private static final String FILE = "reqqmusic_ruby_fix.tsv";
    /** 功能开关（主进程和播放进程启动时按设置置上） */
    static volatile boolean on;

    static final class Fix {
        final int start, end;
        final String surface, reading, song;
        Fix(int start, int end, String surface, String reading, String song) {
            this.start = start; this.end = end; this.surface = surface; this.reading = reading; this.song = song;
        }
    }

    private static final Object LOCK = new Object();
    private static Map<String, List<Fix>> table = new HashMap<>();
    private static String stamp = null;
    private static long lastCheck;

    private static File file() throws Exception {
        android.app.Application app = (android.app.Application) Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null);
        return new File(app.getFilesDir(), FILE);
    }

    /** 文件标记：写文件是临时文件改名替换，inode 一定会变；再加毫秒时间和大小 */
    private static String stampOf(File f) throws Exception {
        if (!f.exists()) return "";
        java.nio.file.attribute.BasicFileAttributes a = Files.readAttributes(f.toPath(), java.nio.file.attribute.BasicFileAttributes.class);
        return a.fileKey() + "|" + a.lastModifiedTime().toMillis() + "|" + a.size();
    }

    /** 直接读文件（读不了就抛异常）；调用方持有 LOCK */
    private static Map<String, List<Fix>> readTable(File f) throws Exception {
        Map<String, List<Fix>> m = new HashMap<>();
        if (f.exists()) for (String l : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
            String[] x = l.split("\t", -1);
            if (x.length < 5) continue;
            try {
                Fix fx = new Fix(Integer.parseInt(x[1]), Integer.parseInt(x[2]), x[3], x[4], x.length > 5 ? x[5] : "");
                m.computeIfAbsent(x[0], k -> new ArrayList<>()).add(fx);
            } catch (NumberFormatException ignored) {
            }
        }
        return m;
    }

    /** 读出最新的表（文件变了就重读；一秒内最多看一次文件） */
    private static Map<String, List<Fix>> current() {
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            if (stamp != null && now - lastCheck < 1000) return table;
            lastCheck = now;
            try {
                File f = file();
                String s = stampOf(f);
                if (s.equals(stamp)) return table;
                table = readTable(f);
                stamp = s;
            } catch (Throwable t) {
                Log.w(Hook.TAG, "注音纠错：读取失败 " + t);
                if (stamp == null) stamp = "";
            }
            return table;
        }
    }

    private static void write(Map<String, List<Fix>> m) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, List<Fix>> e : m.entrySet())
            for (Fix f : e.getValue())
                sb.append(clean(e.getKey())).append('\t').append(f.start).append('\t').append(f.end).append('\t')
                        .append(clean(f.surface)).append('\t').append(clean(f.reading)).append('\t').append(clean(f.song)).append('\n');
        File f = file();
        File tmp = new File(f.getPath() + ".tmp");
        Files.write(tmp.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        if (!tmp.renameTo(f)) { tmp.delete(); throw new java.io.IOException("rename"); }
        synchronized (LOCK) { table = m; stamp = null; lastCheck = 0; }
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    static List<Fix> fixesFor(String line) {
        if (line == null) return Collections.emptyList();
        List<Fix> l = current().get(line);
        return l == null ? Collections.emptyList() : l;
    }

    /** 用户改过的读音套到注音结果上：和改动范围重叠的原注音去掉（能拆成分段的保留范围外的段），再放上用户的读音 */
    static List<Furigana.Ruby> apply(String line, List<Furigana.Ruby> rubies) {
        if (!on || line == null) return rubies;
        List<Fix> fixes = fixesFor(line);
        if (fixes.isEmpty()) return rubies;
        List<Furigana.Ruby> out = new ArrayList<>(rubies);
        boolean changed = false;
        for (Fix f : fixes) {
            if (f.end > line.length() || f.start < 0 || f.start >= f.end || !line.substring(f.start, f.end).equals(f.surface)) continue;
            out = overlay(out, f.start, f.end, f.reading);
            changed = true;
        }
        if (!changed) return rubies;
        out.sort((a, b) -> Integer.compare(a.start, b.start));
        return out;
    }

    /** 把 [start, end) 的读音换成 reading：重叠的原注音去掉（能拆成分段的保留范围外的段） */
    static List<Furigana.Ruby> overlay(List<Furigana.Ruby> in, int start, int end, String reading) {
        List<Furigana.Ruby> next = new ArrayList<>();
        for (Furigana.Ruby r : in) {
            if (r.end <= start || r.start >= end) { next.add(r); continue; }
            if (r.start >= start && r.end <= end) continue;
            List<Furigana.Ruby> ps = Furigana.alignedParts(r);
            if (ps != null) for (Furigana.Ruby p : ps) if (p.end <= start || p.start >= end) next.add(p);
        }
        next.add(new Furigana.Ruby(start, end, reading));
        return next;
    }

    /** 保存一处修改（reading 为 null 表示恢复默认：去掉和这个范围重叠的修改） */
    static void save(String line, int start, int end, String reading, String song) throws Exception {
        if (line.indexOf('\t') >= 0 || line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0) throw new IllegalArgumentException("歌词行含制表符/换行");
        synchronized (LOCK) {
            // 直接读文件：读失败就不写，免得把已有的修改全部冲掉
            Map<String, List<Fix>> m = readTable(file());
            List<Fix> l = m.computeIfAbsent(line, k -> new ArrayList<>());
            l.removeIf(f -> f.start < end && f.end > start);
            if (reading != null) l.add(new Fix(start, end, line.substring(start, end), reading, song));
            if (l.isEmpty()) m.remove(line);
            write(m);
        }
    }

    // ---------------- “选择歌词”页：加“注音纠错”按钮 ----------------

    static void init(ClassLoader cl) {
        try {
            Class<?> act = XposedHelpers.findClass("com.tencent.qqmusic.lyricposter.selection.LyricSelectionActivity", cl);
            XposedHelpers.findAndHookMethod(act, "doOnCreate", android.os.Bundle.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try { addButton((Activity) p.thisObject); } catch (Throwable t) { Log.w(Hook.TAG, "注音纠错按钮: " + t); }
                }
            });
            Log.i(Hook.TAG, "注音纠错：已挂钩");
        } catch (Throwable t) {
            Log.w(Hook.TAG, "注音纠错：挂钩失败 " + t);
        }
    }

    private static int dp(Activity a, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, a.getResources().getDisplayMetrics()));
    }

    /** 在标题栏左侧放一个和底部按钮同样式的小按钮（颜色跟着“复制歌词”按钮） */
    private static void addButton(Activity a) throws Exception {
        MatchUi.ensureRes(a);
        FrameLayout content = a.findViewById(android.R.id.content);
        TextView title = (TextView) XposedHelpers.getObjectField(a, "titleTv");
        TextView copyText = (TextView) XposedHelpers.getObjectField(a, "copyLyricText");
        if (content == null || title == null) return;
        TextView b = new TextView(a);
        b.setText(MatchUi.t(R.string.rubyfix_button));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setPadding(dp(a, 12), 0, dp(a, 12), 0);
        b.setIncludeFontPadding(false);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(a, 30), Gravity.TOP | Gravity.START);
        lp.leftMargin = dp(a, 20);
        content.addView(b, lp);
        Runnable place = () -> {
            int[] t = new int[2], c = new int[2];
            title.getLocationInWindow(t);
            content.getLocationInWindow(c);
            b.setTranslationY(t[1] - c[1] + (title.getHeight() - b.getHeight()) / 2f);
            int color = copyText != null ? copyText.getCurrentTextColor() : Color.WHITE;
            b.setTextColor(color);
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(a, 15));
            bg.setStroke(Math.max(1, dp(a, 1)), (color & 0x00FFFFFF) | 0x66000000);
            b.setBackground(new RippleDrawable(ColorStateList.valueOf((color & 0x00FFFFFF) | 0x33000000), bg, null));
        };
        title.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> b.post(place));
        if (copyText != null) copyText.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> b.post(place));
        b.post(place);
        b.setOnClickListener(v -> {
            try { onClick(a); } catch (Throwable t) { Log.w(Hook.TAG, "注音纠错: " + t); }
        });
    }

    private static void onClick(Activity a) throws Exception {
        List<?> data = (List<?>) XposedHelpers.getObjectField(a, "data");
        String line = null;
        if (data != null) for (Object j : data) {
            if (Boolean.TRUE.equals(XposedHelpers.getObjectField(j, "c")) && !Boolean.TRUE.equals(XposedHelpers.getObjectField(j, "b"))) {
                String t = (String) XposedHelpers.getObjectField(j, "a");
                if (t != null && Kana.hasKanji(t)) { line = t; break; }
            }
        }
        if (line == null) {
            Toast.makeText(a.getApplicationContext(), MatchUi.t(R.string.rubyfix_pick_line), Toast.LENGTH_SHORT).show();
            return;
        }
        String song = "";
        try {
            Object s = XposedHelpers.getObjectField(a, "songInfo");
            if (s != null) song = Songs.name(s) + " - " + Songs.singer(s);
        } catch (Throwable ignored) {
        }
        show(a, line, song);
    }

    private static boolean isKanji(char c) {
        return c == '々' || c == '〆' || Kana.hasKanji(String.valueOf(c));
    }

    /** 当前这一句显示出来的注音（已含用户的修改） */
    private static List<Furigana.Ruby> currentRubies(String line) {
        List<Furigana.Ruby> r = Hook.wholeRubies(line);
        return r == null ? Collections.emptyList() : r;
    }

    // ---------------- 面板 ----------------

    private static final class Panel {
        Activity a; String line, song; MatchUi.Pal p; Dialog dlg;
        LinearLayout chars, choices; FrameLayout rubyLayer; EditText field; TextView hint, reset;
        int cellW, gap;
        int lookupSeq;
        boolean busy; // 正在保存（防连点）
        int selStart = -1, selEnd = -1;
        List<TextView> cells = new ArrayList<>();
    }

    private static void show(Activity a, String line, String song) {
        Panel s = new Panel();
        s.a = a; s.line = line; s.song = song;
        s.p = new MatchUi.Pal(MatchUi.night(a));
        LinearLayout root = MatchUi.sheetRoot(a, s.p);

        TextView title = MatchUi.text(a, 18, s.p.text, true);
        title.setText(MatchUi.t(R.string.rubyfix_title));
        root.addView(title);
        s.hint = MatchUi.text(a, 13, s.p.sub, false);
        s.hint.setText(MatchUi.t(R.string.rubyfix_hint));
        s.hint.setIncludeFontPadding(true);
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hl.topMargin = dp(a, 6);
        root.addView(s.hint, hl);

        // 一个字一个格子，可以横向滑动
        HorizontalScrollView scroll = new HorizontalScrollView(a);
        scroll.setHorizontalScrollBarEnabled(false);
        // 上面一层画注音（每段注音跨它覆盖的几个格子居中），下面一层是一个字一个格子
        LinearLayout stack = new LinearLayout(a);
        stack.setOrientation(LinearLayout.VERTICAL);
        s.rubyLayer = new FrameLayout(a);
        stack.addView(s.rubyLayer, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 16)));
        s.chars = new LinearLayout(a);
        s.chars.setOrientation(LinearLayout.HORIZONTAL);
        stack.addView(s.chars);
        scroll.addView(stack);
        s.cellW = dp(a, 36);
        s.gap = dp(a, 3);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sl.topMargin = dp(a, 16);
        root.addView(scroll, sl);
        for (int i = 0; i < line.length(); i++) {
            final int idx = i;
            char c = line.charAt(i);
            TextView cell = MatchUi.text(a, 20, isKanji(c) ? s.p.text : s.p.hint, false);
            cell.setText(String.valueOf(c));
            cell.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(s.cellW, dp(a, 40));
            if (i > 0) cl.leftMargin = s.gap;
            s.chars.addView(cell, cl);
            s.cells.add(cell);
            if (isKanji(c)) cell.setOnClickListener(v -> tap(s, idx));
        }

        s.field = new EditText(a);
        s.field.setSingleLine(true);
        s.field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        s.field.setTextColor(s.p.text);
        s.field.setHintTextColor(s.p.hint);
        s.field.setHint(MatchUi.t(R.string.rubyfix_field_hint));
        s.field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        s.field.setImeOptions(EditorInfo.IME_ACTION_DONE);
        s.field.setBackground(MatchUi.round(s.p.field, dp(a, 12)));
        s.field.setPadding(dp(a, 14), 0, dp(a, 14), 0);
        s.field.setEnabled(false);
        s.field.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int st, int n, int a2) {}
            @Override public void onTextChanged(CharSequence c, int st, int b2, int n) {}
            @Override public void afterTextChanged(android.text.Editable e) { markChoice(s, e.toString()); drawRubies(s); }
        });
        LinearLayout.LayoutParams fl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 46));
        fl.topMargin = dp(a, 12);
        root.addView(s.field, fl);

        // 词典里的其它读音：点一下填进输入框
        HorizontalScrollView cs = new HorizontalScrollView(a);
        cs.setHorizontalScrollBarEnabled(false);
        s.choices = new LinearLayout(a);
        s.choices.setOrientation(LinearLayout.HORIZONTAL);
        cs.addView(s.choices);
        // 固定高度：候选出现、消失时面板不跳
        LinearLayout.LayoutParams csl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 34));
        csl.topMargin = dp(a, 10);
        root.addView(cs, csl);

        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rl.topMargin = dp(a, 16);
        root.addView(row, rl);
        s.reset = MatchUi.pill(a, s.p, MatchUi.t(R.string.rubyfix_reset), false, s.p.text);
        TextView cancel = MatchUi.pill(a, s.p, MatchUi.t(R.string.rubyfix_cancel), false, s.p.text);
        TextView ok = MatchUi.pill(a, s.p, MatchUi.t(R.string.rubyfix_save), true, s.p.text);
        MatchUi.addPill(a, row, s.reset);
        MatchUi.addPill(a, row, cancel);
        MatchUi.addPill(a, row, ok);
        s.reset.setVisibility(View.GONE);

        // 焦点先放在面板上：输入框启用后不会自动抢焦点弹出键盘，要输入时点它
        root.setFocusableInTouchMode(true);
        root.requestFocus();
        s.field.setShowSoftInputOnFocus(true);
        s.dlg = MatchUi.sheet(a, root);
        // 输入法弹出时面板整体抬到键盘上方：窗口不自己让位，由面板按输入法（或导航栏）高度加底部留白
        android.view.Window w = s.dlg.getWindow();
        if (w != null) {
            w.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING | android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
            w.setDecorFitsSystemWindows(false);
        }
        final int padBottom = root.getPaddingBottom();
        root.setOnApplyWindowInsetsListener((v, in) -> {
            int ime = in.getInsets(android.view.WindowInsets.Type.ime()).bottom;
            int nav = in.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom;
            v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(), padBottom + Math.max(ime, nav));
            return in;
        });
        cancel.setOnClickListener(v -> s.dlg.dismiss());
        ok.setOnClickListener(v -> commit(s, false));
        s.reset.setOnClickListener(v -> commit(s, true));
        s.field.setOnEditorActionListener((v, id, e) -> { commit(s, false); return true; });
        refresh(s);
        s.dlg.show();
    }

    /** 点一个字：没选时选它；点在已选范围紧挨着的字上就往那边扩；否则改成只选这一个字 */
    private static void tap(Panel s, int i) {
        // 规则：
        // 点一个字 → 选中这个字；
        // 点已选范围两头的字 → 把这个字去掉（只剩一个字时再点就取消选择）；点中间的字 → 只选这一个字；
        // 点紧挨着已选范围的汉字 → 把它加进来；点别处 → 改选那个字
        boolean inside = i >= s.selStart && i < s.selEnd;
        if (inside) {
            if (s.selEnd - s.selStart == 1) { s.selStart = -1; s.selEnd = -1; }
            else if (i == s.selStart) s.selStart++;
            else if (i == s.selEnd - 1) s.selEnd--;
            else { s.selStart = i; s.selEnd = i + 1; }
        } else if (s.selStart >= 0 && i == s.selStart - 1) s.selStart = i;
        else if (s.selStart >= 0 && i == s.selEnd) s.selEnd = i + 1;
        else { s.selStart = i; s.selEnd = i + 1; }
        // 默认填上这几个字现在的读音
        String cur = readingOf(s.line, s.selStart, s.selEnd);
        s.field.setText(cur == null ? "" : cur);
        s.field.setSelection(s.field.getText().length());
        refresh(s);
        loadChoices(s, cur);
    }

    /** 后台查词典里这几个字的读音，查到后列成一排按钮（键盘不自动弹出，要手动输入时点输入框） */
    private static void loadChoices(Panel s, String cur) {
        final int seq = ++s.lookupSeq;
        if (s.selStart < 0) { s.choices.removeAllViews(); return; }
        final int st = s.selStart, en = s.selEnd;
        Hook.runInWorker(() -> {
            List<String> l = Furigana.candidates(s.line, st, en);
            Hook.scheduleRelease();
            s.a.runOnUiThread(() -> {
                if (seq != s.lookupSeq || !alive(s)) return;
                s.choices.removeAllViews();
                List<String> all = new ArrayList<>();
                if (cur != null && !cur.isEmpty()) all.add(cur);
                for (String c : l) if (!all.contains(c)) all.add(c);
                if (all.isEmpty()) return;
                for (String c : all) {
                    TextView b = MatchUi.pill(s.a, s.p, c, false, s.p.text);
                    b.setOnClickListener(v -> {
                        s.field.setText(c);
                        s.field.setSelection(c.length());
                        markChoice(s, c);
                    });
                    MatchUi.addPill(s.a, s.choices, b);
                }
                markChoice(s, s.field.getText().toString());
            });
        });
    }

    /** 和输入框内容相同的候选读音高亮 */
    private static void markChoice(Panel s, String text) {
        for (int i = 0; i < s.choices.getChildCount(); i++) {
            TextView b = (TextView) s.choices.getChildAt(i);
            boolean on = b.getText().toString().equals(text);
            b.setTextColor(on ? MatchUi.GREEN_TEXT : s.p.text);
        }
    }

    private static boolean isRunOfKanji(String line, int from, int to) {
        for (int i = from; i < to; i++) if (!isKanji(line.charAt(i))) return false;
        return true;
    }

    /** 所选范围现在的读音：正好有一段注音覆盖这几个字时返回它，范围由几段拼成时拼起来 */
    private static String readingOf(String line, int start, int end) {
        if (start < 0) return null;
        StringBuilder sb = new StringBuilder();
        int at = start;
        List<Furigana.Ruby> rs = new ArrayList<>(currentRubies(line));
        rs.sort((x, y) -> Integer.compare(x.start, y.start));
        for (Furigana.Ruby r : rs) {
            if (r.end <= start || r.start >= end) continue;
            if (r.start >= start && r.end <= end && r.start == at) { sb.append(r.reading); at = r.end; continue; }
            List<Furigana.Ruby> ps = Furigana.alignedParts(r);
            if (ps == null) return null;
            for (Furigana.Ruby p : ps) {
                if (p.end <= start || p.start >= end) continue;
                if (p.start < start || p.end > end || p.start != at) return null;
                sb.append(p.reading);
                at = p.end;
            }
        }
        return at == end ? sb.toString() : null;
    }

    private static void refresh(Panel s) {
        for (int i = 0; i < s.cells.size(); i++) {
            TextView c = s.cells.get(i);
            boolean sel = i >= s.selStart && i < s.selEnd;
            c.setBackground(sel ? MatchUi.round(MatchUi.GREEN_SOFT, MatchUi.dpOf(s.a, 8)) : null);
        }
        boolean any = s.selStart >= 0;
        boolean had = s.field.hasFocus();
        s.field.setEnabled(any);
        if (!had && s.field.hasFocus()) { s.field.clearFocus(); ((View) s.field.getParent()).requestFocus(); }
        drawRubies(s);
        boolean fixed = false;
        if (any) for (Fix f : fixesFor(s.line)) if (f.start < s.selEnd && f.end > s.selStart) fixed = true;
        s.reset.setVisibility(fixed ? View.VISIBLE : View.GONE);
    }

    /** 字格上方的注音：当前的注音，选中范围按输入框里的读音预览 */
    private static void drawRubies(Panel s) {
        if (s.rubyLayer == null) return;
        s.rubyLayer.removeAllViews();
        List<Furigana.Ruby> rs = new ArrayList<>(currentRubies(s.line));
        if (s.selStart >= 0 && s.field != null) {
            String r = Kana.toHiragana(s.field.getText().toString().trim());
            if (!r.isEmpty()) rs = overlay(rs, s.selStart, s.selEnd, r);
        }
        for (Furigana.Ruby r : rs) {
            if (r.start < 0 || r.end > s.line.length() || r.reading.isEmpty()) continue;
            int n = r.end - r.start;
            int w = n * s.cellW + (n - 1) * s.gap;
            boolean sel = r.start < s.selEnd && r.end > s.selStart;
            TextView t = MatchUi.text(s.a, 11, sel ? MatchUi.GREEN_TEXT : s.p.sub, false);
            t.setText(r.reading);
            t.setGravity(Gravity.CENTER);
            t.setSingleLine(true);
            // 读音比字宽时压扁一点再放，放不下才缩小
            t.setAutoSizeTextTypeUniformWithConfiguration(6, 11, 1, TypedValue.COMPLEX_UNIT_SP);
            int extra = s.gap * 2;
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w + extra, ViewGroup.LayoutParams.MATCH_PARENT);
            lp.leftMargin = r.start * (s.cellW + s.gap) - extra / 2;
            s.rubyLayer.addView(t, lp);
        }
    }

    private static void commit(Panel s, boolean reset) {
        if (s.selStart < 0) {
            Toast.makeText(s.a.getApplicationContext(), MatchUi.t(R.string.rubyfix_pick_kanji), Toast.LENGTH_SHORT).show();
            return;
        }
        String r = null;
        if (!reset) {
            r = Kana.toHiragana(s.field.getText().toString().trim().replace(" ", "").replace("　", ""));
            if (r.isEmpty() || !isKana(r)) {
                Toast.makeText(s.a.getApplicationContext(), MatchUi.t(R.string.rubyfix_bad_reading), Toast.LENGTH_SHORT).show();
                return;
            }
        }
        if (s.busy) return;
        s.busy = true;
        final String reading = r;
        final int st = s.selStart, en = s.selEnd;
        final android.content.Context app = s.a.getApplicationContext();
        Hook.runInWorker(() -> {
            boolean ok;
            try {
                save(s.line, st, en, reading, s.song);
                ok = true;
            } catch (Throwable t) {
                Log.w(Hook.TAG, "注音纠错：保存失败 " + t);
                ok = false;
            }
            final boolean saved = ok;
            s.a.runOnUiThread(() -> {
                try {
                    s.busy = false;
                    Toast.makeText(app, MatchUi.t(!saved ? R.string.rubyfix_save_failed : reading == null ? R.string.rubyfix_reset_done : R.string.rubyfix_saved), Toast.LENGTH_SHORT).show();
                    if (saved && alive(s)) s.dlg.dismiss();
                } catch (Throwable t) {
                    Log.w(Hook.TAG, "注音纠错: " + t);
                }
            });
            // 重算这一句（可能要加载词典）放在关闭面板之后，界面不用等
            if (saved) {
                try {
                    Hook.fixChanged(s.line);
                } catch (Throwable t) {
                    Log.w(Hook.TAG, "注音纠错：刷新失败 " + t);
                }
            }
        });
    }

    /** 面板还开着、页面还在 */
    private static boolean alive(Panel s) {
        return !s.a.isFinishing() && !s.a.isDestroyed() && s.dlg != null && s.dlg.isShowing();
    }

    private static boolean isKana(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 0x3041 && c <= 0x3096) || c == 'ー' || c == 'ゝ' || c == 'ゞ')) return false;
        }
        return true;
    }
}
