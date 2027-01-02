package com.gxgloveyoimiya.reqqmusic;

import com.atilika.kuromoji.unidic.Token;
import com.atilika.kuromoji.unidic.Tokenizer;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 振假名引擎：Kuromoji(IPADIC) 结合上下文分词得到读音，再拆出送り仮名，
 * 只给汉字部分标注。若有该歌曲的罗马音歌词，则用它校正汉字读音（得到歌手实际唱法）。
 */
public final class Furigana {

    /** 一段注音：text[start,end) 上方标注 reading（平假名）。 */
    public static final class Ruby {
        public final int start, end;
        public final String reading;
        /** 合并成一个词的注音原来的各段（折行把词切开时退回用各段）；没合并过为 null。 */
        public final List<Ruby> parts;

        Ruby(int start, int end, String reading) {
            this(start, end, reading, null);
        }

        Ruby(int start, int end, String reading, List<Ruby> parts) {
            this.start = start;
            this.end = end;
            this.reading = reading;
            this.parts = parts;
        }

        @Override
        public String toString() {
            return start + "-" + end + ":" + reading;
        }
    }

    private static volatile Tokenizer tokenizer;
    /** 罗马音整句对不上的次数（只在后台单线程里用，供日志统计）。 */
    static int romaMismatch;

    private Furigana() {}

    /** 模块 APK 路径（由 Hook.initZygote 设置），类加载器读不到资源时直接从 APK 里读。 */
    public static volatile String modulePath;
    private static java.util.zip.ZipFile apk;

    /**
     * 进程一启动就打开模块 APK 并一直不关：之后模块被更新（旧 APK 被删）或模块 App 被停掉，
     * 已打开的文件照样能读，词典、读音表在宿主重启前都不受影响。
     */
    static synchronized void pinApk() {
        if (apk != null || modulePath == null) return;
        try {
            apk = new java.util.zip.ZipFile(modulePath);
        } catch (Throwable t) {
            android.util.Log.w(Hook.TAG, "打开模块 APK 失败: " + t);
        }
    }

    static synchronized InputStream open(String path) throws java.io.IOException {
        if (apk != null) {
            java.util.zip.ZipEntry e = apk.getEntry(path);
            if (e != null) return new java.io.BufferedInputStream(apk.getInputStream(e));
        }
        InputStream in = Furigana.class.getClassLoader().getResourceAsStream(path);
        if (in != null) return new java.io.BufferedInputStream(in);
        if (apk == null) {
            if (modulePath == null) throw new java.io.IOException("找不到资源且没有模块路径: " + path + " loader=" + Furigana.class.getClassLoader());
            apk = new java.util.zip.ZipFile(modulePath);
        }
        java.util.zip.ZipEntry e = apk.getEntry(path);
        if (e == null) throw new java.io.IOException("APK 里没有 " + path + " (" + modulePath + ")");
        return new java.io.BufferedInputStream(apk.getInputStream(e));
    }

    /** 歌词里常见的“当て字”读法（词典里没有）：注音纠错时列在候选的后面 */
    private static final Map<String, String[]> LYRIC_READINGS = new java.util.HashMap<>();
    static {
        String[][] t = {
            {"運命", "さだめ"}, {"宿命", "さだめ"}, {"本気", "まじ"}, {"宇宙", "そら"}, {"天空", "そら"}, {"地球", "ほし"},
            {"惑星", "ほし"}, {"未来", "あす"}, {"明日", "あす", "あした"}, {"永遠", "とわ"}, {"瞬間", "とき"}, {"時間", "とき"},
            {"時代", "とき"}, {"刹那", "とき"}, {"理由", "わけ"}, {"現在", "いま"}, {"今", "いま"}, {"強敵", "とも"}, {"友達", "とも"},
            {"故郷", "ふるさと"}, {"真実", "ほんとう", "まこと"}, {"本当", "ほんと"}, {"記憶", "おもいで"}, {"想い出", "おもいで"},
            {"心", "こころ"}, {"心臓", "こころ"}, {"夢", "ゆめ"}, {"世界", "せかい"},
            {"人生", "みち"}, {"道程", "みち"}, {"約束", "やくそく"},
            {"少女", "おとめ"}, {"乙女", "おとめ"}, {"女", "ひと"}, {"男", "ひと"}, {"貴方", "あなた"}, {"貴女", "あなた"},
            {"大人", "おとな"}, {"子供", "こども"}, {"一人", "ひとり"}, {"二人", "ふたり"}, {"景色", "けしき"}, {"日々", "ひび"},
            {"希望", "ひかり"}, {"光", "ひかり"}, {"闇", "やみ"}, {"孤独", "ひとり"}, {"終焉", "おわり"}, {"結末", "おわり"},
            {"未練", "みれん"}, {"感情", "こころ"}, {"言葉", "ことば"}, {"音", "おと"}, {"声", "こえ"}, {"涙", "なみだ"},
        };
        for (String[] r : t) LYRIC_READINGS.put(r[0], java.util.Arrays.copyOfRange(r, 1, r.length));
    }

