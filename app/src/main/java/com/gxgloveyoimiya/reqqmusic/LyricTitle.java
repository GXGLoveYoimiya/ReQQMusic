package com.gxgloveyoimiya.reqqmusic;

import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 不连蓝牙也在系统播放控件（通知栏、锁屏）显示歌词。
 *
 * QQ音乐 只在“连着蓝牙”时把当前歌词行写进 MediaSession 元数据的 TITLE（它的蓝牙/车载歌词），
 * 歌手一栏写成“歌名-歌手”。这个判断在 MediaSessionUpdateController（Q.MEDIA_SESSION_CONTROLLER）
 * 里唯一的 private、无参、返回 boolean 的方法：return !m.x().i0() && BluetoothDeviceManager.E()。
 * 它只在更新元数据那一处被调用，让它恒返回 true 就行，不伪造任何系统蓝牙接口。
 *
 * 运行在播放进程（com.tencent.qqmusic:QQPlayerService）：媒体会话由播放进程更新。
 */
final class LyricTitle {
    private LyricTitle() {}

    /** 控件上的歌名显示哪种语言：SongName.FOLLOW / ZH / JA / EN */
    static volatile int titleLang;

    private static final String PKG = "com.tencent.qqmusicplayerprocess.servicenew.mediasession.";

