package com.gxgloveyoimiya.reqqmusic;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 播放控件里歌词的显示时机（“在播放控件中显示歌词”开启时，播放进程）。
 *
 * QQ音乐 只在换句时把歌词写进歌名一栏；封面加载完、刚切歌、歌词刚加载、遇到空白句时都按“歌名 / 歌手”重写一次，
 * 所以刚开始播放和间奏时会退回歌名。它记下一句的下标、到点再显示，下标一旦提前（中途被别处刷新）就会提前闪出后面的句子。
 *
 * 这里：
 * 1. 媒体信息里该写歌名的时候，换成此刻该唱的那一句（空白句接着显示上一句）；
 * 2. 显示前核对下标，下标指到还没唱到的句子就按播放进度重算；
 * 3. 播放中每 1.5 秒核对一次，显示的句子连续两次和进度对不上，就让 QQ音乐 重新同步。
 *
 * 用到的混淆名都按 QQ音乐 21.0.7.8 核对过，对不上就整段不挂（照 QQ音乐 原样显示）。
 */
final class ControlTiming {
    private ControlTiming() {}

    private static final String PKG = "com.tencent.qqmusicplayerprocess.servicenew.mediasession.";

    private static Field fIdx, fLyric, fKey, fSentences, fText, fStart;
    private static Method mRefresh, mPlayer, mTime, mState, mSong, mSongKey, mSongName, mSinger;
    private static volatile Object ctrl;
    /** 最近一次写进媒体信息的那一句（所属歌曲 + 句子对象 + 文字） */
    private static volatile long shownKey = Long.MIN_VALUE;
    private static volatile Object shownSentence;
    private static volatile String shownText;
    /** 正在写媒体信息的这首歌的歌名、歌手（给“歌名-歌手”一栏分开排版用） */
    static volatile String curName, curSinger;
    /** QQ音乐 的语种编号，取不到是 -1 */
    static volatile int curLang = -1;
    private static Method mLang;
    private static int mismatch, resyncAt = -1;
    private static long resyncKey = Long.MIN_VALUE;
    private static long resyncLoggedKey = Long.MIN_VALUE;