    /**
     * 注音纠错用：词典里这几个字（line 的 [start, end)）可能的读音，平假名，常用的在前。
     * 先查正好是这几个字的词条，再查带上后面送假名的词条（染め → そ），最后单字词条拼起来。
     */
    static List<String> candidates(String line, int start, int end) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        try {
            com.atilika.kuromoji.trie.DoubleArrayTrie trie = trie();
            com.atilika.kuromoji.dict.TokenInfoDictionary dict = dict();
            String surf = line.substring(start, end);
            // 1. 正好是这几个字
            addReadings(trie, dict, surf, "", out);
            // 2. 带上后面的送假名（最多 4 个假名）
            int k = end;
            while (k < line.length() && k - end < 4 && Kana.isKana(line.charAt(k))) {
                k++;
                addReadings(trie, dict, line.substring(start, k), line.substring(end, k), out);
            }
            // JMdict 里的整词读音（乱破 → らっぱ）
            String word = wordReading(surf);
            if (word != null) for (String r : word.split("[,;/ ]")) if (!r.isEmpty()) out.add(Kana.toHiragana(r));
            // 3. 几个字查不到整词时：拆成词典里有的词，各词的读音互相搭配（花＋泡沫 → はなうたかた、はなほうまつ）
            if (end - start > 1 && out.isEmpty() && end - start <= 8) out.addAll(combine(trie, dict, surf));
        } catch (Throwable t) {
            android.util.Log.w(Hook.TAG, "注音纠错：查候选读音失败 " + t);
        }
        // 歌词常见的当て字读法放在词典读音后面
        String[] extra = LYRIC_READINGS.get(line.substring(start, end));
        List<String> l = new ArrayList<>(out);
        if (l.size() > 12) l = new ArrayList<>(l.subList(0, 12));
        if (extra != null) for (String e : extra) { String h = Kana.toHiragana(e); if (!l.contains(h)) l.add(h); }
        // 只选了一个字：这个字的全部读音都列出来
        if (end - start == 1) for (String r : charReadings(line, start)) if (!l.contains(r)) l.add(r);
        return l;
    }

    /** KANJIDIC2：每个汉字的音读、训读（训读去掉送假名），每行“字\t读音,读音” */
    private static final Table KANJI = new Table("com/gxgloveyoimiya/reqqmusic/kanji.txt");

    /**
     * 注音纠错用：line 第 i 个字单独的全部读音，平假名：词典里常用的在前，再是 KANJIDIC2 的音读、训读，
     * 和别的汉字相连时最后加上连浊（は → ば、ぱ）和促音（がく → がっ）的读法。
     */
    static List<String> charReadings(String line, int i) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        int k = i;
        while (k > 0 && line.charAt(k) == '々') k--; // 々 按它重复的那个字
        String c = String.valueOf(line.charAt(k));
        try {
            addReadings(trie(), dict(), c, "", out);
        } catch (Throwable t) {
            android.util.Log.w(Hook.TAG, "注音纠错：查单字读音失败 " + t);
        }
        String all = KANJI.get(c);
        if (all != null) java.util.Collections.addAll(out, all.split(","));
        boolean before = i > 0 && joins(line.charAt(i - 1)), after = i + 1 < line.length() && joins(line.charAt(i + 1));
        List<String> base = new ArrayList<>(out);
        if (before) for (String r : base) {
            int d = DAKU_FROM.indexOf(r.charAt(0)), h = "はひふへほ".indexOf(r.charAt(0));
            if (d >= 0) out.add(DAKU_TO.charAt(d) + r.substring(1));
            if (h >= 0) out.add("ぱぴぷぺぽ".charAt(h) + r.substring(1));
        }
        if (after) for (String r : base)
            if (r.length() > 1 && "つちくき".indexOf(r.charAt(r.length() - 1)) >= 0) out.add(r.substring(0, r.length() - 1) + "っ");
        return new ArrayList<>(out);
    }

    private static boolean joins(char c) {
        return c == '々' || Kana.isKanji(c);
    }

    /** 把整段读音 text 按每个字的读音 rows 切开，返回每个字的读音；切不开返回 null */
    static String[] splitByChar(String text, List<List<String>> rows) {
        String[] out = new String[rows.size()];
        return splitFrom(text, 0, rows, 0, out, new boolean[rows.size() + 1][text.length() + 1]) ? out : null;
    }

    private static boolean splitFrom(String s, int at, List<List<String>> rows, int i, String[] out, boolean[][] failed) {
        if (i == rows.size()) return at == s.length();
        if (failed[i][at]) return false;
        for (String r : rows.get(i)) {
            if (!s.startsWith(r, at)) continue;
            out[i] = r;
            if (splitFrom(s, at + r.length(), rows, i + 1, out, failed)) return true;
        }
        failed[i][at] = true;
        return false;
    }

    /** 一个词面在词典里的读音，常用的在前，最多 max 个（含歌词常见的当て字） */
    private static List<String> wordReadings(com.atilika.kuromoji.trie.DoubleArrayTrie trie, com.atilika.kuromoji.dict.TokenInfoDictionary dict, String w, int max) {
        java.util.LinkedHashSet<String> one = new java.util.LinkedHashSet<>();
        addReadings(trie, dict, w, "", one);
        List<String> l = new ArrayList<>(one);
        if (l.size() > max) l = new ArrayList<>(l.subList(0, max));
        String[] extra = w.length() > 1 && max > 1 ? LYRIC_READINGS.get(w) : null;
        if (extra != null) for (String e : extra) if (!l.contains(e)) l.add(e);
        return l;
    }

    /** 把词典里没有的词拆成词典里有的几段（段数最少的拆法，靠后的一段尽量长），各段读音搭配起来，最多 12 个 */
    private static List<String> combine(com.atilika.kuromoji.trie.DoubleArrayTrie trie, com.atilika.kuromoji.dict.TokenInfoDictionary dict, String w) {
        int n = w.length();
        int[] cnt = new int[n + 1], cut = new int[n + 1]; // cnt[i]：从 i 到结尾最少几段；cut[i]：第一段到哪里
        java.util.Arrays.fill(cnt, 1000);
        cnt[n] = 0;
        for (int i = n - 1; i >= 0; i--)
            for (int j = i + 1; j <= n; j++)
                if (cnt[j] + 1 < cnt[i] && !wordReadings(trie, dict, w.substring(i, j), 1).isEmpty()) { cnt[i] = cnt[j] + 1; cut[i] = j; }
        List<String> out = new ArrayList<>();
        if (cnt[0] >= 1000) return out;
        out.add("");
        for (int i = 0; i < n; i = cut[i]) {
            List<String> rs = wordReadings(trie, dict, w.substring(i, cut[i]), cut[i] - i > 1 ? 4 : 2), next = new ArrayList<>();
            for (String a : out) for (String r : rs) next.add(a + r);
            out = next.size() > 12 ? new ArrayList<>(next.subList(0, 12)) : next;
        }
        return out;
    }

    /** 四个字以上的汉字词拆成两个词，读音各标各的（線香花火 → 線香 せんこう、花火 はなび）；拆不开原样返回 */
    static List<Ruby> splitWords(String line, Ruby r) {
        List<Ruby> out = new ArrayList<>();
        String w = line.substring(r.start, r.end);
        try {
            if (w.length() >= 4 && allKanji(w)) for (int d = 0; d <= w.length() / 2; d++) for (int cut : new int[]{w.length() / 2 + d, w.length() / 2 - d}) {
                if (cut < 2 || w.length() - cut < 2) continue;
                for (String a : wordReadings(trie(), dict(), w.substring(0, cut), 6)) {
                    if (!r.reading.startsWith(a) || a.length() >= r.reading.length()) continue;
                    String rest = r.reading.substring(a.length());
                    for (String b : wordReadings(trie(), dict(), w.substring(cut), 6)) {
                        int k = b.isEmpty() ? -1 : DAKU_FROM.indexOf(b.charAt(0));
                        if (!rest.equals(b) && !(k >= 0 && rest.equals(DAKU_TO.charAt(k) + b.substring(1)))) continue;
                        out.add(new Ruby(r.start, r.start + cut, a));
                        out.add(new Ruby(r.start + cut, r.end, rest));
                        return out;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        out.add(r);
        return out;
    }

    /**
     * 从和罗马音对上的歌词里记下每个词唱的读音（泡沫 → うたかた、宇宙 → そら）。同一个词有几种唱法的不要；
     * 单个汉字读法太活，只收前后都不挨着汉字和送假名的。
     */
    static java.util.Map<String, String> sungWords(List<String> lines, java.util.Map<String, List<Ruby>> rubies) {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        for (String line : lines) {
            List<Ruby> rs = rubies.get(line);
            if (rs == null) continue;
            for (Ruby r : rs) {
                learn(line, r, m);
                if (r.parts != null) for (Ruby p : r.parts) if (p.end - p.start > 1) learn(line, p, m);
            }
        }
        m.values().removeIf(String::isEmpty);
        return m;
    }

    private static void learn(String line, Ruby r, java.util.Map<String, String> m) {
        if (r.start < 0 || r.end > line.length() || r.start >= r.end || r.reading.isEmpty()) return;
        String w = line.substring(r.start, r.end);
        if (!allKanji(w) || w.length() == 1 && !alone(line, r.start, r.end)) return;
        String old = m.get(w);
        m.put(w, old == null || old.equals(r.reading) ? r.reading : ""); // 空 = 有几种唱法
    }

    /** 这一段前面不是汉字，后面不是汉字也不是可能的送假名（助词除外） */
    private static boolean alone(String s, int a, int b) {
        if (a > 0 && Kana.isKanji(s.charAt(a - 1))) return false;
        return b >= s.length() || !Kana.isKanji(s.charAt(b)) && (!Kana.isKana(s.charAt(b)) || "のをにはがへとも".indexOf(s.charAt(b)) >= 0);
    }

    /** 歌名（line 的前 limit 个字）里的词，改用这首歌里唱的读音；拿不准的（只是更长的词的一部分、拆不开）不动 */
    static List<Ruby> withSung(String line, int limit, List<Ruby> in, java.util.Map<String, String> sung) {
        if (sung.isEmpty() || in.isEmpty()) return in;
        List<String> words = new ArrayList<>(sung.keySet());
        words.sort((x, y) -> y.length() - x.length());
        List<Ruby> out = new ArrayList<>(in);
        boolean[] used = new boolean[line.length()];
        for (String w : words) for (int at = line.indexOf(w); at >= 0 && at + w.length() <= limit; at = line.indexOf(w, at + 1)) {
            int a = at, b = at + w.length();
            boolean skip = w.length() == 1 && !alone(line, a, b);
            for (int i = a; i < b; i++) skip |= used[i];
            if (skip) continue;
            String rd = sung.get(w);
            int first = -1;
            boolean inside = true;
            StringBuilder cur = new StringBuilder(); // 现在标的读音
            for (int i = 0; i < out.size(); i++) {
                Ruby r = out.get(i);
                if (r.end <= a || r.start >= b) continue;
                if (first < 0) first = i;
                if (r.start < a || r.end > b) inside = false;
                cur.append(r.reading);
            }
            if (first < 0) continue;
            if (inside && cur.toString().equals(rd)) continue; // 读音本来就一样：保持分词
            if (inside) { // 正好是一个或几个词：整个换掉
                final int fa = a, fb = b;
                out.removeIf(r -> r.start >= fa && r.end <= fb);
                out.add(first, new Ruby(a, b, rd));
            } else { // 在一个更长的词里：这个词是由几段拼起来的，才换其中这一段
                Ruby r = out.get(first);
                if (r.start > a || r.end < b || r.parts == null) continue;
                StringBuilder all = new StringBuilder();
                List<Ruby> ps = new ArrayList<>();
                boolean hit = false;
                for (Ruby p : r.parts) {
                    Ruby q = p.start == a && p.end == b ? new Ruby(a, b, rd) : p;
                    if (q != p) hit = true;
                    ps.add(q);
                    all.append(q.reading);
                }
                if (!hit) continue;
                out.set(first, new Ruby(r.start, r.end, all.toString(), ps));
            }
            for (int i = a; i < b; i++) used[i] = true;
        }
        return out;
    }

    private static Object field(Object o, String name) throws Exception {
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static com.atilika.kuromoji.trie.DoubleArrayTrie trie() throws Exception {
        return (com.atilika.kuromoji.trie.DoubleArrayTrie) field(field(tokenizer(), "viterbiBuilder"), "trie");
    }

    private static com.atilika.kuromoji.dict.TokenInfoDictionary dict() throws Exception {
        return (com.atilika.kuromoji.dict.TokenInfoDictionary) field(field(tokenizer(), "viterbiBuilder"), "dictionary");
    }

    private static final String[] TAILS = {"く", "う", "る", "す", "つ", "む", "ぶ", "ぐ", "ぬ", "い", "き", "える", "ける", "める", "れる", "げる", "せる", "てる", "ねる", "べる", "じる", "しい"};
    private static final String DAKU_FROM = "かきくけこさしすせそたちつてとはひふへほ", DAKU_TO = "がぎぐげござじずぜぞだぢづでどばびぶべぼ";

    /**
     * 没有分段的整词注音（运命 うんめい、闇夜 やみよ）按每个字的词典读音拆到每个字上（う ん/め い 这种按字对齐），
     * 让注音纠错只改其中一个字、折行切开词时能保留其余字的注音。允许连浊（夜 よ→ぞ 不在内，只清→浊）、促音（学 がく→がっ）。
     * 熟字訓（今日 きょう）拆不开，保持不拆。
     */
    static List<Ruby> withCharParts(String line, List<Ruby> in) {
        List<Ruby> out = null;
        for (int i = 0; i < in.size(); i++) {
            Ruby r = in.get(i);
            if (r.parts != null || r.end - r.start < 2 || r.end > line.length() || r.reading.length() < r.end - r.start) continue;
            String surf = line.substring(r.start, r.end);
            if (!allKanji(surf)) continue;
            List<Ruby> ps;
            try {
                ps = splitByChar(surf, r.start, r.reading);
            } catch (Throwable t) {
                return in;
            }
            if (ps == null) ps = tableParts(surf, r.start, r.reading);
            if (ps == null) continue;
            if (out == null) out = new ArrayList<>(in);
            out.set(i, new Ruby(r.start, r.end, r.reading, ps));
        }
        return out == null ? in : out;
    }

    private static List<Ruby> tableParts(String surf, int base, String reading) {
        String lens = CHAR_PARTS.get(surf + Kana.toHiragana(reading));
        if (lens == null || lens.length() != surf.length()) return null;
        List<Ruby> ps = new ArrayList<>();
        int at = 0;
        for (int i = 0; i < lens.length(); i++) {
            int n = lens.charAt(i) - '0';
            if (n <= 0 || at + n > reading.length()) return null;
            ps.add(new Ruby(base + i, base + i + 1, reading.substring(at, at + n)));
            at += n;
        }
        return at == reading.length() ? ps : null;
    }

    private static List<Ruby> splitByChar(String surf, int base, String reading) throws Exception {
        int n = surf.length();
        List<List<String>> cand = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            char c = surf.charAt(i);
            java.util.LinkedHashSet<String> one = new java.util.LinkedHashSet<>();
            if (c == '々' && i > 0) one.addAll(cand.get(i - 1));
            else {
                addReadings(trie(), dict(), String.valueOf(c), "", one);
                // 动词、形容词的训读（付く つ、会う あ、好き す）：带上常见送假名查，去掉送假名
                for (String tail : TAILS) addReadings(trie(), dict(), c + tail, tail, one);
            }
            List<String> l = new ArrayList<>();
            for (String x : one) {
                if (x.isEmpty()) continue;
                l.add(x);
                int d = DAKU_FROM.indexOf(x.charAt(0));
                if (i > 0 && d >= 0) l.add(DAKU_TO.charAt(d) + x.substring(1));
                if (i > 0 && "はひふへほ".indexOf(x.charAt(0)) >= 0) l.add((char) (x.charAt(0) + 2) + x.substring(1)); // は→ぱ
                char last = x.charAt(x.length() - 1);
                if (i < n - 1 && x.length() >= 2 && "つくちき".indexOf(last) >= 0) l.add(x.substring(0, x.length() - 1) + "っ");
            }
            if (l.isEmpty()) return null;
            cand.add(l);
        }
        // 找出能拼成整词读音的切法；有好几种时取各字读音都更常用（排位和最小）的那种
        int[] best = dfs(reading, cand, 0, 0, new int[n], 0, new int[]{Integer.MAX_VALUE}, new int[1][]);
        if (best == null) return null;
        List<Ruby> ps = new ArrayList<>();
        int at = 0;
        for (int i = 0; i < n; i++) {
            ps.add(new Ruby(base + i, base + i + 1, reading.substring(at, best[i])));
            at = best[i];
        }
        return ps;
    }

    /** 这个读音像不像这个名字的：假名部分要对得上；全是汉字的，每个字都要有这样的读法 */
    static boolean nameFits(String n, String kana) {
        StringBuilder re = new StringBuilder();
        int kanaCount = 0;
        for (int i = 0; i < n.length(); ) {
            if (Kana.isKanji(n.charAt(i))) {
                int j = i;
                while (j < n.length() && Kana.isKanji(n.charAt(j))) j++;
                re.append("(.{").append(j - i).append(',').append((j - i) * 4).append("})");
                i = j;
            } else {
                if (!Kana.isKana(n.charAt(i))) return false;
                re.append(Pattern.quote(Kana.toHiragana(n.substring(i, i + 1))));
                kanaCount++;
                i++;
            }
        }
        if (!Pattern.matches(re.toString(), kana)) return false;
        if (kanaCount >= 2) return true;
        try {
            return kanaCount == 0 && splitByChar(n, 0, kana) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static int[] dfs(String reading, List<List<String>> cand, int i, int pos, int[] ends, int score, int[] bestScore, int[][] best) {
        if (i == cand.size()) {
            if (pos == reading.length() && score < bestScore[0]) { bestScore[0] = score; best[0] = ends.clone(); }
            return best[0];
        }
        List<String> l = cand.get(i);
        for (int k = 0; k < l.size(); k++) {
            String x = l.get(k);
            if (!reading.startsWith(x, pos)) continue;
            ends[i] = pos + x.length();
            dfs(reading, cand, i + 1, pos + x.length(), ends, score + k, bestScore, best);
        }
        return best[0];
    }

    /** 查一个词面的所有词条，读音去掉结尾的送假名 tail 后加进 out（按词条成本从低到高，常用的在前） */
    private static void addReadings(com.atilika.kuromoji.trie.DoubleArrayTrie trie, com.atilika.kuromoji.dict.TokenInfoDictionary dict,
                                    String key, String tail, java.util.Set<String> out) {
        int id = trie.lookup(key, 0, 0);
        if (id <= 0) return;
        int[] ids = dict.lookupWordIds(id);
        Integer[] order = new Integer[ids.length];
        for (int i = 0; i < ids.length; i++) order[i] = ids[i];
        java.util.Arrays.sort(order, (x, y) -> Integer.compare(dict.getWordCost(x), dict.getWordCost(y)));
        String kataTail = Kana.toKatakana(tail);
        for (int w : order) {
            // 特征下标：Token 的 getter 下标减 4（发音 13→9，词元读音 10→6，词元 11→7）
            String pron = dict.getFeature(w, 9), lemmaRd = dict.getFeature(w, 6), lemma = dict.getFeature(w, 7);
            String r = pron;
            if (r == null || r.equals("*") || r.isEmpty() || r.indexOf('ー') >= 0) {
                // 发音里有长音符（コー）时用词元读音（コウ），但只在词面就是原形时
                if (key.equals(lemma) && lemmaRd != null && !lemmaRd.equals("*")) r = lemmaRd;
                else if (r == null || r.equals("*") || r.isEmpty()) continue;
            }
            if (!kataTail.isEmpty()) {
                if (!r.endsWith(kataTail) || r.length() == kataTail.length()) continue;
                r = r.substring(0, r.length() - kataTail.length());
            }
            if (r.isEmpty() || r.indexOf('ー') >= 0) continue;
            out.add(Kana.toHiragana(r));
        }
    }

    /**
     * 词典文件也从一直开着的模块 APK 里读（默认是按类加载器找，模块更新后旧 APK 被删，
     * 词典空闲释放后再加载就会找不到）。字段按类型找，混淆后也对得上；失败就保留默认做法。
     */
    private static void pinResolver(Tokenizer.Builder b) {
        try {
            for (Class<?> c = b.getClass(); c != null; c = c.getSuperclass()) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (f.getType() != com.atilika.kuromoji.util.ResourceResolver.class) continue;
                    f.setAccessible(true);
                    final String dir = "com/atilika/kuromoji/unidic/";
                    final com.atilika.kuromoji.util.ResourceResolver orig = (com.atilika.kuromoji.util.ResourceResolver) f.get(b);
                    f.set(b, (com.atilika.kuromoji.util.ResourceResolver) name -> {
                        try {
                            return open(dir + name);
                        } catch (java.io.IOException e) {
                            if (orig != null) return orig.resolve(name);
                            throw e;
                        }
                    });
                    return;
                }
            }
        } catch (Throwable t) {
            android.util.Log.w(Hook.TAG, "词典改从模块 APK 读取失败: " + t);
        }
    }

    public static Tokenizer tokenizer() {
        Tokenizer t = tokenizer;
        if (t == null) {
            synchronized (Furigana.class) {
                t = tokenizer;
                if (t == null) {
                    // 不能用子类：loadDictionaries 按 getClass() 所在的包找词典
                    Tokenizer.Builder b = new Tokenizer.Builder();
                    pinResolver(b);
                    tokenizer = t = b.build();
                }
            }
        }
        return t;
    }

    /** 歌词里偏好的读法（有罗马音时仍会按罗马音校正）。表：resources 里的 override.txt，每行“词=读音”。 */
    static final java.util.Map<String, String> OVERRIDE = new java.util.HashMap<>();

    static {
        try (InputStream in = open("com/gxgloveyoimiya/reqqmusic/override.txt")) {
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
            for (String l; (l = r.readLine()) != null; ) {
                int eq = l.indexOf('=');
                if (eq > 0 && !l.startsWith("#")) OVERRIDE.put(l.substring(0, eq).trim(), Kana.toHiragana(l.substring(eq + 1).trim()));
            }
        } catch (Exception ignored) {
        }
    }

    // ---------- 词表（JMdict：全是汉字、两个字以上的词及读音），用来判断相邻的名词是不是一个复合词 ----------
    /** 按键排序的表（每行“键\t值”）：整张表存成一个字符串加每行起点，二分查找；不拆成 Map，省内存 */
    static final class Table {
        private final String path;
        private volatile String all;
        private volatile int[] at;

        Table(String path) {
            this.path = path;
        }

        /** 键对应的值；没有返回 null */
        String get(String key) {
            if (all == null) load();
            String a = all;
            int[] t = at;
            int lo = 0, hi = t.length - 1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1, st = t[mid], tab = a.indexOf('\t', st);
                int c = compare(a, st, tab, key);
                if (c == 0) {
                    int e = a.indexOf('\n', tab);
                    if (e > tab + 1 && a.charAt(e - 1) == '\r') e--; // 万一被转成 CRLF
                    return a.substring(tab + 1, e);
                }
                if (c < 0) lo = mid + 1; else hi = mid - 1;
            }
            return null;
        }

        private synchronized void load() {
            if (all != null) return;
            StringBuilder b = new StringBuilder();
            try (InputStream in = open(path)) {
                java.io.Reader r = new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8);
                char[] buf = new char[8192];
                for (int n; (n = r.read(buf)) > 0; ) b.append(buf, 0, n);
            } catch (Exception e) {
                b.setLength(0);
            }
            int lines = 0;
            for (int i = 0; i < b.length(); i++) if (b.charAt(i) == '\n') lines++;
            int[] a = new int[lines];
            for (int i = 0, k = 0, st = 0; i < b.length(); i++)
                if (b.charAt(i) == '\n') { a[k++] = st; st = i + 1; }
            at = a;
            all = b.toString();
        }
    }

    /** JMdict：全是汉字、两个字以上的词及读音（每行“词\t读音”），用来判断相邻的名词是不是一个复合词 */
    private static final Table WORDS = new Table("com/gxgloveyoimiya/reqqmusic/words.txt");

    /** 词表里这个词的读音（平假名）；不是词表里的词返回 null。 */
    static String wordReading(String w) {
        return WORDS.get(w);
    }

    /**
     * JmdictFurigana：词典读音拆不开的词（中継 ちゅう+けい 等），每行“词面+整词读音\t每个字读音的长度”。
     * 只收了 withCharParts 自己拆不开的词；能拆开的结果和它一致。
     */
    private static final Table CHAR_PARTS = new Table("com/gxgloveyoimiya/reqqmusic/charparts.txt");

    /** all[from,to) 与 w 按字符比较（词表按 Unicode 码位排序，全是 BMP 汉字，和 String.compareTo 一致） */
    private static int compare(String all, int from, int to, String w) {
        int n = Math.min(to - from, w.length());
        for (int i = 0; i < n; i++) {
            int d = all.charAt(from + i) - w.charAt(i);
            if (d != 0) return d;
        }
        return (to - from) - w.length();
    }

    /**
     * 词被折行切开时，每一半用的分段读音，要和整词读音对得上：
     * 整词读音就是各段拼起来的，照用；只在一段里不同（連濁 こと→ごと），把那一段改成整词里的读法；
     * 整个不同（熟字訓 今日 きょう，分段是 こん+にち），返回 null，不能拆开标。
     */
    static List<Ruby> alignedParts(Ruby r) {
        if (r.parts == null || r.parts.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (Ruby p : r.parts) sb.append(p.reading);
        String a = sb.toString(), d = r.reading;
        if (a.equals(d)) return r.parts;
        int pre = 0, max = Math.min(a.length(), d.length());
        while (pre < max && a.charAt(pre) == d.charAt(pre)) pre++;
        int suf = 0;
        while (suf < max - pre && a.charAt(a.length() - 1 - suf) == d.charAt(d.length() - 1 - suf)) suf++;
        int from = pre, to = a.length() - suf; // a 里不同的部分 [from, to)，对应 d 里 [from, d.length() - suf)
        int at = 0, hit = -1;
        for (int k = 0; k < r.parts.size(); k++) {
            int len = r.parts.get(k).reading.length();
            boolean inside = to > from ? (from >= at && to <= at + len) : (from >= at && from <= at + len);
            if (inside) { hit = k; break; }
            at += len;
        }
        if (hit < 0) return null;
        Ruby p = r.parts.get(hit);
        int ps = 0;
        for (int k = 0; k < hit; k++) ps += r.parts.get(k).reading.length();
        String nr = a.substring(ps, from) + d.substring(from, d.length() - suf) + a.substring(to, ps + p.reading.length());
        if (nr.isEmpty()) return null;
        List<Ruby> out = new ArrayList<>(r.parts);
        out.set(hit, new Ruby(p.start, p.end, nr));
        return out;
    }

    static boolean onePartDiffers(Ruby r, String d) {
        String a = r.reading;
        if (r.parts == null) return false;
        int pre = 0, max = Math.min(a.length(), d.length());
        while (pre < max && a.charAt(pre) == d.charAt(pre)) pre++;
        int suf = 0;
        while (suf < max - pre && a.charAt(a.length() - 1 - suf) == d.charAt(d.length() - 1 - suf)) suf++;
        int from = pre, to = a.length() - suf; // a 里不同的部分 [from, to)
        int at = 0, first = -1, last = -1;
        for (int k = 0; k < r.parts.size(); k++) {
            int len = r.parts.get(k).reading.length();
            if (first < 0 && from < at + len) first = k;
            if (to - 1 < at + len && last < 0) last = k;
            at += len;
        }
        if (at != a.length()) return false;
        if (to <= from) return true; // 只是多出几个假名（插入在一处）
        return first >= 0 && first == last;
    }

    // ---------- 艺人名单（日文维基百科：歌手/声优/作词作曲/乐队等词条名及其读音） ----------
    private static volatile java.util.Map<String, String> names;
    private static volatile int nameMax;

    static java.util.Map<String, String> names() {
        java.util.Map<String, String> m = names;
        if (m != null) return m;
        synchronized (Furigana.class) {
            if (names != null) return names;
            m = new java.util.concurrent.ConcurrentHashMap<>();
            int max = 0;
            try (InputStream in = open("com/gxgloveyoimiya/reqqmusic/names.txt")) {
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
                for (String l; (l = r.readLine()) != null; ) {
                    int t = l.indexOf('\t');
                    if (t <= 0) continue;
                    m.put(l.substring(0, t), l.substring(t + 1)); // 值：“带空格的写法\t带空格的读音”
                    max = Math.max(max, t);
                }
            } catch (Exception ignored) {
            }
            nameMax = max;
            return names = m;
        }
    }

    /** 加入一个现场查到的名字（key 不含空格；value 同名单格式：“带空格的写法\t带空格的读音”）。 */
    public static void addName(String key, String value) {
        names().put(key, value);
        if (Kana.hasKana(key)) translated.clear(); // 查到了日文原名：重新判断哪些是译名
        if (!Kana.hasKana(key)) online.add(key);
        synchronized (Furigana.class) {
            nameMax = Math.max(nameMax, key.length());
        }
    }

    /** 联网查到的、没有假名的名字 */
    private static final java.util.Set<String> online = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final Map<String, Boolean> translated = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 是不是中文译名：联网查到的纯汉字名字，另有读音相同、开头汉字也相同、带假名的日文写法
     * （初音未来 和 初音ミク）。译名不标日语读音。自带名单里的都是日文写法，不算。
     */
    static boolean isTranslatedName(String n) {
        if (!online.contains(n)) return false;
        return translated.computeIfAbsent(n, k -> {
            String rd = nameReading(names().get(k));
            for (Map.Entry<String, String> e : names().entrySet()) {
                String o = e.getKey();
                if (o.charAt(0) == k.charAt(0) && Kana.hasKana(o) && nameReading(e.getValue()).equals(rd)) return true;
            }
            return false;
        });
    }

    private static String nameReading(String v) {
        return Kana.toHiragana(v.substring(v.indexOf('\t') + 1).replace(" ", ""));
    }

    public static boolean knowsName(String key) {
        return names().containsKey(key);
    }

    /** 在 [from,to) 里按名单找人名（最长匹配），返回这些名字里汉字部分的注音；spans 收集每个名字的范围。 */
    public static List<Ruby> nameRubies(String line, int from, int to, List<int[]> spans) {
        java.util.Map<String, String> m = names();
        List<Ruby> out = new ArrayList<>();
        int i = from;
        while (i < to) {
            int hit = 0;
            for (int len = Math.min(nameMax, to - i); len >= 2; len--) {
                String sub = line.substring(i, i + len);
                if (Kana.hasKanji(sub) && m.containsKey(sub)) {
                    // 名字前后紧挨着汉字时可能只是长词的一部分，不算
                    boolean glued = (i > 0 && Kana.isKanji(line.charAt(i - 1))) || (i + len < line.length() && Kana.isKanji(line.charAt(i + len)));
                    if (glued) continue;
                    if (isTranslatedName(sub)) { // 中文译名：不标
                        if (spans != null) spans.add(new int[]{i, i + len});
                        hit = len;
                        break;
                    }
                    String[] v = m.get(sub).split("\t");
                    String[] sp = v[0].split(" "), rp = v.length > 1 ? v[1].split(" ") : new String[]{v[0]};
                    if (v.length > 1 && sp.length == rp.length) {
                        // 姓、名分开对齐：米津 玄師 / よねづ けんし
                        int o = i;
                        for (int q = 0; q < sp.length; q++) {
                            split(sp[q], Kana.toHiragana(rp[q]), o, out);
                            o += sp[q].length();
                        }
                    } else if (sp.length == 1 && rp.length == 2) splitName(sub, Kana.toHiragana(rp[0]), Kana.toHiragana(rp[1]), i, out);
                    else split(sub, Kana.toHiragana(String.join("", rp)), i, out);
                    if (spans != null) spans.add(new int[]{i, i + len});
                    hit = len;
                    break;
                }
            }
            i += hit > 0 ? hit : 1;
        }
        return out;
    }

    /** 读音里用空格分开了姓和名的（なかしま みか），名字也拆成姓、名两段，各标各的 */
    static List<Ruby> splitNames(String text, List<Ruby> in) {
        List<Ruby> out = new ArrayList<>();
        for (Ruby r : in) {
            String[] rp = r.reading.split(" ");
            if (rp.length == 2 && r.end <= text.length()) splitName(text.substring(r.start, r.end), Kana.toHiragana(rp[0]), Kana.toHiragana(rp[1]), r.start, out);
            else out.add(new Ruby(r.start, r.end, r.reading.replace(" ", "")));
        }
        return out;
    }

    /** 没分开写的名字（中島美嘉）按分开的读音（なかしま、みか）找姓和名的分界；看不出来的整个标 */
    private static void splitName(String name, String family, String given, int offset, List<Ruby> out) {
        int best = -1, score = 0;
        for (int k = 1; k < name.length(); k++) {
            int a = fits(name.substring(0, k), family, true), b = fits(name.substring(k), given, false);
            if (a < 0 || b < 0) continue;
            int s = a + b;
            if (s > score) { score = s; best = k; }
        }
        if (best < 0 && name.length() == 4 && allKanji(name)) best = 2; // 当字读音查不到：四个字的名字绝大多数是两字姓
        if (best < 0) { split(name, family + given, offset, out); return; }
        split(name.substring(0, best), family, offset, out);
        split(name.substring(best), given, offset + best, out);
    }

    /** 这几个字能不能读成这样：3 名单里有这个姓，2 每个字的词典读音拼得出来，0 看不出来，-1 假名对不上 */
    private static int fits(String surf, String rd, boolean family) {
        List<Ruby> rs = new ArrayList<>();
        if (!Kana.hasKanji(surf)) return Kana.toHiragana(surf).equals(rd) ? 2 : -1;
        if (family && families().contains(surf + rd)) return 3;
        split(surf, rd, 0, rs);
        if (rs.isEmpty()) return -1;
        try {
            for (Ruby r : rs) {
                String s = surf.substring(r.start, r.end);
                if (!allKanji(s)) return -1;
                if (splitByChar(s, 0, r.reading) == null) return 0;
            }
            return 2;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static volatile java.util.Set<String> families;

    /** 名单里出现过的姓：“中島なかしま” */
    private static java.util.Set<String> families() {
        java.util.Set<String> f = families;
        if (f != null) return f;
        f = new java.util.HashSet<>();
        for (String v : names().values()) {
            String[] p = v.split("\t");
            if (p.length < 2) continue;
            String[] s = p[0].split(" "), r = p[1].split(" ");
            if (s.length == 2 && r.length == 2) f.add(s[0] + Kana.toHiragana(r[0]));
        }
        return families = f;
    }

    /**
     * 署名行的注音：人名按艺人名单（含联网查到的）标。名单里没有、但和假名连着写的单个汉字（黒うさP 的 黒）
     * 单独按词典读：这类名字是普通词拼成的，分词器整体切会切错（黒う → くろい）。全是汉字的名字不猜，等联网查。
     */
    static List<Ruby> creditRubies(String line) {
        List<Ruby> out = nameRubies(line, 0, line.length(), null);
        int c = Math.max(line.indexOf(':'), line.indexOf('：'));
        for (int i = c + 1; i < line.length(); i++) {
            if (!Kana.isKanji(line.charAt(i))) continue;
            boolean prevK = i > 0 && Kana.isKanji(line.charAt(i - 1)), nextK = i + 1 < line.length() && Kana.isKanji(line.charAt(i + 1));
            boolean nearKana = (i > 0 && Kana.isKana(line.charAt(i - 1))) || (i + 1 < line.length() && Kana.isKana(line.charAt(i + 1)));
            if (prevK || nextK || !nearKana) continue;
            boolean covered = false;
            for (Ruby r : out) if (r.start <= i && r.end > i) covered = true;
            if (covered) continue;
            List<Token> ts = tokenizer().tokenize(String.valueOf(line.charAt(i)));
            String rd = ts.size() == 1 ? reading(ts.get(0)) : null;
            if (rd != null && !rd.isEmpty() && !rd.equals("*")) out.add(new Ruby(i, i + 1, Kana.toHiragana(rd)));
        }
        out.sort((x, y) -> Integer.compare(x.start, y.start));
        return out;
    }

    /** 用完释放词典（UniDic 约占 150MB），下次用时重新加载。 */
    public static synchronized void release() {
        tokenizer = null;
    }

    /**
     * 词的假名读音。UniDic 的“发音”用长音符（キョー），“词元读音”是原形（ワラウ）：
     * 没活用的词直接用词元读音；活用的词用发音，其中的长音符按词元读音对应位置还原。
     */
    static String reading(Token t) {
        String pron = t.getPronunciation();
        String lemma = t.getLemmaReadingForm();
        if (pron == null || pron.equals("*") || pron.isEmpty()) return null;
        if (lemma == null || lemma.equals("*")) lemma = "";
        // 原形本身（飛べる 的词元是 飛ぶ，不能用）。但词元读音只是发音的开头一截时不用：
        // 三日 的“三”词元读音是 ミ（三つ 的词根），实际读 ミッ
        if (t.getSurface().equals(t.getLemma()) && !lemma.isEmpty()
                && !(pron.length() > lemma.length() && pron.startsWith(lemma))) return lemma;
        // “发音”按实际音写，づ/ぢ 写成 ズ/ジ（気づく → キズク）；词元读音里是 ヅ/ヂ 的位置改回来
        StringBuilder z = new StringBuilder(pron);
        for (int i = 0; i < z.length() && i < lemma.length(); i++) {
            if (z.charAt(i) == 'ズ' && lemma.charAt(i) == 'ヅ') z.setCharAt(i, 'ヅ');
            else if (z.charAt(i) == 'ジ' && lemma.charAt(i) == 'ヂ') z.setCharAt(i, 'ヂ');
        }
        pron = z.toString();
        if (pron.indexOf('ー') < 0) return pron;
        StringBuilder b = new StringBuilder(pron);
        // 先看词面：活用词尾/送假名（響い → ヒビー、言い → イー、遠ざけよう → トーザケヨー）从末尾对齐，
        // 词面上是假名的位置直接用词面的假名。必须在套词元读音之前，否则会被原形的假名顶掉（響い 成了 ヒビク）
        String sf = t.getSurface();
        int tail = b.length();
        for (int i = sf.length() - 1, j = b.length() - 1; i >= 0 && j >= 0 && Kana.isKana(sf.charAt(i)); i--, j--) {
            char k = Kana.toKatakana(sf.charAt(i));
            if (b.charAt(j) == 'ー' && k != 'ー') b.setCharAt(j, k);
            tail = j;
        }
        // 剩下的长音符在汉字读音里（遠 トー → トオ、映 エー → エイ）：按词元读音对应位置还原
        for (int i = 0; i < tail; i++)
            if (b.charAt(i) == 'ー' && i < lemma.length() && lemma.charAt(i) != 'ー') b.setCharAt(i, lemma.charAt(i));
        return b.toString();
    }

    /**
     * 作词/作曲等署名行（“词：xxx”“作曲 : xxx”“制作人 Producer：xxx”“出品 Produced by：xxx”）：
     * 冒号前是一小段没有假名的标签（中文职务后面常跟英文，所以放宽到 24 个字），且不全是数字（12:30 是时间）。
     */
    static boolean isCredit(String line) {
        int i = -1;
        for (int k = 0; k < Math.min(line.length(), 25); k++) {
            char c = line.charAt(k);
            if (c == ':' || c == '：') { i = k; break; }
        }
        if (i <= 0 || Kana.looksJapanese(line.substring(0, i))) return false;
        boolean label = false;
        for (int k = 0; k < i; k++) {
            char c = line.charAt(k);
            if ("、。，！？!?「」『』".indexOf(c) >= 0) return false; // 标签里不会有句读，有的是句子
            if (!Character.isDigit(c) && !Character.isWhitespace(c)) label = true;
        }
        return label;
    }

    /** 给一行歌词标注；romaji 为同一行的罗马音（没有则传 null）。不是日文时返回空列表。 */
    public static List<Ruby> annotate(String line, String romaji) {
        return annotate(line, romaji, false);
    }

    /** 没套用户修改（注音纠错）前的结果：用户恢复默认时用它重算，不用再跑一遍分词和罗马音校正 */
    static final Map<String, List<Ruby>> rawCache = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, List<Ruby>>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, List<Ruby>> e) { return size() > 600; }
    });

    /** japaneseSong：整首已判定为日文歌时，没有假名的纯汉字行也照样标。用户改过读音（注音纠错）的地方按用户的标。 */
    public static List<Ruby> annotate(String line, String romaji, boolean japaneseSong) {
        List<Ruby> r = annotateRaw(line, romaji, japaneseSong);
        if (!r.isEmpty()) r = withCharParts(Kana.widenDigits(line), r);
        if (!RubyFix.on || line == null) return r;
        rawCache.put(line, r);
        return RubyFix.apply(line, r);
    }

    /** 不套用户修改、不写 rawCache 的注音（统计用） */
    static List<Ruby> annotateRaw(String line, String romaji, boolean japaneseSong) {
        if (line == null || line.isEmpty() || !Kana.hasRubyTarget(line)) return Collections.emptyList();
        line = Kana.widenDigits(line); // 1人 → １人：逐字替换，注音位置不变
        if (isCredit(line)) return creditRubies(line); // 作词作曲行：只标人名
        if (!japaneseSong && !Kana.looksJapanese(line)) return Collections.emptyList();
        List<Ruby> rubies = new ArrayList<>();
        List<Token> tokens = tokenizer().tokenize(line);
        boolean handakuNext = false;
        for (int ti = 0; ti < tokens.size(); ti++) {
            Token t = tokens.get(ti);
            String surface = t.getSurface();
            if (!Kana.hasKanji(surface)) continue;
            String reading = OVERRIDE.containsKey(surface) ? OVERRIDE.get(surface) : contextReading(tokens, ti, reading(t));
            if (surface.equals("何時") && clockTime(line, t.getPosition())) reading = "ナンジ"; // 今何時
            if (reading == null || reading.equals("*") || reading.isEmpty()) {
                // 词典里没有读音的字（随 に → まにまに）：有罗马音时先占个空位，让罗马音对齐时把读音补出来；
                // 对不上就在下面去掉，照旧不标
                if (romaji != null && allKanji(surface)) rubies.add(new Ruby(t.getPosition(), t.getPosition() + surface.length(), ""));
                continue;
            }
            if (handakuNext) { reading = handaku(reading); handakuNext = false; }
            String so = sokuon(tokens, ti, reading);
            if (!so.equals(reading)) {
                // 促音后面的 は行 变半浊音：一歩 いっぽ、六本 ろっぽん、八百 はっぴゃく
                String nr = reading(tokens.get(ti + 1));
                handakuNext = nr != null && !nr.isEmpty() && "ハヒフヘホ".indexOf(nr.charAt(0)) >= 0;
                reading = so;
            }
            split(surface, Kana.toHiragana(reading), t.getPosition(), rubies);
        }
        Numbers.annotate(line, rubies); // 数字（１００回、２０２３年、４月；半角已换成全角）
        // 跨几个词的固定读法（三日月、世界中…）：词典会拆开逐个读错，整体替换
        List<int[]> fixedSpans = applyPhrases(line, rubies, tokens);
        if (romaji != null && !rubies.isEmpty()) {
            try {
                List<Ruby> fixed = correct(line, rubies, tokens, romaji);
                if (fixed != null) {
                    fixed.removeIf(r -> r.reading.isEmpty());
                    return byWord(fixed, tokens, line); // 整行和罗马音对上：每段读音都经过罗马音确认
                }
            } catch (Throwable ignored) {
            }
        }
        rubies.removeIf(r -> r.reading.isEmpty()); // 罗马音没补上的空位
        // 没有罗马音可核对时，分词“拼凑”出来的读音不可信（多是词典里没有的人名/生僻词），宁可不标：
        // 但若这段正好是艺人名单里的名字，就按名单里的实际读音标。
        List<int[]> bad = unreliableRuns(line, tokens);
        for (int[] f : fixedSpans) bad.removeIf(b -> f[0] <= b[0] && f[1] >= b[1]); // 固定读法覆盖的段是可信的
        if (bad.isEmpty()) return compounds(line, byWord(rubies, tokens, line));
        List<Ruby> out = new ArrayList<>();
        for (Ruby r : rubies) {
            boolean drop = false;
            for (int[] b : bad) if (r.start < b[1] && r.end > b[0]) { drop = true; break; }
            if (!drop) out.add(r);
        }
        List<int[]> named = new ArrayList<>();
        List<Ruby> nr = nameRubies(line, 0, line.length(), named);
        for (int k = 0; k < named.size(); k++) {
            int[] n = named.get(k);
            boolean covers = false;
            for (int[] b : bad) if (n[0] <= b[0] && n[1] >= b[1]) covers = true;
            if (!covers) continue;
            out.removeIf(r -> r.start < n[1] && r.end > n[0]);
            for (Ruby r : nr) if (r.start >= n[0] && r.end <= n[1]) out.add(r);
        }
        // 名单里也没有的不可信段：记下来，交给后台去词典网站查（查到后整句重算）
        for (int[] b : bad) {
            boolean got = false;
            for (int[] n : named) if (n[0] <= b[0] && n[1] >= b[1]) got = true;
            if (!got && b[1] - b[0] >= 2 && b[1] - b[0] <= 8) pendingWords.get().add(line.substring(b[0], b[1]));
        }
        out.sort((a, b) -> a.start - b.start);
        return compounds(line, byWord(out, tokens, line));
    }

    /**
     * 复合词的读音：词典按小段读，不管复合词里的连浊、促音（心配事 しんぱい+こと、影法師 かげ+ほうし、一世一代 いち+せい…）。
     * 没有罗马音可核对时，查过整词读音的直接用；没查过、又可能读错的（后半段 か/さ/た/は 行开头会连浊，或含单字段），
     * 记下来交给后台去コトバンク查（查到后整句重算，以后也直接用）。
     */
    static List<Ruby> compounds(String line, List<Ruby> rubies) {
        List<Ruby> out = null;
        for (int i = 0; i < rubies.size(); i++) {
            Ruby r = rubies.get(i);
            if (r.parts == null) continue;
            String w = line.substring(r.start, r.end);
            boolean kanjiOnly = true;
            for (char c : w.toCharArray()) if (!Kana.isKanji(c)) kanjiOnly = false;
            if (!kanjiOnly) continue; // 数字＋量词按数字规则读
            String d = wordReading(w);
            if (d != null) { // 词表里的复合词：用整词读音（影法師 かげぼうし、夢見心地 ゆめみごこち）
                if (!d.equals(r.reading) && onePartDiffers(r, d)) {
                    if (out == null) out = new ArrayList<>(rubies);
                    out.set(i, new Ruby(r.start, r.end, d, r.parts));
                }
                continue;
            }
            String v = names().get(w);
            if (v != null) {
                String rd = Kana.toHiragana(v.substring(v.indexOf('	') + 1).replace(" ", ""));
                // 查到的读音和小段拼出来的长度差不多才用（防止查到同形的别的词）
                if (Math.abs(rd.length() - r.reading.length()) <= 2 && !rd.equals(r.reading)) {
                    if (out == null) out = new ArrayList<>(rubies);
                    out.set(i, new Ruby(r.start, r.end, rd, r.parts));
                }
                continue;
            }
            boolean doubtful = false;
            for (int k = 0; k < r.parts.size(); k++) {
                Ruby p = r.parts.get(k);
                if (p.end - p.start == 1 || k > 0 && "かきくけこさしすせそたちつてとはひふへほ".indexOf(p.reading.charAt(0)) >= 0) doubtful = true;
            }
            if (doubtful && w.length() <= 8) pendingWords.get().add(w);
        }
        return out == null ? rubies : out;
    }

    /**
     * 按日文注音的习惯，一个词标一个整体读音：词典按最短单位切词（不+器用、影+法師、一+世+一+代、１+０+回+目），
     * 紧挨着的几段若同属一个复合词（接头辞＋词、词＋接尾辞、数字＋量词，以及合起来是词表里的词的名词＋名词），合成一段；
     * 不同的词（涙｜溢れ、全部｜君、時折｜負け、明日｜世界）仍各标各的。
     */
    static List<Ruby> byWord(List<Ruby> rubies, List<Token> tokens, String line) {
        if (rubies.size() < 2) return rubies;
        // 先把一定是一个词的（接头辞/接尾辞、数字＋量词）合成单元；单元之间记下是不是“名词＋名词”
        List<List<Ruby>> units = new ArrayList<>();
        List<Boolean> nounNoun = new ArrayList<>(); // nounNoun[k]：单元 k 和 k+1 紧挨着、是名词＋名词
        for (Ruby r : rubies) {
            if (!units.isEmpty()) {
                List<Ruby> u = units.get(units.size() - 1);
                Ruby p = u.get(u.size() - 1);
                int link = p.end == r.start ? link(tokenAt(tokens, p.end - 1), tokenAt(tokens, r.start), line) : 0;
                if (link == 2) { u.add(r); continue; }
                nounNoun.add(link == 1);
            }
            List<Ruby> u = new ArrayList<>();
            u.add(r);
            units.add(u);
        }
        // 名词＋名词：合起来是词表里的一个词才算复合词（自己嫌悪、影法師），取最长的；
        // 否则是两个词（明日｜世界、今｜永遠），各标各的
        List<Ruby> out = new ArrayList<>();
        for (int i = 0; i < units.size(); ) {
            int j = i;
            for (int m = i + 1; m < units.size() && nounNoun.get(m - 1); m++) {
                List<Ruby> um = units.get(m);
                if (wordReading(line.substring(units.get(i).get(0).start, um.get(um.size() - 1).end)) != null) j = m;
            }
            List<Ruby> run = new ArrayList<>();
            for (int k = i; k <= j; k++) run.addAll(units.get(k));
            out.add(join(run));
            i = j + 1;
        }
        return out;
    }

    private static Ruby join(List<Ruby> run) {
        if (run.size() == 1) return run.get(0);
        StringBuilder b = new StringBuilder();
        List<Ruby> parts = new ArrayList<>();
        for (Ruby r : run) {
            b.append(r.reading);
            if (r.parts != null) parts.addAll(r.parts);
            else parts.add(r);
        }
        return new Ruby(run.get(0).start, run.get(run.size() - 1).end, b.toString(), parts);
    }

    private static Token tokenAt(List<Token> tokens, int pos) {
        for (Token t : tokens) if (t.getPosition() <= pos && pos < t.getPosition() + t.getSurface().length()) return t;
        return null;
    }

    /** a、b 两个相邻的词的关系：0 是两个词；1 名词＋名词（是不是复合词要查词表）；2 一定是一个词。 */
    private static int link(Token a, Token b, String line) {
        if (a == null || b == null) return 0;
        if (a == b) return 2;
        // 后一个词带送假名（自分｜磨き、この先｜幸せ）：是另一个词，分开标
        for (char c : b.getSurface().toCharArray()) if (!Kana.isKanji(c) && !Kana.isWideDigit(c)) return 0;
        // 名词后面的 君 在歌词里是“你”（全部｜君），不是称呼后缀 くん
        if (b.getSurface().equals("君") && !"人名".equals(a.getPartOfSpeechLevel3())) return 0;
        String a1 = a.getPartOfSpeechLevel1(), b1 = b.getPartOfSpeechLevel1();
        if ("接頭辞".equals(a1) || "接尾辞".equals(b1)) return 2;
        boolean aNum = "数詞".equals(a.getPartOfSpeechLevel2()) || Kana.isWideDigit(a.getSurface().charAt(0));
        boolean bNum = "数詞".equals(b.getPartOfSpeechLevel2()) || Kana.isWideDigit(b.getSurface().charAt(0));
        if (aNum && (bNum || String.valueOf(b.getPartOfSpeechLevel3()).contains("助数詞"))) return 2;
        if (bNum) { // 数词后面紧跟假名是“数数”的另一个词（二人｜一つ）；一世一代 这种仍是一个词
            int e = b.getPosition() + b.getSurface().length();
            if (e < line.length() && Kana.isKana(line.charAt(e))) return 0;
            // 后面还接着汉字：四字熟语的后半（一世｜一代、三日｜三晩）
            if (e < line.length() && Kana.isKanji(line.charAt(e)) && ("名詞".equals(a1) || "接尾辞".equals(a1))) return 2;
        }
        // 名词＋名词（影＋法師、自問＋自答）；代名词（君、僕）是单独的词
        return "名詞".equals(a1) && "名詞".equals(b1) ? 1 : 0;
    }

    /**
     * 按前后文修正词典选错的读音（UniDic 对接尾辞常给一个固定读法）：
     * 名词＋人 → じん（日本人、宇宙人；数词＋人 仍是 にん：三人、何人）；〜曜＋日 → び（金曜日）。
     */
    static String contextReading(List<Token> tokens, int i, String reading) {
        if (reading == null) return null;
        Token t = tokens.get(i);
        Token prev = i > 0 ? tokens.get(i - 1) : null;
        String s = t.getSurface();
        Token next = i + 1 < tokens.size() ? tokens.get(i + 1) : null;
        String ns = next != null && next.getPosition() == t.getPosition() + s.length() ? next.getSurface() : "";
        // 出す 的活用（動き出せ、飛び出し）：词典常误判成 出る（でせ），后面是 し/す/せ 时一定是 だ
        if (s.endsWith("出") && reading.endsWith("デ") && !ns.isEmpty() && "しすせシスセ".indexOf(ns.charAt(0)) >= 0)
            return reading.substring(0, reading.length() - 1) + "ダ";
        // 下サイ（片假名写的 下さい）：词典按名词读 した
        if (s.equals("下") && (ns.startsWith("サイ") || ns.startsWith("さい"))) return "クダ";
        // 後＋数量（後一回、後少し）：あと
        if (s.equals("後") && reading.equals("ゴ") && next != null && !ns.isEmpty() && "数詞".equals(next.getPartOfSpeechLevel2())) return "アト";
        // 然れど、然れば：歌词里是 されど／されば（词典读 しかれど）
        if (s.startsWith("然れ") && reading.startsWith("シカレ")) return "サ" + reading.substring(2);
        // 染まる：词典有时当成 染みる（しまれない）
        if (s.startsWith("染ま") && reading.startsWith("シマ")) return "ソ" + reading.substring(1);
        // 嘲笑う あざわらう（词典给 あざけわらう）
        if (s.startsWith("嘲笑") && reading.startsWith("アザケワラ")) return "アザワラ" + reading.substring(5);
        // 其んな = そんな
        if (s.equals("其") && ns.startsWith("ん")) return "ソ";
        // 接头辞 今 读 こん 只用在 今世紀、今大会 这类；歌词里 今永遠 之类是 いま
        if (s.equals("今") && reading.equals("コン") && "接頭辞".equals(t.getPartOfSpeechLevel1())
                && (ns.isEmpty() || "世年季大回期週月場次夏冬春秋学作日会後朝晩夜".indexOf(ns.charAt(0)) < 0))
            return "イマ";
        // 何＋汉字名词（何想像、何色）：なに；何＋量词（何回、何人）仍是 なん
        if (s.equals("何") && reading.equals("ナン") && next != null && !ns.isEmpty() && allKanji(ns)
                && "名詞".equals(next.getPartOfSpeechLevel1()) && "普通名詞".equals(next.getPartOfSpeechLevel2())
                && !String.valueOf(next.getPartOfSpeechLevel3()).contains("助数詞"))
            return "ナニ";
        // 泡沫：歌词里是 うたかた（花泡沫、泡沫の夢）；泡沫夢幻、夢幻泡沫、泡沫的 这类汉语词才读 ほうまつ
        if (s.equals("泡沫") && reading.equals("ホウマツ") && (ns.isEmpty() || !Kana.isKanji(ns.charAt(0)))
                && !(prev != null && prev.getSurface().equals("夢幻"))) return "ウタカタ";
        // 度が過ぎる、度が増す：程度的 ど（词典给 たび）
        if (s.equals("度") && reading.equals("タビ") && ns.startsWith("が")) return "ド";
        // 良い（原形）：歌词里几乎都唱 いい；良く、良かった 只能读 よ，不动
        if (s.equals("良い") && reading.equals("ヨイ")) return "イイ";
        // 抱いて：词典一律给 いだく；歌词里多是 だく（腕に抱いて），宾语是 夢、想い 这类抽象的才是 いだく
        if (s.equals("抱い") && reading.equals("イダイ") && !abstractObject(tokens, i)) return "ダイ";
        boolean adjacent = prev != null && prev.getPosition() + prev.getSurface().length() == t.getPosition();
        // 前面不是数字的 月：天上的月亮 つき（“月 地平を”词典会当量词读 がつ）
        if (s.equals("月") && (reading.equals("ガツ") || reading.equals("ゲツ"))
                && !(adjacent && ("数詞".equals(prev.getPartOfSpeechLevel2()) || Kana.isWideDigit(prev.getSurface().charAt(prev.getSurface().length() - 1)))))
            return "ツキ";
        if (!adjacent) return reading;
        // いつの間に：ま
        if (s.equals("間") && reading.equals("アイダ") && prev.getSurface().equals("の") && i >= 2 && tokens.get(i - 2).getSurface().equals("いつ")) return "マ";
        // 接尾辞 声（意気揚々声上げて）：こえ
        if (s.equals("声") && reading.equals("セイ") && "接尾辞".equals(t.getPartOfSpeechLevel1())) return "コエ";
        // お気に入り：気に＋入る 是 いる，不是 はいる
        if ("入る".equals(t.getLemma()) && reading.startsWith("ハイ") && prev.getSurface().equals("に")
                && i >= 2 && tokens.get(i - 2).getSurface().equals("気"))
            return "イ" + reading.substring(2);
        // 名词/动词连用形＋通り（思い通り、いつも通り、予想通り）连浊成 どおり；その通り、言った通り 仍是 とおり
        if (s.startsWith("通り") && reading.startsWith("トオリ")) {
            String pp = prev.getPartOfSpeechLevel1();
            boolean stem = "動詞".equals(pp) && String.valueOf(prev.getConjugationForm()).startsWith("連用形");
            boolean itsumo = prev.getSurface().equals("も") && i >= 2 && tokens.get(i - 2).getSurface().equals("いつ"); // 词典把 いつも 拆成 いつ＋も
            if ("名詞".equals(pp) || stem || itsumo || "副詞".equals(pp) || "代名詞".equals(pp)) return "ド" + reading.substring(1);
        }
        // 接尾辞 色：歌词里是 いろ（絶望色、夢色）；词典给的 しょく 是书面词（地方色）
        if (s.equals("色") && reading.equals("ショク") && "接尾辞".equals(t.getPartOfSpeechLevel1())) return "イロ";
        if (s.equals("人") && reading.equals("ニン") && "接尾辞".equals(t.getPartOfSpeechLevel1())
                && !"数詞".equals(prev.getPartOfSpeechLevel2()))
            return "ジン";
        if (s.equals("日") && reading.equals("ヒ") && prev.getSurface().endsWith("曜")) return "ビ";
        // 汉字词＋桜 连浊成 ざくら（千本桜、夜桜、山桜、八重桜、葉桜）
        if (s.equals("桜") && reading.equals("サクラ") && Kana.isKanji(prev.getSurface().charAt(prev.getSurface().length() - 1))) return "ザクラ";
        // 词典把 名词＋君 当成称呼后缀 くん；歌词里几乎都是“你”（全部君を → ぜんぶ きみ），人名后面才是 くん
        if (s.equals("君") && reading.equals("クン") && !"人名".equals(prev.getPartOfSpeechLevel3())) return "キミ";
        // 代词＋等：僕等 ぼくら、君等 きみら（词典读 とう）
        if (s.equals("等") && "代名詞".equals(prev.getPartOfSpeechLevel1())) return "ラ";
        return reading;
    }

    /** 前面三个词里有 夢、想い、希望 这类抽象名词（夢を抱いて、胸に抱いた想い）：抱く 读 いだく */
    private static boolean abstractObject(List<Token> tokens, int i) {
        for (int k = Math.max(0, i - 3); k < i; k++) {
            String w = tokens.get(k).getSurface();
            for (String x : new String[]{"夢", "想", "思", "希望", "野望", "志", "疑", "誇", "憧", "願", "胸", "不安", "期待", "決意", "理想", "信念", "感情", "恐怖", "殺意"})
                if (w.contains(x)) return true;
        }
        return false;
    }

    /**
     * 数字的促音化：一 イチ、六 ロク、八 ハチ、百 ヒャク 后面紧跟 カ/サ/タ/は 行开头的量词或名词时，
     * 最后一拍变成 ッ（第六感 ダイロッカン、六回 ロッカイ、八歳 ハッサイ、百回 ヒャッカイ、一歩 イッポ）。
     * 只对这四个数字做：别的字会不会促音化是逐词不同的（億回 オクカイ、角形 カクケイ），这类交给词典整词收录。
     * 是否会促音化以 UniDic 第 16 项（ク促/チ促）为准，所以 一人 ひとり 这类和语读法不受影响。
     */
    static String sokuon(List<Token> tokens, int i, String reading) {
        if (reading == null || reading.length() < 2 || i + 1 >= tokens.size()) return reading;
        Token t = tokens.get(i), n = tokens.get(i + 1);
        if (!"数詞".equals(t.getPartOfSpeechLevel2()) || "一六八百".indexOf(t.getSurface()) < 0 || t.getSurface().length() != 1) return reading;
        String[] f = t.getAllFeaturesArray();
        if (f.length < 16 || f[15] == null || !f[15].endsWith("促")) return reading;
        char last = reading.charAt(reading.length() - 1);
        if (f[15].charAt(0) != last) return reading;
        if (n.getPosition() != t.getPosition() + t.getSurface().length() || !allKanji(n.getSurface())) return reading;
        String p1 = n.getPartOfSpeechLevel1();
        if (!("名詞".equals(p1) || "接尾辞".equals(p1))) return reading;
        // 后面是数字（六百、八千）：六百 ろっぴゃく、八百 はっぴゃく 会促音化，八千 はっせん 也会；万/億 不会
        if ("数詞".equals(n.getPartOfSpeechLevel2()) && "百千".indexOf(n.getSurface().charAt(0)) < 0) return reading;
        String nr = reading(n);
        if (nr == null || nr.isEmpty() || "カキクケコサシスセソタチツテトハヒフヘホパピプペポ".indexOf(nr.charAt(0)) < 0) return reading;
        // 八 只在 カ/サ/タ/は 行前促音化；一 六 百 同
        return reading.substring(0, reading.length() - 1) + "ッ";
    }

    /** は行 → ぱ行（促音后） */
    static String handaku(String reading) {
        if (reading == null || reading.isEmpty()) return reading;
        int k = "ハヒフヘホ".indexOf(reading.charAt(0));
        return k < 0 ? reading : "パピプペポ".charAt(k) + reading.substring(1);
    }

    /** 把 override.txt 里多字的固定读法套到整行上；返回被套用的范围。 */
    static List<int[]> applyPhrases(String line, List<Ruby> rubies, List<Token> tokens) {
        List<int[]> spans = new ArrayList<>();
        for (java.util.Map.Entry<String, String> e : OVERRIDE.entrySet()) {
            String k = e.getKey();
            if (k.length() < 2) continue;
            for (int at = line.indexOf(k); at >= 0; at = line.indexOf(k, at + k.length())) {
                // 前后紧挨着汉字时可能是更长的词的一部分，不套；但分词结果在这两处正好断开（八千代｜超えて）时照套
                if (at > 0 && Kana.isKanji(line.charAt(at - 1)) && !tokenEdge(tokens, at)
                        || at + k.length() < line.length() && Kana.isKanji(line.charAt(at + k.length())) && !tokenEdge(tokens, at + k.length())) continue;
                if (k.equals("何時") && clockTime(line, at)) continue;
                final int a = at, b = at + k.length();
                rubies.removeIf(r -> r.start < b && r.end > a);
                split(k, e.getValue(), a, rubies);
                spans.add(new int[]{a, b});
            }
        }
        if (!spans.isEmpty()) rubies.sort((x, y) -> x.start - y.start);
        return spans;
    }

    /** at 处的 何時 是问钟点、时长（今何時、何時間、何時何分）：なんじ，不是 いつ */
    private static boolean clockTime(String line, int at) {
        return line.startsWith("今", at - 1) || line.startsWith("間", at + 2) || line.startsWith("何分", at + 2);
    }

    /** 分词结果里 pos 处是不是两个词的分界 */
    private static boolean tokenEdge(List<Token> tokens, int pos) {
        if (tokens == null) return false;
        for (Token t : tokens) {
            if (t.getPosition() == pos) return true;
            if (t.getPosition() < pos && pos < t.getPosition() + t.getSurface().length()) return false;
        }
        return false;
    }

    /** 词典读不准、等着上网查的词（汉字段）。每个线程各记各的，免得后台重算时把正在处理的下一首歌的记录清掉。 */
    public static final ThreadLocal<java.util.Set<String>> pendingWords = ThreadLocal.withInitial(java.util.LinkedHashSet::new);

    /**
     * 找出读音不可信的连续汉字段：一段连着的汉字被拆成了好几个全是汉字的词，其中有单个汉字的词
     * （例：幾田→幾+田(デン)、結月→結(ケツ)+月(ガツ)、米津玄師→米津+玄+師），
     * 说明词典不认识这个词，只能一个字一个字地硬读。数字＋量词（一度、二人、三回）除外。
     */
    static List<int[]> unreliableRuns(String line, List<Token> tokens) {
        List<int[]> out = new ArrayList<>();
        int i = 0;
        while (i < tokens.size()) {
            if (!inRun(tokens, i)) { i++; continue; }
            int j = i;
            while (j + 1 < tokens.size() && inRun(tokens, j + 1)) j++;
            if (j > i) {
                boolean single = false, numberCounter = true;
                // 紧跟在全角数字后面（１００回目、１億年）：这段是量词/数词，不是不认识的词
                int p0 = tokens.get(i).getPosition();
                boolean afterDigit = p0 > 0 && Kana.isWideDigit(line.charAt(p0 - 1));
                for (int k = i; k <= j; k++) {
                    Token t = tokens.get(k);
                    // 单字词且是词典里很少用的读法（词条代价高）或人名用字，才算“硬读”；東京+駅 这种常见拆法不算
                    // 跟在两字以上的词后面的量词（最終＋回、毎＋日 除外）是常见组合，不算硬读
                    boolean tailCounter = k > i && String.valueOf(t.getPartOfSpeechLevel3()).contains("助数詞") && tokens.get(k - 1).getSurface().length() >= 2;
                    if (t.getSurface().length() == 1 && !tailCounter && ((cost(t) > 9000 && !"接尾辞".equals(t.getPartOfSpeechLevel1())) || "人名".equals(t.getPartOfSpeechLevel3()))) single = true;
                    boolean num = "数詞".equals(t.getPartOfSpeechLevel2()) && "一二三四五六七八九十百千万億兆何幾".indexOf(t.getSurface().charAt(0)) >= 0
                            || k == i && k < j && (t.getSurface().equals("後") || t.getSurface().equals("今")); // 後一歩、今一度：あと/いま＋数量
                    boolean counter = (k > i || afterDigit) && (String.valueOf(t.getPartOfSpeechLevel3()).contains("助数詞") || "接尾辞".equals(t.getPartOfSpeechLevel1()));
                    // 幾＋接尾辞（幾田）是姓，不是“几个”
                    // 幾＋数詞（幾千、幾万）照常是数量
                    if (t.getSurface().equals("幾") && k < j && !String.valueOf(tokens.get(k + 1).getPartOfSpeechLevel3()).contains("助数詞")
                            && !"数詞".equals(tokens.get(k + 1).getPartOfSpeechLevel2())) numberCounter = false;
                    if (!(num || counter)) numberCounter = false;
                }
                // 整段都被拆成单个汉字（結+月、鏡+音）：词典显然不认识这个词
                boolean allSingle = true;
                for (int k = i; k <= j; k++) {
                    String p1 = tokens.get(k).getPartOfSpeechLevel1();
                    // 接头辞（第、各、全、再…）、接尾辞是规则的组合部件，有它们说明是 第＋六＋感 这种可推读音的组合
                    if (tokens.get(k).getSurface().length() != 1 || "接尾辞".equals(p1) || "接頭辞".equals(p1)) allSingle = false;
                }
                if ((single || allSingle) && !numberCounter) {
                    Token a = tokens.get(i), b = tokens.get(j);
                    out.add(new int[]{a.getPosition(), b.getPosition() + b.getSurface().length()});
                }
            }
            i = j + 1;
        }
        return out;
    }

    /**
     * 这个词算不算“连着的汉字段”的一部分。动词/形容词的词干后面正常接着活用（日｜見た、今｜見てる）时
     * 是另一个词，读音可信，不和前面的名词连成一段；词干后面没接活用（微｜睡の）才说明是硬拆出来的。
     */
    private static boolean inRun(List<Token> tokens, int i) {
        Token t = tokens.get(i);
        if (!allKanji(t.getSurface())) return false;
        String p1 = t.getPartOfSpeechLevel1();
        if ("代名詞".equals(p1) && !t.getSurface().equals("何")) return false; // 僕、君、私 总是单独的词（今｜僕の）
        // 今｜何してるの：何 后面没有紧跟汉字（何回、何色）时也是单独的词
        if (t.getSurface().equals("何") && (i + 1 >= tokens.size() || !Kana.isKanji(tokens.get(i + 1).getSurface().charAt(0)))) return false;
        if (!("動詞".equals(p1) || "形容詞".equals(p1)) || i + 1 >= tokens.size()) return true;
        Token n = tokens.get(i + 1);
        if (n.getPosition() != t.getPosition() + t.getSurface().length()) return true;
        String n1 = n.getPartOfSpeechLevel1();
        // 形容词词干＋過ぎ/さ 之类的接尾辞（多過ぎ、強さ）也是正常活用
        return !("助動詞".equals(n1) || "接続助詞".equals(n.getPartOfSpeechLevel2()) || ("形容詞".equals(p1) && "接尾辞".equals(n1)));
    }

    private static java.lang.reflect.Field fWord, fDict;

    /** 词条代价：越高说明这个词/读法越少见。取不到时按常见处理。 */
    static int cost(Token t) {
        try {
            if (fWord == null) {
                java.lang.reflect.Field w = com.atilika.kuromoji.TokenBase.class.getDeclaredField("wordId");
                java.lang.reflect.Field d = com.atilika.kuromoji.TokenBase.class.getDeclaredField("dictionary");
                w.setAccessible(true);
                d.setAccessible(true);
                fDict = d;
                fWord = w;
            }
            if (!t.isKnown()) return 100000;
            return ((com.atilika.kuromoji.dict.Dictionary) fDict.get(t)).getWordCost((Integer) fWord.get(t));
        } catch (Throwable e) {
            return 0;
        }
    }

    private static boolean allKanji(String s) {
        if (s.isEmpty()) return false;
        for (int k = 0; k < s.length(); k++) if (!Kana.isKanji(s.charAt(k))) return false;
        return true;
    }

    /**
     * 送假名的匹配：歌词常用历史假名（想ひ、思ふ、ゐる），词典给的却是现代读音（おもい、おもう、いる），
     * 所以 ひ/ふ/へ/ほ/ゐ/ゑ/を/は 也允许对上对应的现代假名，免得送假名对不齐、读音盖到假名上。
     */
    private static String kanaClass(char c) {
        switch (c) {
            case 'ひ': return "[ひい]";
            case 'ふ': return "[ふう]";
            case 'へ': return "[へえ]";
            case 'ほ': return "[ほお]";
            case 'ゐ': return "[ゐい]";
            case 'ゑ': return "[ゑえ]";
            case 'を': return "[をお]";
            case 'は': return "[はわ]";
            default: return Pattern.quote(String.valueOf(c));
        }
    }

    /** 把一个词的读音按送り仮名拆到各段汉字上。 */
    static void split(String surface, String reading, int offset, List<Ruby> out) {
        // 分段：连续汉字 / 连续非汉字
        List<int[]> segs = new ArrayList<>();
        int i = 0;
        while (i < surface.length()) {
            boolean k = Kana.isKanji(surface.charAt(i));
            int j = i;
            while (j < surface.length() && Kana.isKanji(surface.charAt(j)) == k) j++;
            segs.add(new int[]{i, j, k ? 1 : 0});
            i = j;
        }
        StringBuilder re = new StringBuilder("^");
        for (int[] s : segs) {
            if (s[2] == 1) re.append("(.+?)");
            else for (char c : Kana.toHiragana(surface.substring(s[0], s[1])).toCharArray()) re.append(kanaClass(c));
        }
        re.append("$");
        Matcher m = Pattern.compile(re.toString()).matcher(reading);
        if (m.matches()) {
            int g = 1;
            for (int[] s : segs) {
                if (s[2] == 1) {
                    String r = m.group(g++);
                    out.add(new Ruby(offset + s[0], offset + s[1], r));
                }
            }
        } else {
            // 对不上（例如当字读音特殊），整个词标一个读音，但去掉首尾相同的假名
            int a = 0, b = surface.length(), ra = 0, rb = reading.length();
            while (a < b && ra < rb && !Kana.isKanji(surface.charAt(a)) && Kana.toHiragana(surface.substring(a, a + 1)).charAt(0) == reading.charAt(ra)) { a++; ra++; }
            while (b > a && rb > ra && !Kana.isKanji(surface.charAt(b - 1)) && Kana.toHiragana(surface.substring(b - 1, b)).charAt(0) == reading.charAt(rb - 1)) { b--; rb--; }
            if (a < b && ra < rb) out.add(new Ruby(offset + a, offset + b, reading.substring(ra, rb)));
        }
    }

    /**
     * 用罗马音校正：把整行变成罗马音正则，非汉字部分固定，汉字部分作为捕获组，
     * 和这一行的罗马音整体匹配，捕获到的读音和分词结果“本质不同”时才替换。
     */
    static List<Ruby> correct(String line, List<Ruby> rubies, List<Token> tokens, String romajiLine) {
        String roma = Kana.cleanRomaji(romajiLine);
        if (roma.isEmpty()) return null;
        int miss = romaMismatch;
        // 先只按完整的音节切（sora wo 不会切成 s＋o），切不通再不限制
        List<Ruby> r = correct(line, rubies, tokens, roma, "(?:[bcdfghjkmnprstvwyz]{0,3}[aeiou]|n)+?");
        if (r != null) return r;
        romaMismatch = miss;
        return correct(line, rubies, tokens, roma, "[a-z]+?");
    }

    /** any：读音和词典不同的汉字段在罗马音里允许是什么 */
    private static List<Ruby> correct(String line, List<Ruby> rubies, List<Token> tokens, String roma, String any) {
        // 非汉字部分的读音：假名直接用，助词用发音（は→わ），其他字符（英文字母）原样
        String[] kanaAt = new String[line.length()];
        for (Token t : tokens) {
            String s = t.getSurface();
            int p = t.getPosition();
            boolean particle = t.getPartOfSpeechLevel1().equals("助詞") && (s.equals("は") || s.equals("へ") || s.equals("を"));
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                // 助词 は/へ/を 保留原字：romajiPattern 对它们单独处理（ha|wa 等），
                // 若用发音（お）会被当成前一音节的长音、可省略，导致“を”被并进后面汉字的读音
                if (particle) kanaAt[p + i] = s;
                else if (Kana.isKana(c)) kanaAt[p + i] = Kana.toHiragana(String.valueOf(c));
                else if (Character.isLetter(c) && c < 0x80) kanaAt[p + i] = "#" + Character.toLowerCase(c);
                // 半角数字等：罗马音里会写成读法（24 → nijuuyon），用不限内容的占位，免得被并进汉字读音（全角数字有自己的注音，不走这里）
                else if (Character.isLetterOrDigit(c)) kanaAt[p + i] = "*";
            }
        }
        // 相邻（中间没有假名）的注音合并成一组，避免拆分歧义
        List<int[]> groups = new ArrayList<>(); // [rubyFrom, rubyTo)
        for (int i = 0; i < rubies.size(); i++) {
            if (!groups.isEmpty()) {
                int[] last = groups.get(groups.size() - 1);
                if (rubies.get(last[1] - 1).end == rubies.get(i).start) { last[1] = i + 1; continue; }
            }
            groups.add(new int[]{i, i + 1});
        }
        StringBuilder re = new StringBuilder("^");
        int pos = 0;
        StringBuilder kanaRun = new StringBuilder();
        for (int[] g : groups) {
            int gs = rubies.get(g[0]).start, ge = rubies.get(g[1] - 1).end;
            appendLiteral(re, kanaAt, pos, gs, kanaRun);
            // 优先按分词读音匹配，对不上才放开；避免两个汉字词之间只有空格时切错位置
            StringBuilder pred = new StringBuilder();
            for (int i = g[0]; i < g[1]; i++) pred.append(rubies.get(i).reading);
            // 词典没读音的空位（随）：没有预测可依，尽量多吃（最短匹配会只吃 ma，把剩下的推给后面的词，整行对不上）
            if (pred.length() == 0) re.append("([a-z]+)");
            else re.append("(").append(Kana.romajiPattern(pred.toString())).append("|").append(any).append(")");
            pos = ge;
        }
        appendLiteral(re, kanaAt, pos, line.length(), kanaRun);
        re.append("$");
        Matcher m = Pattern.compile(re.toString()).matcher(roma);
        if (!m.matches()) { romaMismatch++; return null; }

        List<Ruby> out = new ArrayList<>();
        for (int gi = 0; gi < groups.size(); gi++) {
            int[] g = groups.get(gi);
            String cap = m.group(gi + 1);
            StringBuilder predicted = new StringBuilder();
            for (int i = g[0]; i < g[1]; i++) predicted.append(rubies.get(i).reading);
            if (Kana.canon(Kana.toRomaji(predicted.toString())).equals(Kana.canon(cap))) {
                for (int i = g[0]; i < g[1]; i++) out.add(rubies.get(i));
                continue;
            }
            String kana = Kana.fromRomaji(cap);
            if (kana == null || kana.isEmpty()) {
                // 捕获到的罗马音拼不成假名：只剩一两个字母（y、s 这种半个音节）说明这一行对齐错位了，整行都不用罗马音校正；
                // 较长的多半是罗马音本身写法不规范（xi xi），这一段保留词典读音即可
                if (cap.length() <= 2) {
                    romaMismatch++;
                    return null;
                }
                for (int i = g[0]; i < g[1]; i++) out.add(rubies.get(i));
                continue;
            }
            // 罗马音对齐偶尔会错位：某个汉字的读音把旁边假名的音也吞进去（昇→おらのぼ、見→あたしみ、個→っこちょうだい）。
            // 读音明显不像这几个汉字能有的（太长、太短、以小字开头），说明这一整行对齐错了，整行都不用罗马音校正
            if (!plausibleReading(kana, rubies.get(g[0]).start, rubies.get(g[1] - 1).end, line)) {
                romaMismatch++;
                return null;
            }
            out.addAll(splitGroup(rubies, g[0], g[1], cap, kana));
        }
        return out;
    }

    /**
     * 相邻几个汉字词一起被罗马音改了读音时（涙溢れ → なみだこぼ），尽量拆回每个词各自上方：
     * 从两头把“读音和词典一致”的词剥出来，只剩一个词时它就是唱法不同的那个；拆不开才整组标一个读音。
     */
    static List<Ruby> splitGroup(List<Ruby> rubies, int from, int to, String cap, String kana) {
        // 先剥头再剥尾、先剥尾再剥头各试一次（何想像：先剥头会把 なに 的 な 错当成 なん），
        // 取剩下那个词的读音长度和词典读音最接近的一种
        List<Ruby> a = peel(rubies, from, to, cap, true), b = peel(rubies, from, to, cap, false);
        List<Ruby> best = a == null ? b : b == null ? a : diff(a, rubies) <= diff(b, rubies) ? a : b;
        if (best != null) return best;
        List<Ruby> whole = new ArrayList<>();
        whole.add(new Ruby(rubies.get(from).start, rubies.get(to - 1).end, kana));
        return whole;
    }

    /** 拆开后被改读音的那个词：新读音和词典读音的长度差。 */
    private static int diff(List<Ruby> split, List<Ruby> rubies) {
        for (Ruby r : split)
            for (Ruby o : rubies)
                if (o.start == r.start && o.end == r.end && !o.reading.equals(r.reading))
                    return Math.abs(o.reading.length() - r.reading.length());
        return 0;
    }

    private static List<Ruby> peel(List<Ruby> rubies, int from, int to, String cap, boolean headFirst) {
        List<Ruby> head = new ArrayList<>(), tail = new ArrayList<>();
        int a = from, b = to;
        String rest = cap;
        for (int pass = 0; pass < 2; pass++) {
            boolean doHead = (pass == 0) == headFirst;
            while (b - a > 1) {
                if (doHead) {
                    Matcher m = Pattern.compile("^(?:" + Kana.romajiPattern(rubies.get(a).reading) + ")").matcher(rest);
                    if (!m.find() || m.end() == 0 || m.end() >= rest.length()) break;
                    head.add(rubies.get(a++));
                    rest = rest.substring(m.end());
                } else {
                    Matcher m = Pattern.compile("(?:" + Kana.romajiPattern(rubies.get(b - 1).reading) + ")$").matcher(rest);
                    if (!m.find() || m.start() == 0) break;
                    tail.add(0, rubies.get(--b));
                    rest = rest.substring(0, m.start());
                }
            }
        }
        if (b - a != 1) return null;
        String k = Kana.fromRomaji(rest);
        // 剩下的以半个促音结尾（１０回 jikkai 剥掉 kai 后剩 jik）：那个辅音就是 っ
        char last = rest.isEmpty() ? 'a' : rest.charAt(rest.length() - 1);
        if (k == null && rest.length() > 1 && "aiueon".indexOf(last) < 0 && b < to) {
            String k0 = Kana.fromRomaji(rest.substring(0, rest.length() - 1));
            if (k0 != null && !k0.isEmpty()) k = k0 + "っ";
        }
        if (k == null || k.isEmpty()) return null;
        List<Ruby> out = new ArrayList<>(head);
        out.add(new Ruby(rubies.get(a).start, rubies.get(a).end, k));
        out.addAll(tail);
        return out;
    }

    /** 罗马音校正得到的读音是否像样：每个汉字 1~2 拍（单个汉字最多 3 拍），不以 っ/ん/小字/长音 开头。 */
    static boolean plausibleReading(String kana, int start, int end, String line) {
        int kanji = 0, digits = 0;
        for (int i = start; i < end; i++) {
            if (Kana.isKanji(line.charAt(i))) kanji++;
            else if (Kana.isWideDigit(line.charAt(i))) digits++;
        }
        if (kanji == 0 && digits == 0) return true;
        if ("っんーゃゅょぁぃぅぇぉゎ".indexOf(kana.charAt(0)) >= 0) return false;
        if (kana.indexOf('を') >= 0) return false; // を 只做助词，不会出现在汉字的读音里（見→うをみ、放→をはな 都是错位）
        int morae = 0;
        for (int i = 0; i < kana.length(); i++) if ("ゃゅょぁぃぅぇぉゎ".indexOf(kana.charAt(i)) < 0) morae++;
        // 数字：一串数字至少 1 拍（１０００ せん），每位最多约 4 拍（７７７ ななひゃくななじゅうなな）
        return morae >= kanji + (digits > 0 ? 1 : 0) && morae <= kanji * 2 + 1 + digits * 4;
    }

    private static void appendLiteral(StringBuilder re, String[] kanaAt, int from, int to, StringBuilder tmp) {
        tmp.setLength(0);
        for (int i = from; i < to; i++) {
            String k = kanaAt[i];
            if (k == null) continue;
            if (k.equals("*")) {
                if (tmp.length() > 0) { re.append(Kana.romajiPattern(tmp.toString())); tmp.setLength(0); }
                if (i == from || !"*".equals(kanaAt[i - 1])) re.append("[a-z]*?");
            } else if (k.startsWith("#")) {
                if (tmp.length() > 0) { re.append(Kana.romajiPattern(tmp.toString())); tmp.setLength(0); }
                re.append(k.substring(1));
            } else tmp.append(k);
        }
        if (tmp.length() > 0) re.append(Kana.romajiPattern(tmp.toString()));
    }
}
