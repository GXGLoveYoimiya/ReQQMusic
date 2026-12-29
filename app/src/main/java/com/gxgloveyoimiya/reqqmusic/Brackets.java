package com.gxgloveyoimiya.reqqmusic;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 歌名、歌手里的括号：括号里可能还套着括号（天天天国地獄国 (天天天国地狱国 (feat. …))） */
final class Brackets {
    /** 最里层的圆括号 */
    static final Pattern INNER = Pattern.compile("[(（]([^()（）]*)[)）]");

    private Brackets() {
    }

    /** s[open] 是左括号：返回和它配对的右括号位置；左右个数对不上时取后面第一个右括号，没有返回 -1 */
    static int close(String s, int open) {
        char o = s.charAt(open);
        boolean round = o == '(' || o == '（';
        char want = o == '【' ? '】' : o == '[' ? ']' : ')';
        int depth = 0, first = -1;
        for (int j = open; j < s.length(); j++) {
            char c = s.charAt(j);
            if (round ? c == '(' || c == '（' : c == o) depth++;
            else if (round ? c == ')' || c == '）' : c == want) {
                if (first < 0) first = j;
                if (--depth == 0) return j;
            }
        }
        return first;
    }

    /** 括号里的内容拆开：去掉里面套着的括号后剩下的放进 top，套着的放进 nested */
    static void split(String in, List<String> top, List<String> nested) {
        String rest = in;
        for (Matcher m = INNER.matcher(rest); m.find(); m = INNER.matcher(rest)) {
            nested.add(m.group(1).trim());
            rest = rest.substring(0, m.start()) + " " + rest.substring(m.end());
        }
        rest = rest.replaceAll("\\s{2,}", " ").trim();
        if (!rest.isEmpty()) top.add(rest);
    }

    /**
     * 歌名下面的小字：先译名，再 feat.，最后版本等说明。
     * 和歌手栏重复的 feat. 不要；套在译名里的 feat.、版本（把前面的又翻译一遍）前面已经有了就不要。
     */
    static String below(List<String> top, List<String> nested, String singers) {
        List<String> names = new ArrayList<>(), guests = new ArrayList<>();
        List<String> all = new ArrayList<>(top);
        all.addAll(nested);
        for (String s : all) {
            if (JaName.isGuest(s) || singers != null && JaName.allIn(s, singers)) guests.add(s);
            else if (!s.isEmpty() && !SongName.isVersion(s) && !names.contains(s)) names.add(s);
        }
        if (!guests.isEmpty()) { // 后面的都是前面那个的翻译
            String g = guests.get(0);
            if (singers == null || !JaName.allIn(g, singers)) names.add(g.replaceFirst("^[+＋]\\s*(?=\\S)", ""));
        }
        names.addAll(versions(top, nested));
        return String.join(" · ", names);
    }

    /** 版本等说明；把前面的又翻译一遍的不要：English Ver. 后面的 英文版 */
    static List<String> versions(List<String> top, List<String> nested) {
        List<String> out = new ArrayList<>();
        for (String s : top) if (!JaName.isGuest(s) && SongName.isVersion(s) && !repeats(s, out)) out.add(s);
        if (out.isEmpty()) for (String s : nested) if (!JaName.isGuest(s) && SongName.isVersion(s) && !repeats(s, out)) out.add(s);
        return out;
    }

    private static final String[][] SAME = {{"英文|英语", "english"}, {"日文|日语", "japanese|日本語"}, {"中文|国语", "chinese|中国語"}, {"韩文|韩语", "korean|韓国語"},
            {"现场", "live|ライブ"}, {"伴奏|纯音乐", "inst|off ?vocal|karaoke"}, {"翻唱", "cover|カバー"}, {"电视|TV", "\\btv\\b"}, {"钢琴", "piano|ピアノ"}, {"完整", "\\bfull\\b"}};

    private static boolean repeats(String s, List<String> before) {
        if (before.contains(s)) return true;
        if (!Kana.hasKanji(s) || Kana.hasKana(s)) return false;
        for (String[] w : SAME) if (Pattern.compile(w[0]).matcher(s).find())
            for (String b : before) if (Pattern.compile("(?i)" + w[1]).matcher(b).find()) return true;
        return false;
    }
}
