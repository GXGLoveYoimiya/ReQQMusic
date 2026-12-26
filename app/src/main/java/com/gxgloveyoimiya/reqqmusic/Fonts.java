package com.gxgloveyoimiya.reqqmusic;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.util.Log;
import android.widget.TextView;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 字体：QQ音乐 界面字体、歌词字体（可按语言分别指定）、通知栏播放控件字体。
 * <p>
 * 设置里存的字体写法（spec）：空 = 不换；"sys:路径#序号" = 系统字体；"imp:文件名" = 导入的字体
 * （导入时复制进模块的设置目录 fonts/ 下，QQ音乐 和系统界面都能读到）。
 */
final class Fonts {
    static final int DEFAULT = 0, JA = 1, HANS = 2, HANT = 3, LATIN = 4, KO = 5, LANGS = 6;
    static final String SYS = "sys:", IMP = "imp:";
    /** 设置目录下放导入字体的子目录名 */
    static final String DIR = "fonts";

    /** 导入字体所在目录（挂钩进程里由设置文件的位置推出来） */
    static File dir;
    /** 歌词各语言的字体（下标见上面的常量）；全空表示不换 */
    static final String[] lyric = new String[LANGS];
    static boolean lyricOn;
    /** 播放控件字体：ctrlSpec 为空时跟随歌词字体 */
    static boolean ctrlOn;
    static String ctrlSpec = "";

    private Fonts() {
    }

    // ---------------------------------------------------------------- 读设置

    static void readPrefs(de.robv.android.xposed.XSharedPreferences sp) {
        try {
            File f = sp.getFile();
            if (f != null && f.getParentFile() != null) dir = new File(f.getParentFile(), DIR);
        } catch (Throwable ignored) {
        }
        lyricOn = sp.getBoolean(SettingsActivity.KEY_FONT_LYRIC, false);
        for (int i = 0; i < LANGS; i++) lyric[i] = sp.getString(SettingsActivity.KEY_FONT_LYRIC_LANG[i], "");
        ctrlOn = sp.getBoolean(SettingsActivity.KEY_FONT_CTRL, false);
        ctrlSpec = sp.getString(SettingsActivity.KEY_FONT_CTRL_SPEC, "");
    }

    // ---------------------------------------------------------------- 加载字体

    /** 字体写法对应的文件和集合序号；写法无效返回 null */
    static File file(String spec) {
        if (spec == null) return null;
        if (spec.startsWith(SYS)) {
            String p = spec.substring(SYS.length());
            int h = p.lastIndexOf('#');
            return new File(h >= 0 ? p.substring(0, h) : p);
        }
        if (spec.startsWith(IMP) && dir != null) return new File(dir, spec.substring(IMP.length()));
        return null;
    }

