package com.gxgloveyoimiya.reqqmusic;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ReplacementSpan;
import android.util.Log;
import android.widget.TextView;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

/**
 * 播放页（封面页、歌词页）上的歌名和歌手：
 * 开着“更换歌词字体”时跟歌词用同一套字体；开着“为播放页歌名注音”时日文歌名上方标读音。
 */
final class PlayerTitle {
    private PlayerTitle() {}

    static volatile boolean font, ruby;

    /** 歌名、歌手控件的资源名（QQ音乐 21.0.7.8） */
    private static final String ID_TITLE = "l2x", ID_SINGER = "kqz";
    private static int idTitle = -1, idSinger = -1;

    /** 控件 → QQ音乐 自己设的字体 */
    private static final Map<TextView, Typeface> orig = Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /** 我们设上去的字体 */
    private static final Set<Typeface> ours = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** 当前显示着的歌名控件（歌的语言判断出来后重新注音） */
    private static final Map<TextView, Boolean> titles = Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final ThreadLocal<Boolean> own = new ThreadLocal<>();
    /** 歌名 → 注音（空表 = 算过、不标） */
    private static final Map<String, List<Furigana.Ruby>> cache = Collections.synchronizedMap(new java.util.LinkedHashMap<String, List<Furigana.Ruby>>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, List<Furigana.Ruby>> e) { return size() > 64; }
    });
    private static final Set<String> pending = Collections.synchronizedSet(new java.util.HashSet<>());

    static void init() {
        if (!font && !ruby) return;
        XposedHelpers.findAndHookMethod(TextView.class, "setTypeface", Typeface.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                if (!font || own.get() != null) return;
                try {
                    TextView tv = (TextView) p.thisObject;
                    int k = kind(tv);
                    if (k == 0) return;
                    Typeface t = (Typeface) p.args[0];
                    if (t != null && ours.contains(t)) return;
                    orig.put(tv, t);
                    Typeface want = want(tv, t);
                    if (want != null) p.args[0] = want;
                } catch (Throwable e) {
                    Log.w(Hook.TAG, "播放页歌名: " + e);
                }
            }
        });
        XposedHelpers.findAndHookMethod(TextView.class, "setText", CharSequence.class, TextView.BufferType.class, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                if (own.get() != null) return;
                try {
                    TextView tv = (TextView) p.thisObject;
                    int k = kind(tv);
                    if (k == 0) return;
                    if (font) refont(tv);
                    if (k == 1) {
                        titles.put(tv, Boolean.TRUE);
                        if (ruby) annotate(tv);
                    }
                } catch (Throwable e) {
                    Log.w(Hook.TAG, "播放页歌名: " + e);
                }
            }
        });
        Log.i(Hook.TAG, "播放页歌名：已挂钩（字体 " + font + "，注音 " + ruby + "）");
    }

    /** 1 = 歌名，2 = 歌手，0 = 别的控件 */
    private static int kind(TextView tv) {
        int id = tv.getId();
        if (id == android.view.View.NO_ID) return 0;
        if (idTitle <= 0) { // 用 QQ音乐 自己的资源查（控件的资源可能来自插件），查到了才记下
            android.content.Context app = tv.getContext().getApplicationContext();
            if (app == null) return 0;
            android.content.res.Resources r = app.getResources();
            idTitle = r.getIdentifier(ID_TITLE, "id", "com.tencent.qqmusic");
            idSinger = r.getIdentifier(ID_SINGER, "id", "com.tencent.qqmusic");
            if (idTitle <= 0) return 0;
        }
        int k = id == idTitle && idTitle != 0 ? 1 : id == idSinger && idSinger != 0 ? 2 : 0;
        if (k == 0) return 0;
        // 同名的 id 也可能出现在别的页面
        android.content.Context c = tv.getContext();
        while (c instanceof android.content.ContextWrapper && !(c instanceof android.app.Activity))
            c = ((android.content.ContextWrapper) c).getBaseContext();
        // 播放页是在后台线程里提前建好的（控件的 Context 不是 Activity）：明确属于别的页面才排除
        return c instanceof android.app.Activity && !c.getClass().getName().contains("playernew") ? 0 : k;
    }

    private static Typeface want(TextView tv, Typeface base) {
        CharSequence s = tv.getText();
        int lang = Fonts.detect(s == null ? "" : s, Fonts.songLang == Fonts.JA);
        int w = base == null ? 400 : base.getWeight();
        boolean it = base != null && base.isItalic();
        Typeface t = Fonts.lyricTypeface(lang, w, it);
        if (t != null) ours.add(t);
        return t;
    }

    /** 按现在的文字重新选字体（文字的语言可能变了） */
    private static void refont(TextView tv) {
        Typeface cur = tv.getTypeface();
        if (!orig.containsKey(tv) || cur == null || !ours.contains(cur)) orig.put(tv, cur);
        Typeface t = want(tv, orig.get(tv));
        if (t == null || t == cur) return;
        own.set(Boolean.TRUE);
        try { tv.setTypeface(t); } finally { own.remove(); }
    }

    /** 歌的语言判断出来（或换了歌词字体）后：当前显示的歌名重新选字体、重新注音 */
    static void refresh() {
        if (!font && !ruby) return;
        android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        h.post(() -> {
            List<TextView> vs;
            synchronized (titles) { vs = new java.util.ArrayList<>(titles.keySet()); }
            synchronized (orig) { for (TextView tv : orig.keySet()) if (!vs.contains(tv)) vs.add(tv); }
            for (TextView tv : vs) {
                try {
                    if (!tv.isAttachedToWindow()) continue;
                    if (font) refont(tv);
                    if (ruby && titles.containsKey(tv)) annotate(tv);
                } catch (Throwable e) {
                    Log.w(Hook.TAG, "播放页歌名: " + e);
                }
            }
        });
    }

    // ---------------------------------------------------------------- 注音

    private static void annotate(TextView tv) {
        CharSequence cs = tv.getText();
        if (cs == null || cs.length() == 0) return;
        if (cs instanceof Spanned && ((Spanned) cs).getSpans(0, cs.length(), Ruby.class).length > 0) return;
        String text = cs.toString();
        if (!Kana.hasKanji(text)) return;
        // 只给日文歌名注音：带假名，或这首歌已判断为日文歌
        if (!Kana.hasKana(text) && Fonts.songLang != Fonts.JA) return;
        List<Furigana.Ruby> rs = cache.get(text);
        if (rs != null) { apply(tv, text, rs); return; }
        if (!pending.add(text)) return;
        Hook.worker.execute(() -> {
            List<Furigana.Ruby> r;
            try { r = Hook.titleLine(text, text.length()); }
            catch (Throwable e) { Log.w(Hook.TAG, "播放页歌名注音: " + e); r = Collections.emptyList(); }
            finally { pending.remove(text); }
            cache.put(text, r);
            Hook.scheduleRelease();
            final List<Furigana.Ruby> fr = r;
            tv.post(() -> {
                CharSequence now = tv.getText();
                if (now != null && now.toString().equals(text)) apply(tv, text, fr);
            });
        });
    }

    private static void apply(TextView tv, String text, List<Furigana.Ruby> rs) {
        if (rs.isEmpty()) return;
        SpannableString ss = new SpannableString(text);
        for (Furigana.Ruby r : rs) {
            if (r.start < 0 || r.end > text.length() || r.start >= r.end) continue;
            if (ss.getSpans(r.start, r.end, Ruby.class).length > 0) continue;
            ss.setSpan(new Ruby(r.reading), r.start, r.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        own.set(Boolean.TRUE);
        try { tv.setText(ss); } finally { own.remove(); }
    }

    /** 汉字上方画假名：这一段的宽度取汉字和假名里较宽的，行高加上假名的高度 */
    static final class Ruby extends ReplacementSpan {
        final String reading;
        private final Paint small = new Paint(Paint.ANTI_ALIAS_FLAG);

        Ruby(String reading) { this.reading = reading; }

        private void prep(Paint p) {
            small.set(p);
            small.setTextSize(p.getTextSize() * 0.42f);
            small.setFakeBoldText(false);
            // 假名用常规粗细（歌名常是粗体，假名跟着粗会糊成一团），和歌词里的注音一致
            Typeface tf = p.getTypeface();
            if (tf != null && tf.getWeight() > 500) small.setTypeface(Typeface.create(tf, 500, false));
        }

        @Override
        public int getSize(Paint p, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
            prep(p);
            float w = p.measureText(text, start, end), rw = small.measureText(reading);
            if (fm != null) {
                p.getFontMetricsInt(fm);
                int extra = Math.round(small.getTextSize() * 1.05f);
                fm.ascent -= extra;
                fm.top -= extra;
            }
            return Math.round(Math.max(w, rw));
        }

        @Override
        public void draw(Canvas c, CharSequence text, int start, int end, float x, int top, int y, int bottom, Paint p) {
            prep(p);
            float w = p.measureText(text, start, end), rw = small.measureText(reading);
            float total = Math.max(w, rw);
            c.drawText(text, start, end, x + (total - w) / 2, y, p);
            Paint.FontMetrics fm = p.getFontMetrics();
            small.setColor(p.getColor());
            small.setAlpha(Math.round(p.getAlpha() * 0.85f));
            c.drawText(reading, x + (total - rw) / 2, y + fm.ascent - small.descent() * 0.4f, small);
        }
    }
}