    static void init(ClassLoader cl) {
        try {
            Class<?> rlc = XposedHelpers.findClassIfExists(PKG + "RemoteLyricController", cl);
            Class<?> msc = XposedHelpers.findClassIfExists(Q.MEDIA_SESSION_CONTROLLER, cl);
            Class<?> k = XposedHelpers.findClassIfExists("com.lyricengine.base.k", cl);
            Class<?> u = XposedHelpers.findClassIfExists("com.lyricengine.base.u", cl);
            Class<?> g0 = XposedHelpers.findClassIfExists("com.tencent.qqmusicplayerprocess.audio.playlist.g0", cl);
            Class<?> song = XposedHelpers.findClassIfExists("com.tencent.qqmusicplayerprocess.songinfo.SongInfo", cl);
            if (rlc == null || msc == null || k == null || u == null || g0 == null || song == null) {
                Log.w(Hook.TAG, "控件歌词：找不到歌词时机相关的类，跳过");
                return;
            }
            fSentences = field(k, "e", List.class);
            fText = field(u, "a", String.class);
            fStart = field(u, "b", long.class);
            fIdx = field(rlc, "c", int.class);
            fLyric = field(rlc, "f", k);
            fKey = field(rlc, "g", long.class);
            mRefresh = method(rlc, "B", void.class);
            mPlayer = method(g0, "N2", g0);
            mTime = method(g0, "w2", long.class);
            mState = method(g0, "D3", int.class);
            mSong = method(g0, "C3", song);
            mSongKey = method(song, "K2", long.class);
            mSongName = method(song, "s3", String.class);
            mSinger = method(song, "h4", String.class);
            mLang = method(song, Q.LANGUAGE, int.class);
            if (fSentences == null || fText == null || fStart == null || fIdx == null || fLyric == null || fKey == null
                    || mRefresh == null || mPlayer == null || mTime == null || mState == null || mSong == null
                    || mSongKey == null || mSongName == null || mSinger == null || !Modifier.isStatic(mPlayer.getModifiers())) {
                Log.w(Hook.TAG, "控件歌词：歌词时机相关的混淆名对不上，跳过");
                return;
            }
            Method show = null; // RemoteLyricController.A(boolean)：到点显示一句
            for (Method m : rlc.getDeclaredMethods())
                if (m.getName().equals("A") && m.getReturnType() == boolean.class
                        && m.getParameterTypes().length == 1 && m.getParameterTypes()[0] == boolean.class) show = m;
            Method write = null; // MediaSessionUpdateController.E(...)：组装媒体信息（歌名一栏写歌词还是歌名）
            for (Method m : msc.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (Modifier.isStatic(m.getModifiers()) && p.length == 8 && p[0] == msc && p[1] == song && p[6] == u && p[7] == k) write = m;
            }
            if (show == null || write == null) {
                Log.w(Hook.TAG, "控件歌词：找不到显示歌词的方法，跳过");
                return;
            }
            XposedBridge.hookMethod(show, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    ctrl = p.thisObject;
                    startWatch();
                    try {
                        Log.i(Hook.TAG, "控件歌词：显示第 " + fIdx.getInt(p.thisObject) + " 句（进度 " + now() + "ms，" + p.args[0] + "）");
                    } catch (Throwable ignored) {
                    }
                    try {
                        fixIndex(p.thisObject);
                    } catch (Throwable t) {
                        Log.w(Hook.TAG, "控件歌词：核对歌词进度失败 " + t);
                    }
                }
            });
            XposedBridge.hookMethod(write, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        onWrite(p);
                    } catch (Throwable t) {
                        Log.w(Hook.TAG, "控件歌词：保持歌词显示失败 " + t);
                    }
                }
            });
            Log.i(Hook.TAG, "控件歌词：已挂钩歌词显示时机");
        } catch (Throwable t) {
            Log.w(Hook.TAG, "控件歌词：挂钩歌词显示时机失败 " + t);
        }
    }

    // ---------------- 显示前核对下标 ----------------

    private static void fixIndex(Object c) throws Exception {
        Object k = fLyric.get(c);
        List<?> list = k == null ? null : (List<?>) fSentences.get(k);
        if (!timed(list)) return;
        int i = fIdx.getInt(c);
        long now = progress();
        // 到点了（或已过点，QQ音乐 自己会追上）。连着蓝牙时 QQ音乐 会把进度加上耳机延迟，所以留 1 秒余量
        if (i >= 0 && i < list.size() && start(list.get(i)) - now <= 1000) return;
        long key = fKey.getLong(c);
        long t = android.os.SystemClock.uptimeMillis();
        // 刚改过同一处：不来回改（刚换歌、进度还是上一首的时候除外，那时 QQ音乐 会接连按旧进度定下标）
        if (!stale && key == fixKey && i == fixFrom && t - fixTime < 5000) return;
        fixKey = key;
        fixFrom = i;
        fixTime = t;
        int at = indexAt(list, now, false);
        Log.i(Hook.TAG, "控件歌词：句子下标 " + i + " → " + (at < 0 ? 0 : at) + "（进度 " + now + "ms）");
        fIdx.setInt(c, at < 0 ? 0 : at);
    }

    private static long fixKey = Long.MIN_VALUE, fixTime;
    private static int fixFrom = -2;

    // ---------------- 媒体信息：该写歌名的时候写这一句 ----------------

    private static void onWrite(XC_MethodHook.MethodHookParam p) throws Exception {
        Object song = p.args[1];
        if (song == null) return;
        long key = (Long) mSongKey.invoke(song);
        long now = progress();
        curName = (String) mSongName.invoke(song);
        curSinger = (String) mSinger.invoke(song);
        try { curLang = mLang == null ? -1 : (Integer) mLang.invoke(song); } catch (Throwable t) { curLang = -1; }
        Object u = p.args[6];
        String text = u == null ? null : (String) fText.get(u);
        Object pick = null;
        Object c = ctrl;
        Object k = c != null && fKey.getLong(c) == key ? fLyric.get(c) : null;
        List<?> list = k == null ? null : (List<?>) fSentences.get(k);
        if (!TextUtils.isEmpty(text)) {
            // QQ音乐 自己写的句子也要核对：切歌那一下它会把上一首的句子、或按旧下标挑的句子和新歌名一起写进来
            String bad = null;
            if (list == null) bad = "这首歌的歌词还没加载";
            else if (!list.contains(u)) bad = "不是这首歌的歌词";
            else if (timed(list) && start(u) > now + 1000) bad = "还没唱到";
            if (bad == null) {
                remember(key, u, text);
                return;
            }
            Log.i(Hook.TAG, "控件歌词：QQ音乐 要显示“" + text + "”，但" + bad + "（进度 " + now + "ms），改掉");
            if (!timed(list)) { // 没有能用的歌词：显示歌名
                p.args[6] = null;
                return;
            }
        }
        if (timed(list)) {
            int at = indexAt(list, now, true);
            if (at < 0) at = firstText(list); // 前奏：先显示第一句
            if (at >= 0) pick = list.get(at);
        } else if (shownKey == key) {
            pick = shownSentence; // 歌词对象暂时拿不到（例如正在重新加载）：接着显示上一句
        }
        if (pick == null) return; // 没有歌词的歌、歌词还没加载：照旧显示歌名
        Log.i(Hook.TAG, "控件歌词：歌名一栏改显示歌词“" + fText.get(pick) + "”（进度 " + now + "ms，" + (list == null ? "上一句" : "第 " + list.indexOf(pick) + " 句") + "）");
        p.args[6] = pick;
        if (p.args[7] == null && k != null) p.args[7] = k;
        remember(key, pick, (String) fText.get(pick));
    }

    private static void remember(long key, Object u, String text) {
        shownKey = key;
        shownSentence = u;
        shownText = text;
    }

    // ---------------- 播放中定时核对 ----------------

    private static Handler watch;

    private static synchronized void startWatch() {
        if (watch != null) return;
        watch = new Handler(Looper.getMainLooper());
        watch.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    check();
                } catch (Throwable t) {
                    mismatch = 0;
                }
                watch.postDelayed(this, 1500);
            }
        }, 1500);
    }

    private static void check() throws Exception {
        Object c = ctrl;
        if (c == null) return;
        Object player = mPlayer.invoke(null);
        if (player == null || (Integer) mState.invoke(player) != 4) { mismatch = 0; return; } // 4 = 正在播放
        Object song = mSong.invoke(player);
        if (song == null) return;
        long key = (Long) mSongKey.invoke(song);
        if (fKey.getLong(c) != key) { mismatch = 0; return; }
        Object k = fLyric.get(c);
        List<?> list = k == null ? null : (List<?>) fSentences.get(k);
        if (!timed(list)) { mismatch = 0; return; }
        int at = indexAt(list, (Long) mTime.invoke(player), true);
        if (at < 0) { mismatch = 0; return; }
        String want = (String) fText.get(list.get(at));
        if (shownKey == key && want.equals(shownText)) { mismatch = 0; return; }
        if (++mismatch < 2) return;
        mismatch = 0;
        if (key == resyncKey && at == resyncAt) return; // 同步过一次还对不上（例如蓝牙耳机延迟）：不反复刷新
        resyncKey = key;
        resyncAt = at;
        if (resyncLoggedKey != key) {
            resyncLoggedKey = key;
            Log.i(Hook.TAG, "控件歌词：显示的句子和进度对不上，重新同步（应为“" + want + "”）");
        }
        mRefresh.invoke(c);
    }

    // ---------------- 工具 ----------------

    /** 最近一次见到的歌曲及换到它的时间（uptime） */
    private static long progKey = Long.MIN_VALUE, progSince;
    /** 最近一次 progress() 是否把上一首的进度按 0 算了 */
    private static volatile boolean stale;
    private static long staleLogged = Long.MIN_VALUE;

    /**
     * 这首歌的播放进度。刚换歌的一小会儿里，播放器报的可能还是上一首的进度（例如上一首自然播完时停在结尾），
     * 照它找句子会闪出这首歌中间随便一句；所以换歌后 1.5 秒内，进度比“换歌到现在的时间”还多出 1.5 秒以上的，按 0 算。
     * 进程里第一次见到的歌（例如接着上次的位置播放）不受影响。
     */
    private static synchronized long progress() throws Exception {
        Object player = mPlayer.invoke(null);
        if (player == null) return 0;
        Object song = mSong.invoke(player);
        long key = song == null ? Long.MIN_VALUE + 1 : (Long) mSongKey.invoke(song); // 按播放器当前的歌算，不随调用方来回变
        long t = android.os.SystemClock.uptimeMillis();
        if (key != progKey) {
            boolean first = progKey == Long.MIN_VALUE;
            progKey = key;
            progSince = first ? t - 10_000 : t;
        }
        long now = (Long) mTime.invoke(player), since = t - progSince;
        stale = since < 1500 && now > since + 1500;
        if (stale) {
            if (staleLogged != key) {
                staleLogged = key;
                Log.i(Hook.TAG, "控件歌词：刚换歌，播放器的进度 " + now + "ms 还是上一首的，按 0 算");
            }
            return 0;
        }
        return now;
    }

    private static long now() throws Exception {
        Object player = mPlayer.invoke(null);
        return player == null ? 0 : (Long) mTime.invoke(player);
    }

    /** 有时间轴的歌词：至少两句，且最后一句的开始时间大于 0 */
    private static boolean timed(List<?> list) throws Exception {
        return list != null && list.size() >= 2 && start(list.get(list.size() - 1)) > 0;
    }

    private static long start(Object u) throws Exception {
        return fStart.getLong(u);
    }

    /** 此刻（容差 100ms）已经开始的最后一句；textOnly 时跳过空白句。一句都没开始返回 -1 */
    private static int indexAt(List<?> list, long now, boolean textOnly) throws Exception {
        int at = -1;
        for (int i = 0; i < list.size(); i++) {
            Object u = list.get(i);
            if (start(u) > now + 100) break;
            if (!textOnly || !TextUtils.isEmpty((String) fText.get(u))) at = i;
        }
        return at;
    }

    private static int firstText(List<?> list) throws Exception {
        for (int i = 0; i < list.size(); i++)
            if (!TextUtils.isEmpty((String) fText.get(list.get(i)))) return i;
        return -1;
    }

    private static Field field(Class<?> c, String name, Class<?> type) {
        try {
            Field f = c.getDeclaredField(name);
            if (f.getType() != type && !(type == List.class && List.class.isAssignableFrom(f.getType()))) return null;
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Method method(Class<?> c, String name, Class<?> ret) {
        for (Method m : c.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterTypes().length == 0 && m.getReturnType() == ret) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }
}
