package com.gxgloveyoimiya.reqqmusic;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 歌名里有几种语言的名字时，按“歌名语言”设置挑一个（播放页的大字、播放控件） */
final class SongName {
    /** 设置值：跟随歌曲语言 / 中文 / 日文 / 英文（外文） */
    static final int FOLLOW = 0, ZH = 1, JA = 2, EN = 3;
    private static final int KO = 4, FOREIGN = 5, NONE = -1;

    private static final Pattern FEAT = Pattern.compile("\\s+(?i:feat\\.|ft\\.|featuring)\\s*(?=\\S)");
    private static final Pattern GUEST = Pattern.compile("^(?:[+＋]|(?i:feat|ft|featuring|with)\\b).*");
    /** 括号里是这些的是说明，不是歌名 */
    private static final Pattern REMARK = Pattern.compile("^(?:中文|英文|日文|韩文|国语|粤语|日语|英语|韩语)$|原声|独唱|合唱|加速|降调|升调|片段|安可|节选|完整|男声|女声|清唱|钢琴|吉他|管弦|低音|慢速|序曲|昼间|夜间"
            + "|(?i:first take|1st take|sped up|slowed|reverb|reprise|unplugged|orchestra|extended|radio edit|\\b(?:part|pt)\\b\\.? ?\\d)|^(?:19|20)\\d\\d$");
    /** 出处、制作说明（电视剧《…》主题曲、CV、Prod.）：占地方又分不出版本，不显示 */
    private static final Pattern SOURCE = Pattern.compile("(?i)主题曲|插曲|片头|片尾|电视剧|动画|映画|主題歌|挿入歌|オープニング|エンディング|\\bop\\b|\\bed\\b|theme|\\bfrom\\b|\\bcv\\b|\\bprod\\b");
    /** 说明里夹着的客串：Live feat. X → Live */
    private static final Pattern WITH = Pattern.compile("\\s*\\b(?i:feat|ft|featuring)\\b.*");
    private static final Pattern LATIN = Pattern.compile("\\p{IsLatin}"), HANGUL = Pattern.compile("\\p{IsHangul}");

    private SongName() {
    }

    /**
     * mode：设置值；song：QQ音乐 的语种（0 国语、1 粤语、2 闽南语、3 日语、4 韩语、5 英语、6 法语、7、8 其他，9 纯音乐，10 以上是别的外语）。
     * 没有想要的那种语言的名字时，显示原名；跟随歌曲语言时，唱外语的歌原名是中文的改用外文名（挪德卡莱 Nod-Krai：专有名词，《原神》的地名；歌是用外语唱的）。纯音乐没有演唱语言：中外文对照的显示中文，其余显示原名。
     */
    static String pick(String name, String singer, int mode, int song) {
        return name == null ? null : pickName(name, singer, mode, song) + remarks(name);
    }

