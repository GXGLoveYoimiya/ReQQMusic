package com.gxgloveyoimiya.reqqmusic;

import android.util.Log;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 每首歌的整首注音结果存成一个文件，下次放这首歌直接读出来：不用再等、不用加载词典。
 * 位置：QQ音乐 files/reqqmusic_songs/。文件名是歌词（含罗马音）内容的摘要，歌词变了自然对不上。
 * 第一行记模块版本、注音纠错开关：模块更新（词典、算法可能变了）或开关变了就当没缓存。
 * 用户改了读音（注音纠错）时整个清掉。最多留 MAX 首，超出删最久没用过的。
 */
final class SongCache {
    private SongCache() {}

    private static final String DIR = "reqqmusic_songs";
    private static final int MAX = 800;
    private static final String FORMAT = "1";

    private static File dir() throws Exception {
        android.app.Application app = (android.app.Application) Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null);
        File d = new File(app.getFilesDir(), DIR);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static String stamp() {
        long apk = 0;
        try { if (Furigana.modulePath != null) apk = new File(Furigana.modulePath).lastModified(); } catch (Throwable ignored) { }
        return FORMAT + "|" + BuildConfig.VERSION_CODE + "|" + apk + "|" + (RubyFix.on ? 1 : 0);
    }

    private static String key(List<Object[]> lines, List<Object[]> roma) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
        for (Object[] l : lines) { md.update(String.valueOf(l[0]).getBytes(StandardCharsets.UTF_8)); md.update((byte) '\n'); }
        md.update((byte) 0);
        for (Object[] l : roma) { md.update(String.valueOf(l[0]).getBytes(StandardCharsets.UTF_8)); md.update((byte) '\n'); }
        StringBuilder b = new StringBuilder();
        for (byte x : md.digest()) b.append(String.format("%02x", x));
        return b.toString();
    }

    /**
     * 读缓存：命中时把每句的注音放进 out，返回是不是日文歌；没命中返回 null。
     */
    static Boolean load(List<Object[]> lines, List<Object[]> roma, Map<String, List<Furigana.Ruby>> out) {
        try {
            File f = new File(dir(), key(lines, roma));
            if (!f.exists()) return null;
            List<String> rows = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
            if (rows.size() != lines.size() + 1) return null;
            String[] head = rows.get(0).split("\t", -1);
            if (head.length < 2 || !head[0].equals(stamp())) { f.delete(); return null; }
            boolean jp = "1".equals(head[1]);
            for (int i = 0; i < lines.size(); i++) {
                String t = (String) lines.get(i)[0];
                String[] x = rows.get(i + 1).split("\t", -1);
                List<Furigana.Ruby> rs = x[0].isEmpty() ? Collections.emptyList()
                        : ControlRuby.decode(x[0], x.length > 1 ? x[1] : null);
                out.put(t, rs);
            }
            f.setLastModified(System.currentTimeMillis()); // 记作最近用过
            return jp;
        } catch (Throwable t) {
            Log.w(Hook.TAG, "注音缓存：读取失败 " + t);
            return null;
        }
    }

    /** 这首歌有没有存过；没有说明没算过，或还有词没查过读音 */
    static boolean has(List<Object[]> lines, List<Object[]> roma) {
        try {
            return new File(dir(), key(lines, roma)).exists();
        } catch (Throwable t) {
            return true;
        }
    }

    /** 整首注音算完（或查到新读音重算后）写缓存；在注音线程里调用 */
    static void save(List<Object[]> lines, List<Object[]> roma, boolean jp, Map<String, List<Furigana.Ruby>> cache) {
        try {
            File d = dir();
            StringBuilder b = new StringBuilder();
            b.append(stamp()).append('\t').append(jp ? '1' : '0').append('\n');
            for (Object[] l : lines) {
                List<Furigana.Ruby> rs = jp ? cache.get((String) l[0]) : null;
                if (rs != null && !rs.isEmpty()) {
                    String enc = ControlRuby.encode(rs), parts = ControlRuby.encodeParts(rs);
                    // 读音里不会有制表符和换行；以防万一，有就不存这句（显示时按需补算）
                    if (enc.indexOf('\t') < 0 && enc.indexOf('\n') < 0 && parts.indexOf('\n') < 0) b.append(enc).append('\t').append(parts);
                }
                b.append('\n');
            }
            File f = new File(d, key(lines, roma));
            File tmp = new File(d, f.getName() + ".tmp." + android.os.Process.myPid());
            Files.write(tmp.toPath(), b.toString().getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(f)) tmp.delete();
            trim(d);
        } catch (Throwable t) {
            Log.w(Hook.TAG, "注音缓存：写入失败 " + t);
        }
    }

    private static void trim(File d) {
        File[] fs = d.listFiles();
        if (fs == null || fs.length <= MAX) return;
        List<File> list = new ArrayList<>(java.util.Arrays.asList(fs));
        list.sort((a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (int i = 0; i < list.size() - MAX; i++) list.get(i).delete();
    }

    // ---------------------------------------------------------------- 歌名、歌手的读音

    private static final String TITLES = "titles";
    private static java.util.LinkedHashMap<String, String> titles;

    private static java.util.LinkedHashMap<String, String> titles() {
        if (titles != null) return titles;
        java.util.LinkedHashMap<String, String> m = new java.util.LinkedHashMap<>();
        try {
            File f = new File(dir().getParentFile(), DIR + "_" + TITLES);
            if (f.exists()) {
                List<String> rows = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
                if (!rows.isEmpty() && rows.get(0).equals(stamp())) for (int i = 1; i < rows.size(); i++) {
                    int t = rows.get(i).indexOf('\t');
                    if (t > 0) m.put(rows.get(i).substring(0, t), rows.get(i).substring(t + 1));
                }
            }
        } catch (Throwable t) {
            Log.w(Hook.TAG, "歌名读音缓存：读取失败 " + t);
        }
        return titles = m;
    }

    /** 以前算过的歌名读音（重启后也有，不用等词典加载）；没有返回 null */
    static synchronized List<Furigana.Ruby> title(String key) {
        String v = titles().get(key);
        if (v == null) return null;
        List<Furigana.Ruby> out = new ArrayList<>();
        try {
            for (String x : v.split(";")) {
                String[] p = x.split(",", 3);
                out.add(new Furigana.Ruby(Integer.parseInt(p[0]), Integer.parseInt(p[1]), p[2]));
            }
        } catch (RuntimeException e) {
            return null;
        }
        return out;
    }

    /** 查到了新的歌手读音：以前算的歌手注音作废 */
    static synchronized void dropSingers() {
        if (titles().keySet().removeIf(k -> k.startsWith("S:"))) Hook.runInWorker(SongCache::writeTitles);
    }

    /** 马上能查到，写文件放到后台 */
    static synchronized void saveTitle(String key, List<Furigana.Ruby> rs) {
        if (rs.isEmpty() || key.indexOf('\t') >= 0 || key.indexOf('\n') >= 0) return;
        StringBuilder b = new StringBuilder();
        for (Furigana.Ruby r : rs) b.append(b.length() == 0 ? "" : ";").append(r.start).append(',').append(r.end).append(',').append(r.reading);
        java.util.LinkedHashMap<String, String> m = titles();
        if (b.toString().equals(m.put(key, b.toString()))) return;
        while (m.size() > 2000) m.remove(m.keySet().iterator().next());
        Hook.runInWorker(SongCache::writeTitles);
    }

    private static void writeTitles() {
        try {
            List<String> rows = new ArrayList<>();
            rows.add(stamp());
            synchronized (SongCache.class) {
                for (Map.Entry<String, String> e : titles().entrySet()) rows.add(e.getKey() + "\t" + e.getValue());
            }
            File f = new File(dir().getParentFile(), DIR + "_" + TITLES), tmp = new File(f.getPath() + ".tmp");
            Files.write(tmp.toPath(), rows, StandardCharsets.UTF_8);
            tmp.renameTo(f);
        } catch (Throwable t) {
            Log.w(Hook.TAG, "歌名读音缓存：保存失败 " + t);
        }
    }

    /** 用户改了读音：缓存里的旧读音都不能用了 */
    static void clear() {
        try {
            File[] fs = dir().listFiles();
            if (fs != null) for (File f : fs) f.delete();
            synchronized (SongCache.class) { titles = new java.util.LinkedHashMap<>(); }
            new File(dir().getParentFile(), DIR + "_" + TITLES).delete();
            Log.i(Hook.TAG, "注音缓存：已清空");
        } catch (Throwable t) {
            Log.w(Hook.TAG, "注音缓存：清空失败 " + t);
        }
    }
}
