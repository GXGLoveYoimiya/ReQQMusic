package com.gxgloveyoimiya.reqqmusic;

import java.util.HashMap;
import java.util.Map;

/** 假名、罗马音相关的小工具。 */
public final class Kana {
    private Kana() {}

    public static boolean isKanji(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF)
                || (c >= 0xF900 && c <= 0xFAFF) || c == '々' || c == '〆' || c == 'ヶ' || c == '〇';
    }

    public static boolean isHiragana(char c) { return c >= 0x3041 && c <= 0x309F; }
    public static boolean isKatakana(char c) { return (c >= 0x30A1 && c <= 0x30FA) || c == 'ー' || c == 'ヽ' || c == 'ヾ'; }
    public static boolean isKana(char c) { return isHiragana(c) || isKatakana(c); }
    public static char toKatakana(char c) { return c >= 0x3041 && c <= 0x3096 ? (char) (c + 0x60) : c; }

    /** 全角数字（０～９）：和汉字一样要标读音。 */
    public static boolean isWideDigit(char c) { return c >= '０' && c <= '９'; }

    /** 有要标注音的字（汉字、全角数字，或按日文读的半角数字，见 widenDigits）。 */
    public static boolean hasRubyTarget(CharSequence s) {
        boolean ascii = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (isKanji(c) || isWideDigit(c)) return true;
            if (isAsciiDigit(c)) ascii = true;
        }
        if (!ascii) return false; // 每帧都会调用，没有半角数字就不用再换一遍
        String w = widenDigits(s.toString());
        for (int i = 0; i < w.length(); i++) if (isWideDigit(w.charAt(i))) return true;
        return false;
    }

    private static boolean isAsciiDigit(char c) { return c >= '0' && c <= '9'; }
    private static boolean isAsciiLetter(char c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'); }

    /**
     * 把日文里的半角数字换成全角（逐字替换，长度不变，注音位置照用）：歌词里 1人、3回目 这类写法很常见，
     * 词典会把半角数字单独切开，后面的量词就读错（1人 → 人 にん）。
     * 挨着英文字母的（mp3、B2B、Love2U）、英文短语里的（5 Days、Route 66）和时间（12:30）不是按日文读的，保持原样。
     */
    public static String widenDigits(String s) {
        char[] out = null;
        int n = s.length();
        for (int i = 0; i < n; ) {
            if (!isAsciiDigit(s.charAt(i))) { i++; continue; }
            int a = i;
            while (i < n && (isAsciiDigit(s.charAt(i))
                    || ((s.charAt(i) == ',' || s.charAt(i) == '.') && i + 1 < n && isAsciiDigit(s.charAt(i + 1))))) i++;
            char before = a > 0 ? s.charAt(a - 1) : ' ', after = i < n ? s.charAt(i) : ' ';
            if (isAsciiLetter(before) || isAsciiLetter(after) || before == ':' || after == ':' || englishNumber(s, a, i)) continue;
            if (out == null) out = s.toCharArray();
            for (int k = a; k < i; k++) if (isAsciiDigit(out[k])) out[k] = (char) (out[k] - '0' + '０');
        }
        return out == null ? s : new String(out);
    }

    /**
     * s[a,b) 这串数字是不是英文短语里的：后面隔着空格是英文词（5 Days、1, 2, 3 GO），
     * 或前面是英文词、后面没有紧跟日文（Route 66、No. 1）。紧挨着汉字的（第5、3回目）按日文读。
     */
    static boolean englishNumber(String s, int a, int b) {
        if (a > 0 && isKanji(s.charAt(a - 1)) || b < s.length() && (isKanji(s.charAt(b)) || isKana(s.charAt(b)))) return false;
        int i = b, j = a - 1;
        while (i < s.length() && numberGap(s.charAt(i))) i++;
        if (i < s.length() && isAsciiLetter(s.charAt(i))) return true;
        while (j >= 0 && numberGap(s.charAt(j))) j--;
        return j >= 0 && isAsciiLetter(s.charAt(j));
    }

    /** 数字和英文词之间可以隔着的字符（含同一串里的别的数字） */
    private static boolean numberGap(char c) {
        return c == ' ' || c == '\u3000' || c == ',' || c == '.' || c == '-' || c == '\'' || c == '#' || c == '&' || isAsciiDigit(c) || isWideDigit(c);
    }

    public static boolean hasKana(CharSequence s) {
        for (int i = 0; i < s.length(); i++) if (isKana(s.charAt(i))) return true;
        return false;
    }

    public static boolean hasKanji(CharSequence s) {
        for (int i = 0; i < s.length(); i++) if (isKanji(s.charAt(i))) return true;
        return false;
    }

    /** 含日文里没有的汉字（简体字等，不在日文常用编码 Shift_JIS/CP932 里）：说明是中文。 */
    private static final ThreadLocal<java.nio.charset.CharsetEncoder> SJIS = ThreadLocal.withInitial(() -> {
        try {
            return java.nio.charset.Charset.forName("windows-31j").newEncoder();
        } catch (Exception e) {
            return null;
        }
    });

    public static boolean hasChineseOnly(CharSequence s) {
        java.nio.charset.CharsetEncoder enc = SJIS.get();
        if (enc == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (isKanji(c) && !enc.canEncode(c)) return true;
        }
        return false;
    }

    /** 日文里几乎只出现在这些词里的字：后（皇后）、云（云々）…；别处出现就是简体的 後、雲 */
    private static final java.util.regex.Pattern RARE = java.util.regex.Pattern.compile(
            "[后云机梦你呢吧很哪它个怎]|只想|只要|只是|只有|可是|不是|都是|就是|是我|来了|了哦|活着|有着|沿着|我的|我想|我是|我在|我要|我和|我早|放我|被囚|化作|奔向|直到|^那(?!覇|由|智|珂|須|古|賀|辺|美|岐|波|落|伽)"),
        RARE_OK = java.util.regex.Pattern.compile("[皇太王母三午]后|后[妃宮町]|云[々云為爾]|[袖務事強和唐習小床文書]机|机[上下辺]|明窓浄机|^机$");
    /** 日文里能接 的 的词（取自词表，只留最短的词尾） */
    private static final java.util.Set<String> TEKI = new java.util.HashSet<>(java.util.Arrays.asList((
            "一体 一元 一意 一方 一時 一義 一般 世俗 世界 世紀末 世襲 世間 並行 中核 中立 中間視 主体 主情 主観 予備 予防 事務 二元 二次 二義 互助 互恵 互譲 享楽 人 " +
            "人工 人格 人為 人種 人道 人間 今日 他覚 他責 付帯 付随 代表 仮定 仮想 仮言 伝奇 伝統 伝説 体力 体系 作為 侮蔑 侮辱 侵略 侵襲 便宜 保存 保守 信仰 俯瞰 " +
            "俺 個別 倒錯 倫理 偏向 偏執 健康 側所 偶像教徒 偶発 偽善 傍観 僕 儀式 儀礼 儒教 優先 先天 先進 先駆 先験 全 全体 全国 全幅 全方位 全般 公 公式 公理 " +
            "共時 具体 具象 典型 内 内向 内在 内容 内生 内発 内省 内罰 内部 再帰 冒涜 冒瀆 冒険 写実 冷笑 分析 分解 初歩 利他 利己 制度 刹那 刺戟 前時代 前衛 前進 " +
            "副次 副詞 創作 創発 創造 劃一 劃時代 劃期 劇 功利 加虐 加速度 効果 効率 動 包含 包括 区分 半官 半永久 協力 協調 単眼 印象 危機 即興 原初 原則 原始 原理 " +
            "厭世 友好 反復 反抗 反競争 反語 反軍 取 叙事 叙情 古典 可及 可罰 可逆 史 合憲 合理 同志 同所 同時多発 同期 名詞 向米 否定 周期 呪 呪術 和声 唯物論 啓蒙 " +
            "営利 嗜虐 回帰 回避 回顧 因果 因習 図式 国家 国民 国粋 国際 圧倒 圧制 地域 地球 地理 垂直 基本 基礎 壊滅 変則 変態 外 外交 外傷 外向 外形 外生 外発 " +
            "外科 外罰 多元 多義 多角 夢幻 大乗 大域 大大 大局 大衆 大陸 天才 奇跡 奇蹟 好意 好戦 好気 妄想 威嚇 威圧 婉曲 存在論 季節 学 学問 学究 学術 学際 宇宙論 " +
            "守備 安定 宗教 官僚 官能 定型 定期 定言 実利 実務 実存 実用 実証 実践 実際 実験 客観 宣言 家庭 宿命 寄生 寓意 対比 対照 対症 対称 対話 対蹠 封建 専門 " +
            "射 将来 小 小乗 局地 局所 局部 屈辱 巨視 差別 市民 希望 帝国主義 帰納 常習 常識 干渉 平和 平均 平民 平衡 幻惑 幻想 庶民 建設 弁別 強 強制 強圧 強行 " +
            "強迫 弾力 形容詞 形式 待機 後天 後方視 後退 従 従属 循環 微温 微視 徹底 心 心情 心理 必然 快快 思弁 思想 思索 急進 性 性器 性格 恒久 恒常 恣意 恩恵 " +
            "悲観 情緒 意味 意図 意志 意欲 意識 愛国 感傷 感情 感覚 慢慢 慣例 慣用 慣習 懐古 懐疑 懲罰 戦略 戦闘 扇情 手段 打算 批判 技巧 技術 抒情 投機 抜本 択一 " +
            "抽象 持続 指導 挑戦 挑発 挿話 排他 推移 摩擦 操作 擬似 支配 攻撃 政治 教育 教訓 散文 散発 数 数値 敵対 文化 断片 断続 断言 方法論 旋律 日常 日本 明示 " +
            "時期 時間 普遍 暗示 暗黙 暫定 暴力 最終 有意 有機 未来 末期 末梢 本有 本格 本能 栄養 根元 根本 根源 業務 楽天 楽観 概念 構造 標 模範 権 権威 横断 " +
            "機会 機械 機能 欺瞞 武断 死重 段階 比喩 比較 民主 民事 民族 民衆 永続 汎用 決定 決定論 没我 治療 法 法律 泡沫 派生 浪漫 浪花節 消極 消耗 準 演繹 漸次 " +
            "漸近 漸進 潜在 潰滅 激 無機 無罰 無責 煽情 熱 熱情 爆発 牧歌 物 物理 特例 特徴 特異 犠牲 狂 狂信 独創 独占 独善 独断 独裁 猟奇 献身 獣 王道 " +
            "現代 現実 現象 理念 理想 理智 理論 生得 生態 生成 生殖 生理 生産 画一 画時代 画期 畫一 異所 疑似 病 病理 発作 発展 発見 皮相 監 目 直情 直感 直截 " +
            "直接 直線 直覚 直観 相反 相同 相対 相貌 相関 看 瞬間 知 知能 短期 短絡 破壊 破滅 確定 確率 示唆 示差 社交 社会 神 神秘 神経症 神話 禁欲 私 積極 " +
            "究極 空想 空間 突発 立体 端 等方 簡易 精力 系列 系統 素 累加 累積 累進 紳士 組織 経尿道 経時 経済 経皮 経皮内視鏡 経皮経管 経験 結果 統一 統計 統語 絵画 絶対 " +
            "絶望 継続 網羅 総体 総合 総括 縦断 美 美術 義務 習慣 職業 肉 肉体 肉感 肉慾 肉欲 肯定 背徳 能率 脅迫 臨床 臨時 自主 自嘲 自己充足 自己完結 自律 自殺 自滅 " +
            "自然 自然主義 自発 自罰 自虐 自覚 自責 致命 致死 芸術 英雄 茶番 蓋然 虚無 虚飾 蛮 蟲惑 蠱惑 行政 衛生 衝撃 表層 被虐 装飾 補佐 補助 補足 複眼 規則 規範 " +
            "視覚 親和 観察 観念 観照 観血 言語論 計画 記念碑 記述 記録 試験 詩 誇示 誘惑 語彙 説明 論弁 論理 論証 象徴 豪 財政 貴族 買弁 買辦 質 超常 超法規 超絶 " +
            "超越 超越論 身体 軍事 軽蔑 近代 近視眼 追加 退嬰 退廃 逃避 逆説 透過 逐次 逐語 通俗 通時 連接 連続 連鎖 進化論 進歩 遂語 遊戯 運命 過渡 道具 道徳 道義 遡及 " +
            "適応 選択 選言 遺伝 部分 都会 配分 酸化 重層 重点 量 金 金銭 鋭角 長期 閉鎖 開放 間接 間欠 間歇 防衛 限定 陰 陽 随意 隷属 集中 集合 集団 集約 " +
            "離散 電子 電撃 電気 電磁 霊 露悪 静 非競合 面 革命 革新 音楽 音節主音 頓 顕示 類型 類推 風刺 飛躍 驚異 高圧 高踏 魅力 魅惑 魔 魔術 鳥瞰 鵺 鵼 " +
            "黙示").split(" ")));

    /**
     * 是不是中文写法。除了日文里没有的字，没有假名的文字还看用词：最后的修行 每个字日文里都有，
     * 但 后 在日文里只用于 皇后 这类词，的 只跟在 運命的、奇跡的 这类词后面。
     * 人名不要用这个判断（鎖那、是枝），用 hasChineseOnly。
     */
    public static boolean chineseText(CharSequence cs) {
        if (hasChineseOnly(cs)) return true;
        if (!hasKanji(cs) || hasKana(cs)) return false;
        String s = cs.toString().trim();
        if (RARE.matcher(RARE_OK.matcher(s).replaceAll("々")).find()) return true;
        for (int i = s.indexOf('的'); i >= 0; i = s.indexOf('的', i + 1)) {
            if (i == 0 || !isKanji(s.charAt(i - 1)) || i + 1 < s.length() && s.charAt(i + 1) == '中') continue; // 的中
            boolean word = false;
            for (int n = 1; n <= 6 && n <= i && !word; n++) word = TEKI.contains(s.substring(i - n, i));
            if (!word) return true;
        }
        return false;
    }

    /** 句子里有平假名/片假名才当作日文（纯汉字的多半是中文歌词）。 */
    public static boolean looksJapanese(CharSequence s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (isHiragana(c) || (c >= 0x30A1 && c <= 0x30FA)) return true;
        }
        return false;
    }

    /** 片假名转平假名（ー 等保持不变）。 */
    public static String toKatakana(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x3041 && c <= 0x3096) c = (char) (c + 0x60);
            b.append(c);
        }
        return b.toString();
    }

    public static String toHiragana(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x30A1 && c <= 0x30F6) c = (char) (c - 0x60);
            b.append(c);
        }
        return b.toString();
    }

    // ---------------- 罗马音 ----------------

    private static final String[][] TABLE = {
            {"きゃ", "kya"}, {"きゅ", "kyu"}, {"きょ", "kyo"}, {"しゃ", "sha"}, {"しゅ", "shu"}, {"しぇ", "she"}, {"しょ", "sho"},
            {"ちゃ", "cha"}, {"ちゅ", "chu"}, {"ちぇ", "che"}, {"ちょ", "cho"}, {"にゃ", "nya"}, {"にゅ", "nyu"}, {"にょ", "nyo"},
            {"ひゃ", "hya"}, {"ひゅ", "hyu"}, {"ひょ", "hyo"}, {"みゃ", "mya"}, {"みゅ", "myu"}, {"みょ", "myo"},
            {"りゃ", "rya"}, {"りゅ", "ryu"}, {"りょ", "ryo"}, {"ぎゃ", "gya"}, {"ぎゅ", "gyu"}, {"ぎょ", "gyo"},
            {"じゃ", "ja"}, {"じゅ", "ju"}, {"じぇ", "je"}, {"じょ", "jo"}, {"ぢゃ", "ja"}, {"ぢゅ", "ju"}, {"ぢょ", "jo"},
            {"びゃ", "bya"}, {"びゅ", "byu"}, {"びょ", "byo"}, {"ぴゃ", "pya"}, {"ぴゅ", "pyu"}, {"ぴょ", "pyo"},
            {"ふぁ", "fa"}, {"ふぃ", "fi"}, {"ふぇ", "fe"}, {"ふぉ", "fo"}, {"てぃ", "ti"}, {"でぃ", "di"}, {"とぅ", "tu"}, {"どぅ", "du"},
            {"うぃ", "wi"}, {"うぇ", "we"}, {"うぉ", "wo"}, {"ゔぁ", "va"}, {"ゔぃ", "vi"}, {"ゔぇ", "ve"}, {"ゔぉ", "vo"}, {"つぁ", "tsa"},
            {"あ", "a"}, {"い", "i"}, {"う", "u"}, {"え", "e"}, {"お", "o"},
            {"か", "ka"}, {"き", "ki"}, {"く", "ku"}, {"け", "ke"}, {"こ", "ko"},
            {"さ", "sa"}, {"し", "shi"}, {"す", "su"}, {"せ", "se"}, {"そ", "so"},
            {"た", "ta"}, {"ち", "chi"}, {"つ", "tsu"}, {"て", "te"}, {"と", "to"},
            {"な", "na"}, {"に", "ni"}, {"ぬ", "nu"}, {"ね", "ne"}, {"の", "no"},
            {"は", "ha"}, {"ひ", "hi"}, {"ふ", "fu"}, {"へ", "he"}, {"ほ", "ho"},
            {"ま", "ma"}, {"み", "mi"}, {"む", "mu"}, {"め", "me"}, {"も", "mo"},
            {"や", "ya"}, {"ゆ", "yu"}, {"よ", "yo"},
            {"ら", "ra"}, {"り", "ri"}, {"る", "ru"}, {"れ", "re"}, {"ろ", "ro"},
            {"わ", "wa"}, {"ゐ", "i"}, {"ゑ", "e"}, {"を", "wo"}, {"ん", "n"},
            {"が", "ga"}, {"ぎ", "gi"}, {"ぐ", "gu"}, {"げ", "ge"}, {"ご", "go"},
            {"ざ", "za"}, {"じ", "ji"}, {"ず", "zu"}, {"ぜ", "ze"}, {"ぞ", "zo"},
            {"だ", "da"}, {"ぢ", "ji"}, {"づ", "zu"}, {"で", "de"}, {"ど", "do"},
            {"ば", "ba"}, {"び", "bi"}, {"ぶ", "bu"}, {"べ", "be"}, {"ぼ", "bo"},
            {"ぱ", "pa"}, {"ぴ", "pi"}, {"ぷ", "pu"}, {"ぺ", "pe"}, {"ぽ", "po"}, {"ゔ", "vu"},
            {"ぁ", "a"}, {"ぃ", "i"}, {"ぅ", "u"}, {"ぇ", "e"}, {"ぉ", "o"}, {"ゃ", "ya"}, {"ゅ", "yu"}, {"ょ", "yo"}, {"ゎ", "wa"},
    };
    private static final Map<String, String> K2R = new HashMap<>();
    private static final Map<String, String> R2K = new HashMap<>();

    static {
        for (String[] p : TABLE) {
            K2R.put(p[0], p[1]);
            if (!R2K.containsKey(p[1]) && p[0].charAt(0) != 'ぁ' && "ぁぃぅぇぉゃゅょゎゐゑぢ".indexOf(p[0].charAt(0)) < 0) R2K.put(p[1], p[0]);
        }
        String[][] extra = {{"si", "し"}, {"ti", "ち"}, {"tu", "つ"}, {"hu", "ふ"}, {"zi", "じ"}, {"di", "ぢ"}, {"du", "づ"},
                {"sya", "しゃ"}, {"syu", "しゅ"}, {"syo", "しょ"}, {"tya", "ちゃ"}, {"tyu", "ちゅ"}, {"tyo", "ちょ"},
                {"cya", "ちゃ"}, {"cyu", "ちゅ"}, {"cyo", "ちょ"}, {"zya", "じゃ"}, {"zyu", "じゅ"}, {"zyo", "じょ"},
                {"jya", "じゃ"}, {"jyu", "じゅ"}, {"jyo", "じょ"}, {"wo", "を"}, {"nn", "ん"}, {"la", "ら"}, {"li", "り"},
                {"lu", "る"}, {"le", "れ"}, {"lo", "ろ"}, {"ji", "じ"}, {"fu", "ふ"}, {"wi", "うぃ"}, {"we", "うぇ"}};
        for (String[] p : extra) R2K.put(p[0], p[1]);
    }

    /** 平假名转罗马音（Hepburn）。无法转换的字符原样跳过。 */
    public static String toRomaji(String hira) {
        StringBuilder b = new StringBuilder();
        boolean sokuon = false;
        for (int i = 0; i < hira.length(); ) {
            char c = hira.charAt(i);
            if (c == 'っ') { sokuon = true; i++; continue; }
            if (c == 'ー') { if (b.length() > 0) b.append(b.charAt(b.length() - 1)); i++; continue; }
            String r = null;
            if (i + 1 < hira.length()) r = K2R.get(hira.substring(i, i + 2));
            int len = 2;
            if (r == null) { r = K2R.get(String.valueOf(c)); len = 1; }
            if (r == null) { i++; continue; }
            if (sokuon) { b.append(r.startsWith("ch") ? 't' : r.charAt(0)); sokuon = false; }
            b.append(r);
            i += len;
        }
        return b.toString();
    }

    /** 罗马音转平假名；有转不了的字母时返回 null。 */
    public static String fromRomaji(String r) {
        StringBuilder b = new StringBuilder();
        int i = 0, n = r.length();
        while (i < n) {
            char c = r.charAt(i);
            if (i + 1 < n && c == r.charAt(i + 1) && c != 'n' && "aiueo".indexOf(c) < 0) { b.append('っ'); i++; continue; }
            if (c == 't' && i + 2 < n && r.charAt(i + 1) == 'c' && r.charAt(i + 2) == 'h') { b.append('っ'); i++; continue; }
            if (c == 'n' && (i + 1 == n || "aiueoy".indexOf(r.charAt(i + 1)) < 0)) {
                b.append('ん');
                i += (i + 1 < n && r.charAt(i + 1) == 'n' && (i + 2 == n || "aiueoy".indexOf(r.charAt(i + 2)) < 0)) ? 2 : 1;
                continue;
            }
            String k = null;
            int len = 0;
            for (int l = 3; l >= 1; l--) {
                if (i + l > n) continue;
                k = R2K.get(r.substring(i, i + l));
                if (k != null) { len = l; break; }
            }
            if (k == null) return null;
            b.append(k);
            i += len;
        }
        return b.toString();
    }

    /** 罗马音规范化：统一拼写方式并合并长音，用来判断两个读音是否其实相同。 */
    public static String canon(String r) {
        // 促音写不写（ippo / ipo）不算不同
        String s = r.toLowerCase().replace("tch", "ch").replaceAll("([bcdfghjkmpqrstvwxz])\\1", "$1");
        // づ/ぢ 罗马音常写成 zu/ji（つづく → tsuzuku），和 du/di 视为同一个音
        s = s.replace("dzu", "zu").replace("du", "zu").replace("di", "ji");
        s = s.replace("shi", "si").replace("chi", "ti").replace("tsu", "tu").replace("fu", "hu").replace("ji", "zi")
                .replace("sh", "sy").replace("ch", "ty").replace("j", "zy").replace("wo", "o").replace("nn", "n");
        // 拗音有人写成 i+y（kan jiyou = かんじょう、kiyou = きょう），和 jo/kyo 视为同一个音
        s = s.replaceAll("([kgsztnhbpmr])iy([aou])", "$1y$2");
        s = s.replaceAll("([aiueo])\\1+", "$1").replace("ou", "o").replace("ei", "e").replace("uu", "u");
        return s;
    }

    /** 去掉音调符号、转小写、只留字母。 */
    public static String cleanRomaji(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = Character.toLowerCase(s.charAt(i));
            switch (c) {
                case 'ā': case 'â': b.append("aa"); continue;
                case 'ī': case 'î': b.append("ii"); continue;
                case 'ū': case 'û': b.append("uu"); continue;
                case 'ē': case 'ê': b.append("ee"); continue;
                case 'ō': case 'ô': b.append("ou"); continue;
                default:
            }
            if (c >= 'a' && c <= 'z') b.append(c);
        }
        // QQ音乐 有些歌的罗马音是拼音式写法（xi し、qi ち、cu つ、xia しゃ、qiyo ちょ、wu う、yi い），
        // 平文式里不会出现这些字母组合，整行换成平文式再对齐
        return b.toString()
                .replaceAll("xiy?a", "sha").replaceAll("xiy?u", "shu").replaceAll("xiy?o", "sho").replace("xi", "shi")
                .replaceAll("qiy?a", "cha").replaceAll("qiy?u", "chu").replaceAll("qiy?o", "cho").replace("qi", "chi")
                .replace("cu", "tsu").replace("wu", "u").replace("yi", "i");
    }

    /** 一段平假名对应的罗马音正则（允许长音、は/へ/を 等多种写法）。 */
    public static String romajiPattern(String hira) {
        StringBuilder p = new StringBuilder();
        char prevVowel = 0;
        for (int i = 0; i < hira.length(); ) {
            char c = hira.charAt(i);
            // 促音：罗马音多写成双辅音（ippo、itchi），也有不写的（ipo）。只在后面还跟着辅音时才吃掉一个辅音，
            // 否则会把下一拍的辅音吃掉（ipo 被读成 い＋っ＋お）
            if (c == 'っ') { p.append("(?:[bcdfghjkmprstvwz](?=[bcdfghjkmprstvwyz])|)"); i++; continue; }
            if (c == 'ー') { p.append("[aiueo-]*"); i++; continue; }
            // ん：罗马音写 n 或 nn。第二个 n 后面若跟元音/y，它其实是下一个音节（ちゃん なに → chan nani）的开头，
            // 不能被 ん 吃掉，否则后面的读音整体错位（何 被标成 あに）
            if (c == 'ん') { p.append("n(?:n(?![aiueoy]))?'?"); prevVowel = 0; i++; continue; }
            // 历史假名（想ひ、思ふ、ゐる、こゑ）：罗马音常按现代读法写（omoi、omou、iru、koe）
            if (c == 'ゐ' || c == 'ゑ') {
                p.append(c == 'ゐ' ? "(?:wi|i)" : "(?:we|e)");
                prevVowel = c == 'ゐ' ? 'i' : 'e';
                i++;
                continue;
            }
            String two = i + 1 < hira.length() ? hira.substring(i, i + 2) : null;
            String r = two != null ? K2R.get(two) : null;
            int len = 2;
            if (r == null) { r = K2R.get(String.valueOf(c)); len = 1; }
            if (r == null) { i++; continue; }
            String alt;
            if (len == 1 && "あいうえお".indexOf(c) >= 0 && prevVowel != 0 && (prevVowel == r.charAt(0)
                    || (prevVowel == 'o' && c == 'う') || (prevVowel == 'e' && c == 'い'))) {
                alt = "(?:" + r + "|" + prevVowel + ")?";  // 长音：可写可不写
            } else {
                alt = "(?:" + r + altOf(r) + ")";
                if (c == 'は') alt = "(?:ha|wa)";
                else if (c == 'へ') alt = "(?:he|e)";
                else if (c == 'を') alt = "(?:wo|o)";
                else if (len == 1 && c == 'ひ') alt = "(?:hi|i)";
                else if (len == 1 && c == 'ふ') alt = "(?:fu|hu|u)";
                else if (len == 1 && c == 'ほ') alt = "(?:ho|o)";
            }
            p.append(alt);
            prevVowel = r.charAt(r.length() - 1);
            i += len;
        }
        return p.toString();
    }

    private static String altOf(String r) {
        switch (r) {
            case "shi": return "|si";
            case "chi": return "|ti";
            case "tsu": return "|tu";
            case "fu": return "|hu";
            case "ji": return "|zi|di";
            case "zu": return "|du";
            case "sha": return "|sya";
            case "shu": return "|syu";
            case "sho": return "|syo";
            case "cha": return "|tya|cya";
            case "chu": return "|tyu|cyu";
            case "cho": return "|tyo|cyo";
            case "ja": return "|zya|jya";
            case "ju": return "|zyu|jyu";
            case "jo": return "|zyo|jyo";
            case "ra": return "|la";
            case "ri": return "|li";
            case "ru": return "|lu";
            case "re": return "|le";
            case "ro": return "|lo";
            default: return "";
        }
    }
}
