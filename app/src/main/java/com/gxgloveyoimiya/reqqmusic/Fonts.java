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
    /** 假名按实际宽窄排（不再每个字占一整格） */
    static boolean kanaOn;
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
        kanaOn = sp.getBoolean(SettingsActivity.KEY_FONT_KANA, false);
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

    private static final Map<String, File> kanaFiles = new HashMap<>();

    /** 实际读的字体文件：开了“假名按实际宽窄排”时是改过宽度表的副本，做不出来就是原文件 */
    private static File kana(String spec) {
        File src = file(spec);
        if (!kanaOn || src == null || !src.canRead()) return src;
        synchronized (kanaFiles) {
            File have = kanaFiles.get(spec);
            if (have != null) return have;
            File use = src;
            try {
                File d = cacheDir();
                String id = "kana1|" + src.getPath() + "|" + src.length() + "|" + src.lastModified() + "|" + ttcIndex(spec);
                String name = java.util.UUID.nameUUIDFromBytes(id.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
                File f = new File(d, name + ".font"), no = new File(d, name + ".none"); // .none：这个字体不用改或改不了
                ctrlFiles.add(f.getName());
                ctrlFiles.add(no.getName());
                if (f.length() > src.length()) use = f;
                else if (!no.exists()) {
                    long t = android.os.SystemClock.uptimeMillis();
                    if (FontFile.copyWithKana(src, ttcIndex(spec), f)) use = f;
                    else no.createNewFile();
                    Log.i(Hook.TAG, "假名宽度：" + src.getName() + (use == f ? " 已改" : " 不用改") + "，" + (android.os.SystemClock.uptimeMillis() - t) + "ms");
                }
            } catch (Throwable e) {
                Log.w(Hook.TAG, "假名宽度: " + e);
            }
            kanaFiles.put(spec, use);
            return use;
        }
    }

    /** 放字体副本的目录（当前应用的缓存目录）；应用还没启动好时按包名拼出来 */
    private static File cacheDir() {
        android.app.Application app = (android.app.Application) XposedHelpers.callStaticMethod(
                XposedHelpers.findClass("android.app.ActivityThread", null), "currentApplication");
        File c = app != null ? app.getCacheDir() : new File("/data/user/" + android.os.Process.myUid() / 100000 + "/"
                + android.app.Application.getProcessName().split(":")[0] + "/cache");
        File d = new File(c, "reqqmusic_fonts");
        d.mkdirs();
        return d;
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
                File f = kana(spec);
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
    private static android.graphics.fonts.Font font(String spec, int weight) { return font(spec, weight, kana(spec)); }

    /** f：实际读的文件（可以是改过行高的副本） */
    private static android.graphics.fonts.Font font(String spec, int weight, File f) {
        try {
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

    /**
     * 某种语言的歌词字体组：这种语言的字体在前，默认歌词字体其次，再往后是其余各语言选的字体
     * （个别字在前面的字体里没有时，先在用户选的字体里找，都没有才用系统字体）
     */
    static Typeface lyricTypeface(int lang, int weight, boolean italic) {
        return chainFor(lang, weight, italic);
    }

    // ---------------------------------------------------------------- 按语言分段

    private static final ThreadLocal<java.nio.charset.CharsetEncoder[]> ENC = ThreadLocal.withInitial(() -> {
        java.nio.charset.CharsetEncoder[] e = new java.nio.charset.CharsetEncoder[3];
        String[] names = {"GBK", "Big5", "windows-31j"};
        for (int i = 0; i < 3; i++) try { e[i] = java.nio.charset.Charset.forName(names[i]).newEncoder(); } catch (Throwable ignored) { }
        return e;
    });

    /**
     * 这个字在不在字符集里：0 简体（GB2312）、1 繁体（Big5）、2 日文。
     * Android 上叫 GB2312 的编码其实是 GBK（繁体、日文汉字也编得出来），所以要看编出来的字节在不在 GB2312 的汉字区
     */
    private static boolean in(char c, int set) {
        java.nio.charset.CharsetEncoder e = ENC.get()[set];
        if (e == null) return true;
        try {
            if (set != 0) return e.canEncode(c);
            java.nio.ByteBuffer b = e.encode(java.nio.CharBuffer.wrap(new char[]{c}));
            return b.remaining() == 2 && (b.get(0) & 0xFF) >= 0xB0 && (b.get(0) & 0xFF) <= 0xF7 && (b.get(1) & 0xFF) >= 0xA1;
        } catch (java.nio.charset.CharacterCodingException x) {
            return false;
        }
    }

    /** 0 标点、空格、数字等（跟着前面的段）/ 1 汉字假名 / 2 韩文 / 3 拉丁字母 */
    private static int script(int c) {
        if ((c >= 0x3041 && c <= 0x30FF && c != 0x30FB) || (c >= 0x31F0 && c <= 0x31FF) || (c >= 0xFF66 && c <= 0xFF9F)
                || (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF) || (c >= 0xF900 && c <= 0xFAFF)
                || (c >= 0x20000 && c <= 0x3FFFF) || c == 0x3005 || c == 0x3006) return 1;
        if ((c >= 0xAC00 && c <= 0xD7AF) || (c >= 0x1100 && c <= 0x11FF) || (c >= 0x3130 && c <= 0x318F)) return 2;
        if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= 0xC0 && c <= 0x24F && c != 0xD7 && c != 0xF7)) return 3;
        return 0;
    }

    /**
     * 一段连续的汉字假名是哪种语言：带假名＝日文；只有汉字的按字判断——
     * 有日文才用的字（桜：不在简体常用字、繁体字里，只在日文字符集里）＝日文；有繁体字＝繁体中文；其余＝简体中文
     */
    static int cjkLang(CharSequence w) {
        boolean kanji = false;
        for (int i = 0; i < w.length(); i++) {
            char c = w.charAt(i);
            if ((c >= 0x3041 && c <= 0x30FF && c != 0x30FB) || (c >= 0x31F0 && c <= 0x31FF)) return JA;
            if (Character.isIdeographic(c) || Character.isHighSurrogate(c)) kanji = true;
        }
        if (!kanji) return DEFAULT;
        if (knownJa.contains(w.toString())) return JA;
        // 整个词日文都写得出来，简体、繁体却都写不全（百花繚乱：繚 不是简体，乱 不是繁体）＝日文；有只在日文里用的字（桜）也是
        boolean gb = true, big5 = true, ja = true;
        for (int i = 0; i < w.length(); i++) {
            char c = w.charAt(i);
            if (c == 0x3005 || !Character.isIdeographic(c) && !Character.isSurrogate(c)) continue;
            boolean g = in(c, 0), t = in(c, 1), j = in(c, 2);
            if (j && !g && !t) return JA;
            gb &= g; big5 &= t; ja &= j;
        }
        if (ja && !gb && !big5) return JA;
        return traditional(w.toString()) ? HANT : HANS;
    }

    /**
     * 把文字按语言分段，每段 {起点, 终点, 语言}：标点、空格、数字跟着前面那段（开头的跟着后面那段），相邻同语言的合并。
     * 只按文字本身判断，不看这首歌是什么语言。
     */
    static java.util.List<int[]> runs(CharSequence s) {
        java.util.List<int[]> out = new java.util.ArrayList<>();
        int n = s.length(), i = 0;
        while (i < n) {
            int c = Character.codePointAt(s, i), sc = script(c);
            if (sc == 0) { i += Character.charCount(c); continue; }
            int j = i;
            while (j < n) {
                int d = Character.codePointAt(s, j);
                if (script(d) != sc) break;
                j += Character.charCount(d);
            }
            int lang = sc == 1 ? cjkLang(s.subSequence(i, j)) : sc == 2 ? KO : LATIN;
            if (!out.isEmpty() && out.get(out.size() - 1)[2] == lang) out.get(out.size() - 1)[1] = j;
            else {
                if (!out.isEmpty()) out.get(out.size() - 1)[1] = i; // 中间的标点空格跟着前面那段
                out.add(new int[]{out.isEmpty() ? 0 : i, j, lang});
            }
            i = j;
        }
        if (!out.isEmpty()) out.get(out.size() - 1)[1] = n;
        return out;
    }

    /** 已经标过日文注音的纯汉字词（群青、怪物：光看字分不出中文日文）：之后都按日文选字体 */
    private static final java.util.Set<String> knownJa = Collections.newSetFromMap(Collections.synchronizedMap(new LinkedHashMap<String, Boolean>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) { return size() > 500; }
    }));

    /** 这个范围标了日文注音：把它所在的整段汉字记为日文，返回这一段的 {起点, 终点} */
    static int[] markJa(CharSequence s, int start, int end) {
        int a = -1, b = -1;
        for (int i = start; i < end && a < 0; i++) if (script(s.charAt(i)) == 1) a = i;
        if (a < 0) return new int[]{start, end};
        b = a;
        while (a > 0 && script(s.charAt(a - 1)) == 1) a--;
        while (b < s.length() && script(s.charAt(b)) == 1) b++;
        knownJa.add(s.subSequence(a, b).toString());
        return new int[]{Math.min(a, start), Math.max(b, end)};
    }

    /** 文字的主要语言：第一段汉字假名或韩文的语言；没有就看拉丁字母 */
    static int mainLang(CharSequence s) {
        int latin = DEFAULT;
        for (int[] r : runs(s)) {
            if (r[2] != LATIN) return r[2];
            latin = LATIN;
        }
        return latin;
    }

    /** 画这句歌词实际用的字体组（和 apply 里选的一致；算注音位置用） */
    static Typeface lineTypeface(String s, int weight, boolean italic) {
        Integer l = langCache.get(s);
        return chainFor(l != null ? l : langOf(s), weight, italic);
    }

    private static Typeface chainFor(int l, int weight, boolean italic) {
        return loadChain(new String[]{l > 0 && l < LANGS ? lyric[l] : null, lyric[DEFAULT],
                lyric[HANS], lyric[HANT], lyric[JA], lyric[KO], lyric[LATIN]}, weight, italic);
    }

    /** 一首歌的歌词和语言 */
    private static final class Song {
        final java.util.List<String> lines;
        final java.util.Set<String> set;
        final int lang;

        Song(java.util.List<String> lines, int lang) {
            this.lines = lines;
            this.set = new java.util.HashSet<>(lines);
            this.lang = lang;
        }

        boolean contains(String s) {
            if (set.contains(s)) return true;
            for (String x : lines) if (x != null && x.contains(s)) return true;
            return false;
        }
    }

    /** 最近加载过歌词的歌，最新的在最前面（整个换掉，不原地改） */
    private static volatile Song[] songs = new Song[0];
    private static final int MAX_SONGS = 60;
    /** 这个线程上一次认出的整句属于哪首歌：接着画的零碎片段（一个词、一个字）也算这首的 */
    private static final ThreadLocal<Song> lastHit = new ThreadLocal<>();

    /** 歌词第一行（“歌名 - 歌手”）里有这个歌名的那首歌的语言；没有返回 -1 */
    static int langOfTitle(String title) {
        for (Song g : songs) if (!g.lines.isEmpty() && g.lines.get(0) != null && g.lines.get(0).contains(title)) return g.lang;
        return -1;
    }

    /** 最近加载的那首歌是日文歌，而且歌词里出现过这段文字 */
    static boolean inJapaneseSong(String s) {
        Song[] all = songs;
        return all.length > 0 && all[0].lang == JA && all[0].contains(s);
    }

    /** 最近加载的歌词是什么语言（只给新出现、还没归属的文字参考） */
    static volatile int songLang = DEFAULT;

    /**
     * 这段文字用哪种语言的字体组：是某首歌的原文（整句或其中一段）就用那首歌的语言，保证量和画一致；
     * 不是原文的（翻译）按它自己的语言，例如日文歌的中文翻译用中文字体。
     * QQ音乐 会提前加载下一首的歌词，所以不能只看“最近加载的那首”，否则正显示着的句子会突然换字体。
     */
    private static int langOf(String s) {
        Song[] all = songs;
        for (Song g : all) if (g.set.contains(s)) { lastHit.set(g); return g.lang; }
        Song h = lastHit.get();
        if (h != null && h.contains(s)) return h.lang;
        for (int i = 0; i < all.length && i < 3; i++) if (all[i].contains(s)) return all[i].lang;
        int d = mainLang(s);
        return d == DEFAULT ? h != null ? h.lang : songLang : d;
    }

    /** 换了歌：按整首歌词判断语言（有一成以上的句子带假名＝日文；带韩文＝韩文；只有汉字按简繁；否则拉丁） */
    static void onSong(java.util.List<String> lines) {
        if (lines == null || lines.isEmpty()) return;
        Song[] cur = songs;
        if (cur.length > 0 && cur[0].lines.equals(lines)) return; // 就是刚登记过的这首
        int ja = 0, ko = 0, han = 0, hant = 0, latin = 0, n = 0;
        StringBuilder hanText = new StringBuilder();
        for (String x : lines) {
            if (x == null || x.trim().isEmpty()) continue;
            n++;
            int d = detect(x, false);
            if (d == JA) ja++;
            else if (d == KO) ko++;
            else if (d == HANS || d == HANT) { han++; if (d == HANT) hant++; }
            else if (d == LATIN) latin++;
        }
        int l;
        if (n == 0) l = DEFAULT;
        else if (ja * 10 >= n) l = JA;
        else if (ko * 10 >= n) l = KO;
        else if (han > 0 && han >= latin) l = hant * 3 >= han ? HANT : HANS;
        else if (latin > 0) l = LATIN;
        else l = DEFAULT;
        if (l != songLang) Log.i(Hook.TAG, "歌词字体：这首歌按语言 " + l + " 选字体");
        songLang = l;
        Song now = new Song(new java.util.ArrayList<>(lines), l);
        synchronized (Fonts.class) {
            java.util.List<Song> n2 = new java.util.ArrayList<>();
            n2.add(now);
            for (Song g : songs) if (n2.size() < MAX_SONGS && !g.set.equals(now.set)) n2.add(g);
            songs = n2.toArray(new Song[0]);
            // 之前按“不认识的文字”临时判断的，现在知道是这首歌的了；别的歌的句子保持不变
            for (String x : now.set) if (x != null) langCache.put(x, l);
        }
        PlayerTitle.refresh();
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
            if (m != null) {
                // 系统字体表是只读的：复制一份改好再整个换掉
                Map<String, Typeface> copy = new android.util.ArrayMap<>(m.size());
                copy.putAll(m);
                for (Map.Entry<String, Typeface> e : m.entrySet()) {
                    if (!sansFamily(e.getKey()) || e.getValue() == null) continue;
                    Typeface t = load(spec, e.getValue().getWeight(), e.getValue().isItalic());
                    if (t != null) { copy.put(e.getKey(), t); n++; }
                }
                f.set(null, Collections.unmodifiableMap(copy));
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
            return size() > 8192;
        }
    });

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
    private static final ThreadLocal<int[]> metricsDepth = ThreadLocal.withInitial(() -> new int[1]);
    private static final ThreadLocal<Boolean> restoring = new ThreadLocal<>();
    private static final ThreadLocal<Typeface> metricsTf = new ThreadLocal<>();

    /** 对象里类型是 Paint 的字段都记成歌词画笔 */
    private static void scanPaints(Object o) {
        if (o == null) return;
        if (o instanceof Paint) register((Paint) o); // 歌词引擎的画笔类本身就是 Paint（翻译行用的也是它）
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
        Typeface base = qqTypeface.get(p);
        int w = base == null ? 400 : base.getWeight();
        boolean it = base != null && base.isItalic();
        String str = textOf(text, args);
        if (str == null || str.isEmpty()) return;
        Integer lang = langCache.get(str);
        if (lang == null) langCache.put(str, lang = langOf(str));
        Typeface t = chainFor(lang, w, it);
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
                if (name.equals("onDraw") || name.equals("draw") || name.equals("dispatchDraw") || name.equals("getGradientBitmap")
                        || name.equals("onMeasure"))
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
        // 行距、注音位置都按 QQ音乐 原来字体的上下高度算：换了字体也不改行距
        XC_MethodHook metrics = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                int[] d = metricsDepth.get();
                if (++d[0] != 1 || restoring.get() != null) return;
                try {
                    Paint me = (Paint) p.thisObject;
                    if (!lyricPaints.contains(me)) return;
                    Typeface cur = me.getTypeface();
                    if (cur == null || !origOf.containsKey(cur)) return;
                    // 歌词引擎的画笔在 setTypeface 里会顺手重算行高：这里临时换回原字体，量完（最外层返回时）再换回来
                    Boolean wasOwn = own.get();
                    own.set(Boolean.TRUE);
                    try {
                        me.setTypeface(qqTypeface.containsKey(me) ? qqTypeface.get(me) : origOf.get(cur)); // 同一个字体可能替换了几种原字体：以这支画笔自己的为准
                    } finally {
                        if (wasOwn == null) own.remove();
                    }
                    metricsTf.set(cur);
                } catch (Throwable ignored) {
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                int[] d = metricsDepth.get();
                if (--d[0] > 0) return;
                d[0] = 0;
                Typeface cur = metricsTf.get();
                if (cur == null) return;
                metricsTf.remove();
                Boolean wasOwn = own.get();
                own.set(Boolean.TRUE);
                restoring.set(Boolean.TRUE);
                try {
                    ((Paint) p.thisObject).setTypeface(cur);
                } catch (Throwable ignored) {
                } finally {
                    restoring.remove();
                    if (wasOwn == null) own.remove();
                }
            }
        };
        for (Method m : Paint.class.getDeclaredMethods()) {
            String name = m.getName();
            if ((name.equals("getFontMetrics") || name.equals("getFontMetricsInt") || name.equals("ascent") || name.equals("descent")
                    || name.equals("getFontSpacing")) && !java.lang.reflect.Modifier.isStatic(m.getModifiers()))
                try { XposedBridge.hookMethod(m, metrics); } catch (Throwable ignored) { }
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
     * 播放控件用的字体：把用户选的字体当成系统字体用——行高数值和系统原字体完全一样，控件的排版不会有任何变化。
     * 缺字时依次到用户选的其他字体里找，最后才是系统字体。做不出来返回 null（不换字体）。
     */
    static Typeface ctrlTypeface(int lang, Typeface sys) {
        android.graphics.Paint q = new android.graphics.Paint();
        q.setTypeface(sys != null ? sys : Typeface.DEFAULT);
        q.setTextSize(1000);
        android.graphics.Paint.FontMetrics m = q.getFontMetrics();
        int weight = sys == null ? 400 : Math.max(100, Math.min(900, Math.round(sys.getWeight() / 100f) * 100));
        boolean italic = sys != null && sys.isItalic();
        java.util.LinkedHashSet<String> list = new java.util.LinkedHashSet<>();
        String[] all = ctrlSpec != null && !ctrlSpec.isEmpty() ? new String[]{ctrlSpec}
                : new String[]{lang > 0 && lang < LANGS ? lyric[lang] : null, lyric[DEFAULT], lyric[HANS], lyric[HANT], lyric[JA], lyric[KO], lyric[LATIN]};
        for (String sp : all) if (sp != null && !sp.isEmpty()) list.add(sp);
        String metrics = Math.round(m.ascent) + "," + Math.round(m.descent) + "," + Math.round(m.leading) + "," + Math.round(m.top) + "," + Math.round(m.bottom);
        String key = "ctrl\n" + String.join("\n", list) + "|" + weight + "|" + italic + "|" + metrics;
        synchronized (cache) {
            if (cache.containsKey(key)) return cache.get(key);
            android.app.Application app = (android.app.Application) de.robv.android.xposed.XposedHelpers.callStaticMethod(
                    de.robv.android.xposed.XposedHelpers.findClass("android.app.ActivityThread", null), "currentApplication");
            if (app == null) return null; // 还没启动好，下次再试
            Typeface t = null;
            try {
                File d = new File(app.getCacheDir(), "reqqmusic_fonts");
                d.mkdirs();
                Typeface.CustomFallbackBuilder b = null;
                for (String sp : list) {
                    File src = kana(sp);
                    if (src == null || !src.canRead()) continue;
                    int idx = ttcIndex(sp);
                    String id = src.getPath() + "|" + src.length() + "|" + src.lastModified() + "|" + idx + "|" + metrics;
                    File f = new File(d, java.util.UUID.nameUUIDFromBytes(id.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ".font");
                    if (f.length() != src.length()
                            && !FontFile.copyWithMetrics(src, idx, f, -m.ascent / 1000, m.descent / 1000, m.leading / 1000, -m.top / 1000, m.bottom / 1000)) continue;
                    ctrlFiles.add(f.getName());
                    android.graphics.fonts.Font ft = font(sp, weight, f);
                    if (ft == null) continue;
                    android.graphics.fonts.FontFamily fam = new android.graphics.fonts.FontFamily.Builder(ft).build();
                    if (b == null) b = new Typeface.CustomFallbackBuilder(fam); else b.addCustomFallback(fam);
                }
                if (b != null) t = b.setSystemFallback("sans-serif").setStyle(new android.graphics.fonts.FontStyle(weight, italic
                        ? android.graphics.fonts.FontStyle.FONT_SLANT_ITALIC : android.graphics.fonts.FontStyle.FONT_SLANT_UPRIGHT)).build();
                if (t != null) {
                    q.setTypeface(t);
                    android.graphics.Paint.FontMetrics n = q.getFontMetrics();
                    Log.i(Hook.TAG, "控件字体：系统行高 " + metrics + "，换后 " + Math.round(n.ascent) + "," + Math.round(n.descent) + ","
                            + Math.round(n.leading) + "," + Math.round(n.top) + "," + Math.round(n.bottom));
                }
            } catch (Throwable e) {
                Log.w(Hook.TAG, "控件字体加载失败: " + e);
            }
            cache.put(key, t);
            return t;
        }
    }

    /** 这次用到的副本文件名 */
    private static final java.util.Set<String> ctrlFiles = Collections.synchronizedSet(new java.util.HashSet<>());

    /** 系统界面启动后在后台先把字体副本做好，免得第一次显示卡片时在主线程复制文件；顺便删掉以前换下来的字体的副本 */
    static void prepareCtrl() {
        Thread t = new Thread(() -> {
            try {
                for (int i = 0; i < 60; i++) {
                    Thread.sleep(1000);
                    if (ctrlTypeface(DEFAULT, Typeface.DEFAULT) == null) continue;
                    android.app.Application app = (android.app.Application) de.robv.android.xposed.XposedHelpers.callStaticMethod(
                            de.robv.android.xposed.XposedHelpers.findClass("android.app.ActivityThread", null), "currentApplication");
                    File[] fs = new File(app.getCacheDir(), "reqqmusic_fonts").listFiles();
                    // 刚写的可能是别的控件（原字体不同）正在用的，只删一天以前的
                    if (fs != null) for (File f : fs)
                        if (!ctrlFiles.contains(f.getName()) && System.currentTimeMillis() - f.lastModified() > 86400000L) f.delete();
                    return;
                }
            } catch (Throwable e) {
                Log.w(Hook.TAG, "准备控件字体: " + e);
            }
        }, "reqqmusic-font");
        t.setDaemon(true);
        t.start();
    }

    /** 第一段汉字全都是日文里有的字（可能是日文，也可能是中文） */
    static boolean maybeJa(CharSequence s) {
        boolean han = false;
        for (int i = 0; s != null && i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isIdeographic(c)) { if (han) break; continue; }
            han = true;
            if (c != 0x3005 && !in(c, 2)) return false;
        }
        return han;
    }

    /** 给播放卡片上的一个文字控件换字体；qq 为 false 时换回原来的字体；ja：这行字带日文注音。只在主线程调用 */
    static void applyCtrl(TextView tv, boolean qq, boolean ja) {
        if (tv == null) return;
        Typeface cur = tv.getTypeface();
        // 系统界面自己改过字体（不是我们上次设的）：以它为新的原字体
        if (!viewOrig.containsKey(tv) || cur != viewSet.get(tv)) viewOrig.put(tv, cur);
        Typeface orig = viewOrig.get(tv);
        Typeface want = qq && ctrlOn ? ctrlTypeface(ja ? JA : mainLang(String.valueOf(tv.getText())), orig) : null;
        if (want == null) want = orig;
        viewSet.put(tv, want);
        if (cur != want) tv.setTypeface(want);
    }

    /** 控件换字体前的原字体（没换过就是现在的字体） */
    static Typeface ctrlOrig(TextView tv) {
        return viewOrig.containsKey(tv) ? viewOrig.get(tv) : tv.getTypeface();
    }

    /** 播放控件字体有没有可用的设置 */
    static boolean ctrlUsable() {
        if (!ctrlOn) return false;
        if (ctrlSpec != null && !ctrlSpec.isEmpty()) return true;
        for (String s : lyric) if (s != null && !s.isEmpty()) return true;
        return false;
    }
}
