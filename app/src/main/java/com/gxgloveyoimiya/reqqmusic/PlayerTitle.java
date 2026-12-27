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

    static void init() {
        if (!font && !ruby && notes == 0) return;
        if (ruby) hookLongPress();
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
                    if (k == 0) return;
                    CharSequence in = (CharSequence) p.args[0];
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
                    }
                    if (font) refont(tv, (CharSequence) p.args[0]);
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
                                        Typeface o = orig.get(tv);
                                        if (ours.contains(tv.getTypeface())) tv.setTypeface(o);
                                    } finally { own.remove(); }
                                    orig.remove(tv);
                                }
                            } catch (Throwable e) {
                                Log.w(Hook.TAG, "播放页歌名: " + e);
                            }
                        });
                        return;
                    }
                    if (k == 0) return;
                    if (k <= 2) {
                        showBelow(tv, k == 1);
                        titles.put(tv, k == 1 ? Boolean.TRUE : Boolean.FALSE);
                        // 新文字还没有注音：先复原上提（上一首歌留下的），免得这一帧文字偏高、注音出来时又跳回去
                        CharSequence now = tv.getText();
                        if (!(now instanceof Spanned && ((Spanned) now).getSpans(0, now.length(), Ruby.class).length > 0)) lift(tv, false);
                        if (ruby) annotate(tv, k == 1);
                    }
                } catch (Throwable e) {
                    Log.w(Hook.TAG, "播放页歌名: " + e);
                }
            }
        });
        Log.i(Hook.TAG, "播放页歌名：已挂钩（字体 " + font + "，注音 " + ruby + "）");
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
        // 歌的语言只在确实是这首歌时参考：切歌后新歌词还没加载，songLang 还是上一首的（中文歌会先套上日文字体再闪回来）
        boolean jaHint = Fonts.songLang == Fonts.JA && (Fonts.songAt >= titleAt || Fonts.lyricsContain(m));
        int lang = kind(tv) == 3 ? Fonts.HANS : Fonts.detect(m, jaHint);
        int w = base == null ? 400 : base.getWeight();
        boolean it = base != null && base.isItalic();
        Typeface t = Fonts.lyricTypeface(lang, w, it);
        if (t != null) ours.add(t);
        return t;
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

    /** 歌的语言判断出来（或换了歌词字体）后：当前显示的歌名重新选字体、重新注音 */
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
            if (has) { own.set(Boolean.TRUE); try { tv.setText(strip(cs)); } finally { own.remove(); } } // 之前标错了：去掉
            lift(tv, false);
            return;
        }
        if (has) { lift(tv, true); return; }
        String key = (title ? "T:" : "S:") + text;
        List<Furigana.Ruby> rs = cache.get(key);
        if (rs != null) { apply(tv, cs, rs); return; }
        if (!pending.add(key)) return;
        final List<Furigana.Ruby> hint = title ? null : hints.get(text);
        Hook.worker.execute(() -> {
            List<Furigana.Ruby> r;
            try {
                r = title ? Hook.titleLine(text, text.length()) : Furigana.nameRubies(text, 0, text.length(), null);
                r = withoutNotes(text, r);
                if (hint != null) r = merge(r, hint);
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

    private static void apply(TextView tv, CharSequence cs, List<Furigana.Ruby> rs) {
        if (rs.isEmpty()) { lift(tv, false); return; }
        String text = cs.toString();
        SpannableString ss = new SpannableString(cs); // 保留整理文字时加的字体、字号
        for (Furigana.Ruby r : rs) {
            if (r.start < 0 || r.end > text.length() || r.start >= r.end) continue;
            if (ss.getSpans(r.start, r.end, Ruby.class).length > 0) continue;
            ss.setSpan(new Ruby(r.reading), r.start, r.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        own.set(Boolean.TRUE);
        try { tv.setText(ss); } finally { own.remove(); }
        lift(tv, true);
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

    /** 用户改了这段的读音：重新注音 */
    static void fixChanged(String text) {
        cache.remove("T:" + text);
        cache.remove("S:" + text);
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
    private static boolean loggedPopup;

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
    private static String main(String text) {
        int cut = text.length();
        for (int k = 0; k < text.length(); k++) if ("(（[【".indexOf(text.charAt(k)) >= 0) { cut = k; break; }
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

    /**
     * 整理播放页歌名、歌手的文字：
     * 歌手名后的括号读音（开着注音时）改标在名字上方；括号里的中文翻译、版本说明用简体中文字体，按设置小字显示或隐藏；
     * 设成小字或隐藏时，“初音未来 (初音ミク)”这种中文译名后跟日文原名的，只显示原名。没有要改的返回 null。
     */
    private static CharSequence shape(String text, boolean title) {
        if (text.indexOf('(') < 0 && text.indexOf('（') < 0) return null;
        android.text.SpannableStringBuilder out = new android.text.SpannableStringBuilder();
        List<Furigana.Ruby> hint = new java.util.ArrayList<>();
        List<String> under = new java.util.ArrayList<>(); // 小字模式：挪到下面一行的翻译
        boolean changed = false;
        int i = 0, n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            int close = -1;
            if (c == '(' || c == '（') for (int j = i + 1; j < n; j++) if (text.charAt(j) == ')' || text.charAt(j) == '）') { close = j; break; }
            if (close < 0) { out.append(c); i++; continue; }
            String in = text.substring(i + 1, close).trim();
            int segStart = out.length();
            while (segStart > 0 && out.charAt(segStart - 1) != '/' && out.charAt(segStart - 1) != '、') segStart--;
            while (segStart < out.length() && out.charAt(segStart) == ' ') segStart++;
            int segEnd = out.length();
            while (segEnd > segStart && out.charAt(segEnd - 1) == ' ') segEnd--;
            String seg = out.subSequence(segStart, segEnd).toString();
            if (!title && ruby && kanaOnly(in) && Kana.hasKanji(seg) && !Kana.hasKana(seg)) {
                // 小松未可子 (こまつ みかこ)：读音标到名字上方，括号去掉
                out.delete(segEnd, out.length());
                hint.add(new Furigana.Ruby(segStart, segEnd, in.replaceAll("[ 　・]", "")));
                changed = true;
            } else if (notes != 0 && LyricTitle.originalName(in, seg)) {
                out.delete(segStart, out.length());
                out.append(in);
                if (notes == 1) {
                    if (title) under.add(seg);
                    else smallNote(out, seg); // 歌手下面是歌词那一行（带注音），放不下：小字跟在名字后面
                }
                changed = true;
            } else if (chineseNote(in)) {
                if (notes == 2) {
                    out.delete(segEnd, out.length());
                } else if (notes == 1) {
                    out.delete(segEnd, out.length());
                    if (title) under.add(in);
                    else smallNote(out, in);
                } else {
                    int st = out.length();
                    out.append(text, i, close + 1);
                    if (font) {
                        Typeface hans = Fonts.lyricTypeface(Fonts.HANS, 400, false);
                        if (hans != null) out.setSpan(new android.text.style.TypefaceSpan(hans), st, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                }
                changed = true;
            } else {
                out.append(text, i, close + 1);
            }
            i = close + 1;
        }
        if (!changed) return null;
        while (out.length() > 0 && out.charAt(out.length() - 1) == ' ') out.delete(out.length() - 1, out.length());
        if (!hint.isEmpty()) hints.put(out.toString(), hint);
        if (!under.isEmpty()) belowText.put(out.toString(), String.join(" / ", under));
        return out;
    }

    /** 在后面接一段小字翻译：(当山真玲)，用中文字体 */
    private static void smallNote(android.text.SpannableStringBuilder out, String note) {
        out.append(' ');
        int st = out.length();
        out.append('(').append(note).append(')');
        if (font) {
            Typeface hans = Fonts.lyricTypeface(Fonts.HANS, 400, false);
            if (hans != null) out.setSpan(new android.text.style.TypefaceSpan(hans), st, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        out.setSpan(new android.text.style.RelativeSizeSpan(0.72f), st, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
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

        @Override
        public void draw(android.graphics.Canvas c) {
            try {
                android.text.Layout l = tv.getLayout();
                if (text == null || text.isEmpty() || l == null || l.getLineCount() == 0) return;
                float size = tv.getTextSize() * (title ? 0.4f : 0.78f);
                paint.setTextSize(size);
                Typeface tf = font ? Fonts.lyricTypeface(Fonts.HANS, 400, false) : null;
                paint.setTypeface(tf != null ? tf : Typeface.DEFAULT);
                int col = tv.getCurrentTextColor();
                paint.setColor(col);
                paint.setAlpha((int) (android.graphics.Color.alpha(col) * 0.6f));
                int last = l.getLineCount() - 1;
                float base = tv.getTotalPaddingTop() + l.getLineBaseline(last);
                Paint.FontMetrics fm = paint.getFontMetrics();
                float y = base + tv.getPaint().descent() + size * 0.15f - fm.ascent;
                float x = tv.getTotalPaddingLeft() + tv.getScrollX();
                float w = tv.getWidth() - tv.getTotalPaddingLeft() - tv.getTotalPaddingRight();
                CharSequence t = android.text.TextUtils.ellipsize(text, paint, Math.max(0, w), android.text.TextUtils.TruncateAt.END);
                c.drawText(t, 0, t.length(), x, y, paint);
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
            String note = notes == 1 && cs != null ? belowText.get(cs.toString()) : null;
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

    // ---------------------------------------------------------------- 注音不把歌名往下推

    /**
     * 标了注音的一行会变高，歌名和下面的歌手都会往下挪。
     * 把控件往上提同样的高度（负的上边距），歌名位置不变，注音占用上方的空白；上级容器不裁剪，注音不被切掉。
     */
    private static void lift(TextView tv, boolean on) {
        android.view.ViewGroup.LayoutParams lp0 = tv.getLayoutParams();
        if (!(lp0 instanceof android.view.ViewGroup.MarginLayoutParams)) return;
        android.view.ViewGroup.MarginLayoutParams lp = (android.view.ViewGroup.MarginLayoutParams) lp0;
        Object tag = tv.getTag(TAG_BASE);
        int base = tag instanceof Integer ? (Integer) tag : lp.topMargin;
        if (!(tag instanceof Integer)) tv.setTag(TAG_BASE, base);
        int extra = 0;
        if (on) {
            CharSequence t = tv.getText();
            Ruby[] rs = t instanceof Spanned ? ((Spanned) t).getSpans(0, t.length(), Ruby.class) : new Ruby[0];
            if (rs.length > 0) extra = rs[0].extra(tv.getPaint(), tv.getIncludeFontPadding());
        }
        if (lp.topMargin == base - extra) return;
        lp.topMargin = base - extra;
        tv.setLayoutParams(lp);
        if (extra > 0) unclip(tv);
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

    private static void clipSides(android.view.View v) {
        try {
            int w = v.getWidth(), h = v.getHeight();
            if (w <= 0 || h <= 0) return;
            android.graphics.Rect cur = v.getClipBounds();
            android.graphics.Rect want = new android.graphics.Rect(0, -h, w, h * 2);
            if (!want.equals(cur)) v.setClipBounds(want);
        } catch (Throwable ignored) {
        }
    }

    /** 记原来上边距用的 tag key（应用自己的 id 不会用到这个值） */
    private static final int TAG_BASE = 0x7e5a1701;
    /** 已加过“左右裁剪”监听的 tag key */
    private static final int TAG_CLIP = 0x7e5a1702;
    /** 还没放进容器时 QQ 设的原文字（放进容器后发现不是播放页时还原用） */
    private static final int TAG_RAW = 0x7e5a1703;
    /** 最近一次的歌名（括号前）和它变化的时间 */
    private static volatile String lastTitle;
    private static volatile long titleAt;
    /** 下方小字（Below）存在控件上的 tag key */
    private static final int TAG_BELOW = 0x7e5a1704;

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

        /** 注音让行顶往上多出来的高度 */
        int extra(Paint p, boolean fontPadding) {
            prep(p);
            Paint.FontMetricsInt fm = p.getFontMetricsInt();
            int need = (int) Math.floor(rubyBaseline(p) + small.ascent());
            int top = fontPadding ? fm.top : fm.ascent;
            return Math.max(0, top - need);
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
