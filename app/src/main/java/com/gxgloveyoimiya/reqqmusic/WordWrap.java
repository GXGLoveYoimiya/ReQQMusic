package com.gxgloveyoimiya.reqqmusic;

import android.graphics.Paint;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 歌词页折行时不把一个标了注音的词拆到两行（きっと今｜日も → きっと｜今日も）。
 *
 * QQ音乐 每句歌词的折行在 com.lyricengine.common.g.f(文字, 画笔, 首行宽, 其余行宽) 里算，
 * 由句子对象 com.lyricengine.base.u.h(...) 调用。挂 g.f：折行点落在某个注音词中间时，
 * 把折行点挪到这个词开头，剩下的部分再交给 QQ音乐 原来的算法折。行数变了就不改（避免歌词控件里各行位置对不上）。
 *
 * 歌词刚加载时整首注音还没算好，那时折的行没法避开词：算好后（Hook.refreshLyrics）
 * 用当初的参数让这些句子重新折一次行。
 */
final class WordWrap {
    private WordWrap() {}

    private static Method wrapMethod;
    private static Method sentenceWrap;
    /** 句子对象 → 上次折行时 u.h 的参数 */
    private static final Map<Object, Object[]> lastArgs = new java.util.WeakHashMap<>();
    private static final ThreadLocal<Boolean> inner = new ThreadLocal<>();

    static void init(ClassLoader cl) {
        try {
            wrapMethod = XposedHelpers.findClass("com.lyricengine.common.g", cl).getDeclaredMethod("f", String.class, Paint.class, int.class, int.class);
            sentenceWrap = XposedHelpers.findClass("com.lyricengine.base.u", cl).getDeclaredMethod("h", Paint.class, Paint.class, int.class, boolean.class, int.class);
            sentenceWrap.setAccessible(true);
        } catch (Throwable t) {
            Log.w(Hook.TAG, "折行：找不到折行方法 " + t);
            return;
        }
        XposedBridge.hookMethod(sentenceWrap, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    if (p.thisObject != null && p.args != null) synchronized (lastArgs) { lastArgs.put(p.thisObject, p.args.clone()); }
                } catch (Throwable t) {
                    Log.w(Hook.TAG, "折行：记录参数失败 " + t);
                }
            }
        });
        XposedBridge.hookMethod(wrapMethod, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                try {
                    if (inner.get() != null || !(p.getResult() instanceof String[])) return;
                    String[] lines = (String[]) p.getResult();
                    if (lines.length < 2) return;
                    String s = (String) p.args[0];
                    List<Furigana.Ruby> words = Hook.wholeRubies(s);
                    if (words == null || words.isEmpty()) return;
                    String[] fixed = adjust(s, lines, words, (Paint) p.args[1], (Integer) p.args[3]);
                    if (fixed != null) p.setResult(fixed);
                } catch (Throwable t) {
                    Log.w(Hook.TAG, "折行: " + t);
                }
            }
        });
        Log.i(Hook.TAG, "折行：已挂钩");
    }

    private static String[] adjust(String s, String[] lines, List<Furigana.Ruby> words, Paint paint, int width) throws Exception {
        StringBuilder all = new StringBuilder();
        for (String l : lines) all.append(l);
        if (!all.toString().equals(s)) return null; // 折行时去掉过字符（换行符等）：不碰
        List<String> out = new ArrayList<>();
        String[] cur = lines;
        int pos = 0, idx = 0;
        boolean changed = false;
        while (idx < cur.length) {
            String line = cur[idx];
            int end = pos + line.length();
            if (idx == cur.length - 1) { out.add(line); break; }
            int cut = end;
            for (Furigana.Ruby r : words)
                if (r.start > pos && r.start < end && r.end > end) cut = Math.min(cut, r.start);
            if (cut == end) { out.add(line); pos = end; idx++; continue; }
            changed = true;
            out.add(s.substring(pos, cut));
            pos = cut;
            Object res;
            inner.set(Boolean.TRUE); // 剩下的部分按 QQ音乐 原来的算法折，不再经过这里
            try { res = wrapMethod.invoke(null, s.substring(pos), paint, width, width); } finally { inner.remove(); }
            if (!(res instanceof String[])) return null;
            cur = (String[]) res;
            idx = 0;
            if (out.size() > lines.length) return null;
        }
        if (!changed || out.size() != lines.length) return null;
        return out.toArray(new String[0]);
    }

    /** 换了歌词字体：所有句子按新字体重新折行 */
    static void rewrapAll() {
        if (sentenceWrap == null) return;
        List<Map.Entry<Object, Object[]>> list;
        synchronized (lastArgs) { list = new ArrayList<>(lastArgs.entrySet()); }
        for (Map.Entry<Object, Object[]> e : list) {
            try { sentenceWrap.invoke(e.getKey(), e.getValue()); } catch (Throwable t) { Log.w(Hook.TAG, "重新折行: " + t); }
        }
    }

    /** 注音算好后：之前折行把注音词拆开了的句子，用当初的参数重新折一次（在主线程） */
    static void rewrapSplitWords() {
        if (sentenceWrap == null) return;
        List<Map.Entry<Object, Object[]>> list;
        synchronized (lastArgs) { list = new ArrayList<>(lastArgs.entrySet()); }
        for (Map.Entry<Object, Object[]> e : list) {
            try {
                Object u = e.getKey();
                Object t = XposedHelpers.getObjectField(u, "a");
                if (!(t instanceof String)) continue;
                List<Furigana.Ruby> words = Hook.wholeRubies((String) t);
                if (words == null || words.isEmpty()) continue;
                Object lines = XposedHelpers.getObjectField(u, "e");
                if (!(lines instanceof List) || ((List<?>) lines).size() < 2) continue;
                boolean split = false;
                int at = 0;
                List<?> ls = (List<?>) lines;
                for (int i = 0; i + 1 < ls.size() && !split; i++) {
                    Object lt = XposedHelpers.getObjectField(ls.get(i), "a");
                    if (!(lt instanceof String)) break;
                    at += ((String) lt).length();
                    for (Furigana.Ruby r : words) if (r.start < at && r.end > at) split = true;
                }
                if (split) sentenceWrap.invoke(u, e.getValue());
            } catch (Throwable t) {
                Log.w(Hook.TAG, "重新折行: " + t);
            }
        }
    }
}
