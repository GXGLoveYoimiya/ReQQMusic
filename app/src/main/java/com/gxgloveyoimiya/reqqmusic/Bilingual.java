package com.gxgloveyoimiya.reqqmusic;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 中文名和外文名写在一起、没加括号的歌名：轻涟 La vaguelette、Tiny Giant 小巨星 → 拆成中文、外文两半 */
final class Bilingual {
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
    private static final Pattern LATIN = Pattern.compile("\\p{IsLatin}");
    /** 末尾带汉字的括号：星间旅行 Interstellar Journey (中文版) */
    private static final Pattern TAIL = Pattern.compile("\\s*[(（][^()（）]*\\p{IsHan}[^()（）]*[)）]\\s*$");
    private static final Pattern GUEST = Pattern.compile("^(?i:feat|ft|featuring)\\b.*");

    private Bilingual() {
    }

    static boolean mixed(String s) {
        return HAN.matcher(s).find() && LATIN.matcher(s).find();
    }

    /**
     * 返回 {中文（连同末尾的括号说明）, 外文}；不是这种歌名返回 null。
     * 米哈游的歌固定是两种语言对照，哪种在前都拆；别的歌只拆中文在前、外文至少两个词的，
     * 免得把“我的 Boy”这种中英混写的歌名拆开。
     */
    static String[] split(String title, String singers) {
        if (title == null || !mixed(title) || Kana.hasKana(title)) return null;
        String t = title.trim(), tail = "";
        Matcher m = TAIL.matcher(t);
        if (m.find() && m.start() > 0) { tail = " " + m.group().trim(); t = t.substring(0, m.start()).trim(); }
        if (!mixed(t)) return null;
        boolean hoyo = singers != null && (singers.contains("HOYO-MiX") || singers.contains("三Z-STUDIO"));
        int first = -1, last = -1;
        for (Matcher h = HAN.matcher(t); h.find(); last = h.start()) if (first < 0) first = h.start();
        String zh, other;
        int cut = last; // 中文在前：最后一个汉字后面的空格处分开
        while (cut < t.length() && !Character.isWhitespace(t.charAt(cut))) cut++;
        if (cut < t.length()) {
            zh = t.substring(0, cut).trim();
            other = t.substring(cut).trim();
            if (!hoyo && (!other.matches("\\S*\\p{IsLatin}\\S*\\s+.*\\p{IsLatin}.*") || last == first || zh.matches(".*[的地得之是和与在把被给我你]"))) return null;
        } else {
            if (!hoyo) return null;
            cut = first; // 外文在前：第一个汉字前面的空格处分开
            while (cut > 0 && !Character.isWhitespace(t.charAt(cut - 1))) cut--;
            zh = t.substring(cut).trim();
            other = t.substring(0, cut).trim();
        }
        if (LATIN.matcher(zh).find() || !LATIN.matcher(other).find()) return null;
        if ("(（[【-－–/".indexOf(other.charAt(0)) >= 0 || "(（[【".indexOf(zh.charAt(0)) >= 0 || GUEST.matcher(other).matches()) return null;
        return new String[]{zh + tail, other};
    }
}
