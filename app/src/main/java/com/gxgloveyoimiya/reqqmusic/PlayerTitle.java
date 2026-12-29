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
    /** 歌名、歌手括号里的中文翻译和说明：0 照常显示，1 小字显示，2 隐藏 */
    static volatile int notes;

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
    /** 整理后的歌手文字 → 从括号读音得来的注音（括号已去掉，读音改标在名字上方） */
    private static final Map<String, List<Furigana.Ruby>> hints = Collections.synchronizedMap(new java.util.LinkedHashMap<String, List<Furigana.Ruby>>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, List<Furigana.Ruby>> e) { return size() > 32; }
    });

    /** 播放页歌名注音在这个进程里开着 */
    static volatile boolean active;

    static void init(ClassLoader cl) {
        if (!font && !ruby && notes == 0) return;
        active = ruby;
        if (ruby) hookLongPress();
        if (ruby || notes != 0) Hook.runInWorker(JaName::load);
        hookSongLanguage(cl);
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
                    Typeface want = want(tv, tv.getText(), t);
                    if (want != null) p.args[0] = want;
                } catch (Throwable e) {
                    Log.w(Hook.TAG, "播放页歌名: " + e);
                }
            }
        });
        XposedHelpers.findAndHookMethod(TextView.class, "setText", CharSequence.class, TextView.BufferType.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                if (own.get() != null) return;
                try {
                    TextView tv = (TextView) p.thisObject;
                    int k = kind(tv);
                    if (k == 0) {
                        // 列表里同名的控件：放进列表之前记下的文字（多半是空的）作废，不然过后一还原，刚设好的歌名就没了
                        if (idKind(tv) != 0 && tv.getTag(TAG_RAW) != null) { tv.setTag(TAG_RAW, null); origFont(tv); }
                        return;
                    }
                    CharSequence in = (CharSequence) p.args[0];
                    boolean ja = in != null && ofJapaneseSong(in.toString(), k == 1 || k < 0 && idKind(tv) == 1);
                    // 还没放进容器（切歌时 QQ 先给新的一页设文字）：按 id 先处理好，免得先露出原字体再闪一下；
                    // 原来的文字记下，放进容器后发现不是播放页再还原
                    if (k < 0) {
                        k = idKind(tv);
                        if (k == 0) return;
                        tv.setTag(TAG_RAW, in == null ? "" : in);
                    } else tv.setTag(TAG_RAW, null); // 放进容器后 QQ 又设了文字：之前记下的作废
                    if (k == 1 && in != null) { // 歌名变了＝切歌：记下时间（之前判断的歌词语言属于上一首）
                        String m = main(in.toString());
                        if (!m.equals(lastTitle)) { lastTitle = m; titleAt = android.os.SystemClock.uptimeMillis(); }
                    }
                    if (k <= 2 && in != null && !(in instanceof Spanned && ((Spanned) in).getSpans(0, in.length(), Ruby.class).length > 0)) {
                        CharSequence shaped = shape(in.toString(), k == 1);
                        if (shaped != null) p.args[0] = shaped;
                        else if (k == 1 && songLang.containsKey(in.toString())) { // 歌名就是这样，没有要挪的：去掉同名歌留下的小字（原色 (Live) → 原色）
                            belowText.remove(in.toString());
                            translated.remove(in.toString());
                        }
                        if (k == 1 && shaped != null && translated.contains(shaped.toString())) ja = false;
                    }
                    if (font) {
                        refont(tv, (CharSequence) p.args[0]);
                        if (k <= 2) p.args[0] = byLang((CharSequence) p.args[0], orig.get(tv), k == 1 ? baseSize(tv) : 0, ja);
                    }
                } catch (Throwable e) {
                    Log.w(Hook.TAG, "播放页歌名: " + e);
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                if (own.get() != null) return;
                try {
                    TextView tv = (TextView) p.thisObject;
                    int k = kind(tv);
                    if (k < 0) { // 还没放进播放页的容器：放进去后再处理一次（不然这首歌的歌名就一直没有注音）
                        tv.post(() -> {
                            try {
                                Object raw = tv.getTag(TAG_RAW);
                                if (!(raw instanceof CharSequence)) return; // 之后又设过文字，已经处理过了
                                tv.setTag(TAG_RAW, null);
                                CharSequence t = (CharSequence) raw;
                                int k2 = kind(tv);
                                if (k2 > 0) { if (t.length() > 0) tv.setText(t.toString()); }
                                else if (k2 == 0 && raw != null) { // 不是播放页的控件：文字和字体还原
                                    own.set(Boolean.TRUE);
                                    try {
                                        tv.setText((CharSequence) raw);
                                    } finally { own.remove(); }
                                    origFont(tv);
                                }
                            } catch (Throwable e) {
                                Log.w(Hook.TAG, "播放页歌名: " + e);
                            }
                        });
                        return;
                    }
                    if (k == 0) return;
                    if (k == 1) fit(tv);
                    if (k <= 2) {
                        showBelow(tv, k == 1);
                        titles.put(tv, k == 1 ? Boolean.TRUE : Boolean.FALSE);
                        // 新文字还没有注音：先复原上提（上一首歌留下的），免得这一帧文字偏高、注音出来时又跳回去
                        CharSequence now = tv.getText();
                        if (!(now instanceof Spanned && ((Spanned) now).getSpans(0, now.length(), Ruby.class).length > 0)) lift(tv, false);
                        if (ruby) annotate(tv, k == 1);
                        align(tv);
                    }
                } catch (Throwable e) {
                    Log.w(Hook.TAG, "播放页歌名: " + e);
                }
            }
        });
        Log.i(Hook.TAG, "播放页歌名：已挂钩（字体 " + font + "，注音 " + ruby + "）");
    }

    /** 不是播放页的控件：字体还原 */
    private static void origFont(TextView tv) {
        Typeface o = orig.remove(tv);
        if (!ours.contains(tv.getTypeface())) return;
        own.set(Boolean.TRUE);
        try { tv.setTypeface(o); } finally { own.remove(); }
    }

    /** 歌名（括号前）、歌手文字 → 是不是日语歌：QQ音乐 歌曲信息里的语种。显示之前就知道，不用等歌词 */
    private static final Map<String, Boolean> songJa = Collections.synchronizedMap(new java.util.LinkedHashMap<String, Boolean>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) { return size() > 4000; }
    });

    /** 歌名（括号前）→ 歌手栏的文字：小字里和歌手重复的名字不再显示 */
    private static final Map<String, String> songSinger = Collections.synchronizedMap(new java.util.LinkedHashMap<String, String>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> e) { return size() > 4000; }
    });

    /** 歌名语言设置：SongName.FOLLOW / ZH / JA / EN */
    static volatile int titleLang;
    /** 歌名（QQ音乐 给的全文）→ 语种编号 */
    private static final Map<String, Integer> songLang = Collections.synchronizedMap(new java.util.LinkedHashMap<String, Integer>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Integer> e) { return size() > 4000; }
    });
    /** 按设置换成译名显示的歌名：不按日文选字体、不注音 */
    private static final Set<String> translated = Collections.synchronizedSet(new java.util.HashSet<>());

    /** 界面显示歌名、歌手前都要先从 SongInfo 取文字：取的时候顺便记下这首歌的语种和歌手 */
    private static void hookSongLanguage(ClassLoader cl) {
        try {
            Class<?> song = XposedHelpers.findClass(Songs.SONG, cl);
            final java.lang.reflect.Method lang = song.getDeclaredMethod(Q.LANGUAGE);
            if (lang.getReturnType() != int.class) return;
            final java.lang.reflect.Method singer = song.getDeclaredMethod(Q.SINGER);
            XC_MethodHook h = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (!(p.getResult() instanceof String)) return;
                    String s = (String) p.getResult();
                    if (notes != 0 && p.method.getName().equals(Q.NAME) && (!main(s).equals(s) || Bilingual.mixed(s))) { // 只有这些歌名要看歌手是谁
                        try {
                            Object who = singer.invoke(p.thisObject);
                            if (who instanceof String) songSinger.put(main(s), (String) who);
                        } catch (Throwable ignored) {
                        }
                    }
                    if (notes != 0 && p.method.getName().equals(Q.NAME)) try {
                        if (!songLang.containsKey(s) || !main(s).equals(s) || Bilingual.mixed(s)) songLang.put(s, (Integer) lang.invoke(p.thisObject));
                    } catch (Throwable ignored) {
                    }
                    if (!Kana.hasKanji(s)) return; // 只有汉字才分不清是哪国的
                    try {
                        boolean ja = (Integer) lang.invoke(p.thisObject) == 3;
                        boolean name = p.method.getName().equals(Q.NAME);
                        songJa.put(name ? main(s) : s, ja);
                        String[] two = name && notes != 0 ? Bilingual.split(s, songSinger.get(main(s))) : null;
                        if (two != null) songJa.put(main(two[0]), ja); // 整理后只剩中文那一半
                    } catch (Throwable ignored) {
                    }
                }
            };
            XposedHelpers.findAndHookMethod(song, Q.NAME, h);
            XposedHelpers.findAndHookMethod(song, Q.SINGER, h);
            Log.i(Hook.TAG, "播放页歌名：按歌曲语种选字体");
        } catch (Throwable e) {
            Log.w(Hook.TAG, "播放页歌名：取不到歌曲语种 " + e);
        }
    }

    /** 这段歌名、歌手属于日文歌（QQ音乐 给的语种，或者歌词已经加载过） */
    private static boolean ofJapaneseSong(String raw, boolean title) {
        String k = title ? main(raw) : raw;
        return Boolean.TRUE.equals(songJa.get(k)) || title && Fonts.langOfTitle(k) == Fonts.JA;
    }

    /** 只按 id 看是哪一种（不看容器）：1 歌名 / 2 歌手 / 3 制作团队 / 0 都不是。先调用过 kind() */
    private static int idKind(TextView tv) {
        int id = tv.getId();
        if (id == android.view.View.NO_ID || idTitle <= 0) return 0;
        return id == idTitle ? 1 : id == idSinger && id > 0 ? 2 : id == idCredits && id > 0 ? 3 : 0;
    }

    /** 1 = 歌名，2 = 歌手，3 =“制作团队”，0 = 别的控件，-1 = 是这几个 id 但还没放进容器 */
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
        if (par == null) return -1;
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

    private static Typeface want(TextView tv, CharSequence s, Typeface base) {
        String m = s == null ? "" : main(s.toString());
        // 只看文字本身的语言，不看这首歌是什么语言（歌词加载前后不会换字体、闪一下）
        int lang = kind(tv) == 3 ? Fonts.HANS : Fonts.mainLang(m);
        int w = base == null ? 400 : base.getWeight();
        boolean it = base != null && base.isItalic();
        Typeface t = Fonts.lyricTypeface(lang, w, it);
        if (t != null) ours.add(t);
        return t;
    }

    /** 我们按语言加的字体 */
    static final class LangFont extends android.text.style.TypefaceSpan {
        LangFont(Typeface t) { super(t); }
    }

    /** 行高按 QQ音乐 原来的字体算：换了字体（日文、中文字体的行高常比原字体大）控件也不变高，下面的歌手、歌词不跟着动 */
    static final class SameHeight implements android.text.style.LineHeightSpan.WithDensity {
        final Typeface base;
        private final Paint q = new Paint();

        /** 固定按这个字号算（缩小字号后行高不变）；0 = 按当时的字号 */
        final float size;

        SameHeight(Typeface base) { this(base, 0); }
        SameHeight(Typeface base, float size) { this.base = base; this.size = size; }

        @Override
        public void chooseHeight(CharSequence text, int start, int end, int spanstartv, int lineHeight, Paint.FontMetricsInt fm, android.text.TextPaint paint) {
            q.setTypeface(base != null ? base : Typeface.DEFAULT);
            q.setTextSize(size > 0 ? size : paint.getTextSize());
            Paint.FontMetricsInt o = q.getFontMetricsInt();
            fm.ascent = o.ascent; fm.descent = o.descent; fm.top = o.top; fm.bottom = o.bottom;
        }

        @Override
        public void chooseHeight(CharSequence text, int start, int end, int spanstartv, int lineHeight, Paint.FontMetricsInt fm) { }
    }

    /** 每段文字用它自己语言的字体（中文用中文字体，日文用日文字体，混在一起的分段各用各的）；sameHeight：行高保持原字体的 */
    static CharSequence byLang(CharSequence cs, Typeface base) { return byLang(cs, base, -1); }

    /** height：-1 不管行高，0 按当时的字号，其余按这个字号 */
    static CharSequence byLang(CharSequence cs, Typeface base, float height) { return byLang(cs, base, height, false); }

    /** ja：属于日文歌，纯汉字的段（線香花火，光看字像繁体）只要不含中文才有的字就用日文字体 */
    static CharSequence byLang(CharSequence cs, Typeface base, float height, boolean ja) {
        if (cs == null || cs.length() == 0) return cs;
        List<int[]> rs = Fonts.runs(cs);
        android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder(cs);
        for (LangFont f : b.getSpans(0, b.length(), LangFont.class)) b.removeSpan(f);
        for (SameHeight f : b.getSpans(0, b.length(), SameHeight.class)) b.removeSpan(f);
        if (height >= 0) b.setSpan(new SameHeight(base, height), 0, b.length(), Spanned.SPAN_INCLUSIVE_INCLUSIVE);
        int w = base == null ? 400 : base.getWeight();
        boolean it = base != null && base.isItalic();
        for (int[] r : rs) {
            int l = r[2];
            if (ja && (l == Fonts.HANS || l == Fonts.HANT) && !Kana.chineseText(cs.subSequence(r[0], r[1]).toString())) l = Fonts.JA;
            Typeface t = Fonts.lyricTypeface(l, w, it);
            if (t != null) b.setSpan(new LangFont(t), r[0], r[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return b;
    }

    /** 按要显示的文字重新选字体（文字的语言可能变了） */
    private static void refont(TextView tv, CharSequence text) {
        Typeface cur = tv.getTypeface();
        if (!orig.containsKey(tv) || cur == null || !ours.contains(cur)) orig.put(tv, cur);
        Typeface t = want(tv, text, orig.get(tv));
        if (t == null || t == cur) return;
        own.set(Boolean.TRUE);
        try { tv.setTypeface(t); } finally { own.remove(); }
    }

    /** 在长按菜单里换了歌词字体：当前显示的歌名、歌手里每段文字的字体也跟着换（refresh 只换整个控件的） */
    static void fontChanged() {
        refresh();
        if (!font) return;
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            List<TextView> vs;
            synchronized (titles) { vs = new java.util.ArrayList<>(titles.keySet()); }
            for (TextView tv : vs) {
                try {
                    CharSequence cs = tv.getText();
                    boolean title = Boolean.TRUE.equals(titles.get(tv));
                    if (!tv.isAttachedToWindow() || cs == null || cs.length() == 0) continue;
                    boolean ja = !translated.contains(cs.toString()) && ofJapaneseSong(cs.toString(), title);
                    SpannableString ss = new SpannableString(byLang(cs, orig.get(tv), title ? baseSize(tv) : 0, ja));
                    for (Ruby r : ss.getSpans(0, ss.length(), Ruby.class)) jaFont(ss, ss.getSpanStart(r), ss.getSpanEnd(r));
                    own.set(Boolean.TRUE);
                    try { tv.setText(ss); } finally { own.remove(); }
                    if (title) fit(tv);
                    if (ss.getSpans(0, ss.length(), Ruby.class).length > 0) lift(tv, true);
                    if (tv.getTag(TAG_BELOW) instanceof Below) { ((Below) tv.getTag(TAG_BELOW)).cached = null; tv.invalidate(); }
                    align(tv);
                } catch (Throwable e) {
                    Log.w(Hook.TAG, "播放页歌名: " + e);
                }
            }
        });
    }

    /** 歌的语言判断出来后：当前显示的歌名重新选字体、重新注音 */
    static void refresh() {
        if (!font && !ruby && notes == 0) return;
        android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        h.post(() -> {
            List<TextView> vs;
            synchronized (titles) { vs = new java.util.ArrayList<>(titles.keySet()); }
            synchronized (orig) { for (TextView tv : orig.keySet()) if (!vs.contains(tv)) vs.add(tv); }
            for (TextView tv : vs) {
                try {
                    if (!tv.isAttachedToWindow()) continue;
                    if (font) refont(tv, tv.getText());
                    Boolean isTitle = titles.get(tv);
                    if (ruby && isTitle != null) annotate(tv, isTitle);
                    if (isTitle != null) align(tv);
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
        boolean ok = Kana.hasKanji(text) && (!title || japaneseTitle(text)) || !title && hints.containsKey(text);
        if (!ok) {
            if (has) { own.set(Boolean.TRUE); try { tv.setText(strip(cs)); } finally { own.remove(); } align(tv); } // 之前标错了：去掉
            lift(tv, false);
            return;
        }
        if (has) { lift(tv, true); return; }
        String key = (title ? "T:" : "S:") + text;
        if (!title && asked.add(text)) {
            // 带假名的一定是日文名；只有汉字的要正在放日文歌才查（免得给中文歌手标日文读音）
            List<String> names = NameLookup.candidates(text);
            if (!Boolean.TRUE.equals(Hook.songJapanese)) names.removeIf(n -> !Kana.hasKana(n));
            if (!names.isEmpty()) Hook.lookupNames(names);
        }
        List<Furigana.Ruby> rs = cache.get(key);
        if (rs == null && ((rs = SongCache.title(key)) != null || (rs = raws.get(key)) != null)) cache.put(key, rs = RubyFix.apply(text, rs));
        if (rs != null) { apply(tv, cs, rs); return; }
        if (!pending.add(key)) return;
        final List<Furigana.Ruby> hint = title ? null : hints.get(text);
        Hook.worker.execute(() -> {
            List<Furigana.Ruby> r;
            try {
                r = title ? Hook.titleLine(text, text.length()) : Furigana.nameRubies(text, 0, text.length(), null);
                r = withoutNotes(text, r);
                if (hint != null) r = merge(r, Furigana.splitNames(text, hint));
                List<Furigana.Ruby> known = title ? SongCache.title(key) : null; // 等词典的时候歌词那边已经给出了读音
                if (known != null) r = known; else SongCache.saveTitle(key, r);
                r = RubyFix.apply(text, r);
            }
            catch (Throwable e) { Log.w(Hook.TAG, "播放页歌名注音: " + e); r = Collections.emptyList(); }
            finally { pending.remove(key); }
            cache.put(key, r);
            Hook.scheduleRelease();
            final List<Furigana.Ruby> fr = r;
            tv.post(() -> {
                CharSequence now = tv.getText();
                if (now != null && now.toString().equals(text)) apply(tv, now, fr);
            });
            // 封面页和歌词页上写着同样文字的另一个控件：它来的时候这边正在算，没有另外排队
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                List<TextView> vs;
                synchronized (titles) { vs = new java.util.ArrayList<>(titles.keySet()); }
                for (TextView o : vs) {
                    CharSequence now = o.getText();
                    if (o != tv && now != null && now.toString().equals(text) && Boolean.valueOf(title).equals(titles.get(o))) annotate(o, title);
                }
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
        if (translated.contains(text)) return false;
        if (Kana.hasKana(main)) return true;
        if (main.isEmpty() || Kana.chineseText(main)) return false;
        int l = Fonts.langOfTitle(main);
        if (l >= 0) return l == Fonts.JA;
        if (Boolean.TRUE.equals(songJa.get(main(text)))) return true;
        if (Fonts.inJapaneseSong(main)) return true;
        // 歌词还没加载好：写法只能是日文的（百花繚乱），或以前确认过、标过读音的（群青），直接标，免得过一会儿才冒出来
        return Fonts.mainLang(main) == Fonts.JA || SongCache.title("T:" + text) != null;
    }

    private static void apply(TextView tv, CharSequence cs, List<Furigana.Ruby> rs) {
        if (rs.isEmpty()) { lift(tv, false); return; }
        float scale = Boolean.FALSE.equals(titles.get(tv)) ? Ruby.SINGER : Ruby.TITLE;
        String text = cs.toString();
        SpannableString ss = new SpannableString(cs); // 保留整理文字时加的字体、字号
        for (Furigana.Ruby r : rs) {
            if (r.start < 0 || r.end > text.length() || r.start >= r.end) continue;
            if (ss.getSpans(r.start, r.end, Ruby.class).length > 0) continue;
            int[] ja = Fonts.markJa(text, r.start, r.end);
            jaFont(ss, ja[0], ja[1]);
            ss.setSpan(new Ruby(r.reading, scale), r.start, r.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        own.set(Boolean.TRUE);
        try { tv.setText(ss); } finally { own.remove(); }
        if (Boolean.TRUE.equals(titles.get(tv))) fit(tv); // 注音比汉字宽时整行会变宽
        lift(tv, true);
        align(tv);
    }

    /** 标了日文注音的一段用日文字体（光看字会当成中文的 群青；数字和汉字分属两段的 31世 也得合成一段，否则读音会各画一遍） */
    private static void jaFont(SpannableString ss, int start, int end) {
        LangFont[] fs = ss.getSpans(start, end, LangFont.class);
        if (fs.length == 0) return; // 没换字体
        Typeface f0 = fs[0].getTypeface();
        int w = f0 != null ? f0.getWeight() : 400;
        Typeface ja = Fonts.lyricTypeface(Fonts.JA, w, false);
        if (ja == null || fs.length == 1 && f0 == ja) return; // 已经是了
        for (LangFont f : fs) {
            int a = ss.getSpanStart(f), b = ss.getSpanEnd(f);
            Typeface t = f.getTypeface();
            ss.removeSpan(f);
            if (a < start) ss.setSpan(new LangFont(t), a, start, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (b > end) ss.setSpan(new LangFont(t), end, b, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        ss.setSpan(new LangFont(ja), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private static CharSequence strip(CharSequence cs) {
        if (!(cs instanceof Spanned)) return cs;
        SpannableString ss = new SpannableString(cs);
        for (Ruby r : ss.getSpans(0, ss.length(), Ruby.class)) ss.removeSpan(r);
        return ss;
    }

    // ---------------------------------------------------------------- 长按修改注音

    /** 播放页显示的这段歌名、歌手的注音（“修改注音”面板用）；没算过返回 null */
    static List<Furigana.Ruby> rubiesOf(String text) {
        List<Furigana.Ruby> r = cache.get("T:" + text);
        return r != null ? r : cache.get("S:" + text);
    }

    /** 歌名 → 没套用户修改的读音（恢复默认时用） */
    private static final Map<String, List<Furigana.Ruby>> raws = Collections.synchronizedMap(new java.util.HashMap<>());

    static void rememberRaw(String text) {
        for (String k : new String[]{"T:" + text, "S:" + text}) {
            List<Furigana.Ruby> r = cache.get(k);
            if (r != null) raws.put(k, r);
        }
    }

    /** 用户改了这段的读音：重新注音 */
    static void fixChanged(String text) {
        cache.remove("T:" + text);
        cache.remove("S:" + text);
        reapply(text);
        Hook.titleFixed(text);
    }

    /** 从歌词得到了这个歌名的读音：和现在的不同就换上 */
    static void known(String text, List<Furigana.Ruby> rs) {
        String key = "T:" + text;
        List<Furigana.Ruby> now = RubyFix.apply(text, rs), old = cache.get(key);
        SongCache.saveTitle(key, rs);
        if (old != null && old.toString().equals(now.toString())) return;
        cache.put(key, now);
        reapply(text);
    }

    /** 这次启动已经查过读音的歌手文字 */
    private static final Set<String> asked = Collections.synchronizedSet(new java.util.HashSet<>());

    /** 联网查到了新的人名读音：重新标歌手 */
    static void namesFound() {
        if (!active) return;
        SongCache.dropSingers();
        synchronized (cache) { cache.keySet().removeIf(k -> k.startsWith("S:")); }
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            List<TextView> vs;
            synchronized (titles) { vs = new java.util.ArrayList<>(titles.keySet()); }
            for (TextView tv : vs)
                if (Boolean.FALSE.equals(titles.get(tv)) && tv.getText() != null) reapply(tv.getText().toString());
        });
    }

    private static void reapply(String text) {
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            List<TextView> vs;
            synchronized (titles) { vs = new java.util.ArrayList<>(titles.keySet()); }
            for (TextView tv : vs) {
                try {
                    CharSequence cs = tv.getText();
                    if (cs == null || !cs.toString().equals(text)) continue;
                    own.set(Boolean.TRUE);
                    try { tv.setText(strip(cs)); } finally { own.remove(); }
                    annotate(tv, Boolean.TRUE.equals(titles.get(tv)));
                } catch (Throwable e) {
                    Log.w(Hook.TAG, "播放页歌名: " + e);
                }
            }
        });
    }

    private static volatile java.lang.ref.WeakReference<TextView> pressed;
    private static volatile long pressedAt;

    /**
     * 长按歌名、歌手时 QQ音乐 弹出“复制歌名 / 相似歌曲”小菜单：在里面加一项“修改注音”。
     * 先记下长按的是哪个控件，紧接着弹出的菜单就是它的。
     */
    private static void hookLongPress() {
        XC_MethodHook mark = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    if (!(p.thisObject instanceof TextView)) return;
                    TextView tv = (TextView) p.thisObject;
                    int k = kind(tv);
                    if (k != 1 && k != 2) return;
                    pressed = new java.lang.ref.WeakReference<>(tv);
                    pressedAt = android.os.SystemClock.uptimeMillis();
                } catch (Throwable ignored) {
                }
            }
        };
        XposedHelpers.findAndHookMethod(android.view.View.class, "performLongClick", mark);
        XposedHelpers.findAndHookMethod(android.view.View.class, "performLongClick", float.class, float.class, mark);
        XC_MethodHook shown = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    java.lang.ref.WeakReference<TextView> w = pressed;
                    TextView tv = w == null ? null : w.get();
                    if (tv == null || android.os.SystemClock.uptimeMillis() - pressedAt > 1500) return;
                    pressed = null;
                    if (showMenu((android.widget.PopupWindow) p.thisObject, tv)) p.setResult(null);
                } catch (Throwable e) {
                    Log.w(Hook.TAG, "播放页歌名：长按菜单 " + e);
                }
            }
        };
        XposedHelpers.findAndHookMethod(android.widget.PopupWindow.class, "showAsDropDown", android.view.View.class, int.class, int.class, int.class, shown);
        XposedHelpers.findAndHookMethod(android.widget.PopupWindow.class, "showAtLocation", android.view.View.class, int.class, int.class, int.class, shown);
    }

    /**
     * 能改注音时，不弹 QQ音乐 的“复制歌名 / 相似歌曲”小菜单，改弹和长按歌词同样的菜单：
     * 修改注音、复制歌名、相似歌曲（后两项点的是 QQ音乐 原来那两个按钮）。弹了返回 true。
     */
    private static boolean showMenu(android.widget.PopupWindow pw, TextView src) {
        String text = String.valueOf(src.getText());
        if (!RubyFix.on || !Kana.hasKanji(text) || rubiesOf(text) == null) return false;
        android.view.View content = pw.getContentView();
        if (content == null) return false;
        android.app.Activity a = activityOf(src); // 播放页是提前建好的，上下文常常不是 Activity
        if (a == null) a = activityOf(content);
        if (a == null) a = RubyFix.topActivity();
        if (a == null || a.isFinishing()) return false;
        try { MatchUi.ensureRes(a); } catch (Throwable e) { Log.w(Hook.TAG, "播放页歌名：长按菜单词条 " + e); return false; }
        final android.app.Activity fa = a;
        List<String> labels = new java.util.ArrayList<>();
        List<Integer> icons = new java.util.ArrayList<>();
        List<Runnable> acts = new java.util.ArrayList<>();
        labels.add(MatchUi.t(R.string.rubyfix_menu_fix)); icons.add(0); acts.add(() -> RubyFix.showTitle(fa, text));
        TextView copy = findText(content, "复制"), similar = findText(content, "相似");
        if (copy != null) { labels.add(copy.getText().toString()); icons.add(4); acts.add(clickOf(copy)); }
        if (similar != null) { labels.add(similar.getText().toString()); icons.add(5); acts.add(clickOf(similar)); }
        int[] loc = new int[2];
        src.getLocationOnScreen(loc);
        RubyFix.showItems(a, loc[0] + Math.min(src.getWidth() / 3, dpOf(a, 96)), loc[1] + src.getHeight(), labels, icons, acts);
        return true;
    }

    /** 点 QQ音乐 菜单里的这一项（它本身不能点时点能点的外层） */
    private static Runnable clickOf(android.view.View v) {
        return () -> {
            android.view.View t = v;
            while (t != null && !t.isClickable() && t.getParent() instanceof android.view.View) t = (android.view.View) t.getParent();
            boolean ok = t != null && t.performClick();
            Log.i(Hook.TAG, "播放页歌名：长按菜单点了“" + (v instanceof TextView ? ((TextView) v).getText() : "?") + "”（" + (ok ? "已处理" : "没有处理") + "）");
        };
    }

    private static int dpOf(android.content.Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    private static TextView findText(android.view.View v, String part) {
        if (v instanceof TextView && v.getVisibility() == android.view.View.VISIBLE) {
            CharSequence t = ((TextView) v).getText();
            if (t != null && t.toString().contains(part)) return (TextView) v;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView r = findText(g.getChildAt(i), part);
                if (r != null) return r;
            }
        }
        return null;
    }

    private static android.app.Activity activityOf(android.view.View v) {
        android.content.Context c = v.getContext();
        while (c instanceof android.content.ContextWrapper) {
            if (c instanceof android.app.Activity) return (android.app.Activity) c;
            c = ((android.content.ContextWrapper) c).getBaseContext();
        }
        android.view.View root = v.getRootView();
        c = root == null ? null : root.getContext();
        while (c instanceof android.content.ContextWrapper) {
            if (c instanceof android.app.Activity) return (android.app.Activity) c;
            c = ((android.content.ContextWrapper) c).getBaseContext();
        }
        return null;
    }

    // ---------------------------------------------------------------- 括号整理

    /** 第一个括号之前的部分（判断语言用，括号里常是中文翻译） */
    static String main(String text) {
        int cut = text.length();
        for (int k = 0; k < text.length(); k++) if ("(（[【".indexOf(text.charAt(k)) >= 0) { cut = k; break; }
        java.util.regex.Matcher f = FEAT.matcher(text);
        if (f.find() && f.start() > 0 && f.start() < cut) cut = f.start();
        String m = text.substring(0, cut).trim();
        return m.isEmpty() ? text : m;
    }

    /** 括号里是不是中文翻译、版本说明：有汉字、没有假名和拉丁字母（日文版、记忆之旅） */
    private static boolean chineseNote(String in) {
        return Kana.hasKanji(in) && !Kana.hasKana(in) && !in.matches(".*[A-Za-z\\uAC00-\\uD7AF].*");
    }

    /** 全是假名的括号（读音）：こまつ みかこ */
    private static boolean kanaOnly(String in) {
        if (in.isEmpty()) return false;
        for (int i = 0; i < in.length(); i++) {
            char c = in.charAt(i);
            if (c == ' ' || c == '　' || c == '・' || c == 'ー') continue;
            if (!(c >= 0x3041 && c <= 0x30FA)) return false;
        }
        return true;
    }

    /** 歌名末尾用横线夹着的标注：ReawakeR -English TV Size- */
    private static final java.util.regex.Pattern DASH_NOTE = java.util.regex.Pattern.compile("^(.*\\S)\\s+[-－–]\\s*([^-－–]+?)\\s*[-－–]\\s*$");
    /** 歌名后面没加括号的 feat.：線香花火 feat. 幾田りら */
    private static final java.util.regex.Pattern FEAT = java.util.regex.Pattern.compile("\\s+(?i:feat\\.|ft\\.|featuring)\\s*(?=\\S)");
    /** 歌名末尾“ - 版本”：No title - Seaside Remix、xxx - TV Size（横线后面要像版本说明，免得把正常歌名拆开） */
    private static final java.util.regex.Pattern DASH_VER = java.util.regex.Pattern.compile(
            "^(.*\\S)\\s+[-－–]\\s+(.*\\b(?i:remix|mix|ver|version|edit|size|live|instrumental|inst|remaster(?:ed)?|acoustic|arrange|off vocal|piano|cover|short|full|bonus track)\\b[^-－–]*)$");

    /**
     * 整理播放页歌名、歌手的文字（括号整理设成“小字”或“隐藏”时）：
     * 歌名第一行不留括号：括号里的翻译、说明、feat.、版本标注，以及末尾横线夹着的标注，都挪到下面一行用小字显示
     * （“隐藏”时中文翻译不显示，其余照样放到下面）；“初音未来 (初音ミク)”这种中文译名后跟日文原名的，第一行只留原名。
     * 歌手名后面的括号改成和名字居中对齐的小字（“隐藏”时中文翻译去掉）；开着注音时，括号里的假名读音改标在名字上方。
     * 没有要改的返回 null。
     */
    private static CharSequence shape(String text, boolean title) {
        if (!title && ruby) text = JaName.convert(text); // 菅田将晖 (すだ まさき) → 菅田将暉
        String raw = text;
        String singers = title && notes != 0 ? songSinger.get(main(text)) : null;
        String[] two = title && notes != 0 ? Bilingual.split(text, singers) : null; // 轻涟 La vaguelette：英文挪到下面
        if (two != null) text = two[0];
        boolean bracket = text.indexOf('(') >= 0 || text.indexOf('（') >= 0 || text.indexOf('【') >= 0 || text.indexOf('[') >= 0;
        java.util.regex.Matcher dash = title && notes != 0 ? DASH_NOTE.matcher(text) : null;
        boolean hasDash = dash != null && dash.matches();
        if (!hasDash && title && notes != 0) { dash = DASH_VER.matcher(text); hasDash = dash.matches(); }
        if (two == null && !bracket && !hasDash && !(title && notes != 0 && FEAT.matcher(text).find())) return null;
        String tail = null;
        if (hasDash) { tail = dash.group(2).trim(); text = dash.group(1); }
        android.text.SpannableStringBuilder out = new android.text.SpannableStringBuilder();
        List<Furigana.Ruby> hint = new java.util.ArrayList<>();
        List<String> under = new java.util.ArrayList<>(), nested = new java.util.ArrayList<>(); // 挪到下面一行的小字；括号里又套着的括号
        List<String> hidden = new java.util.ArrayList<>(); // 设成“隐藏”的中文翻译
        if (two != null) under.add(two[1]);
        boolean changed = hasDash || two != null;
        int i = 0, n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            int close = -1;
            char want = c == '(' ? ')' : c == '（' ? '）' : c == '【' ? '】' : c == '[' ? ']' : 0;
            if (want != 0) close = Brackets.close(text, i);
            if (close < 0) { out.append(c); i++; continue; }
            String in = text.substring(i + 1, close).trim();
            int segStart = out.length();
            while (segStart > 0 && out.charAt(segStart - 1) != '/' && out.charAt(segStart - 1) != '、') segStart--;
            while (segStart < out.length() && out.charAt(segStart) == ' ') segStart++;
            int segEnd = out.length();
            while (segEnd > segStart && out.charAt(segEnd - 1) == ' ') segEnd--;
            String seg = out.subSequence(segStart, segEnd).toString();
            boolean round = want == ')' || want == '）';
            if (!title && round && ruby && kanaOnly(in) && Kana.hasKanji(seg) && !Kana.hasKana(seg) && !Kana.hasChineseOnly(seg)) {
                // 小松未可子 (こまつ みかこ)：读音标到名字上方，括号去掉。
                // 换不成日文写法、还带简体字的不标，读音留在后面的括号里
                out.delete(segEnd, out.length());
                hint.add(new Furigana.Ruby(segStart, segEnd, in.trim().replaceAll("[ 　・]+", " ")));
                changed = true;
            } else if (notes == 0) {
                out.append(text, i, close + 1); // 照常显示
            } else if (round && LyricTitle.originalName(in, seg)) {
                out.delete(segStart, out.length());
                out.append(in);
                if (notes == 1) {
                    if (title) under.add(seg);
                    else smallNote(out, seg);
                }
                changed = true;
            } else if (in.isEmpty()) {
                out.delete(segEnd, out.length());
                changed = true;
            } else {
                boolean translation = chineseNote(in);
                if (title && translation && notes == 2) Brackets.split(in, hidden, new java.util.ArrayList<>());
                out.delete(segEnd, out.length());
                if (!(translation && notes == 2)) {
                    if (title) Brackets.split(in, under, nested);
                    else smallNote(out, in);
                }
                changed = true;
            }
            i = close + 1;
        }
        if (title && notes != 0) { // 没加括号的 feat. 也挪到下面
            java.util.regex.Matcher f = FEAT.matcher(out.toString());
            if (f.find() && f.start() > 0) {
                under.add(out.subSequence(f.start(), out.length()).toString().trim());
                out.delete(f.start(), out.length());
                changed = true;
            }
        }
        if (tail != null && !tail.isEmpty()) under.add(tail);
        if (!changed) return null;
        while (out.length() > 0 && out.charAt(out.length() - 1) == ' ') out.delete(out.length() - 1, out.length());
        if (out.length() == 0) return null; // 整个歌名都在括号里：不动
        if (!hint.isEmpty()) hints.put(out.toString(), hint);
        if (title && notes != 0) { // 按“歌名语言”换一种语言的名字放在大字，原名挪到下面
            Integer lang = songLang.get(raw);
            String want = SongName.pickName(raw, singers, titleLang, lang == null ? -1 : lang), now = out.toString();
            boolean swap = !want.equals(now) && (under.remove(want) || hidden.remove(want));
            if (swap) {
                under.add(0, now);
                out = new android.text.SpannableStringBuilder(want);
            }
            if (swap && !Kana.hasKana(want)) translated.add(want); else translated.remove(out.toString());
        }
        String below = Brackets.below(under, nested, singers);
        if (!below.isEmpty()) belowText.put(out.toString(), below);
        else if (title) belowText.remove(out.toString());
        return out;
    }

    /** 在后面接一段小字说明：(当山真玲)，和名字居中对齐 */
    private static void smallNote(android.text.SpannableStringBuilder out, String note) {
        out.append(' ');
        int st = out.length();
        out.append('(').append(note).append(')');
        out.setSpan(new Shrink(), st, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    /** 整理后的歌名 → 显示在它下面的小字翻译 */
    private static final Map<String, String> belowText = Collections.synchronizedMap(new java.util.HashMap<>());

    /** 在控件下方画一行小字（翻译）：画在和下一行之间的空隙里，不改变布局 */
    static final class Below extends android.graphics.drawable.Drawable {
        final TextView tv;
        final boolean title;
        String text;
        private final android.text.TextPaint paint = new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);

        Below(TextView tv, boolean title) { this.tv = tv; this.title = title; }

        private android.text.Layout cached;
        private String cachedFor;
        private float cachedSize, cachedWidth;
        private final android.graphics.Rect box = new android.graphics.Rect();

        @Override
        public void draw(android.graphics.Canvas c) {
            try {
                android.text.Layout l = tv.getLayout();
                if (text == null || text.isEmpty() || l == null || l.getLineCount() == 0) return;
                float size = tv.getTextSize() * (title ? 0.42f : 0.78f);
                int col = tv.getCurrentTextColor();
                paint.setColor(col);
                paint.setAlpha((int) (android.graphics.Color.alpha(col) * 0.6f));
                // 歌名短时控件也窄：小字可以用整行的宽度（到上级容器的右边）
                float w = Math.max(0, rowRight(tv) - tv.getTotalPaddingLeft() - tv.getTotalPaddingRight());
                if (cached == null || !text.equals(cachedFor) || size != cachedSize || w != cachedWidth) {
                    paint.setTextSize(size);
                    Typeface tf = font ? Fonts.lyricTypeface(Fonts.mainLang(text), 400, false) : null;
                    paint.setTypeface(tf != null ? tf : Typeface.DEFAULT);
                    CharSequence t = font ? byLang(text, null) : text;
                    cached = android.text.StaticLayout.Builder.obtain(t, 0, t.length(), paint, (int) Math.max(1, w))
                            .setMaxLines(1).setEllipsize(android.text.TextUtils.TruncateAt.END).setIncludePad(false).build();
                    cachedFor = text; cachedSize = size; cachedWidth = w;
                }
                int last = l.getLineCount() - 1;
                float base = tv.getTotalPaddingTop() + l.getLineBaseline(last);
                // 小字的顶端紧贴歌名字形的底边下面一点（英文的 g、y 往下伸得多，按实际文字量）
                CharSequence tt = tv.getText();
                tv.getPaint().getTextBounds(tt.toString(), 0, tt.length(), box);
                float bottom = Math.max(box.bottom, tv.getTextSize() * 0.1f);
                paint.getTextBounds("国", 0, 1, box);
                float y = base + bottom + tv.getTextSize() * 0.05f - box.top;
                float x = tv.getTotalPaddingLeft() + tv.getScrollX() + shiftOf(tv) - inkLeft(cached.getText(), paint);
                c.save();
                c.translate(x, y - cached.getLineBaseline(0));
                cached.draw(c);
                c.restore();
            } catch (Throwable ignored) {
            }
        }

        @Override public void setAlpha(int a) { }
        @Override public void setColorFilter(android.graphics.ColorFilter cf) { }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    /** 按控件现在的文字显示或去掉下方小字 */
    private static void showBelow(TextView tv, boolean title) {
        try {
            CharSequence cs = tv.getText();
            String note = notes != 0 && cs != null ? belowText.get(cs.toString()) : null;
            Object tag = tv.getTag(TAG_BELOW);
            Below b = tag instanceof Below ? (Below) tag : null;
            if (note == null) {
                if (b != null && b.text != null) { b.text = null; b.invalidateSelf(); tv.invalidate(); }
                return;
            }
            if (b == null) {
                b = new Below(tv, title);
                tv.setTag(TAG_BELOW, b);
                final Below bb = b;
                tv.getOverlay().add(b);
                tv.addOnLayoutChangeListener((v, l, t, r, b2, ol, ot, or, ob) -> bb.setBounds(0, 0, v.getWidth(), v.getHeight()));
                b.setBounds(0, 0, tv.getWidth(), tv.getHeight());
            }
            b.text = note;
            unclip(tv);
            b.invalidateSelf();
            tv.invalidate();
        } catch (Throwable e) {
            Log.w(Hook.TAG, "播放页歌名小字: " + e);
        }
    }

    /** 括号里的中文说明上不标注音 */
    private static List<Furigana.Ruby> withoutNotes(String text, List<Furigana.Ruby> rs) {
        if (rs == null || rs.isEmpty()) return rs == null ? Collections.emptyList() : rs;
        List<Furigana.Ruby> out = new java.util.ArrayList<>();
        for (Furigana.Ruby r : rs) {
            int open = -1;
            for (int k = r.start - 1; k >= 0; k--) {
                char c = text.charAt(k);
                if (c == ')' || c == '）') break;
                if (c == '(' || c == '（') { open = k; break; }
            }
            if (open >= 0) {
                int close = -1;
                for (int k = r.end; k < text.length(); k++) if (text.charAt(k) == ')' || text.charAt(k) == '）') { close = k; break; }
                if (close > 0 && chineseNote(text.substring(open + 1, close))) continue;
            }
            out.add(r);
        }
        return out;
    }

    /** 词典注音和括号读音合起来：名字上已有词典注音的保留，没有的用括号读音 */
    private static List<Furigana.Ruby> merge(List<Furigana.Ruby> rs, List<Furigana.Ruby> hint) {
        List<Furigana.Ruby> out = new java.util.ArrayList<>(rs);
        for (Furigana.Ruby h : hint) {
            boolean covered = false;
            for (Furigana.Ruby r : rs) if (r.start < h.end && r.end > h.start) { covered = true; break; }
            if (!covered) out.add(h);
        }
        return out;
    }

    // ---------------------------------------------------------------- 注音不改变排版

    /**
     * 注音不占行高（汉字的位置和没注音时完全一样），画在这一行上方。
     * TextView 自己会把文字裁剪在控件范围内，但会按文字阴影的半径放宽裁剪范围：
     * 加一个透明、半径等于注音高度的阴影，注音就能画到控件上方；上级容器也不裁剪。
     */
    private static void lift(TextView tv, boolean on) {
        int need = 0;
        if (on) {
            CharSequence t = tv.getText();
            Ruby[] rs = t instanceof Spanned ? ((Spanned) t).getSpans(0, t.length(), Ruby.class) : new Ruby[0];
            // 行高按原字体算（SameHeight），基线位置也按原字体的
            Paint m = new Paint(tv.getPaint());
            if (t instanceof Spanned && ((Spanned) t).getSpans(0, t.length(), SameHeight.class).length > 0) {
                Typeface o = orig.get(tv);
                m.setTypeface(o != null ? o : Typeface.DEFAULT);
                m.setTextSize(baseSize(tv));
            }
            for (Ruby r : rs) need = Math.max(need, r.above(tv.getPaint(), m, tv.getIncludeFontPadding(), tv.getTotalPaddingTop()));
        }
        Object sh = tv.getTag(TAG_SHADOW);
        if (need > 0) {
            if (!(sh instanceof float[])) {
                if (tv.getShadowRadius() > 0) { unclip(tv); return; } // QQ 自己有阴影：不动
                tv.setTag(TAG_SHADOW, sh = new float[]{0});
            }
            float[] cur = (float[]) sh;
            if (cur[0] != need) { cur[0] = need; tv.setShadowLayer(need, 0, 0, android.graphics.Color.TRANSPARENT); }
            unclip(tv);
        } else if (sh instanceof float[]) {
            tv.setTag(TAG_SHADOW, null);
            tv.setShadowLayer(0, 0, 0, 0);
        }
    }

    /** 让控件能画到自己上下边界之外（注音、下方小字）：上面两层父容器不裁剪，控件自己只按左右边界裁剪 */
    private static void unclip(TextView tv) {
        android.view.ViewParent p = tv.getParent();
        for (int up = 0; up < 2 && p instanceof android.view.ViewGroup; up++, p = p.getParent()) {
            ((android.view.ViewGroup) p).setClipChildren(false);
            ((android.view.ViewGroup) p).setClipToPadding(false);
        }
        // 父容器不裁剪后，滚动的长歌名会越过自己的右边界跑到红心下面：控件自己按左右边界裁剪（上下放宽）
        if (tv.getTag(TAG_CLIP) == null) {
            tv.setTag(TAG_CLIP, Boolean.TRUE);
            tv.addOnLayoutChangeListener((v, l, t, r, b2, ol, ot, or, ob) -> clipSides(v));
        }
        clipSides(tv);
    }

    /** 控件可以画到的右边界（控件坐标）：控件自己、上级容器、再上一级去掉边距后，取最宽的 */
    private static int rowRight(android.view.View v) {
        int w = v.getWidth();
        android.view.ViewParent par = v.getParent();
        if (par instanceof android.view.View) {
            android.view.View pv = (android.view.View) par;
            w = Math.max(w, pv.getWidth() - pv.getPaddingRight() - v.getLeft());
            // 封面页的歌名容器跟着歌名收窄：再往外一层，右边留和左边一样的边距
            if (pv.getParent() instanceof android.view.View)
                w = Math.max(w, ((android.view.View) pv.getParent()).getWidth() - pv.getLeft() * 2 - v.getLeft());
        }
        return w;
    }

    private static void clipSides(android.view.View v) {
        try {
            int w = rowRight(v), h = v.getHeight();
            if (w <= 0 || h <= 0) return;
            android.graphics.Rect cur = v.getClipBounds();
            android.graphics.Rect want = new android.graphics.Rect(0, -h, w, h * 2);
            if (!want.equals(cur)) v.setClipBounds(want);
        } catch (Throwable ignored) {
        }
    }

    /** 为了左边对齐往左挪了多少（正数，像素）的 tag key */
    private static final int TAG_ALIGN = 0x7e5a1708;

    private static float shiftOf(TextView tv) {
        Object o = tv.getTag(TAG_ALIGN);
        return o instanceof Float ? (Float) o : 0f;
    }

    /**
     * 歌名和歌手名左边对齐：每个字的左边自带一点空白，字号越大空得越多；第一个字的注音比汉字宽时汉字还会被往右推。
     * 把控件往左挪这么多，让第一个字的笔画正好从控件左边开始（宽出来的注音往左伸）。
     */
    private static void align(TextView tv) {
        try {
            CharSequence t = tv.getText();
            float old = shiftOf(tv), dx = t == null || t.length() == 0 ? 0f : Math.max(0f, inkLeft(t, tv.getPaint()));
            if (dx == old || Math.abs(tv.getTranslationX() + old) > 0.5f) return; // QQ 自己在挪它：不动
            tv.setTag(TAG_ALIGN, dx);
            tv.setTranslationX(-dx);
        } catch (Throwable e) {
            Log.w(Hook.TAG, "播放页歌名对齐: " + e);
        }
    }

    /** 这行字第一个字的笔画离行首多远（像素，算上字体、注音撑开的宽度） */
    private static float inkLeft(CharSequence t, Paint base) {
        int n = Character.charCount(Character.codePointAt(t, 0));
        Paint p = new Paint(base);
        float in = 0f;
        if (t instanceof Spanned) {
            Spanned sp = (Spanned) t;
            LangFont[] f = sp.getSpans(0, n, LangFont.class);
            if (f.length > 0 && f[0].getTypeface() != null) p.setTypeface(f[0].getTypeface());
            for (Ruby r : sp.getSpans(0, n, Ruby.class)) if (sp.getSpanStart(r) == 0) in = r.indent(p, t, 0, sp.getSpanEnd(r));
        }
        float size = p.getTextSize();
        p.setTextSize(1000);
        android.graphics.Rect b = new android.graphics.Rect();
        p.getTextBounds(t.toString(), 0, n, b);
        return b.isEmpty() ? in : in + b.left * size / 1000f;
    }

    /** 原字号（缩小长歌名前）的 tag key */
    private static final int TAG_SIZE = 0x7e5a1706;
    /** 正在等排版结果的监听（OnPreDrawListener）的 tag key */
    private static final int TAG_FIT = 0x7e5a1707;
    /** 长歌名最多缩到原字号的多少 */
    private static final float MIN_SCALE = 0.75f;

    /** QQ音乐 给歌名设的字号（我们缩小之前的） */
    private static float baseSize(TextView tv) {
        Object o = tv.getTag(TAG_SIZE);
        return o instanceof Float ? (Float) o : tv.getTextSize();
    }

    /**
     * 长歌名：先缩小字号直到放得下（最小到原来的 3/4），还放不下就照 QQ音乐 原来的方式滚动。
     * 歌名控件的宽度跟着文字走，换歌的那一刻还是上一首的宽度：先按原字号排一次版，画出来之前再看放不放得下，
     * 放不下就缩小、重排，这一帧不画，所以看不到字号变化。行高始终按原字号算（SameHeight），下面的歌手不动。
     */
    private static void fit(TextView tv) {
        float base = baseSize(tv);
        tv.setTag(TAG_SIZE, base);
        if (tv.getTextSize() != base) tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, base);
        if (tv.getTag(TAG_FIT) != null) return; // 已经在等了
        android.view.ViewTreeObserver.OnPreDrawListener l = new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                if (tv.isLayoutRequested() || tv.getWidth() <= 0) return true; // 还没排好版
                tv.getViewTreeObserver().removeOnPreDrawListener(this);
                tv.setTag(TAG_FIT, null);
                try {
                    float b = baseSize(tv);
                    int avail = tv.getWidth() - tv.getTotalPaddingLeft() - tv.getTotalPaddingRight();
                    float need = android.text.Layout.getDesiredWidth(tv.getText(), tv.getPaint());
                    if (avail <= 0 || need <= avail + 1 || tv.getTextSize() != b) return true;
                    tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, Math.max(b * MIN_SCALE, b * avail / need * 0.99f));
                    align(tv);
                    return false;
                } catch (Throwable e) {
                    Log.w(Hook.TAG, "播放页歌名缩放: " + e);
                    return true;
                }
            }
        };
        tv.setTag(TAG_FIT, l);
        tv.getViewTreeObserver().addOnPreDrawListener(l);
    }

    /** 我们加的透明阴影（放宽绘制范围用）的 tag key */
    private static final int TAG_SHADOW = 0x7e5a1705;
    /** 已加过“左右裁剪”监听的 tag key */
    private static final int TAG_CLIP = 0x7e5a1702;
    /** 还没放进容器时 QQ 设的原文字（放进容器后发现不是播放页时还原用） */
    private static final int TAG_RAW = 0x7e5a1703;
    /** 最近一次的歌名（括号前）和它变化的时间 */
    private static volatile String lastTitle;
    private static volatile long titleAt;
    /** 下方小字（Below）存在控件上的 tag key */
    private static final int TAG_BELOW = 0x7e5a1704;

    /** 汉字上方画假名：这一段的宽度取汉字和假名里较宽的；不改变行高，假名画在行的上方 */
    static final class Ruby extends ReplacementSpan {
        /** 假名字号相对于汉字：歌名字大，假名小一些；歌手名字小，假名比例大一些（太小看不清） */
        static final float TITLE = 0.42f, SINGER = 0.56f;
        final String reading;
        final float scale;
        private final Paint small = new Paint(Paint.ANTI_ALIAS_FLAG);

        Ruby(String reading, float scale) { this.reading = reading; this.scale = scale; }

        private void prep(Paint p) {
            small.set(p);
            small.setShadowLayer(0, 0, 0, 0);
            small.setTextSize(p.getTextSize() * scale);
            small.setFakeBoldText(false);
            // 假名用常规粗细（歌名常是粗体，假名跟着粗会糊成一团），和歌词里的注音一致
            Typeface tf = p.getTypeface();
            if (tf != null && tf.getWeight() > 500) small.setTypeface(Typeface.create(tf, 500, false));
        }

        private final android.graphics.Rect box = new android.graphics.Rect(), kana = new android.graphics.Rect();

        /** 假名的基线（相对汉字基线）：按字形的实际边缘，假名底边离汉字顶端只留一点空隙（不按字体行高，那样会离得很远） */
        private float rubyBaseline(Paint p) {
            p.getTextBounds("国", 0, 1, box);
            small.getTextBounds("あ", 0, 1, kana);
            return box.top - p.getTextSize() * 0.035f - kana.bottom;
        }

        /** 假名顶端超出控件上边界多少像素（0 = 没超出） */
        int above(Paint p, Paint metrics, boolean fontPadding, int padTop) {
            prep(p);
            Paint.FontMetricsInt fm = metrics.getFontMetricsInt();
            float base = padTop - (fontPadding ? fm.top : fm.ascent);
            float top = base + rubyBaseline(p) + kana.top;
            return top < 0 ? (int) Math.ceil(-top) + 3 : 0;
        }

        /** 注音比汉字宽时，汉字离这一段左边多远 */
        float indent(Paint p, CharSequence text, int start, int end) {
            prep(p);
            return Math.max(0f, (small.measureText(reading) - p.measureText(text, start, end)) / 2f);
        }

        @Override
        public int getSize(Paint p, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
            prep(p);
            float w = p.measureText(text, start, end), rw = small.measureText(reading);
            if (fm != null) p.getFontMetricsInt(fm); // 行高和没注音时一样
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

    /** 名字后面的小字说明：字号缩小，和前面的字居中对齐（不贴着底线） */
    static final class Shrink extends android.text.style.MetricAffectingSpan {
        static final float SIZE = 0.72f;

        private static void shrink(android.text.TextPaint tp) {
            float s = tp.getTextSize(), n = s * SIZE;
            tp.baselineShift -= Math.round((s - n) * 0.36f);
            tp.setTextSize(n);
        }

        @Override public void updateMeasureState(android.text.TextPaint tp) { shrink(tp); }
        @Override public void updateDrawState(android.text.TextPaint tp) { shrink(tp); }
    }
}
