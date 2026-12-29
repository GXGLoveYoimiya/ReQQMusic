package com.gxgloveyoimiya.reqqmusic;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * QQ音乐 用简体写的日本歌手名换回日文写法：菅田将晖 (すだ まさき) → 菅田将暉。
 * 只换后面带平假名读音的（说明是日本人），中文歌手不受影响。
 */
final class JaName {
    private static final Pattern NAMED = Pattern.compile("([^/、,()（）]+?)(\\s*[(（])([ぁ-ゖー 　・]+)[)）]");

    /** 简体字 → 日文写法（常用的排第一个），和反过来的 */
    private static Map<Character, String> toJa;
    private static Map<Character, Character> toHans;
    /** 名单里的全名、姓、名：简体写法 + 读音 → 日文写法 */
    private static Map<String, String> known;

    private JaName() {
    }

    /** 整个歌手栏：把其中带读音的简体名字换成日文写法，其余原样 */
    static String convert(String singers) {
        if (singers == null || singers.indexOf('(') < 0 && singers.indexOf('（') < 0) return singers;
        Matcher m = NAMED.matcher(singers);
        StringBuilder out = new StringBuilder();
        int at = 0;
        while (m.find()) {
            String n = m.group(1);
            if (!Kana.hasChineseOnly(n) || Kana.hasKana(n)) continue;
            String t = n.trim();
            int st = m.start(1) + n.indexOf(t);
            out.append(singers, at, st).append(name(t, m.group(3)));
            at = st + t.length();
        }
        return at == 0 ? singers : out.append(singers, at, singers.length()).toString();
    }

    /** 一个简体名字的日文写法：先按名单（泽野弘之 → 澤野弘之），再按姓和名，最后逐字换；有字换不了就保持原样 */
    static String name(String hans, String reading) {
        load();
        String[] rp = Kana.toHiragana(reading).trim().split("[ 　・]+");
        String key = fold(hans);
        String hit = known.get(key + "|" + String.join("", rp));
        if (hit != null) return hit;
        for (int k = 1; rp.length == 2 && k < key.length(); k++) { // 名字正式写成假名的：滨崎步 → 浜崎あゆみ
            hit = known.get("K" + key.substring(0, k) + "|" + rp[0] + rp[1]);
            if (hit != null) return hit;
        }
        StringBuilder b = new StringBuilder(hans.length());
        for (int i = 0; i < hans.length(); i++) {
            String j = toJa.get(hans.charAt(i));
            b.append(j != null ? j.charAt(0) : hans.charAt(i));
        }
        if (rp.length == 2) {
            for (int k = 1; k < hans.length(); k++) {
                String f = known.get("F" + key.substring(0, k) + "|" + rp[0]), g = known.get("G" + key.substring(k) + "|" + rp[1]);
                if (f != null) b.replace(0, k, f);
                if (g != null) b.replace(k, hans.length(), g);
            }
        }
        String r = b.toString();
        return Kana.hasChineseOnly(r) ? hans : r;
    }

    private static final Pattern GUEST = Pattern.compile("^(?:[+＋]|(?i:feat|fear|ft|featuring|with)(?:\\.|(?=\\s)))\\s*"); // fear.：QQ音乐 里的错字

    /** 是不是客串说明：+菅田将暉、feat. 幾田りら */
    static boolean isGuest(String note) { return GUEST.matcher(note.trim()).find(); }

    /** 歌名后面的说明（+菅田将暉、feat. 幾田りら）里的人是不是全都在歌手栏里。简体、日文写法算同一个 */
    static boolean allIn(String note, String singers) {
        load();
        java.util.Set<String> who = new java.util.HashSet<>();
        for (String s : (singers + "/" + convert(singers)).split("[/、]")) {
            who.add(plain(s));
            int b = Math.max(s.indexOf('('), s.indexOf('（'));
            if (b > 0) { // 米津玄師 (よねづ けんし)：名字和括号里的都算
                who.add(plain(s.substring(0, b)));
                who.add(plain(s.substring(b + 1).replaceAll("[)）]\\s*$", "")));
            }
        }
        who.remove("");
        String n = GUEST.matcher(note.trim()).replaceFirst("");
        if (who.contains(plain(n))) return true;
        boolean any = false;
        for (String s : n.split("[/、,，&＆×+＋]")) {
            if (plain(s).isEmpty()) continue;
            if (!who.contains(plain(s))) return false;
            any = true;
        }
        return any;
    }

    private static String plain(String s) {
        return fold(java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC).replaceAll("[\\s。.]+", "")) // P丸様｡ = P丸様。
                .toLowerCase(java.util.Locale.ROOT);
    }

    /** 都换成简体、“々”换成前一个字，用来比较（水樹奈々 → 水树奈奈） */
    private static String fold(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '々' && i > 0) { b.append(b.charAt(i - 1)); continue; }
            Character h = toHans.get(c);
            b.append(h != null ? h : c);
        }
        return b.toString();
    }

    static synchronized void load() {
        if (known != null) return;
        Map<Character, String> ja = new HashMap<>();
        Map<Character, Character> hs = new HashMap<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(Furigana.open("com/gxgloveyoimiya/reqqmusic/hans2ja.txt"), StandardCharsets.UTF_8))) {
            for (String l; (l = r.readLine()) != null; ) {
                if (l.length() < 2) continue;
                ja.put(l.charAt(0), l.substring(1));
                for (int i = 1; i < l.length(); i++) hs.putIfAbsent(l.charAt(i), l.charAt(0));
            }
        } catch (Exception ignored) {
        }
        toJa = ja;
        toHans = hs;
        Map<String, String> k = new HashMap<>();
        for (Map.Entry<String, String> e : Furigana.names().entrySet()) {
            String[] p = e.getValue().split("\t");
            if (p.length < 2) continue;
            String rd = Kana.toHiragana(p[1]);
            k.putIfAbsent(fold(e.getKey()) + "|" + rd.replace(" ", ""), e.getKey());
            String[] s = p[0].split(" "), r = rd.split(" ");
            if (s.length != 2 || r.length != 2) continue;
            k.putIfAbsent("F" + fold(s[0]) + "|" + r[0], s[0]);
            if (!Kana.hasKanji(s[1])) k.putIfAbsent("K" + fold(s[0]) + "|" + r[0] + r[1], e.getKey());
            k.putIfAbsent("G" + fold(s[1]) + "|" + r[1], s[1]);
        }
        known = k;
    }
}
