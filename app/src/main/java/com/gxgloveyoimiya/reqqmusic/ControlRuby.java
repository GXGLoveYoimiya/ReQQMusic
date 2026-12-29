package com.gxgloveyoimiya.reqqmusic;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.TextView;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 播放控件歌词的注音：系统播放控件只认纯文字，注音画不进去，所以分三段：
 * 1. 主进程 / 播放进程：整首注音完成后，把每句的注音合并写进 QQ音乐 数据目录的文件（{@link #save}）；
 *    App 在后台切歌时主进程不会加载歌词，播放进程自己接手整首注音并写文件，点进 App 也能直接复用缓存；
 * 2. QQ音乐 播放进程：把当前句写进媒体信息（标题）时，按标题查到注音，放进一个自定义字段 {@link #KEY}；
 * 3. 系统界面：播放卡片设置完歌名后，读这个字段，在卡片浮层上、歌名上方画假名（歌名文字本身不改）。
 * 自定义字段别的 App 和车机不认，不影响它们。
 */
final class ControlRuby {
    private ControlRuby() {}

    /** 媒体信息里的自定义字段：“起,止,读音;起,止,读音…”，位置按标题原文 */
    static final String KEY = "com.gxgloveyoimiya.reqqmusic.RUBY";
    /** 播放进程给 QQ音乐 的媒体信息打的标记：系统界面只缩小带这个标记的歌名，不动其他播放器 */
    static final String KEY_FIT = "com.gxgloveyoimiya.reqqmusic.FIT";
    /** 下面一行“歌名 · 歌手”里歌名部分的长度（播放进程写，系统界面读） */
    static final String KEY_SONG_LEN = "com.gxgloveyoimiya.reqqmusic.SONG_LEN";
    private static final String FILE = "reqqmusic_control_ruby.tsv";
    private static final String MAIN_SIG_FILE = "reqqmusic_main_sig";
    private static final int MAX_CACHED_LINES = 1500;

    // ---------------- 1. 共享注音缓存：读写文件 ----------------

    /** 把最近几首歌（第一首是当前这首）每句的注音合并写进文件；在注音线程里调用。 */
    private static final Object SAVE_LOCK = new Object();
    private static final Object TABLE_LOCK = new Object();

    static void save(List<List<String>> songs, Map<String, List<Furigana.Ruby>> cache) {
        synchronized (SAVE_LOCK) {
            // 主进程和播放进程都会写这个文件：读旧内容、合并、写回整个过程要加跨进程的文件锁，否则后写的会冲掉先写的
            try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(new File(file().getPath() + ".lock").toPath(),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
                 java.nio.channels.FileLock ignored = ch.lock()) {
                saveLocked(songs, cache);
            } catch (Throwable t) {
                Log.w(Hook.TAG, "控件注音：写文件失败 " + t);
            }
        }
    }

    private static void saveLocked(List<List<String>> songs, Map<String, List<Furigana.Ruby>> cache) {
        try {
            LinkedHashMap<String, String> merged = new LinkedHashMap<>();
            java.util.Set<String> gone = new java.util.HashSet<>(); // 用户设成不注音的：文件里的旧读音不再保留
            for (List<String> song : songs) for (int li = 0; li < song.size(); li++) {
                String line = song.get(li);
                if (line.indexOf('\t') >= 0 || line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0 || merged.containsKey(line)) continue;
                List<Furigana.Ruby> rs = cache.get(line);
                if (rs == null) continue;
                if (rs.isEmpty()) {
                    if (RubyFix.on && !RubyFix.fixesIn(line).isEmpty()) {
                        gone.add(line);
                        int d = line.indexOf(" - ");
                        if (li < 3 && d > 0) gone.add(line.substring(0, d).trim());
                    }
                    continue;
                }
                String enc = encode(rs);
                if (enc.isEmpty()) continue;
                String parts = encodeParts(rs);
                merged.put(line, parts.isEmpty() ? enc : enc + "\t" + parts); // 第三列：合并词的原分段
                // 开头“歌名 - 歌手”行：暂停时媒体标题只显示歌名，顺手把纯歌名也存一份
                int dash = line.indexOf(" - ");
                if (li < 3 && dash > 0) {
                    String pure = line.substring(0, dash).trim();
                    int lead = pure.isEmpty() ? 0 : line.indexOf(pure);
                    if (!pure.isEmpty() && !merged.containsKey(pure)) {
                        List<Furigana.Ruby> sub = new ArrayList<>();
                        for (Furigana.Ruby r : rs) {
                            if (r.start >= lead && r.end <= lead + pure.length())
                                sub.add(new Furigana.Ruby(r.start - lead, r.end - lead, r.reading));
                        }
                        if (!sub.isEmpty()) merged.put(pure, encode(sub));
                        else if (RubyFix.on && !RubyFix.fixesIn(line).isEmpty()) gone.add(pure);
                    }
                }
            }
            // 保留文件里之前算过的歌（最多留 MAX_CACHED_LINES 行），切回旧歌或点进 App 时不用重算
            File f = file();
            if (f.exists()) {
                for (String l : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                    if (merged.size() >= MAX_CACHED_LINES) break;
                    int tab = l.indexOf('\t');
                    if (tab <= 0) continue;
                    String k = l.substring(0, tab);
                    if (!merged.containsKey(k) && !gone.contains(k)) merged.put(k, l.substring(tab + 1));
                }
            }
            StringBuilder b = new StringBuilder();
            int count = 0;
            for (Map.Entry<String, String> e : merged.entrySet()) {
                if (++count > MAX_CACHED_LINES) break;
                b.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
            }
            File tmp = new File(f.getPath() + ".tmp." + android.os.Process.myPid());
            Files.write(tmp.toPath(), b.toString().getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(f)) {
                tmp.delete();
                Log.w(Hook.TAG, "控件注音：写文件失败");
            }
        } catch (Throwable t) {
            Log.w(Hook.TAG, "控件注音：写文件失败 " + t);
        }
    }

    /**
     * 共享缓存里存的是套过用户修改（注音纠错）的注音。纠错开关和上次启动时不一样时整个清掉，
     * 免得关了纠错还显示改过的读音（或开了却不显示）。主进程启动时调用。
     */
    private static volatile boolean fixStateSynced;

    static void syncFixState(boolean fixOn) {
        if (fixStateSynced) return;
        fixStateSynced = true;
        try {
            File f = file();
            File mark = new File(f.getParentFile(), "reqqmusic_ruby_fix_state");
            String now = SongCache.stamp(); // 含模块版本和纠错开关：模块更新后读音可能变了，旧的不能再用
            String was = mark.exists() ? new String(Files.readAllBytes(mark.toPath()), StandardCharsets.UTF_8).trim() : "0";
            if (now.equals(was)) return;
            synchronized (SAVE_LOCK) {
                try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(new File(f.getPath() + ".lock").toPath(),
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
                     java.nio.channels.FileLock ignored = ch.lock()) {
                    if (f.exists() && !f.delete()) return;
                }
            }
            Files.write(mark.toPath(), now.getBytes(StandardCharsets.UTF_8));
            Log.i(Hook.TAG, "模块更新或注音纠错开关已变，清空共享注音缓存");
        } catch (Throwable t) {
            Log.w(Hook.TAG, "控件注音：清缓存失败 " + t);
        }
    }

    /** 主进程收到新歌歌词时立刻打个标记，避免播放进程重复加载词典。 */
    static void markMainSong(String sig) {
        try {
            File f = sigFile();
            File tmp = new File(f.getPath() + ".tmp." + android.os.Process.myPid());
            Files.write(tmp.toPath(), sig.getBytes(StandardCharsets.UTF_8));
            tmp.renameTo(f);
        } catch (Throwable ignored) {
        }
    }

    /** 最近 5 秒内主进程是否已经接手了这首歌。 */
    private static boolean mainHandled(String sig) {
        try {
            File f = sigFile();
            if (!f.exists()) return false;
            if (System.currentTimeMillis() - f.lastModified() > 5000) return false;
            String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            return sig.equals(s);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 尝试直接从共享缓存文件把整首歌的注音装进 sentenceCache（比如后台切歌时播放进程已经算好了）。
     * 命中返回 true，调用方可跳过 1.5 秒延迟和词典加载，立刻显示注音。
     */
    static boolean loadSongInto(List<Object[]> lines, Map<String, List<Furigana.Ruby>> sentenceCache, List<String> outTexts) {
        try {
            if (!Hook.japaneseSong(lines)) return false;

            if (!songAlreadyCached(lines)) return false;
            Map<String, String> m = currentTable();

            outTexts.clear();
            for (Object[] l : lines) {
                String t = (String) l[0];
                outTexts.add(t);
                String enc = m.get(t);
                if (enc != null) sentenceCache.put(t, RubyFix.apply(t, decode(enc, partsTable.get(t))));
                // 缓存里没有、但可能需要注音的行不写空结果，显示时由 App 按需补算
                else if (!Kana.hasRubyTarget(t)) sentenceCache.put(t, Collections.emptyList());
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static String encode(List<Furigana.Ruby> rs) {
        StringBuilder b = new StringBuilder();
        for (Furigana.Ruby r : rs) {
            if (r.reading.isEmpty()) continue;
            if (b.length() > 0) b.append(';');
            b.append(r.start).append(',').append(r.end).append(',').append(r.reading);
        }
        return b.toString();
    }

    /**
     * 合并词的原分段（App 里折行把合并词切开时退回用）：“序号=起,止,读音/起,止,读音;…”，
     * 序号是该词在 encode 结果里的位置。
     */
    static String encodeParts(List<Furigana.Ruby> rs) {
        StringBuilder b = new StringBuilder();
        int i = 0;
        for (Furigana.Ruby r : rs) {
            if (r.reading.isEmpty()) continue; // 和 encode 一样跳过，序号才对得上
            if (r.parts != null && !r.parts.isEmpty()) {
                if (b.length() > 0) b.append(';');
                b.append(i).append('=');
                for (int j = 0; j < r.parts.size(); j++) {
                    Furigana.Ruby x = r.parts.get(j);
                    if (j > 0) b.append('/');
                    b.append(x.start).append(',').append(x.end).append(',').append(x.reading);
                }
            }
            i++;
        }
        return b.toString();
    }

    static List<Furigana.Ruby> decode(String enc, String parts) {
        List<Furigana.Ruby> out = decode(enc);
        if (parts == null || parts.isEmpty()) return out;
        for (String item : parts.split(";")) {
            int eq = item.indexOf('=');
            if (eq <= 0) continue;
            try {
                int i = Integer.parseInt(item.substring(0, eq));
                if (i < 0 || i >= out.size()) continue;
                List<Furigana.Ruby> ps = decode(item.substring(eq + 1).replace('/', ';'));
                Furigana.Ruby r = out.get(i);
                if (!ps.isEmpty()) out.set(i, new Furigana.Ruby(r.start, r.end, r.reading, ps));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    private static List<Furigana.Ruby> decode(String enc) {
        List<Furigana.Ruby> out = new ArrayList<>();
        if (enc == null || enc.isEmpty()) return out;
        for (String part : enc.split(";")) {
            String[] x = part.split(",", 3);
            if (x.length < 3) continue;
            try {
                out.add(new Furigana.Ruby(Integer.parseInt(x[0]), Integer.parseInt(x[1]), x[2]));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    private static File file() throws Exception {
        android.app.Application app = (android.app.Application) Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null);
        return new File(app.getFilesDir(), FILE);
    }

    private static File sigFile() throws Exception {
        android.app.Application app = (android.app.Application) Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null);
        return new File(app.getFilesDir(), MAIN_SIG_FILE);
    }

    // ---------------- 2. 播放进程：给媒体信息加字段 + 后台切歌兜底注音 ----------------

    private static volatile Map<String, String> table = new HashMap<>();
    /** 行 → 合并词的原分段（只主进程命中缓存时用） */
    private static volatile Map<String, String> partsTable = new HashMap<>();
    private static volatile String tableStamp = "";
    private static volatile boolean reloading;
    private static Handler mainHandler;
    private static volatile String lastPlayerSong;
    private static volatile MediaSession lastSession;
    private static volatile MediaMetadata lastRawMeta;
    private static final ThreadLocal<Boolean> reemitting = new ThreadLocal<>();

    static void initPlayer(ClassLoader cl) {
        XposedHelpers.findAndHookMethod("android.media.session.MediaSession", null, "setMetadata", MediaMetadata.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                MediaMetadata md = (MediaMetadata) p.args[0];
                if (md == null) return;
                String title = md.getString(MediaMetadata.METADATA_KEY_TITLE);
                if (title == null || title.isEmpty()) return;
                if (!Boolean.TRUE.equals(reemitting.get())) {
                    lastSession = (MediaSession) p.thisObject;
                    lastRawMeta = md;
                }
                String enc = lookup(title);
                if (enc == null) return;
                p.args[0] = withRuby(md, enc);
            }
        });
        hookPlayerLyrics(cl);
        Log.i(Hook.TAG, "控件注音：播放进程已挂钩");
    }

    /**
     * 给 MediaMetadata 附加注音字段。
     * 不能直接用 new MediaMetadata.Builder(md)：Android 14+ 中从 MediaMetadataCompat
     * 反序列化出的 MediaMetadata 其 mBitmapDimensionLimit 可能为 0，
     * Builder(md) 构造器会把封面按该上限缩成 1x1 纯色方块。
     * 改用无参 Builder + 复制原始 Bundle，完整保留原封面位图。
     */
    /** 播放进程：给媒体信息打上“可缩小字号”的标记（“拆分播放控件中的长句”开启时） */
    static void markFit() {
        XposedHelpers.findAndHookMethod("android.media.session.MediaSession", null, "setMetadata", MediaMetadata.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                MediaMetadata md = (MediaMetadata) p.args[0];
                if (md == null || md.containsKey(KEY_FIT) || !isLyricLine(md)) return; // 只给正经歌词行打标记
                p.args[0] = withExtra(md, KEY_FIT, "1");
            }
        });
    }

    /** 当前这首歌的歌词行（拆分后），播放进程里用来认出“歌名一栏现在是歌词” */
    private static volatile java.util.Set<String> lyricLines = java.util.Collections.emptySet();

    private static void rememberLines(Object k) {
        try {
            java.util.Set<String> set = new java.util.HashSet<>();
            for (Object u : (List<?>) XposedHelpers.getObjectField(k, "e")) {
                Object t = XposedHelpers.getObjectField(u, "a");
                if (t instanceof String) set.add(((String) t).trim());
            }
            lyricLines = set;
        } catch (Throwable ignored) {
        }
    }

    /**
     * 歌名一栏这时显示的是不是一行正经歌词：必须是当前歌词里的某一行。
     * 暂停、刚切歌时显示的是歌名本身，不在歌词里；署名、版权声明、“歌名 - 歌手”等信息行也不算。
     */
    private static boolean isLyricLine(MediaMetadata md) {
        String title = md.getString(MediaMetadata.METADATA_KEY_TITLE);
        if (title == null || title.trim().isEmpty() || !lyricLines.contains(title.trim())) return false;
        return isPlainLine(title);
    }

    /** 不是信息行（系统界面里只有这句文字可看） */
    private static boolean isPlainLine(String t) {
        return !isInfoLine(t) && !t.contains(" - ");
    }

    private static MediaMetadata withRuby(MediaMetadata md, String enc) {
        return withExtra(md, KEY, enc);
    }

    static MediaMetadata withExtra(MediaMetadata md, String key, String val) {
        try {
            android.os.Bundle orig = (android.os.Bundle) XposedHelpers.getObjectField(md, "mBundle");
            if (orig != null) {
                MediaMetadata.Builder b = new MediaMetadata.Builder();
                XposedHelpers.setObjectField(b, "mBundle", new android.os.Bundle(orig));
                return b.putString(key, val).build();
            }
        } catch (Throwable t) {
            Log.w(Hook.TAG, "控件注音：复制媒体信息失败 " + t);
        }
        return new MediaMetadata.Builder(md).putString(key, val).build();
    }

    /**
     * 挂钩播放进程的歌词加载：App 在后台切歌时主进程不加载歌词，
     * 播放进程等 300ms 确认主进程没接手且缓存未命中后，直接整首注音并写共享缓存。
     */
    private static void hookPlayerLyrics(ClassLoader cl) {
        Class<?> bean = XposedHelpers.findClassIfExists("com.tencent.qqmusic.business.lyricnew.load.model.b", cl);
        Class<?> lyric = XposedHelpers.findClassIfExists("com.lyricengine.base.k", cl);
        if (bean == null || lyric == null) {
            Log.w(Hook.TAG, "控件注音：播放进程找不到歌词加载类");
            return;
        }
        final Handler h = new Handler(Looper.getMainLooper());
        XposedBridge.hookAllConstructors(bean, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                Object[] a = p.args;
                if (a == null || a.length < 4) return;
                Object lrc = a[1], roma = a[3];
                if (!lyric.isInstance(lrc)) return;
                final List<Object[]> lines = Hook.sentences(lrc);
                final List<Object[]> romaLines = lyric.isInstance(roma) ? Hook.sentences(roma) : Collections.emptyList();
                if (lines.isEmpty()) return;
                final String sig = lines.size() + "|" + romaLines.size() + "|" + lines.get(0)[0] + "|" + lines.get(lines.size() - 1)[0];
                if (sig.equals(lastPlayerSong)) return;
                lastPlayerSong = sig;

                h.postDelayed(() -> Hook.runInWorker(() -> {
                    if (!sig.equals(lastPlayerSong)) return; // 已经又切歌了
                    if (mainHandled(sig)) return; // 前台由主进程负责，不重复加载词典
                    if (songAlreadyCached(lines) && SongCache.has(lines, romaLines)) { // 没有按歌的缓存 = 还有词没查过读音
                        reemitCurrentIfMatched();
                        return;
                    }
                    long t = System.currentTimeMillis();
                    Hook.annotateSong(lines, romaLines);
                    Log.i(Hook.TAG, "控件注音：后台整首注音完成，耗时 " + (System.currentTimeMillis() - t) + "ms");
                    reemitCurrentIfMatched();
                    Hook.scheduleRelease();
                }), 1200);
            }
        });
    }

    /** 刚注完音后，如果当前正在显示的那一句刚好有了注音，补发一次元数据让通知栏立刻刷出假名；只在注音线程调用 */
    private static void reemitCurrentIfMatched() {
        reemitCurrent(false);
    }

    /** gone：这一句的注音刚被用户去掉，没有注音也要补发，好把旧的假名撤下来 */
    private static void reemitCurrent(boolean gone) {
        MediaSession s = lastSession;
        MediaMetadata md = lastRawMeta;
        if (s == null || md == null) return;
        String title = md.getString(MediaMetadata.METADATA_KEY_TITLE);
        if (title == null || title.isEmpty()) return;
        if (!gone && currentTable().get(title) == null) return; // 在注音线程里调用，可以读文件
        if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper());
        mainHandler.post(() -> {
            if (lastRawMeta != md || lastSession != s) return; // 这期间已经换了一句
            reemitting.set(Boolean.TRUE);
            try {
                s.setMetadata(md);
            } catch (Throwable ignored) {
            } finally {
                reemitting.set(Boolean.FALSE);
            }
        });
    }

    private static boolean songAlreadyCached(List<Object[]> lines) {
        Map<String, String> m = currentTable();
        if (m.isEmpty()) return false;
        int need = 0, hit = 0;
        for (int i = 0; i < lines.size(); i++) {
            String t = (String) lines.get(i)[0];
            if (!Kana.hasRubyTarget(t)) continue;
            if (i < 3 && t.indexOf(" - ") > 0) continue; // 标题行可能含未查到的人名，不计入门槛
            if (Furigana.isCredit(t)) continue;
            if (!Kana.looksJapanese(t) && Kana.chineseText(t)) continue;
            need++;
            if (m.containsKey(t) || RubyFix.on && !RubyFix.fixesFor(t).isEmpty()) hit++; // 用户设成不注音的不在表里
        }
        return need > 0 && hit * 100 >= need * 85; // 至少 85% 的含汉字歌词行都在缓存里，才算整首命中
    }

    /** 文件的 inode + 修改时间（毫秒）+ 大小；同秒内连续写文件时只看 lastModified 会漏掉变化 */
    private static String fileStamp() throws Exception {
        File f = file();
        if (!f.exists()) return "";
        BasicFileAttributes attr = Files.readAttributes(f.toPath(), BasicFileAttributes.class);
        return attr.fileKey() + "|" + attr.lastModifiedTime().toMillis() + "|" + attr.size();
    }

    /** 读出最新的表（文件变了就重读）；会读文件、可能还要拆长句，不要在主线程调用 */
    private static Map<String, String> currentTable() {
        synchronized (TABLE_LOCK) {
            try {
                return reloadTable();
            } catch (Throwable e) {
                return table;
            }
        }
    }

    private static Map<String, String> reloadTable() throws Exception {
        {
            String stamp = fileStamp();
            if (stamp.isEmpty()) {
                table = new HashMap<>();
                partsTable = new HashMap<>();
                tableStamp = "";
                return table;
            }
            File f = file();
            if (!stamp.equals(tableStamp)) {
                Map<String, String> m = new HashMap<>(), pm = new HashMap<>();
                for (String l : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                    int tab = l.indexOf('\t');
                    if (tab <= 0) continue;
                    String k = l.substring(0, tab), enc = l.substring(tab + 1);
                    int tab2 = enc.indexOf('\t');
                    if (tab2 >= 0) {
                        pm.put(k, enc.substring(tab2 + 1));
                        enc = enc.substring(0, tab2);
                    }
                    m.put(k, enc);
                    // 开了长句拆分时，为通知栏拆出的各段生成对应注音（每行的拆法记下来，文件更新时不用重算）
                    if (!splitOn) continue;
                    List<Segment> segs = splitMemo.get(k);
                    if (segs == null && !splitMemo.containsKey(k)) {
                        if (splitMemo.size() > 4000) splitMemo.clear();
                        segs = splitJapaneseLine(k);
                        splitMemo.put(k, segs);
                    }
                    if (segs != null) {
                        for (Segment seg : segs) {
                            String encSeg = sliceEncoded(enc, seg.start, seg.end);
                            if (!encSeg.isEmpty() && !m.containsKey(seg.text)) m.put(seg.text, encSeg);
                        }
                    }
                }
                table = m;
                partsTable = pm;
                tableStamp = stamp;
            }
        }
        return table;
    }

    /** 长句拆分已挂钩（只在播放进程、开关开启时为 true） */
    private static volatile boolean splitOn;
    /** 歌词行 → 拆分结果（null 表示不拆）；只在 currentTable 里（已加锁）读写 */
    private static final Map<String, List<Segment>> splitMemo = new HashMap<>();

    /**
     * 查一行的注音。在 setMetadata 里调用（可能是播放进程主线程），所以只读内存里的表；
     * 文件变了就交给注音线程重读，读完补发一次当前这句。
     */
    private static String lookup(String title) {
        try {
            if (!reloading && !fileStamp().equals(tableStamp)) {
                reloading = true;
                boolean had = table.containsKey(title);
                Hook.runInWorker(() -> {
                    boolean gone = false;
                    try {
                        gone = had && !currentTable().containsKey(title);
                    } finally {
                        reloading = false;
                    }
                    reemitCurrent(gone);
                });
            }
        } catch (Throwable ignored) {
        }
        String enc = table.get(title);
        int note = enc == null ? title.indexOf(" (") : -1; // 原色 (1st Take Ver.)：注音按括号前面的歌名查
        return note > 0 ? table.get(title.substring(0, note)) : enc;
    }

    // ---------------- 2.5 通知栏日文/英文长句均匀拆分为多段 ----------------

    /** 通知栏单行可完整显示的视觉宽度上限（以当前系统字体 1 个全角汉字宽为 1.0 计） */
    private static final float REMOTE_MAX_WIDTH_JP = 10.8f;
    private static final float REMOTE_MAX_WIDTH_EN = 9.5f;
    private static final int REMOTE_MAX_PARTS = 5;

    private static Paint measurePaint;
    private static float measureEm = 0f;

    /** 用当前系统默认粗体（与通知栏标题一致）实测字符宽度，自动适配宽体/自定义字体 */
    private static synchronized float measureWithSystemFont(String s, int from, int to) {
        if (measurePaint == null) {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setTextSize(100f);
            p.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            float em = p.measureText("漢");
            measurePaint = p;
            measureEm = em > 10f ? em : 100f;
        }
        return measurePaint.measureText(s, from, to) / measureEm;
    }

    static final class Segment {
        final String text;
        final int start, end;
        final float width;

        Segment(String text, int start, int end, float width) {
            this.text = text;
            this.start = start;
            this.end = end;
            this.width = width;
        }
    }

    private static final class CutCand {
        final int rs, re;
        final float cost;
        final float minSide;

        CutCand(int rs, int re, float cost, float minSide) {
            this.rs = rs;
            this.re = re;
            this.cost = cost;
            this.minSide = minSide;
        }
    }

    /** 计算子串的视觉宽度（优先用系统字体实测，异常时回退字符经验表） */
    private static float visualWidth(String s, int from, int to) {
        if (to <= from) return 0f;
        try {
            return measureWithSystemFont(s, from, to);
        } catch (Throwable ignored) {
        }
        float w = 0f;
        for (int i = from; i < to; i++) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t') w += 0.35f;
            else if ("ilIjtf1'!|.,:;".indexOf(c) >= 0) w += 0.40f;
            else if (c == 'm' || c == 'w' || c == 'M' || c == 'W') w += 0.92f;
            else if (c >= 'A' && c <= 'Z') w += 0.78f;
            else if (c <= 0x007F || (c >= 0xFF61 && c <= 0xFF9F)) w += 0.66f;
            else if ((c >= 0x3000 && c <= 0x9FFF) || (c >= 0xF900 && c <= 0xFAFF) || (c >= 0xFF00 && c <= 0xFFEF)) w += 1.0f;
            else w += 0.75f;
        }
        return w;
    }

    /**
     * 通用 N 段动态规划均匀切分器：
     * 按总宽度自动确定段数 k（2..REMOTE_MAX_PARTS），在保证每段不超出 maxW 的前提下，
     * 尽量让各段长度均匀并落在标点/助词/从句等自然边界上；若 k 段仍有溢出则自动尝试 k+1 段。
     */
    private static List<Segment> solveNWaySplit(String line, int ts, int te, List<CutCand> cands, float defaultMinSide, float maxW) {
        if (cands == null || cands.isEmpty()) return null;
        float totalW = visualWidth(line, ts, te);
        int kInit = Math.max(2, Math.min(REMOTE_MAX_PARTS, (int) Math.ceil(totalW / maxW)));

        List<Segment> best = runDpSplit(line, ts, te, cands, totalW, kInit, defaultMinSide, maxW);
        float bestMax = maxSegmentWidth(best);
        while ((best == null || bestMax > maxW) && kInit < REMOTE_MAX_PARTS) {
            kInit++;
            List<Segment> alt = runDpSplit(line, ts, te, cands, totalW, kInit, defaultMinSide, maxW);
            float altMax = maxSegmentWidth(alt);
            if (alt != null && (best == null || altMax < bestMax)) {
                best = alt;
                bestMax = altMax;
            } else {
                break;
            }
        }
        // 若因候选点不足导致无解，降级尝试更少段数
        for (int k = Math.min(kInit - 1, REMOTE_MAX_PARTS - 1); best == null && k >= 2; k--) {
            best = runDpSplit(line, ts, te, cands, totalW, k, defaultMinSide, maxW);
        }
        return best;
    }

    private static float maxSegmentWidth(List<Segment> segs) {
        if (segs == null || segs.isEmpty()) return Float.MAX_VALUE;
        float mx = 0f;
        for (Segment s : segs) if (s.width > mx) mx = s.width;
        return mx;
    }

    private static List<Segment> runDpSplit(String line, int ts, int te, List<CutCand> cands, float totalW, int k, float defaultMinSide, float maxW) {
        int m = cands.size() + 2; // 0 = start, 1..cands.size() = cuts, m-1 = end
        if (m - 1 < k) return null;

        float ideal = totalW / k;
        final float INF = 1e18f;
        float[][] dp = new float[k + 1][m];
        int[][] parent = new int[k + 1][m];
        for (int p = 0; p <= k; p++) {
            java.util.Arrays.fill(dp[p], INF);
            java.util.Arrays.fill(parent[p], -1);
        }
        dp[0][0] = 0f;

        for (int p = 1; p <= k; p++) {
            int jStart = (p == k) ? (m - 1) : p;
            int jEnd = (p == k) ? (m - 1) : (m - 1 - (k - p));
            for (int j = jStart; j <= jEnd; j++) {
                int segEnd = (j == m - 1) ? te : cands.get(j - 1).rs;
                float cutPen = (p == k) ? 0f : cands.get(j - 1).cost;
                float jMin = (p == k) ? defaultMinSide : cands.get(j - 1).minSide;
                for (int prev = p - 1; prev < j; prev++) {
                    if (dp[p - 1][prev] >= INF) continue;
                    int segStart = (prev == 0) ? ts : cands.get(prev - 1).re;
                    if (segEnd <= segStart) continue;
                    float prevMin = (prev == 0) ? defaultMinSide : cands.get(prev - 1).minSide;
                    float minSide = Math.max(jMin, prevMin);
                    float w = visualWidth(line, segStart, segEnd);
                    if (w < minSide) continue;
                    float ov = Math.max(0f, w - maxW);
                    float diff = w - ideal;
                    float sc = dp[p - 1][prev]
                            + ov * ov * 10.0f + ov * 8.0f
                            + diff * diff * 0.35f + Math.abs(diff) * 0.4f
                            + cutPen;
                    if (sc < dp[p][j]) {
                        dp[p][j] = sc;
                        parent[p][j] = prev;
                    }
                }
            }
        }

        if (dp[k][m - 1] >= INF) return null;
        int[] idxs = new int[k + 1];
        int cur = m - 1;
        for (int p = k; p >= 0; p--) {
            idxs[p] = cur;
            cur = (p > 0) ? parent[p][cur] : -1;
        }
        List<Segment> res = new ArrayList<>(k);
        for (int t = 0; t < k; t++) {
            int a = (idxs[t] == 0) ? ts : cands.get(idxs[t] - 1).re;
            int b = (idxs[t + 1] == m - 1) ? te : cands.get(idxs[t + 1] - 1).rs;
            res.add(new Segment(line.substring(a, b), a, b, visualWidth(line, a, b)));
        }
        return res;
    }

    private static boolean isSplitSpace(char c) {
        return c == ' ' || c == '\u3000' || c == '\t';
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    /** 拼音文字的字母：拉丁字母（含 é ñ ü ß 等）、西里尔字母、希腊字母 */
    private static boolean isAlphaLetter(char c) {
        if (c < 0x80) return isAsciiLetter(c);
        if (!Character.isLetter(c)) return false;
        Character.UnicodeScript sc = Character.UnicodeScript.of(c);
        return sc == Character.UnicodeScript.LATIN || sc == Character.UnicodeScript.CYRILLIC || sc == Character.UnicodeScript.GREEK;
    }

    private static boolean isKanjiChar(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF) || c == '々';
    }

    private static boolean isHiraChar(char c) {
        return c >= 0x3041 && c <= 0x3096;
    }

    private static boolean isKataChar(char c) {
        return (c >= 0x30A1 && c <= 0x30FA) || c == 'ー';
    }

    private static final String PUNCT_AFTER = "、。！？!?,.…・―—」』）)";
    private static final String[] MULTI_PARTICLES = {
            "けれど", "ながら", "ばかり", "くらい", "ぐらい", "だって",
            "から", "まで", "より", "けど", "のに", "ので", "ても", "でも",
            "って", "だけ", "しか", "たら", "なら", "つつ"
    };
    private static final String SINGLE_PARTICLES = "はがをにでともへやの";
    private static final String NO_START_CHARS = "、。！？!?,.…・―—」』）)ーっゃゅょぁぃぅぇぉッャュョァィゥェォ";
    private static final String MULTI_BAD_NEXT = "はがをにでともへのだなじしよねさかけ";
    private static final String TTE_EXTRA_BAD_NEXT = "たているくきみあお";

    /**
     * 判断一条日文歌词是否过长且有合理切分点；若满足则均匀拆成 2..4 段。
     * 优先在空格处切分；若无合适空格，再兜底尝试在标点、助词或て/で形边界切分（宁缺毋滥）。
     * 只针对日文歌词（含假名，或不含简体专用字的汉字行，跳过署名行）。
     */
    static List<Segment> splitJapaneseLine(String line) {
        if (line == null || line.isEmpty()) return null;
        if (Furigana.isCredit(line)) return null;
        if (!Kana.looksJapanese(line) && (!Kana.hasKanji(line) || Kana.chineseText(line))) return null;

        int n = line.length();
        int ts = 0, te = n;
        while (ts < te && isSplitSpace(line.charAt(ts))) ts++;
        while (te > ts && isSplitSpace(line.charAt(te - 1))) te--;
        if (te - ts < 6) return null;
        if (visualWidth(line, ts, te) <= REMOTE_MAX_WIDTH_JP) return null;

        // 1. 优先在空格处切
        List<Segment> res = splitAtSpaces(line, ts, te);
        if (res != null) return res;

        // 2. 无空格兜底：仅在标点、助词或て/で形边界切分，绝不硬拆词中
        return splitByPunctOrParticle(line, ts, te);
    }

    /**
     * 中文长句：只在空格处切（中文歌词习惯用空格分句；没有空格就不拆，不在字中间硬切）。
     * 跳过署名行；宽度上限和日文一样按全角字算。
     */
    static List<Segment> splitChineseLine(String line) {
        if (line == null || line.isEmpty()) return null;
        if (Furigana.isCredit(line) || isZhCredit(line) || !Kana.hasKanji(line)) return null;
        int ts = 0, te = line.length();
        while (ts < te && isSplitSpace(line.charAt(ts))) ts++;
        while (te > ts && isSplitSpace(line.charAt(te - 1))) te--;
        if (te - ts < 6) return null;
        if (visualWidth(line, ts, te) <= REMOTE_MAX_WIDTH_JP) return null;
        return splitAtSpaces(line, ts, te);
    }

    /**
     * 中文长句没有空格时：先看标点，再看演唱停顿（逐字歌词里两个字之间明显更长的空档，
     * 通常是换气、断句的地方）。都没有就不拆，不在字中间硬切。u 是这句歌词对象（取逐字时间 u.g）。
     */
    static List<Segment> splitChineseNoSpace(String line, Object u) {
        if (line == null || line.isEmpty() || !Kana.hasKanji(line)) return null;
        int ts = 0, te = line.length();
        while (ts < te && isSplitSpace(line.charAt(ts))) ts++;
        while (te > ts && isSplitSpace(line.charAt(te - 1))) te--;
        if (te - ts < 6) return null;
        if (visualWidth(line, ts, te) <= REMOTE_MAX_WIDTH_JP) return null;

        java.util.TreeMap<Integer, Float> cost = new java.util.TreeMap<>(); // 切点位置 → 代价（越小越好）
        // 1. 标点后
        for (int i = ts + 1; i < te; i++) {
            if ("，、。！？；,!?;…".indexOf(line.charAt(i - 1)) >= 0 && NO_START_CHARS.indexOf(line.charAt(i)) < 0)
                cost.put(i, -2.5f);
        }
        // 2. 演唱停顿：字与字之间的空档明显长于这句的一般水平（中位数的 2.5 倍，且至少 150ms）
        try {
            Object g = u == null ? null : XposedHelpers.getObjectField(u, "g");
            if (g instanceof List && ((List<?>) g).size() >= 4) {
                List<?> chars = (List<?>) g;
                int n = chars.size();
                long[] gap = new long[n - 1];
                int[] at = new int[n - 1];
                for (int i = 0; i + 1 < n; i++) {
                    Object a = chars.get(i), b = chars.get(i + 1);
                    long endA = ((Number) XposedHelpers.getObjectField(a, "a")).longValue()
                            + ((Number) XposedHelpers.getObjectField(a, "b")).longValue();
                    gap[i] = ((Number) XposedHelpers.getObjectField(b, "a")).longValue() - endA;
                    at[i] = ((Number) XposedHelpers.getObjectField(b, "c")).intValue();
                }
                long[] sorted = gap.clone();
                java.util.Arrays.sort(sorted);
                long median = Math.max(0, sorted[sorted.length / 2]);
                long threshold = Math.max(150, median * 5 / 2);
                for (int i = 0; i < gap.length; i++) {
                    int pos = at[i];
                    if (gap[i] < threshold || pos <= ts || pos >= te) continue;
                    char nx = line.charAt(pos);
                    if (isSplitSpace(nx) || NO_START_CHARS.indexOf(nx) >= 0 || ZH_NO_START.indexOf(nx) >= 0) continue;
                    float c = -Math.min(3f, gap[i] / 200f);
                    Float old = cost.get(pos);
                    cost.put(pos, old == null ? c : Math.min(old, c) - 0.5f); // 标点和停顿重合，更可靠
                }
            }
        } catch (Throwable ignored) {
        }
        if (cost.isEmpty()) return null;
        List<CutCand> cands = new ArrayList<>();
        for (Map.Entry<Integer, Float> e : cost.entrySet()) cands.add(new CutCand(e.getKey(), e.getKey(), e.getValue(), 3.0f));
        return solveNWaySplit(line, ts, te, cands, 3.0f, REMOTE_MAX_WIDTH_JP);
    }

    /** 歌曲信息行里才会出现的词：版权声明、出品发行、公司名等 */
    private static final String[] INFO_WORDS = {"著作权", "版权", "未经", "授权", "翻唱", "翻录", "商用", "商业化",
            "纯音乐", "出品", "发行", "监制", "企划", "统筹", "有限公司", "工作室", "℗", "©", "Records", "Entertainment"};

    /**
     * 歌曲信息行（作词作曲等署名、出品公司、版权声明、开头的“歌名 - 歌手”）：
     * 播放控件里不拆、也不缩小字号。引言、旁白这类有内容的句子不算，照常处理。
     */
    static boolean isInfoLine(String line) {
        if (line == null || line.isEmpty()) return false;
        if (Furigana.isCredit(line) || isZhCredit(line) || isEnglishCredit(line)) return true;
        for (String w : INFO_WORDS) if (line.contains(w)) return true;
        return false;
    }

    /** 中文署名行：开头 30 个字以内有冒号（职务：名单）。正常歌词行几乎不带冒号 */
    private static boolean isZhCredit(String line) {
        int c = line.indexOf('：');
        if (c < 0) c = line.indexOf(':');
        return c > 0 && c <= 30;
    }

    /** 中文里不该出现在一段开头的字：语气词、结构助词等（切在它们前面会把“的眼眸”这类甩到下一段） */
    private static final String ZH_NO_START = "的了着过吗呢吧啊呀哦么嘛地得";

    /** 收集空格切分点（括号、引号里的尽量不切），均匀拆成几段；找不到合适的拆法返回 null */
    private static List<Segment> splitAtSpaces(String line, int ts, int te) {
        List<CutCand> spaceCands = new ArrayList<>();
        int quoteDepth = 0;
        int i = ts;
        while (i < te) {
            char ch = line.charAt(i);
            if (!isSplitSpace(ch)) {
                if ("「『（(".indexOf(ch) >= 0) quoteDepth++;
                else if ("」』）)".indexOf(ch) >= 0 && quoteDepth > 0) quoteDepth--;
                i++;
                continue;
            }
            int rs = i;
            while (i < te && isSplitSpace(line.charAt(i))) i++;
            int re = i;
            if (rs <= ts || re >= te) continue;

            float cost = 0f;
            boolean wideSpace = (re - rs >= 2) || line.charAt(rs) == '\u3000';
            char prev = line.charAt(rs - 1);
            char next = line.charAt(re);
            if (wideSpace || PUNCT_AFTER.indexOf(prev) >= 0) cost -= 1.8f;
            // 括号内侧的空格（“「 あの人は… 」”）不切：否则右括号会落到下一段开头，左括号留在上一段末尾
            if ("」』）)】".indexOf(next) >= 0 || "「『（(【".indexOf(prev) >= 0) continue;
            if (quoteDepth > 0) cost += 4.0f;
            if (isAlphaLetter(prev) && isAlphaLetter(next)) cost += 2.5f;
            spaceCands.add(new CutCand(rs, re, cost, 2.0f));
        }
        return solveNWaySplit(line, ts, te, spaceCands, 2.0f, REMOTE_MAX_WIDTH_JP);
    }

    /** 补助动词、助动词等：て/で、助词后面紧跟它们时不是新的一节（“喜んで|いる”不切） */
    private static final String[] AUX_START = {"いる", "いた", "いて", "いま", "いれ", "ある", "あっ", "あり", "あれ",
            "おく", "おい", "おこ", "おけ", "しま", "ちゃ", "じゃ", "くる", "くれ", "きた", "きて", "こな", "いく", "いけ", "いっ",
            "いか", "みる", "みて", "みた", "みよ", "ほし", "くだ", "もら", "あげ", "ない", "なか", "なく", "なけ", "です", "でし",
            "だろ", "しょ", "しな", "たま", "すぎ", "られ", "させ", "せる", "ばか", "ほど", "まで", "から", "だけ", "しか", "など", "なら", "けど", "けれ"};

    /** 系统自带的分词（ICU，按词典切日文）：下标处是不是词的边界；出错返回 null（只用自己的规则） */
    static boolean[] wordBounds(String s) {
        try {
            android.icu.text.BreakIterator bi = android.icu.text.BreakIterator.getWordInstance(java.util.Locale.JAPANESE);
            bi.setText(s);
            boolean[] r = new boolean[s.length() + 1];
            for (int p = bi.first(); p != android.icu.text.BreakIterator.DONE; p = bi.next()) r[p] = true;
            return r;
        } catch (Throwable t) {
            return null;
        }
    }

    /** cut 后面那个词（到下一个词边界）是不是能单独起头的实词：至少两个字，不是补助动词、助词 */
    private static boolean contentWordAt(String line, int cut, int te, boolean[] wb) {
        int q = cut + 1;
        while (q < te && !wb[q]) q++;
        if (q - cut < 2) return false;
        if ("っんゃゅょぁぃぅぇぉゎーがをはへやのねよさぞぜわ".indexOf(line.charAt(cut)) >= 0) return false;
        for (String a : AUX_START) if (line.startsWith(a, cut)) return false;
        return true;
    }

    /** cut 前一个字是单独的助词：它自己是一个词，前面那个词也不是单个平假名（“な/に”这种是分词没认出“なに”） */
    private static boolean particleToken(String line, int ts, int cut, boolean[] wb) {
        if (!wb[cut - 1] || cut - 2 < ts) return false;
        int j = cut - 2;
        while (j > ts && !wb[j]) j--;
        return cut - 1 - j >= 2 || !isHiraChar(line.charAt(cut - 2));
    }

    private static List<Segment> splitByPunctOrParticle(String line, int ts, int te) {
        List<CutCand> cands = new ArrayList<>();
        boolean[] wb = wordBounds(line);
        int quoteDepth = "「『（(".indexOf(line.charAt(ts)) >= 0 ? 1 : 0; // 循环从第 2 个字起看前一个字，第 1 个字在这里计入

        for (int cut = ts + 2; cut <= te - 2; cut++) {
            char prev = line.charAt(cut - 1);
            if (cut - 1 == ts) { /* 已在循环前计入 */ } else if ("「『（(".indexOf(prev) >= 0) quoteDepth++;
            else if ("」』）)".indexOf(prev) >= 0 && quoteDepth > 0) quoteDepth--;

            char nxt = line.charAt(cut);
            if (NO_START_CHARS.indexOf(nxt) >= 0 || isSplitSpace(nxt)) continue;

            boolean matched = false;
            boolean isNoParticle = false;
            float bonus = 0f;

            if (PUNCT_AFTER.indexOf(prev) >= 0) {
                matched = true;
                bonus = -2.5f;
            } else if (wb != null && !wb[cut]) {
                continue; // 系统分词认为这里在一个词中间
            } else {
                // 多字助词/接续词（けれど/ながら/から/まで/けど/のに/ので/ても/でも/って/だけ 等）
                String mpFound = null;
                for (String mp : MULTI_PARTICLES) {
                    int mlen = mp.length();
                    if (cut - ts >= mlen + 1 && line.regionMatches(cut - mlen, mp, 0, mlen)) {
                        char beforeMp = line.charAt(cut - mlen - 1);
                        if (isKanjiChar(beforeMp) || isHiraChar(beforeMp) || isKataChar(beforeMp)) {
                            mpFound = mp;
                            break;
                        }
                    }
                }
                if (mpFound != null) {
                    boolean skipMp = false;
                    if ("なら".equals(mpFound) && cut - ts >= 4 && line.regionMatches(cut - 4, "さよなら", 0, 4)) {
                        skipMp = true;
                    } else if (MULTI_BAD_NEXT.indexOf(nxt) >= 0) {
                        skipMp = true;
                    } else if ("って".equals(mpFound) && TTE_EXTRA_BAD_NEXT.indexOf(nxt) >= 0) {
                        skipMp = true;
                    }
                    if (!skipMp) {
                        matched = true;
                        bonus = (isKanjiChar(nxt) || isKataChar(nxt) || "「『（(".indexOf(nxt) >= 0) ? -1.5f : -0.5f;
                    }
                }

                // 单字助词（は/が/を/に/で/と/も/へ/や/の）
                if (!matched && SINGLE_PARTICLES.indexOf(prev) >= 0) {
                    char beforePrev = (cut - 2 >= ts) ? line.charAt(cut - 2) : 0;
                    boolean skipSingle = false;
                    if (prev == 'の' && ("こそあど".indexOf(beforePrev) >= 0
                            || (cut + 3 <= te && line.regionMatches(cut, "間にか", 0, 3)))) {
                        skipSingle = true;
                    } else if (prev == 'で' && nxt == '来') {
                        skipSingle = true;
                    }
                    if (!skipSingle) {
                        if (isKanjiChar(nxt) || isKataChar(nxt) || "「『（(".indexOf(nxt) >= 0 || isAsciiLetter(nxt)) {
                            matched = true;
                            isNoParticle = (prev == 'の');
                            bonus = isNoParticle ? 2.0f : -1.0f;
                        } else if (prev == 'を' && isHiraChar(nxt) && nxt != 'っ' && nxt != 'ん') {
                            matched = true;
                            bonus = -0.5f;
                        } else if (wb != null && "はがをにともで".indexOf(prev) >= 0 && particleToken(line, ts, cut, wb) && isHiraChar(nxt) && contentWordAt(line, cut, te, wb)) {
                            matched = true; // 助词后面接平假名写的实词（“あなたが|ひとり”）
                            bonus = 0.3f;
                        }
                    }
                }

                // て/で形接续：仅在后接汉字/片假名/引号且非补助动词“来”时切分
                if (!matched && (prev == 'て' || prev == 'で')) {
                    if (nxt != '来' && (isKanjiChar(nxt) || isKataChar(nxt) || "「『（(".indexOf(nxt) >= 0)) {
                        matched = true;
                        bonus = -0.3f;
                    } else if (wb != null && isHiraChar(nxt) && contentWordAt(line, cut, te, wb)) {
                        matched = true; // て/で形后面接平假名写的实词（“喜んで|あなた”）
                        bonus = 0.2f;
                    }
                }
            }

            if (!matched) continue;
            float cost = bonus + (quoteDepth > 0 ? 4.0f : 0f);
            cands.add(new CutCand(cut, cut, cost, isNoParticle ? 4.0f : 3.0f));
        }
        return solveNWaySplit(line, ts, te, cands, 3.0f, REMOTE_MAX_WIDTH_JP);
    }

    private static final java.util.HashSet<String> EN_CLAUSE_START = new java.util.HashSet<>(java.util.Arrays.asList(
            "and", "but", "or", "so", "yet", "because", "cause", "when", "while", "where",
            "if", "though", "although", "until", "til", "unless", "before", "after", "since",
            "that", "which", "who", "whom", "whose", "what", "how", "why", "then", "than", "as",
            // 法
            "et", "mais", "ou", "donc", "car", "quand", "lorsque", "lorsqu", "qu", "puisqu", "parce", "puisque", "si", "comme", "que", "qui", "où", "alors",
            // 西
            "y", "pero", "o", "porque", "cuando", "mientras", "donde", "aunque", "hasta", "quien", "como", "pues", "entonces", "ni",
            // 葡
            "e", "mas", "quando", "enquanto", "onde", "se", "embora", "quem", "então", "nem",
            // 意
            "ma", "perché", "mentre", "dove", "finché", "che", "chi", "come", "poi", "allora",
            // 德
            "und", "aber", "oder", "denn", "weil", "wenn", "als", "während", "wo", "ob", "obwohl", "bis", "dass", "doch", "sondern", "bevor", "nachdem",
            // 俄、乌
            "и", "но", "а", "или", "потому", "когда", "пока", "где", "если", "хотя", "что", "чтобы", "как", "кто", "который", "которая", "которые", "ведь", "тогда",
            "і", "й", "але", "або", "коли", "якщо", "що", "щоб", "як", "хто", "де"
    ));
    private static final java.util.HashSet<String> EN_PREP_START = new java.util.HashSet<>(java.util.Arrays.asList(
            "in", "on", "at", "to", "for", "with", "from", "into", "onto", "over", "under",
            "through", "across", "about", "around", "without", "within", "between", "behind",
            "beyond", "beneath", "beside", "above", "below", "against", "toward", "towards", "like",
            "dans", "sur", "sous", "avec", "pour", "sans", "vers", "chez", "contre", "entre", "depuis", "pendant", "malgré",
            "en", "con", "para", "por", "sin", "sobre", "bajo", "hacia", "desde",
            "em", "com", "sem", "até", "no", "na", "nos", "nas",
            "per", "senza", "su", "tra", "fra", "verso", "dentro", "sopra", "sotto", "nel", "nella",
            "auf", "mit", "für", "ohne", "über", "unter", "durch", "gegen", "nach", "bei", "von", "aus", "zwischen", "hinter", "vor",
            "в", "во", "на", "с", "со", "для", "без", "под", "над", "через", "из", "от", "до", "по", "про", "перед", "за", "между",
            "у", "з", "під"
    ));
    private static final java.util.HashSet<String> EN_BIND_PREV = new java.util.HashSet<>(java.util.Arrays.asList(
            "a", "an", "the", "my", "your", "his", "her", "its", "our", "their",
            "this", "that", "these", "those", "to", "of", "in", "on", "at", "for",
            "with", "by", "from", "into", "no", "not", "very", "so", "too", "as",
            "dont", "cant", "wont", "im", "youre", "were", "theyre", "its", "hes", "shes",
            "ill", "youll", "ive", "youve", "id", "youd", "isnt", "arent", "wasnt", "werent",
            // 法：冠词、物主、主语/宾语代词、介词
            "le", "la", "les", "un", "une", "des", "du", "de", "au", "aux", "mon", "ma", "mes", "ton", "ta", "tes", "son", "sa", "ses",
            "notre", "votre", "leur", "je", "tu", "il", "elle", "nous", "vous", "ils", "elles", "ne", "me", "te", "se", "ce", "cette", "ces",
            "dans", "sur", "avec", "pour", "sans", "à", "en", "y", "qui", "que",
            // 西
            "el", "los", "las", "una", "unos", "unas", "del", "al", "mi", "mis", "tus", "su", "sus", "nuestro", "nos", "lo", "le", "les",
            "con", "para", "por", "sin", "muy", "más", "este", "esta", "ese", "esa",
            // 葡
            "o", "os", "as", "um", "uma", "do", "da", "dos", "das", "ao", "meu", "minha", "teu", "tua", "seu", "sua", "lhe", "não",
            "em", "na", "com", "sem", "muito", "esse", "essa",
            // 意
            "il", "lo", "gli", "uno", "di", "della", "alla", "mio", "mia", "tuo", "suo", "mi", "ti", "si", "ci", "vi", "non", "nel", "per", "senza", "molto", "questo", "questa",
            // 德
            "der", "die", "das", "den", "dem", "des", "ein", "eine", "einen", "einem", "einer", "mein", "meine", "dein", "deine", "sein", "seine",
            "ich", "du", "er", "sie", "es", "wir", "ihr", "zu", "nicht", "im", "am", "auf", "mit", "für", "von", "vom", "zum", "zur", "sehr",
            // 俄、乌
            "не", "ни", "я", "ты", "он", "она", "мы", "вы", "они", "мой", "моя", "моё", "мои", "твой", "твоя", "твоё", "твои", "его", "её", "наш", "ваш",
            "в", "во", "на", "с", "со", "к", "ко", "по", "о", "об", "у", "за", "из", "от", "до", "для", "без", "под", "над", "это", "этот", "эта",
            "ти", "мій", "твій", "з"
    ));

    private static boolean looksEnglishLine(String s) {
        if (s == null || s.isEmpty()) return false;
        if (Kana.looksJapanese(s) || Kana.hasKanji(s)) return false;
        int letters = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0xAC00 && c <= 0xD7AF) return false; // 排除韩文
            if (isAlphaLetter(c)) letters++;
        }
        return letters >= 2;
    }

    private static boolean isEnglishCredit(String s) {
        if (s == null) return false;
        String t = s.trim().toLowerCase(java.util.Locale.ROOT);
        int colon = t.indexOf(':');
        if (colon < 0) colon = t.indexOf('：');
        if (colon > 0 && colon <= 24) {
            String head = t.substring(0, colon).trim();
            if (head.contains("lyric") || head.contains("compos") || head.contains("arrang")
                    || head.contains("produc") || head.contains("vocal") || head.contains("mix")
                    || head.contains("master") || head.contains("guitar") || head.contains("piano")
                    || head.contains("drum") || head.contains("bass") || head.contains("string")
                    || head.contains("record") || head.contains("music") || head.contains("words")
                    || head.contains("singer") || head.contains("artist")) {
                return true;
            }
        }
        return t.startsWith("written by ") || t.startsWith("composed by ")
                || t.startsWith("produced by ") || t.startsWith("arranged by ")
                || t.startsWith("lyrics by ") || t.startsWith("music by ")
                || t.startsWith("performed by ");
    }

    /** 词里有撇号时，取撇号后（tail）或撇号前（head）那部分的小写字母；没有撇号返回空串 */
    private static String elided(String s, int from, int to, boolean tail) {
        int ap = -1;
        for (int i = from; i < to; i++) {
            char c = s.charAt(i);
            if (c == '\'' || c == '\u2019') { ap = i; if (!tail) break; }
        }
        if (ap < 0) return "";
        return tail ? extractWordClean(s, ap + 1, to) : extractWordClean(s, from, ap);
    }

    private static String extractWordClean(String s, int from, int to) {
        StringBuilder sb = new StringBuilder(to - from);
        for (int i = from; i < to; i++) {
            char c = s.charAt(i);
            if (Character.isLetter(c)) sb.append(Character.toLowerCase(c)); // 撇号等去掉：don't → dont，l'amour → lamour
        }
        return sb.toString();
    }

    /**
     * 判断一条英文歌词是否过长且有合理空格切分点；按词边界均匀拆成 2..4 段。
     * 优先在标点后、从句连词/介词前切分，避免把冠词/介词/代词缩写与其修饰词劈开。
     */
    static List<Segment> splitEnglishLine(String line) {
        if (line == null || line.isEmpty()) return null;
        if (Furigana.isCredit(line) || isEnglishCredit(line)) return null;
        if (!looksEnglishLine(line)) return null;

        int n = line.length();
        int ts = 0, te = n;
        while (ts < te && isSplitSpace(line.charAt(ts))) ts++;
        while (te > ts && isSplitSpace(line.charAt(te - 1))) te--;
        if (te - ts < 10) return null;
        if (visualWidth(line, ts, te) <= REMOTE_MAX_WIDTH_EN) return null;

        List<CutCand> cands = new ArrayList<>();
        int quoteDepth = 0;
        int i = ts;
        while (i < te) {
            char ch = line.charAt(i);
            if (!isSplitSpace(ch)) {
                if ("([（「『".indexOf(ch) >= 0) quoteDepth++;
                else if (")]）」』".indexOf(ch) >= 0 && quoteDepth > 0) quoteDepth--;
                i++;
                continue;
            }
            int rs = i;
            while (i < te && isSplitSpace(line.charAt(i))) i++;
            int re = i;
            if (rs <= ts || re >= te) continue;

            float cost = 0f;
            char prev = line.charAt(rs - 1);
            char next = line.charAt(re);
            if (")]）」』】".indexOf(next) >= 0 || "([（「『【".indexOf(prev) >= 0) continue; // 括号内侧的空格不切
            boolean hasPunct = ",.!?;:…—–-)]”\"".indexOf(prev) >= 0;
            if (hasPunct) {
                cost -= 4.5f;
            } else {
                int pwStart = rs - 1;
                while (pwStart > ts && !isSplitSpace(line.charAt(pwStart - 1))) pwStart--;
                int nwEnd = re;
                while (nwEnd < te && !isSplitSpace(line.charAt(nwEnd))) nwEnd++;

                String prevWord = extractWordClean(line, pwStart, rs);
                String nextWord = extractWordClean(line, re, nwEnd);

                // 法语、意大利语的省音：d'un、l'amour 看撇号后面的词；qu'on、c'est 看撇号前面的词
                String prevTail = elided(line, pwStart, rs, true);
                String nextHead = elided(line, re, nwEnd, false);

                if (EN_CLAUSE_START.contains(nextWord) || EN_CLAUSE_START.contains(nextHead)) cost -= 2.2f;
                else if (EN_PREP_START.contains(nextWord)) cost -= 1.0f;

                if (EN_BIND_PREV.contains(prevWord) || EN_BIND_PREV.contains(prevTail)) cost += 4.5f;
            }

            if (")]）」』".indexOf(next) >= 0) cost += 6.0f;
            else if (quoteDepth > 0) cost += 4.0f;

            cands.add(new CutCand(rs, re, cost, 2.2f));
        }
        return solveNWaySplit(line, ts, te, cands, 2.2f, REMOTE_MAX_WIDTH_EN);
    }

    /** 从整句编码好的注音串里切出 [start, end) 子串对应的注音，并平移下标 */
    private static String sliceEncoded(String enc, int start, int end) {
        if (enc == null || enc.isEmpty()) return "";
        StringBuilder b = new StringBuilder();
        for (String part : enc.split(";")) {
            String[] x = part.split(",", 3);
            if (x.length < 3) continue;
            try {
                int s = Integer.parseInt(x[0]), e = Integer.parseInt(x[1]);
                if (s >= start && e <= end) {
                    if (b.length() > 0) b.append(';');
                    b.append(s - start).append(',').append(e - start).append(',').append(x[2]);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return b.toString();
    }

    /**
     * 挂钩播放进程的 RemoteLyricController.onLoadSuc：
     * 仅对日文歌中过长且含空格的歌词，按最合理的空格拆成前后两句（优先用逐字时间戳，无逐字则按宽度比例），
     * 替换 RemoteLyricController 持有的歌词副本（不影响 App 内歌词页）。
     */
    static void hookRemoteSplit(ClassLoader cl) {
        try {
            Class<?> rlc = XposedHelpers.findClassIfExists("com.tencent.qqmusicplayerprocess.servicenew.mediasession.RemoteLyricController", cl);
            final Class<?> lyricCls = XposedHelpers.findClassIfExists("com.lyricengine.base.k", cl);
            if (rlc == null || lyricCls == null) {
                Log.w(Hook.TAG, "控件歌词：找不到 RemoteLyricController，跳过日文长句拆分");
                return;
            }
            java.lang.reflect.Field kf = null;
            for (java.lang.reflect.Field f : rlc.getDeclaredFields()) {
                if (f.getType() == lyricCls) { kf = f; break; }
            }
            if (kf == null) {
                Log.w(Hook.TAG, "控件歌词：找不到 RemoteLyricController 歌词字段");
                return;
            }
            kf.setAccessible(true);
            final java.lang.reflect.Field lyricField = kf;
            // 下面用到的混淆名（u.a/b/c/g、u.i() 复制一句、RemoteLyricController.B() 刷新）先核对，QQ音乐 更新后对不上就不拆
            Class<?> sentCls = XposedHelpers.findClassIfExists("com.lyricengine.base.u", cl);
            Method copy = null;
            if (sentCls != null) for (Method m : sentCls.getDeclaredMethods())
                if (m.getName().equals("i") && m.getParameterTypes().length == 0 && m.getReturnType() == sentCls) copy = m;
            boolean fieldsOk = false;
            try {
                fieldsOk = sentCls != null && sentCls.getDeclaredField("a").getType() == String.class
                        && sentCls.getDeclaredField("b").getType() == long.class
                        && sentCls.getDeclaredField("c").getType() == long.class;
            } catch (NoSuchFieldException ignored) {
            }
            if (copy == null || !fieldsOk) {
                Log.w(Hook.TAG, "控件歌词：歌词句子类对不上，跳过长句拆分");
                return;
            }
            Method refresh = null;
            for (Method m : rlc.getDeclaredMethods())
                if (m.getName().equals("B") && m.getParameterTypes().length == 0 && m.getReturnType() == void.class) refresh = m;
            if (refresh != null) refresh.setAccessible(true);
            final Method refreshM = refresh;

            int hooked = 0;
            for (Method m : rlc.getDeclaredMethods()) {
                if (!m.getName().equals("onLoadSuc") || m.getParameterTypes().length != 1) continue;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Object origK = lyricField.get(p.thisObject);
                            if (origK == null) return;
                            Object splitK = buildSplitLyric(origK, lyricCls);
                            rememberLines(splitK != null ? splitK : origK);
                            if (splitK == null) return;
                            lyricField.set(p.thisObject, splitK);
                            if (refreshM != null) refreshM.invoke(p.thisObject);
                        } catch (Throwable t) {
                            Log.w(Hook.TAG, "控件歌词：日文长句拆分失败 " + t);
                        }
                    }
                });
                hooked++;
            }
            if (hooked > 0) {
                splitOn = true;
                Log.i(Hook.TAG, "控件歌词：已挂钩日文长句拆分");
            }
        } catch (Throwable t) {
            Log.w(Hook.TAG, "控件歌词：挂钩日文长句拆分失败 " + t);
        }
    }

    private static Object buildSplitLyric(Object origK, Class<?> lyricCls) throws Exception {
        Object rawList = XposedHelpers.getObjectField(origK, "e");
        if (!(rawList instanceof List)) return null;
        List<?> origList = (List<?>) rawList;
        if (origList.isEmpty()) return null;

        // 按整首判断是否日文歌或英文歌（跳过前 3 行歌名 - 歌手和署名行，中文/韩文歌不拆）
        int cjk = 0, kana = 0, en = 0, total = 0;
        for (int i = 0; i < origList.size(); i++) {
            Object u = origList.get(i);
            Object tObj = XposedHelpers.getObjectField(u, "a");
            if (!(tObj instanceof String)) continue;
            String t = (String) tObj;
            if (i < 3 && t.indexOf(" - ") > 0) continue;
            if (Furigana.isCredit(t) || isEnglishCredit(t)) continue;
            if (t.trim().isEmpty()) continue;
            total++;
            boolean k = Kana.looksJapanese(t);
            if (k || Kana.hasKanji(t)) cjk++;
            if (k) kana++;
            if (looksEnglishLine(t)) en++;
        }
        boolean isJp = cjk > 0 && kana * 10 >= cjk * 3 && cjk * 5 >= total; // 和 Hook.japaneseSong 一致
        boolean isEn = !isJp && (en >= 3 && total > 0 && en * 10 >= total * 5);
        // 中文歌：含汉字的行占三成以上、假名很少（韩文歌没有汉字，不会算进来）
        boolean isZh = !isJp && !isEn && cjk > 0 && cjk * 10 >= total * 3;
        if (!isJp && !isEn && !isZh) return null;

        List<Object> out = new ArrayList<>();
        int splitCount = 0;
        for (int i = 0; i < origList.size(); i++) {
            Object u = origList.get(i);
            Object tObj = XposedHelpers.getObjectField(u, "a");
            if (!(tObj instanceof String)) { out.add(u); continue; }
            String text = (String) tObj;
            if ((i < 3 && text.indexOf(" - ") > 0) || isInfoLine(text)) { out.add(u); continue; }
            List<Segment> segs = isJp ? splitJapaneseLine(text) : isZh ? splitChineseLine(text) : null;
            if (segs == null && isZh) segs = splitChineseNoSpace(text, u);
            if (segs == null) segs = splitEnglishLine(text);
            if (segs == null || segs.size() < 2) { out.add(u); continue; }

            long start = XposedHelpers.getLongField(u, "b");
            long dur = XposedHelpers.getLongField(u, "c");
            long nextStart = (i + 1 < origList.size()) ? XposedHelpers.getLongField(origList.get(i + 1), "b") : -1L;
            long end = dur > 0 ? start + dur : (nextStart > start ? nextStart : -1L);
            if (nextStart > start && (end <= start || end > nextStart)) end = nextStart;
            if (end <= start + 500) { out.add(u); continue; }

            long[] times = findSplitTimes(u, segs, start, end);
            for (int j = 0; j < segs.size(); j++) {
                Segment seg = segs.get(j);
                Object uj = XposedHelpers.callMethod(u, "i");
                XposedHelpers.setObjectField(uj, "a", seg.text);
                XposedHelpers.setObjectField(uj, "b", times[j]);
                XposedHelpers.setObjectField(uj, "c", Math.max(100L, times[j + 1] - times[j]));
                out.add(uj);
            }
            splitCount++;
        }
        if (splitCount == 0) return null;

        Object copyK = lyricCls.getConstructor(lyricCls).newInstance(origK);
        XposedHelpers.setObjectField(copyK, "e", new java.util.concurrent.CopyOnWriteArrayList<>(out));
        Log.i(Hook.TAG, "控件歌词：" + (isJp ? "日文" : isZh ? "中文" : "拼音文字") + "长句拆分 " + splitCount + " 句（" + origList.size() + " → " + out.size() + " 句）");
        return copyK;
    }

    /** 优先从逐字时间戳（u.g）取各分段首字的精确开始时间，缺失的边界按视觉宽度比例插值 */
    private static long[] findSplitTimes(Object u, List<Segment> segs, long start, long end) {
        int k = segs.size();
        long[] times = new long[k + 1];
        times[0] = start;
        times[k] = end;

        // 1. 尝试从逐字时间戳取各分段起点的精确时间
        try {
            Object charsObj = XposedHelpers.getObjectField(u, "g");
            if (charsObj instanceof List) {
                List<?> chars = (List<?>) charsObj;
                long prevT = start;
                for (int j = 1; j < k; j++) {
                    int targetIdx = segs.get(j).start;
                    long minAllowed = prevT + 200;
                    long maxAllowed = end - 200L * (k - j);
                    if (minAllowed > maxAllowed) break;
                    for (Object ch : chars) {
                        if (ch == null) continue;
                        int idx = ((Number) XposedHelpers.getObjectField(ch, "c")).intValue();
                        if (idx < targetIdx) continue;
                        long t = XposedHelpers.getLongField(ch, "a");
                        long cand = -1L;
                        if (t >= minAllowed && t <= maxAllowed) cand = t;
                        else if (t >= 200 && start + t >= minAllowed && start + t <= maxAllowed) cand = start + t;
                        if (cand > 0) {
                            times[j] = cand;
                            prevT = cand;
                        }
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // 2. 对未拿到精确时间的边界，在相邻已知时间点之间按累计视觉宽度插值
        float[] cumW = new float[k + 1];
        for (int j = 0; j < k; j++) cumW[j + 1] = cumW[j] + segs.get(j).width;
        int prevKnown = 0;
        for (int j = 1; j <= k; j++) {
            if (times[j] > 0) {
                if (j > prevKnown + 1) {
                    float spanW = Math.max(0.1f, cumW[j] - cumW[prevKnown]);
                    long spanT = times[j] - times[prevKnown];
                    for (int m = prevKnown + 1; m < j; m++) {
                        float ratio = (cumW[m] - cumW[prevKnown]) / spanW;
                        times[m] = times[prevKnown] + Math.round(spanT * ratio);
                    }
                }
                prevKnown = j;
            }
        }
        return times;
    }

    // ---------------- 3. 系统界面：画注音 ----------------
    // 歌名文字一个字都不改（改成带格式的文字会被别处显示成 OBJ 占位符，也会撑高这一行）；
    // 假名画在播放卡片的浮层（ViewOverlay）上、歌名的上方。不改任何容器的裁剪设置：
    // 卡片里的封面、模糊、阴影依赖这些设置，改了会让封面显示异常。

    /** 播放卡片（歌名的父容器）→ 画在它浮层上的注音；只在主线程读写 */
    private static final Map<android.view.ViewGroup, RubyLayer> layers = new java.util.WeakHashMap<>();

    /** 系统界面里：画注音（“为播放控件中的歌词注音”）；放不下的歌词缩小字号（“拆分播放控件中的长句”） */
    private static volatile boolean rubyUi, fitUi, animUi;

    /** 播放控件字体（只换 QQ音乐 的卡片） */
    static volatile boolean fontUi;

    static void initSystemUi(ClassLoader cl, boolean ruby, boolean fit, boolean anim) {
        rubyUi = ruby;
        fitUi = fit;
        fontUi = Fonts.ctrlUsable();
        animUi = anim;
        int n = 0;
        // 通知栏、锁屏的播放卡片；焦点通知（灵动岛）的播放卡片。都在 setInfoText 里按媒体信息设置歌名
        n += hookInfoText(cl, "com.android.systemui.statusbar.notification.mediacontrol.MiuiMediaViewControllerImpl", "holder");
        n += hookInfoText(cl, "com.android.systemui.statusbar.notification.mediaisland.MiuiIslandMediaViewBinderImpl", null);
        if (n == 0) return; // 不是系统界面主程序的类加载器（系统界面里还会再加载一次自己），不挂绘制
        if (fontUi) Fonts.prepareCtrl();
        if (fit) {
            // 卡片换文字不一定走 setInfoText（切歌、暂停时的过渡）：文字一换掉就先恢复原字号，不让歌名带着上一句的小字号出现
            XposedHelpers.findAndHookMethod(TextView.class, "setText", CharSequence.class, TextView.BufferType.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (baseSize.isEmpty()) return;
                    TextView tv = (TextView) p.thisObject;
                    Float b = baseSize.get(tv);
                    if (b == null || tv.getTextSize() == b) return;
                    CharSequence t = tv.getText();
                    if (t == null || !t.toString().equals(fitText.get(tv)))
                        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, b);
                }
            });
        }
        if (!ruby) {
            Log.i(Hook.TAG, "控件歌词：系统界面挂钩 " + n + " 处");
            return;
        }
        // 歌名重画（文字、位置、透明度变化）时，浮层跟着重画
        XposedHelpers.findAndHookMethod(TextView.class, "onDraw", Canvas.class, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                if (layers.isEmpty()) return;
                Object parent = ((TextView) p.thisObject).getParent();
                RubyLayer l = parent instanceof android.view.ViewGroup ? layers.get(parent) : null;
                if (l != null && l.title() == p.thisObject) l.invalidateSelf();
            }
        });
        Log.i(Hook.TAG, "控件注音：系统界面挂钩 " + n + " 处");
    }

    /** holderField 为 null 时，view holder 是 setInfoText 的参数 */
    private static int hookInfoText(ClassLoader cl, String cls, String holderField) {
        Class<?> c = XposedHelpers.findClassIfExists(cls, cl);
        if (c == null) return 0;
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals("setInfoText")) continue;
            if (holderField != null ? m.getParameterTypes().length != 0 : m.getParameterTypes().length != 1) continue;
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (!animUi) return;
                    try { // 换句动画：先把这一刻显示的歌词（连同假名）原样存下来，换句时拿它当“上一句”
                        Object holder = holderField != null ? XposedHelpers.getObjectField(p.thisObject, holderField) : p.args[0];
                        if (holder != null) snapshot((TextView) XposedHelpers.getObjectField(holder, "titleText"));
                    } catch (Throwable ignored) {
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object holder = holderField != null ? XposedHelpers.getObjectField(p.thisObject, holderField) : p.args[0];
                        Object md = XposedHelpers.getObjectField(p.thisObject, "mediaMataData");
                        if (holder == null) return;
                        TextView tv = (TextView) XposedHelpers.getObjectField(holder, "titleText");
                        MediaMetadata mm = md instanceof MediaMetadata ? (MediaMetadata) md : null;
                        // 只处理 QQ音乐 的卡片：别的 App 就算带了同样的标记，也按没有处理（不注音、不缩字号、不做动画）
                        boolean qq = fromQQ(p.thisObject, mm);
                        TextView ar = null;
                        try {
                            ar = (TextView) XposedHelpers.getObjectField(holder, "artistText");
                        } catch (Throwable ignored) { }
                        if (!qq) { // 控件是各个播放器共用的：把我们改过的全部还原，别的一概不碰
                            restore(tv);
                            restore(ar);
                            if (rubyUi) update(tv, null);
                            return;
                        }
                        remember(tv);
                        remember(ar);
                        // 字体先换好：后面缩字号、注音、动画都按换过的字体量
                        if (fontUi) {
                            Fonts.applyCtrl(tv, true, mm != null && mm.containsKey(KEY) && sameText(tv, mm.getString(MediaMetadata.METADATA_KEY_TITLE)));
                            // 上面一行是日文时，下面一行里分不出中文日文的汉字（群青）也按日文
                            Fonts.applyCtrl(ar, true, tv.getTypeface() == Fonts.ctrlTypeface(Fonts.JA, Fonts.ctrlOrig(tv)) && Fonts.maybeJa(ar.getText()));
                        }
                        // QQ音乐 正在把歌词显示在歌名一栏（下面一行是“歌名 · 歌手”）
                        boolean lyric = mm != null && mm.containsKey(KEY_SONG_LEN);
                        if (fitUi) fit(tv, mm != null && mm.containsKey(KEY_FIT)
                                && sameText(tv, mm.getString(MediaMetadata.METADATA_KEY_TITLE)));
                        if (rubyUi) update(tv, mm);
                        if (animUi) animate(tv, lyric, lyric ? mm.getString(MediaMetadata.METADATA_KEY_ARTIST) : null);
                        TextView artist = ar;
                        if (artist != null) {
                            if (lyric) styleArtist(artist, mm);
                            else levelBrackets(tv); // 还没唱到歌词：歌名一栏是歌名
                            // 下面一行“歌名 · 歌手”放不下也稍微缩小字号（只在 QQ音乐 显示歌词时）
                            if (fitUi) fitArtist(artist, lyric || (mm != null && mm.containsKey(KEY_FIT)));
                        }
                    } catch (Throwable t) {
                        Log.w(Hook.TAG, "控件注音: " + t);
                    }
                }
            });
            n++;
        }
        return n;
    }

    /** 控件被我们改动之前的样子 */
    private static final class Before {
        final int minH, minLines, gravity;
        final float size;

        Before(TextView tv) {
            minH = tv.getMinHeight();
            minLines = tv.getMinLines();
            gravity = tv.getGravity();
            size = tv.getTextSize();
        }
    }

    private static final Map<TextView, Before> before = new java.util.WeakHashMap<>();

    /** 第一次在 QQ音乐 的卡片上动这个控件之前调用 */
    private static void remember(TextView tv) {
        if (tv != null && !before.containsKey(tv)) before.put(tv, new Before(tv));
    }

    /** 这个控件换给别的播放器用了：高度、对齐、字号、字体、行高全部恢复成改动之前的 */
    private static void restore(TextView tv) {
        if (tv == null) return;
        Before o = before.remove(tv);
        if (o == null) return; // 没动过
        Object running = tv.getTag(ANIM_TAG);
        if (running instanceof android.animation.Animator) ((android.animation.Animator) running).end();
        lastTitle.remove(tv);
        lastSong.remove(tv);
        baseSize.remove(tv);
        fitText.remove(tv);
        waiting.remove(tv);
        lastChange.remove(tv);
        shots.remove(tv);
        // 两个播放器这一行文字相同时系统不会重新设置文字，歌名和歌手的粗细样式要自己去掉
        CharSequence t = tv.getText();
        if (t instanceof android.text.Spanned && ((android.text.Spanned) t).getSpans(0, t.length(), Styled.class).length > 0)
            tv.setText(t.toString());
        Fonts.applyCtrl(tv, false, false);
        if (tv.getTextSize() != o.size) tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, o.size);
        // getMinHeight 返回 -1 表示原来是按行数限制的
        if (tv.getMinHeight() != o.minH) {
            if (o.minH >= 0) tv.setMinHeight(o.minH); else tv.setMinLines(Math.max(0, o.minLines));
        }
        if (tv.getGravity() != o.gravity) tv.setGravity(o.gravity);
    }

    /** 这张播放卡片是不是 QQ音乐 的；看不出是哪个 App 时，只有带着我们的标记才算 */
    private static boolean fromQQ(Object ctrl, MediaMetadata mm) {
        String pkg = null;
        try {
            Object mc = XposedHelpers.getObjectField(ctrl, "mediaController");
            if (mc instanceof android.media.session.MediaController) pkg = ((android.media.session.MediaController) mc).getPackageName();
        } catch (Throwable ignored) {
        }
        if (pkg == null) try {
            Object data = XposedHelpers.getObjectField(ctrl, "mediaData");
            if (data != null) pkg = (String) XposedHelpers.getObjectField(data, "packageName");
        } catch (Throwable ignored) {
        }
        if (pkg == null) return mm != null && (mm.containsKey(KEY) || mm.containsKey(KEY_FIT) || mm.containsKey(KEY_SONG_LEN));
        return pkg.equals("com.tencent.qqmusic");
    }

    /** 卡片显示的文字就是这份媒体信息里的歌名（卡片会去掉首尾空白） */
    private static boolean sameText(TextView tv, String title) {
        CharSequence t = tv.getText();
        return title != null && t != null && title.trim().equals(t.toString().trim());
    }

    /** 歌名控件 → 系统原本的字号（像素） */
    private static final Map<TextView, Float> baseSize = new java.util.WeakHashMap<>();
    /** 缩小时最小到原字号的这个比例；再放不下就照旧用省略号 */
    private static final float MIN_FIT = 0.7f;
    private static String lastFitLog;
    /** 歌名控件 → 当前缩小字号所对应的那句文字 */
    private static final Map<TextView, String> fitText = new java.util.WeakHashMap<>();

    /**
     * 歌词太长、没能拆开（或拆完仍放不下）时，把这一句的字号缩小到刚好放下。
     * 按原字号量出整句宽度，和控件可用宽度比，直接算出该用的字号；同一句反复刷新时字号不变，不会闪。
     * 控件高度锁定为原字号时的高度、文字竖直居中，所以下面的歌名、歌手等位置不动。
     */
    private static void fitArtist(TextView tv, boolean ours) {
        if (tv == null) return;
        Float base = baseSize.get(tv);
        if (base == null) {
            if (!ours) return;
            base = tv.getTextSize();
            baseSize.put(tv, base);
        }
        final float b = base;
        if (!ours) {
            if (tv.getTextSize() != b) tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, b);
            return;
        }
        if (applyArtistFit(tv, b)) return;
        whenLaidOut(tv, String.valueOf(tv.getText()), b, true);
    }

    /** 还没排版的控件 → 等着缩小字号的那句文字 */
    private static final Map<TextView, String> waiting = new java.util.WeakHashMap<>();
    /** 监听挂在哪个窗口上。窗口没了监听也跟着没了：控件换到别的窗口后要重新挂，不然这个控件再也不会缩小字号 */
    private static final Map<TextView, java.lang.ref.WeakReference<android.view.ViewTreeObserver>> waitingOn = new java.util.WeakHashMap<>();

    /**
     * 控件排好版、下一次绘制之前再缩小字号。每个控件最多挂一个监听（灵动岛里有个从不显示的占位卡片，
     * 每句都挂的话会一直堆着）；这期间文字换了，或控件换给了别的播放器，就什么都不做。
     */
    private static void whenLaidOut(TextView tv, String want, float b, boolean artist) {
        android.view.ViewTreeObserver now = tv.getViewTreeObserver();
        java.lang.ref.WeakReference<android.view.ViewTreeObserver> on = waitingOn.get(tv);
        if (waiting.put(tv, want) != null && on != null && on.get() == now) return;
        waitingOn.put(tv, new java.lang.ref.WeakReference<>(now));
        now.addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                android.view.ViewTreeObserver o = tv.getViewTreeObserver();
                if (o.isAlive()) o.removeOnPreDrawListener(this);
                String w = waiting.remove(tv);
                if (w == null || !before.containsKey(tv) || !w.equals(String.valueOf(tv.getText()))) return true;
                return !(artist ? applyArtistFit(tv, b) : applyFit(tv, b)) || tv.getTextSize() == b;
            }
        });
    }

    /** 下面一行本来字就小：最多缩到原字号的 85%，还放不下就照旧用省略号 */
    private static final float MIN_FIT_ARTIST = 0.85f;

    private static boolean applyArtistFit(TextView tv, float b) {
        float avail = tv.getWidth() - tv.getCompoundPaddingLeft() - tv.getCompoundPaddingRight();
        if (avail <= 0) return false;
        lockHeight(tv, b);
        CharSequence t = tv.getText();
        if (t == null) t = "";
        android.text.TextPaint paint = new android.text.TextPaint(tv.getPaint());
        paint.setTextSize(b);
        float need = android.text.Layout.getDesiredWidth(t, paint);
        float scale = need <= avail ? 1f : Math.max(MIN_FIT_ARTIST, avail / need * 0.98f);
        setSize(tv, b * scale, scale, t);
        return true;
    }

    private static void setSize(TextView tv, float target, float scale, CharSequence t) {
        if (scale < 1f) fitText.put(tv, t.toString()); else fitText.remove(tv);
        if (Math.abs(tv.getTextSize() - target) >= 0.5f) tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, target);
    }

    /** 缩小字号后控件不变矮：最小高度设成系统原字体、原字号的一行高（不能用当时的实际高度，那可能是被撑高过的）；文字竖直居中 */
    private static void lockHeight(TextView tv, float b) {
        android.graphics.Typeface orig = Fonts.ctrlOrig(tv);
        Paint q = new Paint();
        q.setTypeface(orig != null ? orig : android.graphics.Typeface.DEFAULT);
        q.setTextSize(b);
        Paint.FontMetricsInt fm = q.getFontMetricsInt();
        int h = (tv.getIncludeFontPadding() ? fm.bottom - fm.top : fm.descent - fm.ascent)
                + tv.getCompoundPaddingTop() + tv.getCompoundPaddingBottom();
        if (tv.getMinHeight() == h) return;
        tv.setMinHeight(h);
        tv.setGravity((tv.getGravity() & ~android.view.Gravity.VERTICAL_GRAVITY_MASK) | android.view.Gravity.CENTER_VERTICAL);
    }

    /** “歌名 · 歌手”：歌名粗、歌手细，一眼分得开（只改这个控件里的显示，不改媒体信息） */
    private static void styleArtist(TextView tv, MediaMetadata m) {
        CharSequence t = tv.getText();
        if (t == null || t.length() == 0) return;
        if (t instanceof android.text.Spanned && ((android.text.Spanned) t).getSpans(0, t.length(), Styled.class).length > 0) return;
        int len;
        try {
            len = Integer.parseInt(m.getString(KEY_SONG_LEN));
        } catch (Throwable e) {
            return;
        }
        String s = t.toString();
        if (len <= 0 || len > s.length() || !s.startsWith(LyricTitle.SEP, len)) return;
        android.text.SpannableString sp = new android.text.SpannableString(s);
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            android.graphics.Typeface tf = tv.getTypeface() != null ? tv.getTypeface() : android.graphics.Typeface.DEFAULT;
            // 卡片里这一行本来是粗体：歌名保持原样，歌手改成常规粗细（原本就不粗时，歌名加粗）
            int w = tf.getWeight();
            if (w >= 600) sp.setSpan(new android.text.style.TypefaceSpan(android.graphics.Typeface.create(tf, 400, false)), len, s.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            else sp.setSpan(new android.text.style.TypefaceSpan(android.graphics.Typeface.create(tf, 700, false)), 0, len, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        raiseBrackets(sp);
        sp.setSpan(new Styled(), 0, s.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        tv.setText(sp);
        if (!s.equals(lastStyleLog)) {
            lastStyleLog = s;
            Log.i(Hook.TAG, "控件歌词：歌手一栏分开显示（" + s + "，字体粗细 " + (tv.getTypeface() == null ? "?" : tv.getTypeface().getWeight()) + "）");
        }
    }

    private static String lastStyleLog;

    private static void levelBrackets(TextView tv) {
        CharSequence t = tv.getText();
        if (t == null || t instanceof android.text.Spanned && ((android.text.Spanned) t).getSpans(0, t.length(), Styled.class).length > 0) return;
        android.text.SpannableString sp = new android.text.SpannableString(t.toString());
        if (!raiseBrackets(sp)) return;
        sp.setSpan(new Styled(), 0, sp.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        tv.setText(sp);
    }

    /** 给每个半角括号加上 Level；没有括号返回 false */
    private static boolean raiseBrackets(android.text.SpannableString sp) {
        String s = sp.toString();
        boolean any = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '(' && c != ')') continue;
            int close = c == '(' ? Brackets.close(s, i) : i, open = c == '(' ? i : s.lastIndexOf('(', i);
            String in = open >= 0 && close > open ? s.substring(open, close) : s;
            sp.setSpan(new Level(Kana.hasKanji(in) || Kana.hasKana(in) ? "国" : "E"), i, i + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            any = true;
        }
        return any;
    }

    /** 半角括号按 g、y 的长度往下伸，和大写字母、汉字放一起像往下坠：移到和括号里的字上下居中（不影响行高） */
    static final class Level extends android.text.style.CharacterStyle {
        private final String ref;

        Level(String ref) { this.ref = ref; }

        @Override
        public void updateDrawState(android.text.TextPaint tp) {
            android.graphics.Rect a = new android.graphics.Rect(), b = new android.graphics.Rect();
            tp.getTextBounds("(", 0, 1, a);
            tp.getTextBounds(ref, 0, 1, b);
            tp.baselineShift += Math.round((b.top + b.bottom - a.top - a.bottom) / 2f);
        }
    }

    /** 标记：这段文字已经分开排过版（不改任何外观） */
    static final class Styled extends android.text.style.CharacterStyle {
        @Override
        public void updateDrawState(android.text.TextPaint tp) {
        }
    }

    /** 歌名控件 → 上一次显示的那句、所属歌曲（换句动画用） */
    private static final Map<TextView, String> lastTitle = new java.util.WeakHashMap<>(), lastSong = new java.util.WeakHashMap<>();


    /**
     * 同一首歌里换句时上滚（参考 QQ音乐 封面页的小歌词）：上一句和这一句一起往上滚，
     * 上一句越过这一行的上边、这一句还在下边以外的部分都按位置渐隐，没有硬边。
     *
     * 两句都画在卡片的浮层上（这一句是把歌名控件本身画一遍，样式、注音留白都一致），动画期间歌名控件本身透明。
     * 只用 saveLayer + DST_IN 渐变这种所有系统都支持的画法；任何一步出错都直接结束动画，绝不往外抛。
     */
    private static void animate(TextView tv, boolean lyric, String song) {
        if (tv == null) return;
        String s = String.valueOf(tv.getText());
        String old = lastTitle.put(tv, s);
        String oldSong = lastSong.put(tv, song);
        // 只在同一首歌里一句换下一句时动；切歌、暂停回到歌名时直接换
        if (!lyric || song == null || !song.equals(oldSong) || old == null || old.equals(s) || !tv.isShown()) return;
        if (!(tv.getParent() instanceof android.view.ViewGroup) || tv.getHeight() <= 0) return;
        Object running = tv.getTag(ANIM_TAG);
        if (running instanceof android.animation.Animator) ((android.animation.Animator) running).end();
        else if (tv.getAlpha() < 1f) return; // 系统界面自己在调透明度（展开、收起），不插手
        final android.view.ViewGroup card = (android.view.ViewGroup) tv.getParent();
        final int h = tv.getHeight();
        // 参考 QQ音乐 封面页的多行歌词：两句一起上滚，离开的一句稍微变小、进来的一句由稍小长到正常。
        // 它那里同时显示好几行，这里只有一行，所以距离、缩放、起步都收敛一些，两句的淡入淡出错开
        final float k = Math.max(0, Math.min(10, animLevel)) / 10f; // 动画幅度 0–1
        final float d = h * (0.3f + 0.7f * k); // 滚动距离：0.3 行到整整一行
        final float gap = 0.06f * k;            // 不在当前位置的一句缩小的比例
        final float feather = h * 0.5f; // 渐隐带的宽度
        Shot shot = shots.get(tv);
        if (shot == null || !old.equals(shot.text)) return; // 没存到上一句的样子：直接换
        final OldLine ghost = new OldLine(tv, shot.copy(), feather);
        final NewLine fresh = new NewLine(tv, feather);
        ghost.setBounds(0, 0, card.getWidth(), card.getHeight());
        fresh.setBounds(0, 0, card.getWidth(), card.getHeight());
        android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(0f, 1f);
        // 句子换得很快（拆开的短句、快歌）时缩短动画，免得一句还没滚到位下一句就来了（QQ音乐 遇到短句也不做完整动画）
        long now = android.os.SystemClock.uptimeMillis();
        Long prev = lastChange.put(tv, now);
        va.setDuration(prev != null && now - prev < 1200 ? 260 : Math.round(320 + 280 * k));
        // 曲线：幅度小时平缓起步平缓停下 (0.4, 0, 0.2, 1)，幅度大时接近 QQ音乐 封面页歌词的 (0.15, 0.44, 0.37, 0.95)
        va.setInterpolator(new android.view.animation.PathInterpolator(0.4f - 0.25f * k, 0.44f * k, 0.2f + 0.17f * k, 1f - 0.05f * k));
        va.addUpdateListener(a -> {
            try {
                float f = (float) a.getAnimatedValue();
                ghost.dy = -d * f;
                // 两句错开淡入淡出：上一句在前一小半就淡完，这一句后一半才清楚，
                // 同一时间只有一句是清楚的（这里只有一行的位置，两句都半透明叠在一起就是重影）
                ghost.fade = Math.max(0f, 1f - f / 0.4f);
                ghost.scale = 1f - gap * f;
                fresh.dy = d * (1f - f);
                fresh.fade = Math.max(0f, Math.min(1f, (f - 0.25f) / 0.5f));
                fresh.scale = 1f - gap * (1f - f);
                ghost.invalidateSelf();
                fresh.invalidateSelf();
                RubyLayer l = layers.get(card);
                if (l != null) l.invalidateSelf();
            } catch (Throwable t) {
                a.cancel();
            }
        });
        va.addListener(new android.animation.AnimatorListenerAdapter() {
            private boolean done;

            @Override
            public void onAnimationEnd(android.animation.Animator a) {
                if (done) return;
                done = true;
                try {
                    tv.setTag(ANIM_TAG, null);
                    rubyAnim.remove(tv);
                    tv.setAlpha(1f);
                    card.getOverlay().remove(ghost);
                    card.getOverlay().remove(fresh);
                    RubyLayer l = layers.get(card);
                    if (l != null) l.invalidateSelf();
                } catch (Throwable ignored) {
                }
            }

            @Override
            public void onAnimationCancel(android.animation.Animator a) {
                onAnimationEnd(a);
            }
        });
        try {
            card.getOverlay().add(ghost);
            card.getOverlay().add(fresh);
            fresh.dy = d;
            fresh.fade = 0f;
            fresh.scale = 1f - gap;
            rubyAnim.put(tv, Boolean.TRUE);
            tv.setTag(ANIM_TAG, va);
            tv.setAlpha(0f);
            va.start();
        } catch (Throwable t) {
            va.cancel();
        }
    }

    /** 歌名控件 → 上次换句的时间 */
    private static final Map<TextView, Long> lastChange = new java.util.WeakHashMap<>();

    /** 换句动画的幅度 0–10（设置里的“动画幅度”，系统界面启动时读一次） */
    static volatile int animLevel = 3;

    /** 按控件的对齐方式取缩放中心：靠左的歌词以左端为中心缩放，不会左右晃 */
    private static float pivotX(TextView tv) {
        int hg = tv.getGravity() & android.view.Gravity.HORIZONTAL_GRAVITY_MASK;
        if (hg == android.view.Gravity.CENTER_HORIZONTAL) return (tv.getLeft() + tv.getRight()) / 2f;
        if (hg == android.view.Gravity.RIGHT || hg == android.view.Gravity.END) return tv.getRight() - tv.getCompoundPaddingRight();
        return tv.getLeft() + tv.getCompoundPaddingLeft();
    }

    /** 正在换句的歌名控件（动画期间控件本身透明，假名由两句的图层连同文字一起画，平时的注音层不画） */
    static final Map<TextView, Boolean> rubyAnim = new java.util.WeakHashMap<>();

    /** 一句歌词连同假名的样子：卡片宽、从假名顶端到歌名控件底端的一条图 */
    static final class Shot {
        android.graphics.Bitmap bmp;
        float top;      // 图的顶端（卡片坐标）
        float inkTop;   // 这一句（含假名）最高处
        String text;

        Shot copy() {
            Shot c = new Shot();
            c.bmp = bmp.copy(bmp.getConfig(), false);
            c.top = top;
            c.inkTop = inkTop;
            c.text = text;
            return c;
        }
    }

    /** 歌名控件 → 最近一次存下的样子（反复复用同一张图） */
    private static final Map<TextView, Shot> shots = new java.util.WeakHashMap<>();

    /** 把歌名控件此刻的文字和假名画进一张图（换句动画的“上一句”）。动画进行中不存，那时控件是透明的占位 */
    private static void snapshot(TextView tv) {
        try {
            if (!before.containsKey(tv)) return; // 现在显示的不是 QQ音乐 的歌词（别的播放器的卡片）：不碰
            if (!(tv.getParent() instanceof android.view.ViewGroup) || rubyAnim.containsKey(tv)) return;
            if (tv.getWidth() <= 0 || tv.getHeight() <= 0 || !tv.isShown()) return;
            android.view.ViewGroup card = (android.view.ViewGroup) tv.getParent();
            RubyLayer l = layers.get(card);
            if (l != null && l.title() != tv) l = null;
            float inkTop = tv.getTop();
            if (l != null) {
                float t = l.inkTop(tv);
                if (!Float.isNaN(t)) inkTop = Math.min(inkTop, t);
            }
            float top = (float) Math.floor(inkTop) - 2;
            int w = card.getWidth(), h = (int) Math.ceil(tv.getBottom() - top) + 2;
            if (w <= 0 || h <= 0) return;
            Shot sh = shots.get(tv);
            if (sh == null) shots.put(tv, sh = new Shot());
            if (sh.bmp == null || sh.bmp.getWidth() != w || sh.bmp.getHeight() != h) {
                sh.bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
            } else {
                sh.bmp.eraseColor(0);
            }
            Canvas bc = new Canvas(sh.bmp);
            bc.translate(0, -top);
            bc.save();
            bc.translate(tv.getLeft(), tv.getTop());
            tv.draw(bc);
            bc.restore();
            if (l != null) l.paint(bc);
            sh.top = top;
            sh.inkTop = inkTop;
            sh.text = String.valueOf(tv.getText());
        } catch (Throwable ignored) {
        }
    }

    /** 用一条竖直渐变把 saveLayer 里画好的内容按位置渐隐 */
    private static void maskV(Canvas c, Paint mask, float y0, int a0, float y1, int a1, float top, float bottom) {
        mask.setShader(new android.graphics.LinearGradient(0, y0, 0, y1, a0 << 24 | 0xFFFFFF, a1 << 24 | 0xFFFFFF,
                android.graphics.Shader.TileMode.CLAMP));
        c.drawRect(0, top, c.getWidth(), bottom, mask);
    }

    private static Paint dstIn() {
        Paint p = new Paint();
        p.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN));
        return p;
    }

    /** 滚上来的这一句：把歌名控件按原样画在下移 dy 的位置，超出这一行下边的部分渐隐 */
    static final class NewLine extends android.graphics.drawable.Drawable {
        private final TextView tv;
        private final float feather;
        private final Paint mask = dstIn();
        float fade, dy, scale = 1f;

        NewLine(TextView tv, float feather) {
            this.tv = tv;
            this.feather = feather;
        }

        @Override
        public void draw(Canvas c) {
            try {
                float top = tv.getTop(), bottom = tv.getBottom();
                int sc = c.saveLayer(0, 0, c.getWidth(), bottom + dy + 1, null);
                c.save();
                c.scale(scale, scale, pivotX(tv), (top + bottom) / 2f + dy);
                c.translate(0, dy);
                c.save();
                c.translate(tv.getLeft(), top);
                tv.draw(c); // 控件自己的内容（不含它的透明度），样式和平时完全一样
                c.restore();
                // 假名和文字算一个整体：同样的位移、缩放、渐隐
                if (tv.getParent() instanceof android.view.ViewGroup) {
                    RubyLayer l = layers.get((android.view.ViewGroup) tv.getParent());
                    if (l != null && l.title() == tv) l.paint(c);
                }
                c.restore();
                // 透明度：整体 fade × 位置渐隐（这一行下边以上不透明，往下 feather 处全透明）
                maskV(c, mask, bottom, Math.round(255 * fade), bottom + feather, 0, 0, bottom + dy + 1);
                c.restoreToCount(sc);
            } catch (Throwable ignored) {
            }
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(android.graphics.ColorFilter cf) {}
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    /** 滚出去的上一句（连同假名，用换句前存下的图）：越过它自己最高处（假名顶端）的部分渐隐 */
    static final class OldLine extends android.graphics.drawable.Drawable {
        private final TextView tv;
        private final Shot shot;
        private final float feather;
        private final Paint mask = dstIn();
        private final Paint bp = new Paint(Paint.FILTER_BITMAP_FLAG);
        float fade = 1f, dy, scale = 1f;

        OldLine(TextView tv, Shot shot, float feather) {
            this.tv = tv;
            this.shot = shot;
            this.feather = feather;
        }

        @Override
        public void draw(Canvas c) {
            try {
                float bottom = shot.top + shot.bmp.getHeight();
                int sc = c.saveLayer(0, shot.top + dy - feather - 1, c.getWidth(), bottom, null);
                c.save();
                c.scale(scale, scale, pivotX(tv), (tv.getTop() + tv.getBottom()) / 2f + dy);
                c.drawBitmap(shot.bmp, 0, shot.top + dy, bp);
                c.restore();
                // 透明度：fade × 位置渐隐（静止时最高处以下不透明；往上 feather 处全透明），从头顶开始消失
                maskV(c, mask, shot.inkTop - feather, 0, shot.inkTop, Math.round(255 * fade), shot.top + dy - feather - 1, bottom);
                c.restoreToCount(sc);
            } catch (Throwable ignored) {
            }
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(android.graphics.ColorFilter cf) {}
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    /** 歌名控件上标记“透明度是我们的动画在改” */
    private static final int ANIM_TAG = 0x7e0a11c3;

    private static void fit(TextView tv, boolean ours) {
        if (tv == null) return;
        Float base = baseSize.get(tv);
        if (base == null) {
            if (!ours) return; // 没缩过、也不是 QQ音乐 的歌名：完全不碰
            base = tv.getTextSize();
            baseSize.put(tv, base);
        }
        final float b = base;
        CharSequence shown = tv.getText();
        String st = shown == null ? "" : shown.toString();
        if (!isPlainLine(st)) ours = false; // 歌曲信息行（切歌时的“歌名 - 歌手”、署名等）保持原字号
        if (!ours) { // 别的播放器复用了这个控件，或是歌曲信息行：恢复原字号
            if (tv.getTextSize() != b) tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, b);
            return;
        }
        if (applyFit(tv, b)) return;
        whenLaidOut(tv, st, b, false);
    }

    /** 控件还没排版（量不到宽度）返回 false */
    private static boolean applyFit(TextView tv, float b) {
        float avail = tv.getWidth() - tv.getCompoundPaddingLeft() - tv.getCompoundPaddingRight();
        if (avail <= 0) return false;
        lockHeight(tv, b);
        CharSequence t = tv.getText();
        android.text.TextPaint paint = new android.text.TextPaint(tv.getPaint());
        paint.setTextSize(b);
        float need = t == null ? 0 : paint.measureText(t, 0, t.length());
        float scale = need <= avail ? 1f : Math.max(MIN_FIT, avail / need * 0.98f);
        float target = b * scale;
        if (scale < 1f && t != null) fitText.put(tv, t.toString()); else fitText.remove(tv);
        if (Math.abs(tv.getTextSize() - target) < 0.5f) return true;
        if (scale < 1f && t != null && !t.toString().equals(lastFitLog)) {
            lastFitLog = t.toString();
            Log.i(Hook.TAG, "控件歌词：缩小字号 " + Math.round(scale * 100) + "%（" + t + "）");
        }
        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, target);
        return true;
    }

    /** 按媒体信息更新这个歌名上方要画的注音；没有注音就清掉 */
    private static void update(TextView tv, MediaMetadata md) {
        if (tv == null || !(tv.getParent() instanceof android.view.ViewGroup)) return;
        android.view.ViewGroup card = (android.view.ViewGroup) tv.getParent();
        String enc = md == null ? null : md.getString(KEY);
        String title = md == null ? null : md.getString(MediaMetadata.METADATA_KEY_TITLE);
        CharSequence shown = tv.getText();
        String s = shown == null ? "" : shown.toString();
        int off = title == null ? -1 : title.indexOf(s); // 卡片显示的是去掉首尾空白的标题
        List<int[]> pos = new ArrayList<>();
        List<String> rd = new ArrayList<>();
        if (enc != null && !s.isEmpty() && off >= 0) for (String part : enc.split(";")) {
            String[] x = part.split(",", 3);
            if (x.length < 3) continue;
            int a, b;
            try {
                a = Integer.parseInt(x[0]) - off;
                b = Integer.parseInt(x[1]) - off;
            } catch (NumberFormatException e) {
                continue;
            }
            if (a < 0 || b > s.length() || a >= b) continue;
            pos.add(new int[]{a, b});
            rd.add(x[2]);
        }
        RubyLayer l = layers.get(card);
        if (pos.isEmpty()) {
            if (l != null) l.set(null, null, null, null);
            return;
        }
        if (l == null) {
            l = new RubyLayer();
            final RubyLayer layer = l;
            card.getOverlay().add(l);
            card.addOnLayoutChangeListener((v, a, b, c2, d, oa, ob, oc, od) -> layer.setBounds(0, 0, v.getWidth(), v.getHeight()));
            tv.addOnLayoutChangeListener((v, a, b, c2, d, oa, ob, oc, od) -> layer.invalidateSelf());
            layers.put(card, l);
        }
        l.setBounds(0, 0, card.getWidth(), card.getHeight());
        l.set(tv, s, pos.toArray(new int[0][]), rd.toArray(new String[0]));
    }

    /** 卡片浮层上的一层：按歌名当前的位置、字号、颜色、透明度，在每个词上方画假名 */
    static final class RubyLayer extends android.graphics.drawable.Drawable {
        private java.lang.ref.WeakReference<TextView> title = new java.lang.ref.WeakReference<>(null);
        private String text;
        private int[][] pos;
        private String[] reading;
        private final Paint rp = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Rect bounds = new android.graphics.Rect();

        void set(TextView title, String text, int[][] pos, String[] reading) {
            this.title = new java.lang.ref.WeakReference<>(title);
            this.text = text;
            this.pos = pos;
            this.reading = reading;
            invalidateSelf();
        }

        /** 最近一次画出的假名最高处（卡片坐标，不含动画位移）；没画假名为 NaN */
        private float ink = Float.NaN;

        float inkTop(TextView tv) {
            return tv == title.get() && pos != null && text != null && text.contentEquals(tv.getText()) ? ink : Float.NaN;
        }

        @Override
        public void draw(Canvas c) {
            TextView tv = title.get();
            if (tv != null && rubyAnim.containsKey(tv)) return; // 换句动画期间由两句的图层连同文字一起画
            paint(c);
        }

        /** 按歌名控件现在的位置画假名（换句动画的图层会先自己平移、缩放画布再调用） */
        void paint(Canvas c) {
            TextView tv = title.get();
            if (tv == null || pos == null || tv.getVisibility() != android.view.View.VISIBLE || !text.contentEquals(tv.getText())) return;
            android.text.Layout l = tv.getLayout();
            if (l == null || l.getLineCount() == 0) return;
            if (tv.getEllipsize() == android.text.TextUtils.TruncateAt.MARQUEE && tv.isSelected()) return; // 走马灯滚动时假名跟不上
            Paint p = tv.getPaint();
            rp.set(p);
            rp.setTextSize(p.getTextSize() * 0.5f);
            rp.setColor(tv.getCurrentTextColor());
            // 换句动画期间控件本身透明，假名按文字本身的透明度画（整体的淡入淡出由图层负责）
            rp.setAlpha(Math.round(Color.alpha(tv.getCurrentTextColor()) * (rubyAnim.containsKey(tv) ? 1f : tv.getAlpha())));
            // 假名紧贴汉字的实际顶端：汉字字形顶端 − 小间隙 − 假名字形底端
            p.getTextBounds("国", 0, 1, bounds);
            int kanjiTop = bounds.top;
            rp.getTextBounds("あ", 0, 1, bounds);
            float y = tv.getTop() + tv.getTranslationY() + tv.getExtendedPaddingTop() + l.getLineBaseline(0)
                    + kanjiTop - p.getTextSize() * 0.035f - bounds.bottom;
            ink = y + bounds.top; // 假名字形最高处
            float left = tv.getLeft() + tv.getTranslationX() + tv.getCompoundPaddingLeft() - tv.getScrollX();
            int visibleEnd = l.getEllipsisCount(0) > 0 ? l.getEllipsisStart(0) : l.getLineEnd(0); // 省略号之后的字没画出来，不标
            int n = pos.length;
            float[] cx = new float[n], x0s = new float[n], x1s = new float[n];
            float[] rawW = new float[n], w = new float[n];
            int[] visIdx = new int[n];
            int m = 0;
            rp.setTextScaleX(1f);
            for (int i = 0; i < n; i++) {
                int a = pos[i][0], b = pos[i][1];
                if (b > visibleEnd) continue;
                float x0 = l.getPrimaryHorizontal(a), x1 = b >= l.getLineEnd(0) ? l.getLineRight(0) : l.getPrimaryHorizontal(b);
                float base = x1 - x0;
                float rw = rp.measureText(reading[i]);
                // 单个词的假名最多比汉字宽两成；再宽先横向压窄（默认最窄压到一半）
                float wi = rw > base * 1.2f ? rw * Math.max(0.5f, base * 1.2f / rw) : rw;
                visIdx[m] = i;
                x0s[m] = x0;
                x1s[m] = x1;
                cx[m] = (x0 + x1) * 0.5f;
                rawW[m] = rw;
                w[m] = wi;
                m++;
            }
            // 相邻两词假名间距不足时，只对称压瘦（优先压超出自己边界的那一侧），绝不偏移汉字正中心
            float minGap = rp.getTextSize() * 0.28f;
            for (int k = 0; k + 1 < m; k++) {
                float gap = (cx[k + 1] - w[k + 1] * 0.5f) - (cx[k] + w[k] * 0.5f);
                if (gap >= minGap) continue;
                float need = minGap - gap;
                float mid = (x1s[k] + x0s[k + 1]) * 0.5f;
                float overL = Math.max(0f, (cx[k] + w[k] * 0.5f) - (mid - minGap * 0.5f));
                float overR = Math.max(0f, (mid + minGap * 0.5f) - (cx[k + 1] - w[k + 1] * 0.5f));
                float takeL, takeR;
                if (overL + overR > 0.001f) {
                    float fromOver = Math.min(need, overL + overR);
                    takeL = fromOver * (overL / (overL + overR));
                    takeR = fromOver - takeL;
                    float rem = need - fromOver;
                    if (rem > 0f) {
                        float sum = w[k] + w[k + 1];
                        if (sum > 0.001f) {
                            takeL += rem * (w[k] / sum);
                            takeR += rem * (w[k + 1] / sum);
                        }
                    }
                } else {
                    takeL = need * 0.5f;
                    takeR = need * 0.5f;
                }
                w[k] = Math.max(rawW[k] * 0.32f, w[k] - 2f * takeL);
                w[k + 1] = Math.max(rawW[k + 1] * 0.32f, w[k + 1] - 2f * takeR);
            }
            for (int k = 0; k < m; k++) {
                float sx = rawW[k] > 0.001f ? Math.min(1f, w[k] / rawW[k]) : 1f;
                rp.setTextScaleX(sx);
                float drawnW = rp.measureText(reading[visIdx[k]]);
                c.drawText(reading[visIdx[k]], left + cx[k] - drawnW * 0.5f, y, rp);
            }
        }

        TextView title() { return title.get(); }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(android.graphics.ColorFilter cf) {}
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }
}