    static int ttcIndex(String spec) {
        if (spec == null || !spec.startsWith(SYS)) return 0;
        int h = spec.lastIndexOf('#');
        try {
            return h >= 0 ? Integer.parseInt(spec.substring(h + 1)) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static final Map<String, Typeface> cache = new HashMap<>();
    private static final Map<String, Boolean> axisCache = new HashMap<>();

    /** 按字重取字体：可变字体设字重轴；普通字体由系统按字重选（必要时合成粗体）。失败返回 null */
    static Typeface load(String spec, int weight, boolean italic) {
        if (spec == null || spec.isEmpty()) return null;
        weight = Math.max(100, Math.min(900, Math.round(weight / 100f) * 100));
        String key = spec + "|" + weight + "|" + italic;
        synchronized (cache) {
            if (cache.containsKey(key)) return cache.get(key);
            Typeface t = null;
            try {
                File f = file(spec);
                if (f != null && f.canRead()) {
                    int idx = ttcIndex(spec);
                    Boolean axis = axisCache.get(spec);
                    if (axis == null) {
                        FontFile ff = FontFile.read(f, idx, null);
                        axisCache.put(spec, axis = ff != null && ff.weightAxis);
                    }
                    Typeface.Builder b = new Typeface.Builder(f).setTtcIndex(idx);
                    if (axis) t = b.setFontVariationSettings("'wght' " + weight).setWeight(weight).setItalic(italic).build();
                    else {
                        Typeface base = b.build();
                        if (base != null) t = Typeface.create(base, weight, italic);
                    }
                }
            } catch (Throwable e) {
                Log.w(Hook.TAG, "加载字体失败 " + spec + ": " + e);
            }
            cache.put(key, t);
            return t;
        }
    }

    /**
     * 几个字体串成一组：前面的字体里没有的字，依次到后面的字体里找，都没有才用系统字体。
     * 歌词用“这种语言的字体 → 默认歌词字体”，免得缺字的地方直接跳回系统字体。
     */
    static Typeface loadChain(String[] specs, int weight, boolean italic) {
        java.util.LinkedHashSet<String> list = new java.util.LinkedHashSet<>();
        for (String sp : specs) if (sp != null && !sp.isEmpty()) list.add(sp);
        if (list.isEmpty()) return null;
        if (list.size() == 1) return load(list.iterator().next(), weight, italic);
        weight = Math.max(100, Math.min(900, Math.round(weight / 100f) * 100));
        String key = String.join("\n", list) + "|" + weight + "|" + italic;
        synchronized (cache) {
            if (cache.containsKey(key)) return cache.get(key);
            Typeface t = null;
            try {
                Typeface.CustomFallbackBuilder b = null;
                for (String sp : list) {
                    android.graphics.fonts.Font f = font(sp, weight);
                    if (f == null) continue;
                    android.graphics.fonts.FontFamily fam = new android.graphics.fonts.FontFamily.Builder(f).build();
                    if (b == null) b = new Typeface.CustomFallbackBuilder(fam);
                    else b.addCustomFallback(fam);
                }
                if (b != null) {
                    b.setSystemFallback("sans-serif");
                    b.setStyle(new android.graphics.fonts.FontStyle(weight, italic
                            ? android.graphics.fonts.FontStyle.FONT_SLANT_ITALIC : android.graphics.fonts.FontStyle.FONT_SLANT_UPRIGHT));
                    t = b.build();
                }
            } catch (Throwable e) {
                Log.w(Hook.TAG, "加载字体组失败: " + e);
            }
            if (t == null) t = load(list.iterator().next(), weight, italic);
            cache.put(key, t);
            return t;
        }
    }

    /** 单个字体文件（可变字体设好字重轴）；调用方已持有 cache 锁 */
    private static android.graphics.fonts.Font font(String spec, int weight) {
        try {
            File f = file(spec);
            if (f == null || !f.canRead()) return null;
            int idx = ttcIndex(spec);
            Boolean axis = axisCache.get(spec);
            if (axis == null) {
                FontFile ff = FontFile.read(f, idx, null);
                axisCache.put(spec, axis = ff != null && ff.weightAxis);
            }
            android.graphics.fonts.Font.Builder b = new android.graphics.fonts.Font.Builder(f).setTtcIndex(idx);
            if (axis) b.setFontVariationSettings("'wght' " + weight).setWeight(weight);
            return b.build();
        } catch (Throwable e) {
            return null;
        }
    }

    /** 某种语言的歌词字体组：这种语言的字体在前，默认歌词字体在后 */
    static Typeface lyricTypeface(int lang, int weight, boolean italic) {
        return loadChain(new String[]{lang > 0 && lang < LANGS ? lyric[lang] : null, lyric[DEFAULT]}, weight, italic);
    }

    // ---------------------------------------------------------------- 语言

    private static Object hantToHans;

    /** 判断一段文字的语言。jaHint：已知它属于日文歌词（只有汉字时按日文） */
    static int detect(CharSequence s, boolean jaHint) {
        if (s == null) return DEFAULT;
        boolean han = false, latin = false;
        for (int i = 0; i < s.length(); ) {
            int c = Character.codePointAt(s, i);
            i += Character.charCount(c);
            if ((c >= 0x3041 && c <= 0x30FF && c != 0x30FB) || (c >= 0x31F0 && c <= 0x31FF) || (c >= 0xFF66 && c <= 0xFF9F)) return JA;
            if ((c >= 0xAC00 && c <= 0xD7AF) || (c >= 0x1100 && c <= 0x11FF) || (c >= 0x3130 && c <= 0x318F)) return KO;
            if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF) || (c >= 0xF900 && c <= 0xFAFF) || (c >= 0x20000 && c <= 0x3FFFF)) han = true;
            else if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= 0xC0 && c <= 0x24F && c != 0xD7 && c != 0xF7)) latin = true;
        }
        if (han) return jaHint ? JA : traditional(s.toString()) ? HANT : HANS;
        return latin ? LATIN : DEFAULT;
    }

    /** 繁体转简体后有变化 = 含繁体字 */
    private static boolean traditional(String s) {
        try {
            synchronized (Fonts.class) {
                if (hantToHans == null) hantToHans = android.icu.text.Transliterator.getInstance("Hant-Hans");
                return !((android.icu.text.Transliterator) hantToHans).transliterate(s).equals(s);
            }
        } catch (Throwable e) {
            return false;
        }
    }

    /** 某种语言的歌词用哪个字体：没单独指定就用默认那个；都没有返回空 */
    static String lyricSpec(int lang) {
        String s = lang > 0 && lang < LANGS ? lyric[lang] : null;
        if (s == null || s.isEmpty()) s = lyric[DEFAULT];
        return s == null ? "" : s;
    }

    // ---------------------------------------------------------------- QQ音乐 界面字体

    /** 把 QQ音乐 里的系统默认字体（sans-serif 系列）换成指定字体，保留各自的字重 */
    @SuppressWarnings("unchecked")
    static void installUi(String spec) {
        Typeface regular = load(spec, 400, false);
        if (regular == null) {
            Log.w(Hook.TAG, "界面字体读不到，不更换: " + spec);
            return;
        }
        int n = 0;
        try {
            Field f = Typeface.class.getDeclaredField("sSystemFontMap");
            f.setAccessible(true);
            Map<String, Typeface> m = (Map<String, Typeface>) f.get(null);
            if (m != null) for (Map.Entry<String, Typeface> e : new java.util.ArrayList<>(m.entrySet())) {
                if (!sansFamily(e.getKey()) || e.getValue() == null) continue;
                Typeface t = load(spec, e.getValue().getWeight(), e.getValue().isItalic());
                if (t != null) { m.put(e.getKey(), t); n++; }
            }
        } catch (Throwable e) {
            Log.w(Hook.TAG, "替换系统字体表失败: " + e);
        }
        Typeface bold = load(spec, 700, false), italic = load(spec, 400, true), boldItalic = load(spec, 700, true);
        setStatic("DEFAULT", regular);
        setStatic("SANS_SERIF", regular);
        setStatic("DEFAULT_BOLD", bold);
        try {
            Field f = Typeface.class.getDeclaredField("sDefaults");
            f.setAccessible(true);
            Typeface[] d = (Typeface[]) f.get(null);
            if (d != null && d.length >= 4) {
                d[0] = regular;
                d[1] = bold;
                d[2] = italic;
                d[3] = boldItalic;
            }
        } catch (Throwable e) {
            Log.w(Hook.TAG, "替换默认字体组失败: " + e);
        }
        try {
            Method sd = Typeface.class.getDeclaredMethod("setDefault", Typeface.class);
            sd.setAccessible(true);
            sd.invoke(null, regular);
        } catch (Throwable e) {
            Log.w(Hook.TAG, "设置默认字体失败: " + e);
        }
        Log.i(Hook.TAG, "界面字体已更换（字体表 " + n + " 项）");
    }

    private static boolean sansFamily(String k) {
        if (k == null) return false;
        String s = k.toLowerCase(java.util.Locale.ROOT);
        if (s.contains("mono") || s.contains("emoji") || s.contains("cursive") || s.contains("casual")
                || s.contains("symbol") || s.contains("courier")) return false;
        return !(s.contains("serif") && !s.contains("sans-serif"));
    }

    private static void setStatic(String name, Typeface t) {
        if (t == null) return;
        try {
            Field f = Typeface.class.getDeclaredField(name);
            f.setAccessible(true);
            f.set(null, t);
        } catch (Throwable e) {
            Log.w(Hook.TAG, "替换 Typeface." + name + " 失败: " + e);
        }
    }

    // ---------------------------------------------------------------- 歌词字体

    /** 歌词用到的画笔（折行、绘制时传进来的那几支） */
    private static final java.util.Set<Paint> lyricPaints =
            Collections.synchronizedSet(Collections.newSetFromMap(new java.util.WeakHashMap<>()));
    /** 画笔 → QQ音乐 自己设的字体（换回来、取字重用） */
    private static final Map<Paint, Typeface> qqTypeface = Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final ThreadLocal<Boolean> own = new ThreadLocal<>();
    private static final Map<String, Integer> langCache = Collections.synchronizedMap(new LinkedHashMap<String, Integer>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Integer> e) {
            return size() > 1024;
        }
    });

    /** 换了歌（歌词重新加载）：语言判断重新来 */
    static void clearLangCache() {
        langCache.clear();
    }

    /** 记下参数里的画笔：它们是画歌词用的 */
    static void register(Object[] args) {
        if (!lyricOn || args == null) return;
        for (Object a : args) if (a instanceof Paint) register((Paint) a);
    }

    private static void register(Paint p) {
        if (lyricPaints.add(p)) qqTypeface.put(p, unwrap(p.getTypeface()));
    }

    /** 我们换上的字体 → 换之前 QQ音乐 用的字体（复制画笔时会把我们的字体一起复制过去，要认回原来的） */
    private static final Map<Typeface, Typeface> origOf = Collections.synchronizedMap(new java.util.IdentityHashMap<>());

    private static Typeface unwrap(Typeface t) {
        if (t == null) return null;
        Typeface o = origOf.get(t);
        return o != null || origOf.containsKey(t) ? o : t;
    }

    private static final ThreadLocal<Integer> drawing = new ThreadLocal<>();

    /** 对象里类型是 Paint 的字段都记成歌词画笔 */
    private static void scanPaints(Object o) {
        if (o == null) return;
        for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass())
            for (Field f : c.getDeclaredFields()) {
                if (!Paint.class.isAssignableFrom(f.getType()) || java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(o);
                    if (v instanceof Paint) register((Paint) v);
                } catch (Throwable ignored) {
                }
            }
    }

    /** 量字、画字之前：按这段文字的语言给歌词画笔换上对应字体（量和画用同一套，折行和高亮位置对得上） */
    private static void apply(Paint p, Object text, Object[] args) {
        if (p == null) return;
        if (!lyricPaints.contains(p)) {
            if (drawing.get() == null) return;
            register(p);
        }
        String s = textOf(text, args);
        if (s == null || s.isEmpty()) return;
        Integer lang = langCache.get(s);
        if (lang == null) {
            lang = detect(s, Hook.japaneseLine(s));
            langCache.put(s, lang);
        }
        Typeface base = qqTypeface.get(p);
        int w = base == null ? 400 : base.getWeight();
        boolean it = base != null && base.isItalic();
        Typeface t = lyricTypeface(lang, w, it);
        if (t == null) t = base;
        else if (t != base) origOf.put(t, base);
        if (p.getTypeface() == t) return;
        own.set(Boolean.TRUE);
        try {
            p.setTypeface(t);
        } finally {
            own.remove();
        }
    }

    private static String textOf(Object text, Object[] args) {
        if (text instanceof String) return (String) text;
        if (text instanceof char[] && args.length >= 3 && args[1] instanceof Integer && args[2] instanceof Integer) {
            char[] c = (char[]) text;
            int a = (Integer) args[1], n = (Integer) args[2];
            if (a >= 0 && n >= 0 && a + n <= c.length) return new String(c, a, n);
            return null;
        }
        if (text instanceof CharSequence) return text.toString();
        return null;
    }

    /** QQ音乐 主进程：挂上歌词字体相关的钩子 */
    static void installLyric(ClassLoader cl) {
        boolean any = false;
        for (String s : lyric) if (s != null && !s.isEmpty()) any = true;
        if (!any) {
            lyricOn = false;
            return;
        }
        XC_MethodHook reg = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                register(p.args);
            }
        };
        try {
            XposedHelpers.findAndHookMethod("com.lyricengine.base.u", cl, "h", Paint.class, Paint.class, int.class, boolean.class, int.class, reg);
        } catch (Throwable e) {
            Log.w(Hook.TAG, "歌词字体：找不到句子折行方法: " + e);
        }
        try {
            XposedHelpers.findAndHookMethod("com.lyricengine.common.g", cl, "f", String.class, Paint.class, int.class, int.class, reg);
        } catch (Throwable e) {
            Log.w(Hook.TAG, "歌词字体：找不到折行方法: " + e);
        }
        // 画每一行歌词的方法：参数里的画笔也记下（有的画笔只在绘制时出现）
        for (String cn : new String[]{"com.lyricengine.base.v", "com.lyricengine.ui.base.f"}) {
            Class<?> c = XposedHelpers.findClassIfExists(cn, cl);
            if (c == null) continue;
            for (Method m : c.getDeclaredMethods()) {
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length > 0 && ps[0] == Canvas.class) XposedBridge.hookMethod(m, reg);
            }
        }
        // 歌词引擎的画笔都包在 com.lyricengine.ui.base.d 里，动画时还会 copy() 出新的（淡入淡出、换行位图用）：
        // 新建、复制出来的都记下，否则换行动画那几帧会用回系统字体
        Class<?> rp = XposedHelpers.findClassIfExists("com.lyricengine.ui.base.d", cl);
        if (rp != null) {
            XC_MethodHook scan = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    scanPaints(p.thisObject);
                    if (p.getResult() != null && p.getResult() != p.thisObject) scanPaints(p.getResult());
                }
            };
            XposedBridge.hookAllConstructors(rp, scan);
            for (Method m : rp.getDeclaredMethods())
                if (!java.lang.reflect.Modifier.isStatic(m.getModifiers()) && m.getReturnType() == rp) XposedBridge.hookMethod(m, scan);
        }
        // 歌词控件绘制期间画的字（换行动画的位图、单行歌词等）用到的画笔也记下
        XC_MethodHook ctx = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                Integer d = drawing.get();
                drawing.set(d == null ? 1 : d + 1);
            }

            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                Integer d = drawing.get();
                if (d == null || d <= 1) drawing.remove();
                else drawing.set(d - 1);
            }
        };
        for (String cn : new String[]{"com.lyricengine.ui.base.BaseLyricView", "com.lyricengine.ui.LineFeedAnimationLyricView",
                "com.lyricengine.ui.LineFeedAnimationLyricView$InnerLyricView", "com.lyricengine.ui.SingleLyricView",
                "com.lyricengine.ui.MultiAnimationLyricView$InnerLyricView", "com.lyricengine.ui.MultiLyricView$d"}) {
            Class<?> c = XposedHelpers.findClassIfExists(cn, cl);
            if (c == null) continue;
            for (Method m : c.getDeclaredMethods()) {
                String name = m.getName();
                if (name.equals("onDraw") || name.equals("draw") || name.equals("dispatchDraw") || name.equals("getGradientBitmap"))
                    try { XposedBridge.hookMethod(m, ctx); } catch (Throwable ignored) { }
            }
        }
        // QQ音乐 自己改画笔字体时记下来（不是我们换的才算）
        try {
            XposedHelpers.findAndHookMethod(Paint.class, "setTypeface", Typeface.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (own.get() == null && lyricPaints.contains(p.thisObject)) qqTypeface.put((Paint) p.thisObject, unwrap((Typeface) p.args[0]));
                }
            });
            // 整支画笔照另一支复制（Paint.set）：字体也跟着变了
            XposedHelpers.findAndHookMethod(Paint.class, "set", Paint.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    Paint me = (Paint) p.thisObject;
                    if (lyricPaints.contains(me)) qqTypeface.put(me, unwrap(me.getTypeface()));
                }
            });
        } catch (Throwable e) {
            Log.w(Hook.TAG, "歌词字体：挂钩 setTypeface 失败: " + e);
        }
        XC_MethodHook onPaint = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    apply((Paint) p.thisObject, p.args[0], p.args);
                } catch (Throwable ignored) {
                }
            }
        };
        int n = 0;
        for (Method m : Paint.class.getDeclaredMethods()) {
            String name = m.getName();
            if (!name.equals("measureText") && !name.equals("breakText") && !name.equals("getTextWidths")
                    && !name.equals("getTextBounds") && !name.equals("getRunAdvance")) continue;
            Class<?>[] ps = m.getParameterTypes();
            if (ps.length == 0 || java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
            if (ps[0] != String.class && ps[0] != char[].class && ps[0] != CharSequence.class) continue;
            try { XposedBridge.hookMethod(m, onPaint); n++; } catch (Throwable ignored) { }
        }
        XC_MethodHook onCanvas = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    Object last = p.args[p.args.length - 1];
                    if (last instanceof Paint) apply((Paint) last, p.args[0], p.args);
                } catch (Throwable ignored) {
                }
            }
        };
        for (String cn : new String[]{"android.graphics.BaseCanvas", "android.graphics.Canvas", "android.graphics.BaseRecordingCanvas", "android.graphics.RecordingCanvas"}) {
            Class<?> c;
            try { c = Class.forName(cn); } catch (Throwable e) { continue; }
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals("drawText")) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 0 || ps[ps.length - 1] != Paint.class) continue;
                if (ps[0] != String.class && ps[0] != char[].class && ps[0] != CharSequence.class) continue;
                try { XposedBridge.hookMethod(m, onCanvas); n++; } catch (Throwable ignored) { }
            }
        }
        Log.i(Hook.TAG, "歌词字体已挂钩 " + n + " 个量字/画字方法");
    }

    // ---------------------------------------------------------------- 播放控件字体（系统界面）

    private static final Map<TextView, Typeface> viewOrig = new java.util.WeakHashMap<>();
    private static final Map<TextView, Typeface> viewSet = new java.util.WeakHashMap<>();

    /**
     * 给播放卡片上的一个文字控件换字体：QQ音乐 的卡片按文字语言选字体；别的 App 的卡片换回原来的字体。
     * jaHint：这首歌的歌词是日文（只有汉字的行也按日文）。只在主线程调用。
     */
    static void applyCtrl(TextView tv, boolean qq, boolean jaHint) {
        if (tv == null) return;
        Typeface cur = tv.getTypeface();
        // 系统界面自己改过字体（不是我们上次设的）：以它为新的原字体
        if (!viewOrig.containsKey(tv) || cur != viewSet.get(tv)) viewOrig.put(tv, cur);
        Typeface orig = viewOrig.get(tv);
        Typeface want = null;
        if (qq && ctrlOn) {
            int lang = detect(tv.getText(), jaHint);
            int w = orig == null ? 400 : orig.getWeight();
            boolean it = orig != null && orig.isItalic();
            want = ctrlSpec == null || ctrlSpec.isEmpty() ? lyricTypeface(lang, w, it) : load(ctrlSpec, w, it);
        }
        if (want == null) want = orig;
        viewSet.put(tv, want);
        if (cur != want) tv.setTypeface(want);
    }

    /** 播放控件字体有没有可用的设置 */
    static boolean ctrlUsable() {
        if (!ctrlOn) return false;
        if (ctrlSpec != null && !ctrlSpec.isEmpty()) return true;
        for (String s : lyric) if (s != null && !s.isEmpty()) return true;
        return false;
    }
}