    /**
     * 歌名后面括号里的版本等说明，原样接在选出的歌名后面：原色 和 原色 (1st Take Ver.) 要分得出来。
     * 翻译、读音、feat.、出处都不要：控件上放不下，对分辨版本也没用。
     */
    private static String remarks(String name) {
        List<String> top = new ArrayList<>(), nested = new ArrayList<>();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            int close = c == '(' || c == '（' ? Brackets.close(name, i) : -1;
            if (close < 0) continue;
            if (i > 0) Brackets.split(name.substring(i + 1, close), top, nested);
            i = close;
        }
        StringBuilder out = new StringBuilder();
        for (String in : Brackets.versions(top, nested)) {
            if (SOURCE.matcher(in).find() && !in.contains("版") && !in.toLowerCase(java.util.Locale.ROOT).contains("ver")) continue;
            out.append(" (").append(WITH.matcher(in).replaceFirst("")).append(')');
        }
        return out.toString();
    }

    /** 是版本、出处等说明，不是译名（要先排除 feat.） */
    static boolean isVersion(String in) {
        return LyricTitle.NOTE.matcher(in).find() || REMARK.matcher(in).find();
    }

    /** 只要歌名，不带版本说明 */
    static String pickName(String name, String singer, int mode, int song) {
        String plain = original(name, singer);
        int want = mode != FOLLOW ? mode : song >= 0 && song <= 2 ? ZH : song == 3 ? JA : song == 4 ? KO : song == 5 || song == 6 || song >= 10 ? EN : song == 7 || song == 8 ? FOREIGN : NONE;
        if (want == NONE) return plain;
        StringBuilder outer = new StringBuilder();
        List<String> all = new ArrayList<>();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            int close = -1;
            if (c == '(' || c == '（') close = Brackets.close(name, i);
            if (close < 0) { outer.append(c); continue; }
            String in = Brackets.INNER.matcher(name.substring(i + 1, close)).replaceAll("").trim();
            if (!in.isEmpty() && !LyricTitle.NOTE.matcher(in).find() && !REMARK.matcher(in).find() && !GUEST.matcher(in).matches() && !JaName.isGuest(in)
                    && !(singer != null && JaName.allIn(in, singer))) all.add(in);
            i = close;
        }
        String main = noGuest(outer.toString().replaceAll("\\s{2,}", " ").trim());
        String[] two = Bilingual.split(main, singer);
        if (two != null) {
            all.add(0, two[0].trim());
            all.add(1, two[1].trim());
        } else if (!main.isEmpty()) {
            all.add(0, main);
        }
        if (mode == FOLLOW && song >= 6 && song != 9) { // 法语等外语歌，英文名和那种语言的名字都有：My Curse, My Fate (Destin et malédiction)
            String own = notEnglish(all);
            if (own != null) return own;
        }
        if (two == null && !main.isEmpty() && langOf(main, song == 3) == want) return main;
        for (String s : all) if (langOf(s, song == 3 && s.equals(main)) == want) return s;
        if (mode == FOLLOW && want != ZH && langOf(plain, song == 3) == ZH)
            for (String s : all) if (!isChinese(s) && langOf(s, false) != NONE) return s;
        return plain;
    }

    /** 英语以外的外语才有的常用词（die、son 这类英语里也有的不收），和省音写法 l'、d'、qu' */
    private static final Pattern FOREIGN_WORD = Pattern.compile("(?i)(?<![\\p{L}'’])(?:(?:et|le|la|les|un|une|des|du|de|au|aux|mon|ma|mes|ta|tes|ses|je|tu|il|est|sur|dans|pour|avec|sans|que|qui"
            + "|el|los|las|del|y|mi|con|por|para|una|uno|lo|gli|della|di|che|sono|non|per"
            + "|der|das|dem|den|ein|eine|und|ich|du|nicht|mein|meine|ist|von|im|zu|o|os|da|do|dos|em|meu|minha|ad|ex|cum|sub)(?![\\p{L}'’])|(?:l|d|j|qu)['’]\\p{L})");
    private static final Pattern ENGLISH_WORD = Pattern.compile("(?i)(?<![\\p{L}'’])(?:the|of|my|your|our|and|to|in|is|are|you|we|for|with|from|this|that|it|i|at|be)(?![\\p{L}])");
    /** 带变音符号的拉丁字母，或俄文、希腊文这类别的字母 */
    private static final Pattern FOREIGN_LETTER = Pattern.compile("[\\p{IsLatin}&&[^A-Za-zＡ-Ｚａ-ｚ]]|\\p{IsCyrillic}|\\p{IsGreek}");

    /** 排在最前的外文名不像外语（是英文名）、后面又有明显是外语的名字时，返回那个外语名；否则返回 null */
    private static String notEnglish(List<String> all) {
        boolean english = false;
        for (String s : all) {
            if (Kana.hasKanji(s) || Kana.hasKana(s) || HANGUL.matcher(s).find()) continue;
            boolean foreign = FOREIGN_LETTER.matcher(s).find() || FOREIGN_WORD.matcher(s).find() && !ENGLISH_WORD.matcher(s).find();
            if (foreign) return english ? s : null;
            english = true;
        }
        return null;
    }

    static boolean isChinese(String s) { return langOf(s, false) == ZH; }

    /** 原名：去掉括号；中外文写在一起的留中文 */
    private static String original(String name, String singer) {
        String s = LyricTitle.trimNotes(name);
        String[] two = Bilingual.split(s, singer);
        return noGuest(two != null ? two[0].trim() : s);
    }

    /** 去掉没加括号的 feat. */
    private static String noGuest(String s) {
        Matcher f = FEAT.matcher(s);
        return f.find() && f.start() > 0 ? s.substring(0, f.start()).trim() : s;
    }

    /** japanese：日语歌的歌名只有汉字时算日文（残響散歌），除非带简体字 */
    private static int langOf(String s, boolean japanese) {
        Matcher f = FEAT.matcher(s);
        if (f.find() && f.start() > 0) s = s.substring(0, f.start());
        if (Kana.hasKana(s)) return JA;
        if (HANGUL.matcher(s).find()) return KO;
        if (Kana.hasKanji(s)) return japanese && !Kana.chineseText(s) ? JA : ZH;
        return LATIN.matcher(s).find() ? EN : NONE;
    }
}
