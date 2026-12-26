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

    /** 歌名、歌手、歌词页歌手旁“制作团队”按钮的资源名（QQ音乐 21.0.7.8） */
    private static final String ID_TITLE = "l2x", ID_SINGER = "kqz", ID_CREDITS = "l4r";
    /** 它们在播放页里的上一级容器：歌名 l33；歌手 kr7（封面页）、kr3（歌词页）；“制作团队” kr3 */
    private static final String P_TITLE = "l33", P_SINGER_COVER = "kr7", P_SINGER_LYRIC = "kr3";
    private static int idTitle = -1, idSinger = -1, idCredits = -1, pTitle, pCover, pLyric;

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
                    if (k <= 2) {
                        titles.put(tv, k == 1 ? Boolean.TRUE : Boolean.FALSE);
                        if (ruby) annotate(tv, k == 1);
                    }
                } catch (Throwable e) {
                    Log.w(Hook.TAG, "播放页歌名: " + e);
                }
            }
        });
        Log.i(Hook.TAG, "播放页歌名：已挂钩（字体 " + font + "，注音 " + ruby + "）");
    }

    /** 1 = 歌名，2 = 歌手，3 =“制作团队”，0 = 别的控件 */
    private static int kind(TextView tv) {
        int id = tv.getId();
        if (id == android.view.View.NO_ID) return 0;
        if (idTitle <= 0) { // 用 QQ音乐 自己的资源查（控件的资源可能来自插件），查到了才记下
            android.content.Context app = tv.getContext().getApplicationContext();
            if (app == null) return 0;
            android.content.res.Resources r = app.getResources();
            idTitle = r.getIdentifier(ID_TITLE, "id", "com.tencent.qqmusic");
            idSinger = r.getIdentifier(ID_SINGER, "id", "com.tencent.qqmusic");
            idCredits = r.getIdentifier(ID_CREDITS, "id", "com.tencent.qqmusic");
            pTitle = r.getIdentifier(P_TITLE, "id", "com.tencent.qqmusic");
            pCover = r.getIdentifier(P_SINGER_COVER, "id", "com.tencent.qqmusic");
            pLyric = r.getIdentifier(P_SINGER_LYRIC, "id", "com.tencent.qqmusic");
            if (idTitle <= 0) return 0;
        }
        int k = id == idTitle ? 1 : id == idSinger && id > 0 ? 2 : id == idCredits && id > 0 ? 3 : 0;
        if (k == 0) return 0;
        // 歌曲列表等地方也有同名的控件：按播放页里的上一级容器区分（还没放进容器时先不管，放进去后设文字时再处理）
        android.view.ViewParent par = tv.getParent();
        int pid = par instanceof android.view.View ? ((android.view.View) par).getId() : 0;
        if (pid == 0 || pid == android.view.View.NO_ID) return 0;
        if (k == 1 && pid != pTitle) return 0;
        if (k == 2 && pid != pCover && pid != pLyric) return 0;
        if (k == 3 && pid != pLyric) return 0;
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
                    Boolean isTitle = titles.get(tv);
                    if (ruby && isTitle != null) annotate(tv, isTitle);
                } catch (Throwable e) {
                    Log.w(Hook.TAG, "播放页歌名: " + e);
                }
            }
        });
    }

    // ---------------------------------------------------------------- 注音

    /** 歌名：日文的部分标读音；歌手：只标名单里有的名字 */
    private static void annotate(TextView tv, boolean title) {
        CharSequence cs = tv.getText();
        if (cs == null || cs.length() == 0) return;
        String text = cs.toString();
        boolean has = cs instanceof Spanned && ((Spanned) cs).getSpans(0, cs.length(), Ruby.class).length > 0;
        boolean ok = Kana.hasKanji(text) && (!title || japaneseTitle(text));
        if (!ok) {
            if (has) { own.set(Boolean.TRUE); try { tv.setText(text); } finally { own.remove(); } } // 之前标错了：去掉
            return;
        }
        if (has) return;
        String key = (title ? "T:" : "S:") + text;
        List<Furigana.Ruby> rs = cache.get(key);
        if (rs != null) { apply(tv, text, rs); return; }
        if (!pending.add(key)) return;
        Hook.worker.execute(() -> {
            List<Furigana.Ruby> r;
            try { r = title ? Hook.titleLine(text, text.length()) : Furigana.nameRubies(text, 0, text.length(), null); }
            catch (Throwable e) { Log.w(Hook.TAG, "播放页歌名注音: " + e); r = Collections.emptyList(); }
            finally { pending.remove(key); }
            cache.put(key, r);
            Hook.scheduleRelease();
            final List<Furigana.Ruby> fr = r;
            tv.post(() -> {
                CharSequence now = tv.getText();
                if (now != null && now.toString().equals(text)) apply(tv, text, fr);
            });
        });
    }

    /**
     * 歌名是不是日文：带假名就是；只有汉字的（“群青”和中文歌名分不出来）要这首歌的歌词是日文，
     * 而且歌词里出现了这个歌名（确认是这首歌的歌词，不是上一首的）。
     */
    private static boolean japaneseTitle(String text) {
        int cut = text.length();
        for (int k = 0; k < text.length(); k++) if ("(（[【".indexOf(text.charAt(k)) >= 0) { cut = k; break; }
        String main = text.substring(0, cut).trim();
        if (Kana.hasKana(main)) return true;
        if (main.isEmpty() || Kana.hasChineseOnly(main)) return false;
        return Fonts.songLang == Fonts.JA && Fonts.lyricsContain(main);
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

        private final android.graphics.Rect box = new android.graphics.Rect();

        /** 假名的基线（相对汉字基线）：贴着汉字实际的顶端往上一点，不按字体的行高（字体组的行高很大，会离得很远） */
        private float rubyBaseline(Paint p) {
            p.getTextBounds("国", 0, 1, box);
            return box.top - p.getTextSize() * 0.06f - small.descent();
        }

        @Override
        public int getSize(Paint p, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
            prep(p);
            float w = p.measureText(text, start, end), rw = small.measureText(reading);
            if (fm != null) {
                p.getFontMetricsInt(fm);
                // 假名的顶端要放得下：不够才把这一行加高
                int need = (int) Math.floor(rubyBaseline(p) + small.ascent());
                if (need < fm.ascent) fm.ascent = need;
                if (need < fm.top) fm.top = need;
            }
            return Math.round(Math.max(w, rw));
        }

        @Override
        public void draw(Canvas c, CharSequence text, int start, int end, float x, int top, int y, int bottom, Paint p) {
            prep(p);
            float w = p.measureText(text, start, end), rw = small.measureText(reading);
            float total = Math.max(w, rw);
            c.drawText(text, start, end, x + (total - w) / 2, y, p);
            small.setColor(p.getColor());
            small.setAlpha(Math.round(p.getAlpha() * 0.85f));
            c.drawText(reading, x + (total - rw) / 2, y + rubyBaseline(p), small);
        }
    }
}
