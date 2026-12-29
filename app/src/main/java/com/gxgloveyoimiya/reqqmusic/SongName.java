package com.gxgloveyoimiya.reqqmusic;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 播放控件上的歌名只有一行：歌名里有几种语言的名字时，按设置挑一个 */
final class SongName {
    /** 设置值：跟随歌曲语言 / 中文 / 日文 / 英文（外文） */
    static final int FOLLOW = 0, ZH = 1, JA = 2, EN = 3;
    private static final int KO = 4, NONE = -1;

    private static final Pattern FEAT = Pattern.compile("\\s+(?i:feat\\.|ft\\.|featuring)\\s*(?=\\S)");
    private static final Pattern GUEST = Pattern.compile("^(?:[+＋]|(?i:feat|ft|featuring|with)\\b).*");
    /** 括号里是这些的是说明，不是歌名 */
    private static final Pattern REMARK = Pattern.compile("^(?:中文|英文|日文|韩文|国语|粤语|日语|英语|韩语)$|原声|独唱|合唱|加速|降调|升调|片段|安可|节选|完整|男声|女声|清唱|钢琴|吉他|管弦|低音|慢速|序曲|昼间|夜间");
    private static final Pattern LATIN = Pattern.compile("\\p{IsLatin}"), HANGUL = Pattern.compile("\\p{IsHangul}");

    private SongName() {
    }

    /**
     * mode：设置值；song：QQ音乐 的语种（0 国语、1 粤语、2 闽南语、3 日语、4 韩语、5 英语、6 法语、9 纯音乐，10 以上是别的外语）。
     * 没有想要的那种语言的名字时，显示原名。纯音乐没有演唱语言：中外文对照的显示中文，其余显示原名。
     */
    static String pick(String name, String singer, int mode, int song) {
        if (name == null) return null;
        String plain = original(name, singer);
        int want = mode != FOLLOW ? mode : song >= 0 && song <= 2 ? ZH : song == 3 ? JA : song == 4 ? KO : song == 5 || song == 6 || song >= 10 ? EN : NONE;
        if (want == NONE) return plain;
        StringBuilder outer = new StringBuilder();
        List<String> all = new ArrayList<>();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            int close = -1;
            if (c == '(' || c == '（') for (int j = i + 1; j < name.length(); j++) if (name.charAt(j) == ')' || name.charAt(j) == '）') { close = j; break; }
            if (close < 0) { outer.append(c); continue; }
            String in = name.substring(i + 1, close).trim();
            if (!in.isEmpty() && !LyricTitle.NOTE.matcher(in).find() && !REMARK.matcher(in).find() && !GUEST.matcher(in).matches()
                    && !(singer != null && JaName.allIn(in, singer))) all.add(in);
            i = close;
        }
        String main = noGuest(outer.toString().replaceAll("\\s{2,}", " ").trim(), singer);
        String[] two = Bilingual.split(main, singer);
        if (two != null) {
            all.add(0, two[0].trim());
            all.add(1, two[1].trim());
        } else if (!main.isEmpty()) {
            all.add(0, main);
            if (langOf(main, song == 3) == want) return main;
        }
        for (String s : all) if (langOf(s, false) == want) return s;
        return plain;
    }

    /** 原名：去掉括号；中外文写在一起的留中文 */
    private static String original(String name, String singer) {
        String s = LyricTitle.trimNotes(name);
        String[] two = Bilingual.split(s, singer);
        return noGuest(two != null ? two[0].trim() : s, singer);
    }

    /** 没加括号的 feat. 和歌手栏重复时去掉 */
    private static String noGuest(String s, String singer) {
        Matcher f = FEAT.matcher(s);
        return singer != null && f.find() && f.start() > 0 && JaName.allIn(s.substring(f.start()), singer) ? s.substring(0, f.start()).trim() : s;
    }

    /** japanese：日语歌的歌名只有汉字时算日文（残響散歌），除非带简体字 */
    private static int langOf(String s, boolean japanese) {
        Matcher f = FEAT.matcher(s);
        if (f.find() && f.start() > 0) s = s.substring(0, f.start());
        if (Kana.hasKana(s)) return JA;
        if (HANGUL.matcher(s).find()) return KO;
        if (Kana.hasKanji(s)) return japanese && !Kana.hasChineseOnly(s) ? JA : ZH;
        return LATIN.matcher(s).find() ? EN : NONE;
    }
}