    static void init(ClassLoader cl) {
        Class<?> c = find(cl);
        if (c == null) { Log.w(Hook.TAG, "控件歌词：找不到 MediaSessionUpdateController"); return; }
        Method gate = gate(c);
        XposedBridge.hookMethod(gate, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) { p.setResult(Boolean.TRUE); }
        });
        Log.i(Hook.TAG, "控件歌词：已挂钩 " + c.getName() + "." + gate.getName());
        ControlTiming.init(cl);
        // 歌词占了歌名一栏后，“歌名-歌手”挤在下面一行：去掉括号里的翻译和读音，留下 (TV size)、(Live) 这类说明
        de.robv.android.xposed.XposedHelpers.findAndHookMethod("android.media.session.MediaSession", null, "setMetadata", android.media.MediaMetadata.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    android.media.MediaMetadata md = (android.media.MediaMetadata) p.args[0];
                    if (md == null) return;
                    String artist = md.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST);
                    String name = ControlTiming.curName, singer = ControlTiming.curSinger;
                    String title0 = md.getString(android.media.MediaMetadata.METADATA_KEY_TITLE);
                    // 还没唱到歌词时，歌名一栏是歌词开头的“歌名 - 歌手”：改成正常的歌名、歌手两行，不重复显示
                    if (title0 != null && name != null && singer != null && artist != null && artist.equals(name + "-" + singer)
                            && header(title0.trim(), name)) {
                        android.os.Bundle b = new android.os.Bundle((android.os.Bundle) de.robv.android.xposed.XposedHelpers.getObjectField(md, "mBundle"));
                        b.remove(ControlRuby.KEY); b.remove(ControlRuby.KEY_FIT); b.remove(ControlRuby.KEY_SONG_LEN);
                        android.media.MediaMetadata.Builder mb = new android.media.MediaMetadata.Builder();
                        de.robv.android.xposed.XposedHelpers.setObjectField(mb, "mBundle", b);
                        mb.putString(android.media.MediaMetadata.METADATA_KEY_TITLE, SongName.pick(name, singer, titleLang, ControlTiming.curLang));
                        mb.putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, trimNotes(JaName.convert(singer)));
                        p.args[0] = mb.build();
                        return;
                    }
                    // 卡片显示的是歌名（不是歌词）时：歌名也只留原文，去掉括号里的翻译
                    String title = md.getString(android.media.MediaMetadata.METADATA_KEY_TITLE);
                    if (title != null && name != null && title.equals(name)) {
                        String t2 = SongName.pick(title, singer, titleLang, ControlTiming.curLang);
                        if (t2 != null && !t2.equals(title)) {
                            md = ControlRuby.withExtra(md, android.media.MediaMetadata.METADATA_KEY_TITLE, t2);
                            p.args[0] = md;
                        }
                    }
                    if (artist != null && name != null && singer != null && artist.equals(name + "-" + singer)) {
                        // QQ音乐 写的“歌名-歌手”：分隔符换成“ · ”，并记下歌名长度，系统界面里把两部分区分开显示
                        String a = SongName.pick(name, singer, titleLang, ControlTiming.curLang), b = trimNotes(JaName.convert(singer));
                        md = ControlRuby.withExtra(md, android.media.MediaMetadata.METADATA_KEY_ARTIST, a + SEP + b);
                        p.args[0] = ControlRuby.withExtra(md, ControlRuby.KEY_SONG_LEN, String.valueOf(a.length()));
                        return;
                    }
                    String cut = trimNotes(JaName.convert(artist));
                    if (cut != null && !cut.equals(artist)) p.args[0] = ControlRuby.withExtra(md, android.media.MediaMetadata.METADATA_KEY_ARTIST, cut);
                } catch (Throwable t) {
                    Log.w(Hook.TAG, "控件歌词：精简歌手栏失败 " + t);
                }
            }
        });
    }

    /** 这一行是不是歌词开头的“歌名 - 歌手”（歌名后面紧跟横线） */
    private static boolean header(String line, String name) {
        for (String n : new String[]{name.trim(), trimNotes(name), mainPart(name)}) {
            if (n == null || n.isEmpty() || !line.startsWith(n)) continue;
            String rest = line.substring(n.length()).trim();
            // 歌名后面可能还跟着括号翻译：千本桜 (千本樱) - 初音ミク
            while (rest.startsWith("(") || rest.startsWith("（")) {
                int c = Math.max(rest.indexOf(')'), rest.indexOf('）'));
                if (c < 0) break;
                rest = rest.substring(c + 1).trim();
            }
            if (rest.startsWith("-") || rest.startsWith("－") || rest.startsWith("–")) return true;
        }
        return false;
    }

    /** 第一个括号之前的部分 */
    private static String mainPart(String s) {
        int a = s.indexOf('('), b = s.indexOf('（');
        int c = a < 0 ? b : b < 0 ? a : Math.min(a, b);
        return c > 0 ? s.substring(0, c).trim() : s.trim();
    }

    /** 歌词占了歌名一栏时，下面一行歌名和歌手之间的分隔符 */
    static final String SEP = " · ";

    /** 括号里是这些词就算说明，保留 */
    static final java.util.regex.Pattern NOTE = java.util.regex.Pattern.compile(
            "(?i)(\\bver\\b|version|\\blive\\b|remix|\\bmix\\b|\\bedit\\b|\\btv\\b|size|feat|\\bft\\.|cover|acoustic|instrumental|\\binst\\b|off ?vocal|"
            + "short|\\bfull\\b|piano|\\bop\\b|\\bed\\b|theme|\\bfrom\\b|\\bcv\\b|prod|english|japanese|chinese|korean|remaster|demo|karaoke|"
            + "版|ver|バージョン|ライブ|カバー|弾き語り|主題歌|挿入歌|劇場|映画|现场|伴奏|翻唱|纯音乐|电视剧|动画|主题曲|插曲|片头|片尾|オープニング|エンディング)");

    /**
     * 去掉括号里的翻译和读音：全是假名（读音）、全是汉字（中文翻译）、全是韩文，
     * 或外面不是拉丁字母而括号里全是拉丁字母（人名转写）。带说明词的一律保留。
     */
    static String trimNotes(String s) {
        if (s == null || (s.indexOf('(') < 0 && s.indexOf('（') < 0)) return s;
        StringBuilder out = new StringBuilder();
        int i = 0, n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '(' || c == '（') {
                int close = -1;
                for (int j = i + 1; j < n; j++) if (s.charAt(j) == ')' || s.charAt(j) == '）') { close = j; break; }
                String in = close > i ? s.substring(i + 1, close).trim() : "";
                if (close > i && originalName(in, out)) {
                    // 初音未来 (初音ミク)：括号里是日文原名，外面是中文译名，改成只显示原名
                    int st = segmentStart(out);
                    out.setLength(st);
                    if (st > 0 && " /、".indexOf(out.charAt(st - 1)) < 0) out.append(' ');
                    out.append(in);
                    i = close + 1;
                    continue;
                }
                if (close > i) { // 控件上不出现括号（翻译、说明、别名都不显示）
                    while (out.length() > 0 && out.charAt(out.length() - 1) == ' ') out.setLength(out.length() - 1);
                    i = close + 1;
                    continue;
                }
                if (close > i && dropNote(in, out)) {
                    while (out.length() > 0 && out.charAt(out.length() - 1) == ' ') out.setLength(out.length() - 1);
                    i = close + 1;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        String r = out.toString().replaceAll(" {2,}", " ").trim();
        return r.isEmpty() ? s : r;
    }

    /** out 末尾这一段（上一个 / 或开头之后）的起点，去掉开头的空格 */
    private static int segmentStart(CharSequence out) {
        int st = out.length();
        while (st > 0 && out.charAt(st - 1) != '/' && out.charAt(st - 1) != '、') st--;
        while (st < out.length() && out.charAt(st) == ' ') st++;
        return st;
    }

    /** 括号里是日文原名（有假名也有汉字，不是说明），外面那段是没有假名的汉字名（中文译名） */
    static boolean originalName(String in, CharSequence out) {
        if (in.isEmpty() || NOTE.matcher(in).find() || !Kana.hasKana(in) || !Kana.hasKanji(in)) return false;
        String seg = out.subSequence(segmentStart(out), out.length()).toString().trim();
        return !seg.isEmpty() && Kana.hasKanji(seg) && !Kana.hasKana(seg);
    }

    private static boolean dropNote(String in, CharSequence before) {
        if (in.isEmpty() || NOTE.matcher(in).find()) return false;
        boolean kana = false, han = false, latin = false, hangul = false, other = false;
        for (int k = 0; k < in.length(); k++) {
            char ch = in.charAt(k);
            Character.UnicodeBlock b = Character.UnicodeBlock.of(ch);
            if (ch == ' ' || ch == '・' || ch == '·' || ch == 'ー' || ch == '.' || ch == '\'' || ch == '-' || ch == '/' || ch == '&' || ch == ',' || ch == '、') continue;
            if (b == Character.UnicodeBlock.HIRAGANA || b == Character.UnicodeBlock.KATAKANA || b == Character.UnicodeBlock.KATAKANA_PHONETIC_EXTENSIONS) kana = true;
            else if (b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS || b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A || ch == '々') han = true;
            else if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')) latin = true;
            else if (b == Character.UnicodeBlock.HANGUL_SYLLABLES) hangul = true;
            else if (Character.isLetter(ch)) other = true; // 别的文字（标点、～、！之类不算）
        }
        if (other) return false;
        if (kana && !han && !latin && !hangul) return true;          // 读音：(ヨアソビ)
        if (han && !kana && !latin && !hangul) return true;          // 中文翻译：(偶像)、(织部里沙)
        if (hangul && !kana && !han && !latin) return true;          // 韩文
        if (latin && !kana && !han && !hangul) {                     // 转写：필릭스 (Felix)；外面也是拉丁字母就保留
            for (int k = 0; k < before.length(); k++) {
                char ch = before.charAt(before.length() - 1 - k);
                if (ch == '-' || ch == '/') break;
                if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')) return false;
            }
            return true;
        }
        return false;
    }

    /** 先试 Q 里的已知类名；QQ音乐 更新后混淆名变了，就在同一个包里按特征找 */
    private static Class<?> find(ClassLoader cl) {
        Class<?> c = load(cl, Q.MEDIA_SESSION_CONTROLLER);
        if (c != null && isController(c)) return c;
        String abc = "abcdefghijklmnopqrstuvwxyz";
        for (int i = 0; i < abc.length(); i++) {
            c = load(cl, PKG + abc.charAt(i));
            if (c != null && isController(c)) return c;
        }
        for (int i = 0; i < abc.length(); i++) {
            for (int j = 0; j < abc.length(); j++) {
                c = load(cl, PKG + abc.charAt(i) + abc.charAt(j));
                if (c != null && isController(c)) return c;
            }
        }
        return null;
    }

    /** 特征：有一个只收 MediaSessionCompat 的构造器，并且恰好有一个 private、无参、返回 boolean 的实例方法 */
    private static boolean isController(Class<?> c) {
        try {
            boolean ctor = false;
            for (Constructor<?> k : c.getDeclaredConstructors()) {
                Class<?>[] p = k.getParameterTypes();
                if (p.length == 1 && p[0].getName().endsWith(".MediaSessionCompat")) ctor = true;
            }
            return ctor && gate(c) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 那个判断方法；不唯一时返回 null（宁可不挂，也不挂错） */
    private static Method gate(Class<?> c) {
        Method found = null;
        for (Method m : c.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (Modifier.isPrivate(mod) && !Modifier.isStatic(mod)
                    && m.getReturnType() == boolean.class && m.getParameterTypes().length == 0) {
                if (found != null) return null;
                found = m;
            }
        }
        return found;
    }

    private static Class<?> load(ClassLoader cl, String name) {
        try { return Class.forName(name, false, cl); } catch (Throwable t) { return null; }
    }
}
