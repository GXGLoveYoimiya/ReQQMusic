package com.gxgloveyoimiya.reqqmusic;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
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
 * 注音纠错：在播放页长按一句歌词，弹出菜单选“修改注音”（另一项“歌词海报”照旧进 QQ 的选择歌词页），
 * 在这一句里点选一个或几个相邻的汉字，输入读音保存。改过的读音永久保存在本机，
 * 以后给这一句标注音时（歌词页、播放控件）都按用户改的读音标。
 *
 * 读音存成空的表示“不注音”。在播放页改的歌名，歌词开头“歌名 - 歌手”那行和播放控件也照着改。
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

    /** 用在这一行上的全部修改：开头是“歌名 - 歌手”时，先放对这个歌名做的修改，再放对这一行自己做的 */
    static List<Fix> fixesIn(String line) {
        List<Fix> own = fixesFor(line);
        int dash = line == null ? -1 : line.indexOf(" - ");
        if (dash <= 0) return own;
        String head = line.substring(0, dash).trim();
        List<Fix> l = fixesFor(head);
        int note = head.indexOf(" (");
        if (l.isEmpty() && note > 0) l = fixesFor(head = head.substring(0, note).trim());
        if (l.isEmpty()) return own;
        int lead = line.indexOf(head);
        List<Fix> out = new ArrayList<>();
        for (Fix f : l) out.add(new Fix(f.start + lead, f.end + lead, f.surface, f.reading, f.song));
        out.addAll(own);
        return out;
    }

    /** 用户改过的读音套到注音结果上：和改动范围重叠的原注音去掉（能拆成分段的保留范围外的段），再放上用户的读音 */
    static List<Furigana.Ruby> apply(String line, List<Furigana.Ruby> rubies) {
        if (!on || line == null) return rubies;
        List<Fix> fixes = fixesIn(line);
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

    /** 把 [start, end) 的读音换成 reading（空的表示不注音）：重叠的原注音去掉（能拆成分段的保留范围外的段） */
    static List<Furigana.Ruby> overlay(List<Furigana.Ruby> in, int start, int end, String reading) {
        List<Furigana.Ruby> next = new ArrayList<>();
        for (Furigana.Ruby r : in) {
            if (r.end <= start || r.start >= end) { next.add(r); continue; }
            if (r.start >= start && r.end <= end) continue;
            List<Furigana.Ruby> ps = Furigana.alignedParts(r);
            if (ps != null) for (Furigana.Ruby p : ps) if (p.end <= start || p.start >= end) next.add(p);
        }
        if (!reading.isEmpty()) next.add(new Furigana.Ruby(start, end, reading));
        return next;
    }

    /**
     * 保存一处修改。reading 为 null 表示恢复默认：去掉和这个范围重叠的修改；为空表示不注音。
     * 范围外原来设成不注音的部分保留。noneOnly：只去掉“不注音”，用户填过的读音留着。
     */
    static void save(String line, int start, int end, String reading, String song, boolean noneOnly) throws Exception {
        if (line.indexOf('\t') >= 0 || line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0) throw new IllegalArgumentException("歌词行含制表符/换行");
        if (fixesFor(line).isEmpty()) { // 第一次改：记下现在的读音，恢复默认时照原样放回（重算的可能不一样：有的是对着罗马音校正过的）
            Hook.rememberRaw(line);
            PlayerTitle.rememberRaw(line);
        }
        synchronized (LOCK) {
            // 直接读文件：读失败就不写，免得把已有的修改全部冲掉
            Map<String, List<Fix>> m = readTable(file());
            List<Fix> l = m.computeIfAbsent(line, k -> new ArrayList<>());
            for (Fix f : new ArrayList<>(l)) {
                if (f.start >= end || f.end <= start || noneOnly && !f.reading.isEmpty()) continue;
                l.remove(f);
                if (!f.reading.isEmpty() || f.surface.length() != f.end - f.start) continue;
                if (f.start < start) l.add(new Fix(f.start, start, f.surface.substring(0, start - f.start), "", f.song));
                if (f.end > end) l.add(new Fix(end, f.end, f.surface.substring(end - f.start), "", f.song));
            }
            if (reading != null) l.add(new Fix(start, end, line.substring(start, end), reading, song));
            if (l.isEmpty()) m.remove(line);
            write(m);
        }
        SongCache.clear(); // 存下的整首注音里是旧读音
    }

    // ---------------- 播放页长按歌词：弹出“修改注音 / 歌词海报”菜单 ----------------

    private static final String LONG_PRESS = "com.tencent.qqmusic.business.playernew.view.playerlyric.PlayerMultiLineLyricViewDelegate$b";

    static void init(ClassLoader cl) {
        try {
            Class<?> g = XposedHelpers.findClass(LONG_PRESS, cl);
            XposedHelpers.findAndHookMethod(g, "onLongPress", MotionEvent.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (!on && !Fonts.lyricOn) return;
                    try {
                        if (longPress(p, cl)) p.setResult(null);
                    } catch (Throwable t) {
                        Log.w(Hook.TAG, "注音纠错：长按菜单 " + t);
                    }
                }
            });
            Log.i(Hook.TAG, "注音纠错：已挂钩");
        } catch (Throwable t) {
            Log.w(Hook.TAG, "注音纠错：挂钩失败 " + t);
        }
    }

    /** 能弹菜单就弹并返回 true（原方法不再执行）；拿不到句子或 QQ 自己本来就不进歌词海报时返回 false，交给原方法 */
    private static boolean longPress(XC_MethodHook.MethodHookParam p, ClassLoader cl) throws Throwable {
        Object d = outer(p.thisObject);
        if (d == null) { Log.i(Hook.TAG, "注音纠错：长按交回 QQ（1）"); return false; }
        Object vm = XposedHelpers.getObjectField(d, "i");
        // 和原方法一样的前置判断：这两种情况 QQ 不进歌词海报，原样交给它
        Object n = XposedHelpers.callMethod(XposedHelpers.callMethod(vm, Q.LYRIC_HOLD), "getValue");
        if (Boolean.TRUE.equals(n)) { Log.i(Hook.TAG, "注音纠错：长按交回 QQ（2）"); return false; }
        Object style = XposedHelpers.callMethod(vm, "r");
        Class<?> d5 = XposedHelpers.findClass("com.tencent.qqmusic.business.playernew.interactor.playerstyle.d5", cl);
        if (Boolean.TRUE.equals(XposedHelpers.callStaticMethod(d5, "r", style))) { Log.i(Hook.TAG, "注音纠错：长按交回 QQ（3）"); return false; }

        View sv = (View) XposedHelpers.getObjectField(d, "n");
        MotionEvent e = (MotionEvent) p.args[0];
        if (sv == null || e == null) { Log.i(Hook.TAG, "注音纠错：长按交回 QQ（4）"); return false; }
        int idx = (Integer) XposedHelpers.callMethod(sv, "getSelectLyricIndex", e.getY());
        Object repo = XposedHelpers.getObjectField(d, "L0");
        Object lyric = repo == null ? null : XposedHelpers.callMethod(repo, "e");
        if (lyric == null) { Log.i(Hook.TAG, "注音纠错：长按交回 QQ（5）"); return false; }
        List<Object[]> ss = Hook.sentences(lyric);
        if (idx < 0 || idx >= ss.size()) { Log.i(Hook.TAG, "注音纠错：长按交回 QQ（6）"); return false; }
        String line = (String) ss.get(idx)[0];
        // 只有日文歌、这一句有汉字时才给“修改注音”
        boolean canFix = on && line != null && Kana.hasKanji(line) && Hook.japaneseSong(ss);
        Activity a = activityOf(sv.getContext());
        if (a == null) a = activityOf(sv.getRootView().getContext());
        if (a == null) a = topActivity();
        if (a == null || a.isFinishing()) { Log.i(Hook.TAG, "注音纠错：长按交回 QQ（8）"); return false; }
        MatchUi.ensureRes(a);
        String song = "";
        try {
            Object si = XposedHelpers.callMethod(vm, "getCurrentSong");
            if (si != null) song = Songs.name(si) + " - " + Songs.singer(si);
        } catch (Throwable ignored) {
        }
        final String fSong = song;
        final Activity fa = a;
        Runnable poster = () -> {
            try {
                XposedBridge.invokeOriginalMethod(p.method, p.thisObject, p.args);
            } catch (Throwable t) {
                Log.w(Hook.TAG, "注音纠错：打开歌词海报失败 " + t);
            }
        };
        View more = findShown(a.getWindow().getDecorView(), a.getResources().getIdentifier(Q.LYRIC_MENU_BUTTON, "id", a.getPackageName()));
        Runnable settings = more == null ? null : more::performClick;
        Runnable font = Fonts.lyricOn ? () -> FontPick.show(fa, line) : null;
        showMenu(a, Math.round(e.getRawX()), Math.round(e.getRawY()), canFix ? () -> show(fa, line, fSong) : null, font, poster, settings);
        return true;
    }

    private static int dp(Activity a, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, a.getResources().getDisplayMetrics()));
    }

    /** 内部类指向外层对象的字段（混淆后不一定叫 this$0，按类型找） */
    private static Object outer(Object inner) throws Exception {
        Class<?> host = inner.getClass().getEnclosingClass();
        for (java.lang.reflect.Field f : inner.getClass().getDeclaredFields()) {
            if (host != null && f.getType() == host) {
                f.setAccessible(true);
                return f.get(inner);
            }
        }
        return null;
    }

    /** 歌词页底部的“词”按钮（点开是 QQ 自带的歌词功能面板）；不在屏幕上就返回 null */
    private static View findShown(View v, int id) {
        if (id == 0 || v == null) return null;
        if (v.getId() == id && v.isShown()) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findShown(g.getChildAt(i), id);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** 当前在前台的 Activity（控件的 Context 不是 Activity 时用） */
    @SuppressWarnings("unchecked")
    static Activity topActivity() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object t = at.getMethod("currentActivityThread").invoke(null);
            java.lang.reflect.Field f = at.getDeclaredField("mActivities");
            f.setAccessible(true);
            for (Object r : ((Map<Object, Object>) f.get(t)).values()) {
                Class<?> rc = r.getClass();
                java.lang.reflect.Field pf = rc.getDeclaredField("paused");
                pf.setAccessible(true);
                if (pf.getBoolean(r)) continue;
                java.lang.reflect.Field af = rc.getDeclaredField("activity");
                af.setAccessible(true);
                return (Activity) af.get(r);
            }
        } catch (Throwable t) {
            Log.w(Hook.TAG, "注音纠错：找不到当前页面 " + t);
        }
        return null;
    }

    private static Activity activityOf(Context c) {
        while (c instanceof ContextWrapper) {
            if (c instanceof Activity) return (Activity) c;
            c = ((ContextWrapper) c).getBaseContext();
        }
        return null;
    }

    /**
     * 在手指按下的位置弹一个小菜单：竖排几行，每行左边线条图标、右边文字（样式照 QQ音乐 歌词面板下半部分的列表）。
     * 下面放得下就放在手指下方，放不下才放到上方；左右靠近屏幕边缘时往里收。
     */
    private static void showMenu(Activity a, int x, int y, Runnable fix, Runnable font, Runnable poster, Runnable settings) {
        List<String> labels = new ArrayList<>();
        List<Integer> icons = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();
        if (fix != null) { labels.add(MatchUi.t(R.string.rubyfix_menu_fix)); icons.add(Icon.RUBY); acts.add(fix); }
        if (font != null) { labels.add(MatchUi.t(R.string.rubyfix_menu_font)); icons.add(Icon.FONT); acts.add(font); }
        labels.add(MatchUi.t(R.string.rubyfix_menu_poster)); icons.add(Icon.POSTER); acts.add(poster);
        if (settings != null) { labels.add(MatchUi.t(R.string.rubyfix_menu_more)); icons.add(Icon.MORE); acts.add(settings); }

        showItems(a, x, y, labels, icons, acts);
    }

    /** 长按菜单：一列带图标的项，放在手指下方（放不下时放上方） */
    static void showItems(Activity a, int x, int y, List<String> labels, List<Integer> icons, List<Runnable> acts) {
        boolean night = MatchUi.night(a);
        int cardColor = night ? 0xFF2A2A2D : 0xFFFFFFFF;
        int textColor = night ? 0xFFEDEDED : 0xFF1A1A1A;
        int pressColor = night ? 0x24FFFFFF : 0x0F000000;

        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(a, 6), 0, dp(a, 6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(cardColor);
        bg.setCornerRadius(dp(a, 14));
        box.setBackground(bg);
        box.setClipToOutline(true);
        box.setElevation(dp(a, 8));

        FrameLayout wrap = new FrameLayout(a); // 留出阴影的位置
        int shadow = dp(a, 12);
        wrap.setPadding(shadow, shadow, shadow, shadow);
        wrap.setClipToPadding(false);
        wrap.addView(box, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        PopupWindow w = new PopupWindow(wrap, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        w.setOutsideTouchable(true);
        w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        w.setAnimationStyle(0);

        float density = a.getResources().getDisplayMetrics().density;
        for (int i = 0; i < labels.size(); i++) {
            LinearLayout row = new LinearLayout(a);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(a, 16), 0, dp(a, 24), 0);
            row.setMinimumWidth(dp(a, 168));
            row.setBackground(new RippleDrawable(ColorStateList.valueOf(pressColor), null, new android.graphics.drawable.ColorDrawable(Color.WHITE)));

            View ic = new View(a);
            ic.setBackground(new Icon(icons.get(i), textColor, density * 0.8f));
            row.addView(ic, new LinearLayout.LayoutParams(dp(a, 22), dp(a, 22)));

            TextView t = new TextView(a);
            t.setText(labels.get(i));
            t.setTextColor(textColor);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            t.setSingleLine(true);
            t.setIncludeFontPadding(false);
            LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tl.leftMargin = dp(a, 12);
            row.addView(t, tl);

            final Runnable r = acts.get(i);
            row.setOnClickListener(v -> {
                w.dismiss();
                try { r.run(); } catch (Throwable th) { Log.w(Hook.TAG, "注音纠错: " + th); }
            });
            box.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 46)));
        }

        View root = a.getWindow().getDecorView();
        wrap.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        int mw = wrap.getMeasuredWidth(), mh = wrap.getMeasuredHeight();
        int sw = root.getWidth(), sh = root.getHeight(), m = dp(a, 4), gap = dp(a, 16);
        int px = Math.max(m, Math.min(x - shadow - dp(a, 24), sw - mw - m));
        // 下面放得下就放在手指下方，放不下才放到上方
        boolean above = y + gap + mh - shadow > sh - m;
        int py = above ? Math.max(m - shadow, y - gap - mh + shadow) : y + gap - shadow;
        root.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        box.setAlpha(0f);
        box.setTranslationY(above ? dp(a, 6) : -dp(a, 6));
        w.showAtLocation(root, Gravity.NO_GRAVITY, px, py);
        box.animate().alpha(1f).translationY(0f).setDuration(150)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.5f)).start();
    }

    /** 菜单里的线条图标，画在给定区域正中（和 QQ 面板里的图标同一路） */
    private static final class Icon extends android.graphics.drawable.Drawable {
        static final int RUBY = 0, POSTER = 1, MORE = 2, FONT = 3, COPY = 4, SEARCH = 5;
        private final int type;
        private final float d;
        private final android.graphics.Paint stroke = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint fill = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

        Icon(int type, int color, float density) {
            this.type = type; this.d = density;
            stroke.setStyle(android.graphics.Paint.Style.STROKE);
            stroke.setStrokeWidth(1.6f * density / 0.78f * 0.78f);
            stroke.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            stroke.setStrokeJoin(android.graphics.Paint.Join.ROUND);
            stroke.setColor(color);
            fill.setColor(color);
            fill.setTextAlign(android.graphics.Paint.Align.CENTER);
            fill.setFakeBoldText(true);
        }

        @Override
        public void draw(android.graphics.Canvas c) {
            android.graphics.Rect b = getBounds();
            float cx = b.exactCenterX(), cy = b.exactCenterY(), u = d;
            switch (type) {
                case RUBY: { // 汉字“字”上面带小字注音“じ”
                    fill.setTextSize(9 * u);
                    c.drawText("じ", cx, cy - 6 * u, fill);
                    fill.setTextSize(17 * u);
                    c.drawText("字", cx, cy + 11 * u, fill);
                    break;
                }
                case POSTER: { // 图片框 + 山 + 太阳
                    android.graphics.RectF r = new android.graphics.RectF(cx - 10 * u, cy - 11 * u, cx + 10 * u, cy + 11 * u);
                    c.drawRoundRect(r, 4 * u, 4 * u, stroke);
                    android.graphics.Path p = new android.graphics.Path();
                    p.moveTo(cx - 10 * u, cy + 6 * u);
                    p.lineTo(cx - 4 * u, cy);
                    p.lineTo(cx + 1 * u, cy + 4 * u);
                    p.lineTo(cx + 4 * u, cy + 1.5f * u);
                    p.lineTo(cx + 10 * u, cy + 6 * u);
                    c.drawPath(p, stroke);
                    c.drawCircle(cx + 4 * u, cy - 5 * u, 2 * u, stroke);
                    break;
                }
                case FONT: { // 大写 A + 小写 a
                    fill.setTextSize(17 * u);
                    c.drawText("A", cx - 3.5f * u, cy + 6 * u, fill);
                    fill.setTextSize(12 * u);
                    c.drawText("a", cx + 6 * u, cy + 6 * u, fill);
                    break;
                }
                case COPY: { // 两张叠着的纸
                    c.drawRoundRect(new android.graphics.RectF(cx - 6 * u, cy - 6 * u, cx + 10 * u, cy + 10 * u), 3 * u, 3 * u, stroke);
                    android.graphics.Path p = new android.graphics.Path();
                    p.moveTo(cx - 10 * u, cy + 5 * u);
                    p.lineTo(cx - 10 * u, cy - 8 * u);
                    p.quadTo(cx - 10 * u, cy - 10 * u, cx - 8 * u, cy - 10 * u);
                    p.lineTo(cx + 5 * u, cy - 10 * u);
                    c.drawPath(p, stroke);
                    break;
                }
                case SEARCH: { // 放大镜
                    c.drawCircle(cx - 2 * u, cy - 2 * u, 7.5f * u, stroke);
                    c.drawLine(cx + 3.5f * u, cy + 3.5f * u, cx + 9.5f * u, cy + 9.5f * u, stroke);
                    break;
                }
                default: { // 和歌词页底部“词”按钮一样：圆角框里一个“词”
                    android.graphics.RectF r = new android.graphics.RectF(cx - 11 * u, cy - 11 * u, cx + 11 * u, cy + 11 * u);
                    c.drawRoundRect(r, 6 * u, 6 * u, stroke);
                    fill.setTextSize(13 * u);
                    android.graphics.Paint.FontMetrics fm = fill.getFontMetrics();
                    c.drawText("词", cx, cy - (fm.ascent + fm.descent) / 2, fill);
                    break;
                }
            }
        }

        @Override public void setAlpha(int alpha) { stroke.setAlpha(alpha); fill.setAlpha(alpha); }
        @Override public void setColorFilter(android.graphics.ColorFilter cf) { stroke.setColorFilter(cf); fill.setColorFilter(cf); }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    private static boolean isKanji(char c) {
        return c == '々' || c == '〆' || Kana.hasKanji(String.valueOf(c));
    }

    /** 当前这一句显示出来的注音（已含用户的修改） */
    private static List<Furigana.Ruby> currentRubies(Panel s) {
        // 有的歌词里有一句和歌名一模一样：改的是哪个就看哪个的
        List<Furigana.Ruby> r = s.title ? PlayerTitle.rubiesOf(s.line) : Hook.wholeRubies(s.line);
        return r == null ? Collections.emptyList() : r;
    }

    // ---------------- 面板 ----------------

    private static final class Panel {
        Activity a; String line, song; MatchUi.Pal p; Dialog dlg;
        boolean title; // 改的是播放页的歌名、歌手
        LinearLayout chars, choices, perChar; android.widget.ScrollView perCharBox; FrameLayout rubyLayer; EditText field; TextView hint, reset;
        int cellW, gap;
        int lookupSeq;
        List<List<String>> rows; // 选了几个字时每个字各自的读音
        boolean busy; // 正在保存（防连点）
        int selStart = -1, selEnd = -1;
        List<TextView> cells = new ArrayList<>();
    }

    /** 播放页长按歌名、歌手 →“修改注音” */
    static void showTitle(Activity a, String text) {
        try {
            MatchUi.ensureRes(a);
            show(a, text, "", true);
        } catch (Throwable t) {
            Log.w(Hook.TAG, "注音纠错：歌名 " + t);
        }
    }

    private static void show(Activity a, String line, String song) {
        show(a, line, song, false);
    }

    private static void show(Activity a, String line, String song, boolean isTitle) {
        Panel s = new Panel();
        s.a = a; s.line = line; s.song = song; s.title = isTitle;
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

        // 选了几个字时：每个字一行，各自的全部读音，点一下只换这个字的
        s.perCharBox = new android.widget.ScrollView(a);
        s.perCharBox.setVerticalScrollBarEnabled(false);
        s.perChar = new LinearLayout(a);
        s.perChar.setOrientation(LinearLayout.VERTICAL);
        s.perCharBox.addView(s.perChar);
        s.perCharBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams pcl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0);
        pcl.topMargin = dp(a, 4);
        root.addView(s.perCharBox, pcl);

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
        ok.setOnClickListener(v -> commit(s, SAVE));
        s.reset.setOnClickListener(v -> commit(s, RESET));
        s.field.setOnEditorActionListener((v, id, e) -> { commit(s, SAVE); return true; });
        refresh(s);
        loadChoices(s, null);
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
        String cur = readingOf(s, s.selStart, s.selEnd);
        s.field.setText(cur == null ? "" : cur);
        s.field.setSelection(s.field.getText().length());
        refresh(s);
        loadChoices(s, cur);
    }

    /** 后台查词典里这几个字的读音，查到后列成一排按钮（键盘不自动弹出，要手动输入时点输入框） */
    private static void loadChoices(Panel s, String cur) {
        final int seq = ++s.lookupSeq;
        s.choices.removeAllViews();
        addNone(s);
        buildRows(s);
        if (s.selStart < 0) return;
        final int st = s.selStart, en = s.selEnd;
        Hook.runInWorker(() -> {
            List<String> l = Furigana.candidates(s.line, st, en);
            List<List<String>> rows = new ArrayList<>();
            if (en - st > 1) for (int i = st; i < en; i++) rows.add(Furigana.charReadings(s.line, i));
            Hook.scheduleRelease();
            s.a.runOnUiThread(() -> {
                if (seq != s.lookupSeq || !alive(s)) return;
                s.choices.removeAllViews();
                addNone(s);
                fillRows(s, rows);
                List<String> all = new ArrayList<>();
                if (cur != null && !cur.isEmpty()) all.add(cur);
                for (String c : l) if (!all.contains(c)) all.add(c);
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

    /** 选了几个字：先按字数把行摆好（高度随选字一次到位），读音查到后再填 */
    private static void buildRows(Panel s) {
        s.rows = null;
        s.perChar.removeAllViews();
        int n = s.selStart < 0 ? 0 : s.selEnd - s.selStart;
        s.perCharBox.setVisibility(n > 1 ? View.VISIBLE : View.GONE);
        if (n < 2) return;
        int rowH = dp(s.a, 42);
        for (int i = s.selStart; i < s.selEnd; i++) {
            LinearLayout row = new LinearLayout(s.a);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = MatchUi.text(s.a, 18, s.p.text, false);
            name.setText(String.valueOf(s.line.charAt(i)));
            name.setGravity(Gravity.CENTER);
            row.addView(name, new LinearLayout.LayoutParams(dp(s.a, 32), ViewGroup.LayoutParams.MATCH_PARENT));
            HorizontalScrollView hs = new HorizontalScrollView(s.a);
            hs.setHorizontalScrollBarEnabled(false);
            LinearLayout list = new LinearLayout(s.a);
            list.setOrientation(LinearLayout.HORIZONTAL);
            hs.addView(list);
            LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            hl.leftMargin = dp(s.a, 6);
            row.addView(hs, hl);
            s.perChar.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowH));
        }
        // 最多露出四行半，再多上下滑动
        s.perCharBox.getLayoutParams().height = n > 4 ? rowH * 9 / 2 : rowH * n;
        s.perCharBox.requestLayout();
        s.perCharBox.scrollTo(0, 0);
    }

    private static LinearLayout rowList(Panel s, int i) {
        return (LinearLayout) ((HorizontalScrollView) ((LinearLayout) s.perChar.getChildAt(i)).getChildAt(1)).getChildAt(0);
    }

    private static void fillRows(Panel s, List<List<String>> rows) {
        if (rows.isEmpty() || rows.size() != s.perChar.getChildCount()) return;
        s.rows = rows;
        for (int i = 0; i < rows.size(); i++) {
            final int at = i;
            LinearLayout list = rowList(s, i);
            for (String r : rows.get(i)) {
                TextView b = MatchUi.pill(s.a, s.p, r, false, s.p.text);
                b.setOnClickListener(v -> pickForChar(s, at, r));
                MatchUi.addPill(s.a, list, b);
            }
        }
    }

    /** 第 at 个字改用读音 r，其余的字保持输入框里现在的读音；现在的读音按字切不开时，其余的字用各自最常用的 */
    private static void pickForChar(Panel s, int at, String r) {
        if (s.rows == null) return;
        String[] ps = Furigana.splitByChar(Kana.toHiragana(s.field.getText().toString().trim()), s.rows);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.rows.size(); i++)
            sb.append(i == at ? r : ps != null ? ps[i] : s.rows.get(i).isEmpty() ? "" : s.rows.get(i).get(0));
        s.field.setText(sb);
        s.field.setSelection(sb.length());
    }

    /** 候选读音最前面的“不注音”：没选字时是整句，选了字只管选中的字；点了直接保存。这个范围里本来就没有注音时不放 */
    private static void addNone(Panel s) {
        boolean all = s.selStart < 0, any = false;
        for (Furigana.Ruby r : currentRubies(s)) if (all || r.start < s.selEnd && r.end > s.selStart) any = true;
        if (!any) return;
        TextView b = MatchUi.pill(s.a, s.p, MatchUi.t(all ? R.string.rubyfix_none_all : R.string.rubyfix_none), false, s.p.text);
        b.setOnClickListener(v -> commit(s, NONE));
        MatchUi.addPill(s.a, s.choices, b);
    }

    /** 和输入框内容相同的候选读音高亮 */
    private static void markChoice(Panel s, String text) {
        for (int i = 0; i < s.choices.getChildCount(); i++) {
            TextView b = (TextView) s.choices.getChildAt(i);
            boolean on = b.getText().toString().equals(text);
            b.setTextColor(on ? MatchUi.GREEN_TEXT : s.p.text);
        }
        if (s.rows == null) return;
        String[] ps = Furigana.splitByChar(Kana.toHiragana(text.trim()), s.rows);
        for (int i = 0; i < s.rows.size(); i++) {
            LinearLayout list = rowList(s, i);
            for (int k = 0; k < list.getChildCount(); k++) {
                TextView b = (TextView) list.getChildAt(k);
                b.setTextColor(ps != null && b.getText().toString().equals(ps[i]) ? MatchUi.GREEN_TEXT : s.p.text);
            }
        }
    }

    /** 所选范围现在的读音：正好有一段注音覆盖这几个字时返回它，范围由几段拼成时拼起来 */
    private static String readingOf(Panel s, int start, int end) {
        if (start < 0) return null;
        StringBuilder sb = new StringBuilder();
        int at = start;
        List<Furigana.Ruby> rs = new ArrayList<>(currentRubies(s));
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
        for (Fix f : fixesFor(s.line)) if (any ? f.start < s.selEnd && f.end > s.selStart : f.reading.isEmpty()) fixed = true;
        s.reset.setVisibility(fixed ? View.VISIBLE : View.GONE);
    }

    /** 字格上方的注音：当前的注音，选中范围按输入框里的读音预览 */
    private static void drawRubies(Panel s) {
        if (s.rubyLayer == null) return;
        s.rubyLayer.removeAllViews();
        List<Furigana.Ruby> rs = new ArrayList<>(currentRubies(s));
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

    private static final int SAVE = 0, RESET = 1, NONE = 2;

    /** 没选字时：“不注音”管整句，“恢复默认”去掉这句里所有的不注音 */
    private static void commit(Panel s, int what) {
        final boolean whole = s.selStart < 0;
        if (whole && what == SAVE) {
            Toast.makeText(s.a.getApplicationContext(), MatchUi.t(R.string.rubyfix_pick_kanji), Toast.LENGTH_SHORT).show();
            return;
        }
        String r = what == NONE ? "" : null;
        if (what == SAVE) {
            r = Kana.toHiragana(s.field.getText().toString().trim().replace(" ", "").replace("　", ""));
            if (r.isEmpty() || !isKana(r)) {
                Toast.makeText(s.a.getApplicationContext(), MatchUi.t(R.string.rubyfix_bad_reading), Toast.LENGTH_SHORT).show();
                return;
            }
        }
        if (s.busy) return;
        s.busy = true;
        final String reading = r;
        final int st = whole ? 0 : s.selStart, en = whole ? s.line.length() : s.selEnd;
        final android.content.Context app = s.a.getApplicationContext();
        Hook.runInWorker(() -> {
            boolean ok;
            try {
                save(s.line, st, en, reading, s.song, whole && reading == null);
                ok = true;
            } catch (Throwable t) {
                Log.w(Hook.TAG, "注音纠错：保存失败 " + t);
                ok = false;
            }
            final boolean saved = ok;
            s.a.runOnUiThread(() -> {
                try {
                    s.busy = false;
                    Toast.makeText(app, MatchUi.t(!saved ? R.string.rubyfix_save_failed : reading == null ? R.string.rubyfix_reset_done : reading.isEmpty() ? R.string.rubyfix_none_done : R.string.rubyfix_saved), Toast.LENGTH_SHORT).show();
                    if (saved && alive(s)) s.dlg.dismiss();
                } catch (Throwable t) {
                    Log.w(Hook.TAG, "注音纠错: " + t);
                }
            });
            // 重算这一句（可能要加载词典）放在关闭面板之后，界面不用等
            if (saved) {
                try {
                    if (s.title) PlayerTitle.fixChanged(s.line);
                    else {
                        Hook.fixChanged(s.line);
                        if (PlayerTitle.rubiesOf(s.line) != null) PlayerTitle.fixChanged(s.line); // 和歌名一模一样的一句
                    }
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
