package com.gxgloveyoimiya.reqqmusic;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.Log;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * QQ音乐（21.0.7.8 测试）：
 * 1. 歌词加载完成（LyricLoadBean 构造）时，后台给原歌词每句注音，有罗马音歌词就用它校正；
 * 2. 歌词行绘制（com.lyricengine 的行对象 v / SentenceUI20）期间拦截 Canvas.drawText，
 *    在汉字上方用同一画笔缩小字号画假名，高亮颜色、描边会一并生效。
 */
public class Hook implements IXposedHookLoadPackage, de.robv.android.xposed.IXposedHookZygoteInit {

    @Override
    public void initZygote(StartupParam sp) {
        Furigana.modulePath = sp.modulePath;
    }

    static final String TAG = "ReQQMusic";
    static final boolean DEBUG = false;

    /** 注音字号相对正文的比例。 */
    static final float RUBY_SCALE = 0.5f;

    /** 后台线程出了意料之外的错只记日志：不处理的话整个 QQ音乐 会跟着闪退 */
    private static final Thread.UncaughtExceptionHandler LOG_ONLY = (t, e) -> Log.e(TAG, "后台任务出错（" + t.getName() + "）", e);

    static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ReQQMusic");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setUncaughtExceptionHandler(LOG_ONLY);
        return t;
    });

    /** 句子文本 → 注音（当前及最近歌曲） */
    private static final Map<String, List<Furigana.Ruby>> sentenceCache = Collections.synchronizedMap(lru(3000));
    /** 屏幕上的行文本（可能是句子折行后的一部分）→ 注音；空列表表示没有或正在计算 */
    private static final Map<String, List<Furigana.Ruby>> lineCache = Collections.synchronizedMap(lru(3000));
    private static volatile String lastSong;
    private static volatile List<String> currentSentences = Collections.emptyList();
    /**
     * 最近加载过的几份歌词。同一首歌除了原文还会单独加载翻译等歌词（会把 currentSentences 换成翻译），
     * 折行/逐字高亮时画的是原文的一段，要在这几份里都找，不然找不到整句、只能单独硬标这一段。
     */
    private static final java.util.concurrent.CopyOnWriteArrayList<List<String>> recentSongs = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** 当前正在绘制的歌词行文本（每个线程一份）。 */
    private static final ThreadLocal<String> drawingLine = new ThreadLocal<>();
    private static final String NONE = new String("");
    /** 正在画的是翻译行：不标注音（翻译常和原文同字，按文字区分不了，只能按行对象区分）。 */
    private static final String TRANS = new String("");
    /** 已认出的翻译行对象（弱引用，行重新排版后旧对象自动回收）。 */
    private static final java.util.Set<Object> transLines =
            java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));
    /** 翻译歌词对象 → 上次收集时的行签名（只在主线程读写）。 */
    private static final java.util.Map<Object, Integer> transSig = new java.util.WeakHashMap<>();
    private static final ThreadLocal<java.util.ArrayDeque<String>> lineStack = ThreadLocal.withInitial(java.util.ArrayDeque::new);
    private static final ThreadLocal<Boolean> inRuby = new ThreadLocal<>();
    private static final ThreadLocal<Paint> rubyPaint = ThreadLocal.withInitial(Paint::new);

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        boolean systemUi = "com.android.systemui".equals(lp.packageName);
        if (!"com.tencent.qqmusic".equals(lp.packageName) && !systemUi) return;
        try { // 调试用：setprop debug.reqqmusic.off 1 时整个模块不生效，用来对比原版表现
            if ("1".equals(Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, "debug.reqqmusic.off"))) return;
        } catch (Throwable ignored) {
        }
        Furigana.pinApk();
        UpdateCheck.pinAssets();
        // 系统界面：“为播放控件中的歌词注音”（在播放卡片的歌名上画注音）；“拆分播放控件中的长句”里放不下的句子缩小字号
        if (systemUi) {
            if (!lp.packageName.equals(lp.processName)) return;
            boolean ruby = pref(SettingsActivity.KEY_LYRIC_TITLE_RUBY), fit = pref(SettingsActivity.KEY_LYRIC_TITLE_SPLIT),
                    anim = pref(SettingsActivity.KEY_LYRIC_TITLE_ANIM);
            if (anim) ControlRuby.animLevel = prefInt(SettingsActivity.KEY_LYRIC_TITLE_ANIM_LEVEL, SettingsActivity.DEFAULT_ANIM_LEVEL);
            try { Fonts.readPrefs(new de.robv.android.xposed.XSharedPreferences(BuildConfig.APPLICATION_ID, SettingsActivity.PREFS)); } catch (Throwable t) { Log.w(TAG, "读取字体设置失败: " + t); }
            boolean font = Fonts.ctrlUsable();
            if (font && !(pref(SettingsActivity.KEY_LYRIC_TITLE) && (ruby || fit || anim))) { ruby = false; fit = false; anim = false; }
            if (font || (pref(SettingsActivity.KEY_LYRIC_TITLE) && (ruby || fit || anim))) try { ControlRuby.initSystemUi(lp.classLoader, ruby, fit, anim); } catch (Throwable t) { Log.w(TAG, "控件注音: " + t); }
            return;
        }
        // 播放进程：只做“在播放控件中显示歌词”（媒体会话由播放进程更新），其它功能都只在主进程
        if ("com.tencent.qqmusic:QQPlayerService".equals(lp.processName)) {
            if (pref(SettingsActivity.KEY_LYRIC_TITLE)) {
                LyricTitle.titleLang = prefInt(SettingsActivity.KEY_LYRIC_TITLE_LANG, 0);
                try { LyricTitle.init(lp.classLoader); } catch (Throwable t) { Log.w(TAG, "控件歌词: " + t); }
                if (pref(SettingsActivity.KEY_LYRIC_TITLE_SPLIT))
                {
                    try { ControlRuby.hookRemoteSplit(lp.classLoader); } catch (Throwable t) { Log.w(TAG, "控件长句拆分: " + t); }
                    try { ControlRuby.markFit(); } catch (Throwable t) { Log.w(TAG, "控件歌词缩小字号: " + t); }
                }
                if (pref(SettingsActivity.KEY_LYRIC_TITLE_RUBY)) {
                    controlRuby = true;
                    RubyFix.on = pref(SettingsActivity.KEY_RUBY_FIX);
                    try { ControlRuby.initPlayer(lp.classLoader); } catch (Throwable t) { Log.w(TAG, "控件注音: " + t); }
                }
            }
            return;
        }
        if (!lp.packageName.equals(lp.processName)) return;
        ClassLoader cl = lp.classLoader;
        // 各功能开关（模块设置页里改，重启 QQ音乐 后生效）
        boolean furigana = true, guard = false, manual = false, all = false, chorus = false, chorusCustom = false, tagFix = false, importFix = false, moduleMatch = false;
        int chorusColor = SettingsActivity.DEFAULT_CHORUS_COLOR;
        try {
            de.robv.android.xposed.XSharedPreferences sp = new de.robv.android.xposed.XSharedPreferences(BuildConfig.APPLICATION_ID, SettingsActivity.PREFS);
            furigana = sp.getBoolean(SettingsActivity.KEY_FURIGANA, true);
            guard = sp.getBoolean(SettingsActivity.KEY_MATCH_GUARD, false);
            manual = sp.getBoolean(SettingsActivity.KEY_MATCH_MANUAL, false);
            all = sp.getBoolean(SettingsActivity.KEY_MATCH_ALL, false);
            tagFix = sp.getBoolean(SettingsActivity.KEY_TAG_FIX, false);
            importFix = sp.getBoolean(SettingsActivity.KEY_IMPORT_FIX, false);
            controlRuby = sp.getBoolean(SettingsActivity.KEY_LYRIC_TITLE, false) && sp.getBoolean(SettingsActivity.KEY_LYRIC_TITLE_RUBY, false);
            moduleMatch = sp.getBoolean(SettingsActivity.KEY_MATCH_MODULE, false);
            AutoMatch.preferMini = sp.getBoolean(SettingsActivity.KEY_MATCH_MINI, false);
            AiJudge.on = sp.getBoolean(SettingsActivity.KEY_AI_MATCH, false);
            AiJudge.url = sp.getString(SettingsActivity.KEY_AI_URL, SettingsActivity.DEFAULT_AI_URL);
            AiJudge.key = sp.getString(SettingsActivity.KEY_AI_KEY, "");
            AiJudge.model = sp.getString(SettingsActivity.KEY_AI_MODEL, "");
            chorus = sp.getBoolean(SettingsActivity.KEY_CHORUS_MARK, false);
            chorusCustom = sp.getBoolean(SettingsActivity.KEY_CHORUS_CUSTOM, false);
            chorusColor = sp.getInt(SettingsActivity.KEY_CHORUS_COLOR, chorusColor);
            Fonts.readPrefs(sp);
            if (sp.getBoolean(SettingsActivity.KEY_FONT_UI, false)) {
                String ui = sp.getString(SettingsActivity.KEY_FONT_UI_SPEC, "");
                if (ui != null && !ui.isEmpty()) try { Fonts.installUi(ui); } catch (Throwable t) { Log.w(TAG, "界面字体: " + t); }
            }
        } catch (Throwable e) {
            Log.w(TAG, "读取设置失败: " + e);
        }
        Q.init(cl); // 核对容易改名的混淆名（见 Q）
        Match.init(cl, guard, manual, all);
        if (moduleMatch) try { AutoMatch.init(cl); } catch (Throwable t) { Log.w(TAG, "模块匹配: " + t); }
        if (tagFix) try { TagFix.init(cl); } catch (Throwable t) { Log.w(TAG, "标签修正: " + t); }
        if (importFix) try { ImportFix.init(cl); } catch (Throwable t) { Log.w(TAG, "导入歌曲区分: " + t); }
        if (chorus) try { ChorusMark.init(cl, chorusCustom, chorusColor); } catch (Throwable t) { Log.w(TAG, "副歌标记: " + t); }
        // QQ音乐启动（Application 创建完）后检查模块更新；设置里关掉了就什么都不做
        try {
            XposedHelpers.findAndHookMethod(android.app.Instrumentation.class, "callApplicationOnCreate", android.app.Application.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    UpdateCheck.start((android.app.Application) p.args[0]);
                }
            });
        } catch (Throwable e) {
            Log.w(TAG, "挂钩应用启动失败: " + e);
        }
        if (Fonts.lyricOn) try { Fonts.installLyric(cl); } catch (Throwable t) { Log.w(TAG, "歌词字体: " + t); }
        // 长按歌词菜单：修改注音（要开注音）、歌词字体（要开歌词字体）任一项开着就挂上
        RubyFix.on = furigana && pref(SettingsActivity.KEY_RUBY_FIX);
        if (RubyFix.on || Fonts.lyricOn) RubyFix.init(cl);
        // 播放页的歌名、歌手：跟歌词同一字体；日文歌名注音
        PlayerTitle.font = Fonts.lyricOn;
        PlayerTitle.ruby = furigana && pref(SettingsActivity.KEY_TITLE_RUBY);
        PlayerTitle.notes = prefInt(SettingsActivity.KEY_TITLE_NOTES, 0);
        PlayerTitle.titleLang = prefInt(SettingsActivity.KEY_LYRIC_TITLE_LANG, 0);
        try { PlayerTitle.init(cl); } catch (Throwable t) { Log.w(TAG, "播放页歌名: " + t); }
        if (!furigana) { Log.i(TAG, "振假名已关闭"); return; }
        if (!skip("load")) hookLoad(cl);
        if (!skip("wrap")) WordWrap.init(cl);
        // 记下界面上的歌词控件：注音在后台算好后让它们重画一次（暂停时 QQ音乐 不会自己重画，注音就一直出不来）
        try {
            XposedBridge.hookAllConstructors(XposedHelpers.findClass("com.lyricengine.ui.base.BaseLyricView", cl), new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    synchronized (lyricViews) { lyricViews.put((android.view.View) p.thisObject, Boolean.TRUE); }
                }
            });
        } catch (Throwable e) {
            Log.w(TAG, "挂钩歌词控件失败: " + e);
        }
        if (!skip("line")) hookLineDraw(cl, "com.lyricengine.base.v", "a");
        if (!skip("line")) hookLineDraw(cl, "com.lyricengine.ui.base.f", "mText");
        if (!skip("trans"))
        for (String v : new String[]{"com.lyricengine.ui.LineFeedAnimationLyricView$InnerLyricView",
                "com.lyricengine.ui.MultiAnimationLyricView$InnerLyricView", "com.lyricengine.ui.MultiLyricView$d"})
            hookTransOwner(cl, v);
        if (!skip("canvas")) hookCanvas();
        // 底部迷你播放条、播放页顶部的单行歌词（SingleLyricView）也只有一行高，注音会被父容器切掉：
        // 布局后让上面几层不裁剪子内容（只放开裁剪，不改大小和位置）
        if (!skip("clip1")) {
        try {
            XposedHelpers.findAndHookMethod("com.lyricengine.ui.SingleLyricView", cl, "onDraw", Canvas.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    android.view.View v = (android.view.View) p.thisObject;
                    if (v.getTag(0x7f0f0f0f) != null) return;
                    v.setTag(0x7f0f0f0f, Boolean.TRUE);
                    unclipFor(v);
                }
            });
        } catch (Throwable e) {
            Log.w(TAG, "挂钩单行歌词布局失败: " + e);
        }
        }
        // 封面页那行歌词是高度只有一行（81px）的 LineFeedAnimationLyricView，外面套着固定尺寸的容器，
        // 超出顶部的注音会被这几层裁掉。单行高度的歌词控件布局后，让它和上面几层父容器不裁剪子内容。
        if (!skip("clip2")) {
        try {
            // LineFeedAnimationLyricView 本身没重写 onLayout（继承 ScrollView），挂它里面的 InnerLyricView
            XposedHelpers.findAndHookMethod("com.lyricengine.ui.LineFeedAnimationLyricView$InnerLyricView", cl, "onLayout",
                    boolean.class, int.class, int.class, int.class, int.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            if (!(((android.view.View) p.thisObject).getParent() instanceof android.view.View)) return;
                            android.view.View v = (android.view.View) ((android.view.View) p.thisObject).getParent();
                            if (v.getHeight() <= 0 || v.getHeight() > v.getResources().getDisplayMetrics().density * 80) return;
                            if (v.getTag(0x7f0f0f0f) != null) return; // 已放开过（onLayout 很频繁，不必每次都设）
                            v.setTag(0x7f0f0f0f, Boolean.TRUE);
                            if (v instanceof android.view.ViewGroup) {
                                ((android.view.ViewGroup) v).setClipChildren(false);
                                ((android.view.ViewGroup) v).setClipToPadding(false);
                            }
                            unclipFor(v);
                        }
                    });
        } catch (Throwable e) {
            Log.w(TAG, "找不到单行歌词控件: " + e);
        }
        }
        // 封面那行：歌词照原样只露出一行（遮挡关系不变）；这一行里的注音先记下来，
        // 等整个控件画完、裁剪恢复后再浮在上层补画，位置跟着歌词一起滚动。
        // 字已经滚出可见范围的行，注音也不画，不会露出上一行的残影。
        if (!skip("feed")) {
        try {
            XposedHelpers.findAndHookMethod("com.lyricengine.ui.LineFeedAnimationLyricView", cl, "draw", Canvas.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    android.view.View v = (android.view.View) p.thisObject;
                    int h = v.getHeight();
                    if (h <= 0 || h > v.getResources().getDisplayMetrics().density * 80) return;
                    Canvas c = (Canvas) p.args[0];
                    // 文字和注音共用一个窗口：从注音顶端到这一行底部。不再一刀切：整块画进图层，
                    // 最后按位置在上下边缘做渐隐（见 feedMask）。图层上下各多留一段，够最宽的渐隐带用
                    float room = feedRoom.containsKey(v) ? feedRoom.get(v) : 0f;
                    float wide = h * FEED_WIDE;
                    int sx = v.getScrollX(), sy = v.getScrollY();
                    // 图层和裁剪用同一组整数边界：小数边界时图层会取整，多出的一条像素会不经遮罩直接画出来
                    int top = (int) Math.ceil(sy - room - wide), bottom = (int) Math.floor(sy + h + wide);
                    // 上沿不超过上面那个控件（歌手名）的下沿：换句往上滑的旧句不会叠到歌手名上
                    float lim = feedLimit(v);
                    if (!Float.isNaN(lim)) top = Math.max(top, (int) Math.ceil(sy + lim));
                    if (top >= bottom) return;
                    // 图层左右比控件宽一点：行首、行尾的注音比汉字宽时会伸出去；歌词文字仍只露出控件那么宽
                    int side = feedSide(v);
                    clipSave.set(c.saveLayer(sx - side, top, sx + v.getWidth() + side, bottom, null));
                    c.clipRect(sx - side, top, sx + v.getWidth() + side, bottom);
                    c.save();
                    c.clipRect(sx, top, sx + v.getWidth(), bottom);
                    android.graphics.Matrix entry = c.getMatrix();
                    android.graphics.Matrix inv = new android.graphics.Matrix();
                    entry.invert(inv);
                    entryInverse.set(inv);
                    entryCanvas.set(c);
                    entryView.set(v);
                    deferred.set(new ArrayList<>());
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    Integer sc = clipSave.get();
                    if (sc == null) return;
                    clipSave.remove();
                    List<Deferred> list = deferred.get();
                    deferred.remove();
                    entryInverse.remove();
                    entryCanvas.remove();
                    entryView.remove();
                    Canvas c = (Canvas) p.args[0];
                    android.view.View v = (android.view.View) p.thisObject;
                    try {
                        c.restoreToCount(sc + 1); // 只留图层，去掉歌词文字的左右裁剪
                        drawFeedRuby(c, v, list);
                        feedMask(c, v);
                    } catch (Throwable e) {
                        if (DEBUG) Log.w(TAG, "封面歌词渐隐出错", e);
                    }
                    c.restoreToCount(sc);
                }
            });
        } catch (Throwable e) {
            Log.w(TAG, "挂钩单行歌词绘制失败: " + e);
        }
        }
        // 硬件加速下，里面的歌词 View 单独重画时不会经过外层的 draw()：这时注音会被直接画一遍，
        // 加上外层补画的那一遍就成了两层（颜色变深/上下不一）。所以单独重画时也只记录，
        // 交给外层补画，并让外层重画一次。
        if (!skip("inner")) {
        try {
            XposedHelpers.findAndHookMethod("com.lyricengine.ui.LineFeedAnimationLyricView$InnerLyricView", cl, "onDraw", Canvas.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    // 已在外层 draw() 里：标记“内层这次真的重画了”，外层就用这次的结果（哪怕是空的，
                    // 比如切到没有歌词的歌），不再沿用上一次缓存的注音
                    if (deferred.get() != null) { childDrew.set(Boolean.TRUE); return; }
                    android.view.View inner = (android.view.View) p.thisObject;
                    if (!(inner.getParent() instanceof android.view.View)) return;
                    android.view.View outer = (android.view.View) inner.getParent();
                    int h = outer.getHeight();
                    if (h <= 0 || h > outer.getResources().getDisplayMetrics().density * 80) return;
                    deferred.set(new ArrayList<>());
                    entryView.set(outer);
                    innerOwned.set(Boolean.TRUE);
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (innerOwned.get() == null) return;
                    innerOwned.remove();
                    List<Deferred> list = deferred.get();
                    deferred.remove();
                    android.view.View outer = entryView.get();
                    entryView.remove();
                    childDrew.remove();
                    if (outer == null || list == null) return;
                    deferCache.put(outer, list); // 内层单独重画过：以这次为准
                    outer.invalidate();
                }
            });
        } catch (Throwable e) {
            Log.w(TAG, "挂钩单行歌词内层绘制失败: " + e);
        }
        }
        // 换行动画期间 QQ音乐把当前行/上一行先画成只有一行高的位图（getGradientBitmap）再缩放绘制，
        // 位图里放不下注音。记下位图里那行字的位置和画笔，画位图时按同样的缩放补画注音。
        if (!skip("bmp")) {
        try {
            XposedBridge.hookAllMethods(XposedHelpers.findClass("com.lyricengine.ui.LineFeedAnimationLyricView$InnerLyricView", cl),
                    "getGradientBitmap", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            bitmapText.set(new BitmapLine[1]);
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            BitmapLine[] h = bitmapText.get();
                            bitmapText.remove();
                            if (h != null && h[0] != null && p.getResult() instanceof android.graphics.Bitmap)
                                bitmapLines.put((android.graphics.Bitmap) p.getResult(), h[0]);
                        }
                    });
            hookDrawBitmap();
            Log.i(TAG, "已挂钩换行位图动画");
        } catch (Throwable e) {
            Log.w(TAG, "挂钩换行位图动画失败: " + e);
        }
        }
    }


    /** 让一行高的歌词控件 v 能在自身上方画出注音：放开上面几层父容器的裁剪 */
    static void unclipFor(android.view.View v) {
        android.view.ViewParent pp = v.getParent();
        for (int k = 0; k < 4 && pp instanceof android.view.ViewGroup; k++, pp = pp.getParent()) {
            ((android.view.ViewGroup) pp).setClipChildren(false);
            ((android.view.ViewGroup) pp).setClipToPadding(false);
        }
    }

    private static final java.util.Map<android.view.View, Boolean> lyricViews = new java.util.WeakHashMap<>();
    private static final Runnable REFRESH = () -> {
        WordWrap.rewrapSplitWords(); // 注音算好了：之前把词拆到两行的句子重新折行
        List<android.view.View> vs;
        synchronized (lyricViews) { vs = new ArrayList<>(lyricViews.keySet()); }
        for (android.view.View v : vs) {
            if (!v.isAttachedToWindow()) continue;
            v.invalidate();
            // 封面那行的注音由外层补画（见 feed）：外层也要重画
            if (v.getParent() instanceof android.view.View) ((android.view.View) v.getParent()).invalidate();
        }
    };

    /** 注音结果有更新：稍后让歌词控件重画（多行同时算好时合并成一次） */
    static void refreshLyrics() {
        if (main == null) main = new android.os.Handler(android.os.Looper.getMainLooper());
        main.removeCallbacks(REFRESH);
        main.postDelayed(REFRESH, 30);
    }

    /** 调试：setprop debug.reqqmusic.skip "canvas,bmp" 之类，跳过指定挂钩（查性能问题时逐个排除） */
    private static String skipList;
    /** 读一个默认关闭的开关；读不到按关闭处理 */
    private static boolean pref(String key) {
        try {
            return new de.robv.android.xposed.XSharedPreferences(BuildConfig.APPLICATION_ID, SettingsActivity.PREFS).getBoolean(key, false);
        } catch (Throwable e) {
            Log.w(TAG, "读取设置失败: " + e);
            return false;
        }
    }

    private static int prefInt(String key, int def) {
        try {
            return new de.robv.android.xposed.XSharedPreferences(BuildConfig.APPLICATION_ID, SettingsActivity.PREFS).getInt(key, def);
        } catch (Throwable e) {
            return def;
        }
    }

    /** “为播放控件中的歌词注音”：主进程把整首注音写给播放进程 */
    static volatile boolean controlRuby;

    static boolean skip(String k) {
        if (skipList == null) {
            try { skipList = "," + Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, "debug.reqqmusic.skip") + ","; }
            catch (Throwable t) { skipList = ""; }
        }
        boolean r = skipList.contains("," + k + ",");
        if (r) Log.i(TAG, "调试：跳过挂钩 " + k);
        return r;
    }

    // ---------------- 歌词加载 ----------------

    private void hookLoad(ClassLoader cl) {
        Class<?> bean = XposedHelpers.findClassIfExists("com.tencent.qqmusic.business.lyricnew.load.model.b", cl);
        Class<?> lyric = XposedHelpers.findClassIfExists("com.lyricengine.base.k", cl);
        if (bean == null || lyric == null) {
            Log.w(TAG, "找不到歌词加载类，只能逐行注音（无罗马音校正）");
            return;
        }
        XposedBridge.hookAllConstructors(bean, new XC_MethodHook() {
            /** 歌词交给界面之前先定好这首歌用什么字体：等注音算完再定的话，已经显示出来的句子会突然换字体 */
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    Object[] a = p.args;
                    if (a == null || a.length < 4 || !lyric.isInstance(a[1])) return;
                    List<String> texts = new ArrayList<>();
                    for (Object[] l : sentences(a[1])) texts.add((String) l[0]);
                    Fonts.onSong(texts);
                } catch (Throwable e) {
                    Log.w(TAG, "歌词字体：提前判断语言失败 " + e);
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                Object[] a = p.args;
                if (a == null || a.length < 4) return;
                Object lrc = a[1], roma = a[3];
                if (!lyric.isInstance(lrc)) return;
                final List<Object[]> lines = sentences(lrc);
                final List<Object[]> romaLines = lyric.isInstance(roma) ? sentences(roma) : Collections.emptyList();
                if (lines.isEmpty()) return;
                String sig = lines.size() + "|" + romaLines.size() + "|" + lines.get(0)[0] + "|" + lines.get(lines.size() - 1)[0];
                if (sig.equals(lastSong)) return;
                lastSong = sig;
                if (controlRuby) ControlRuby.syncFixState(RubyFix.on); // 第一次收到歌词时（此时才拿得到 App 的 files 目录）
                if (controlRuby) ControlRuby.markMainSong(sig);
                // 这首歌以前算过：直接用存下的结果（不等、不加载词典）
                java.util.Map<String, List<Furigana.Ruby>> saved = new java.util.HashMap<>();
                Boolean savedJp = SongCache.load(lines, romaLines, saved);
                if (savedJp != null) {
                    sentenceCache.putAll(saved);
                    songJapanese = savedJp;
                    rememberRoma(lines, romaLines);
                    List<String> texts = new ArrayList<>();
                    for (Object[] l : lines) texts.add((String) l[0]);
                    currentSentences = texts;
                    pushRecent(texts);
                    headerTitle(texts);
                    songPending = false;
                    lineCache.clear();
                    refreshLyrics();
                    if (controlRuby && savedJp) worker.execute(() -> ControlRuby.save(recentSongs, sentenceCache));
                    Log.i(TAG, "命中本地注音缓存（" + (savedJp ? "日文歌" : "非日文歌") + "）：" + texts.size() + " 句，首句：" + texts.get(0));
                    return;
                }
                // 若播放进程后台切歌时已算好并写入共享缓存，直接复用，免去 1.5 秒等待和词典重载
                List<String> cachedTexts = new ArrayList<>();
                if (controlRuby && ControlRuby.loadSongInto(lines, sentenceCache, cachedTexts)) {
                    songJapanese = true;
                    rememberRoma(lines, romaLines);
                    currentSentences = cachedTexts;
                    pushRecent(cachedTexts);
                    headerTitle(cachedTexts);
                    songPending = false;
                    lineCache.clear();
                    refreshLyrics();
                    // 没有按歌的缓存，说明还有词没查过读音（当时没网），或缓存被清掉了：先用着这份，稍后在后台重算、补查，查清了才存
                    if (main == null) main = new android.os.Handler(android.os.Looper.getMainLooper());
                    main.postDelayed(() -> worker.execute(() -> {
                        if (currentSentences != cachedTexts || SongCache.has(lines, romaLines)) return; // 已经换歌，或播放进程刚算好
                        annotateSong(lines, romaLines);
                        refreshLyrics();
                        scheduleRelease();
                    }), SONG_START_DELAY_MS);
                    Log.i(TAG, "命中共享注音缓存：" + cachedTexts.size() + " 句，首句：" + cachedTexts.get(0));
                    return;
                }
                // 切歌时 QQ音乐 同时在换封面、做转场动画；词典加载要分配上百 MB，马上开始会让主线程等 GC，
                // 封面迟迟换不过来。稍等界面换完再开始（这期间画到的行照常排队，整首算完后统一用整首的结果）
                if (main == null) main = new android.os.Handler(android.os.Looper.getMainLooper());
                songPending = true;
                main.postDelayed(() -> worker.execute(() -> {
                    long t = System.currentTimeMillis();
                    try { annotateSong(lines, romaLines); } finally { songPending = false; lineCache.clear(); refreshLyrics(); }
                    Log.i(TAG, "耗时 " + (System.currentTimeMillis() - t) + "ms");
                    scheduleRelease();
                }), SONG_START_DELAY_MS);
            }
        });
        Log.i(TAG, "已挂钩歌词加载");
    }

    /** 把一首歌放到“最近几首”最前面，只留 3 首；主线程和注音线程都会调用 */
    private static void pushRecent(List<String> texts) {
        synchronized (recentSongs) {
            recentSongs.add(0, texts);
           
            Fonts.onSong(texts);
            while (recentSongs.size() > 3) recentSongs.remove(recentSongs.size() - 1);
        }
    }

    /** 歌词第一行“歌名 - 歌手”里歌名的读音交给播放页的歌名用：QQ音乐 提前加载下一首时就备好了，切过去直接带注音 */
    private static void headerTitle(List<String> texts) {
        if (!PlayerTitle.active) return;
        for (int i = 0; i < 3 && i < texts.size(); i++) {
            String t = texts.get(i);
            int dash = t == null ? -1 : t.indexOf(" - ");
            if (dash <= 0) continue;
            String title = PlayerTitle.main(t.substring(0, dash));
            List<Furigana.Ruby> rs = sentenceCache.get(t), out = new ArrayList<>();
            if (rs == null || !t.startsWith(title)) return;
            for (Furigana.Ruby r : rs) if (r.end <= title.length()) out.add(r);
            if (!out.isEmpty()) PlayerTitle.known(title, out);
            return;
        }
    }

    /** 播放页的歌手名：名单里没有的去查，查到后刷新 */
    static void lookupNames(List<String> names) {
        lookup.execute(() -> { if (NameLookup.resolve(names)) PlayerTitle.namesFound(); });
    }

    static void runInWorker(Runnable r) {
        worker.execute(r);
    }

    /** 取出歌词对象里每句的 [文本, 开始时间]。 */
    static List<Object[]> sentences(Object lyric) {
        List<Object[]> out = new ArrayList<>();
        try {
            Object list = XposedHelpers.getObjectField(lyric, "e");
            if (!(list instanceof List)) return out;
            for (Object s : (List<?>) list) {
                Object text = XposedHelpers.getObjectField(s, "a");
                long start = XposedHelpers.getLongField(s, "b");
                if (text instanceof String) out.add(new Object[]{text, start});
            }
        } catch (Throwable e) {
            Log.w(TAG, "读取歌词句子失败: " + e);
        }
        return out;
    }

    /**
     * 按整首判断是否日文歌：只看歌词本身，不看开头的“歌名 - 歌手”行和作词作曲行
     * （英文版的歌手名里有假名，如“YOASOBI (ヨアソビ)”，不能因此算成日文歌）。
     * 含汉字或假名的行里带假名的占三成以上，并且这些行至少占全部歌词的两成（英文歌里偶尔一句日文不算）。
     */
    static boolean japaneseSong(List<Object[]> lines) {
        int cjk = 0, kana = 0, all = 0;
        for (int i = 0; i < lines.size(); i++) {
            Object o = lines.get(i)[0];
            if (!(o instanceof String)) continue;
            String t = (String) o;
            if (t.trim().isEmpty()) continue;
            if ((i < 3 && t.contains(" - ")) || Furigana.isCredit(t)) continue;
            all++;
            boolean k = Kana.looksJapanese(t);
            if (k || Kana.hasKanji(t)) cjk++;
            if (k) kana++;
        }
        return cjk > 0 && kana * 10 >= cjk * 3 && cjk * 5 >= all;
    }

    static void annotateSong(List<Object[]> lines, List<Object[]> roma) {
        try {
            boolean byIndex = roma.size() == lines.size();
            List<String> texts = new ArrayList<>();
            int done = 0, fixed = 0, withRoma = 0;
            Furigana.romaMismatch = 0;
            int cjk = 0, kana = 0;
            for (Object[] l : lines) {
                String t = (String) l[0];
                boolean k = Kana.looksJapanese(t);
                if (k || Kana.hasKanji(t)) cjk++;
                if (k) kana++;
            }
            boolean jp = japaneseSong(lines);
            NameLookup.load();
            Furigana.pendingWords.get().clear();
            final java.util.Map<String, String> lineRoma = new java.util.HashMap<>(); // 每句用到的罗马音（查到新词后重算用）
            List<String> sure = new ArrayList<>();  // 注音和罗马音对上的句子
            List<String> who = new ArrayList<>();   // 要现场查读音的人名
            List<Integer> nameLines = new ArrayList<>(); // 含人名的行（标题行、作词作曲行），查到后重算
            songJapanese = jp;
            songRoma.clear();
            for (int i = 0; i < lines.size(); i++) {
                String text = (String) lines.get(i)[0];
                long start = (Long) lines.get(i)[1];
                texts.add(text);
                if (jp && Furigana.isCredit(text)) {
                    int c = Math.max(text.indexOf(':'), text.indexOf('：'));
                    for (String n : NameLookup.candidates(text.substring(c + 1))) if (!who.contains(n)) who.add(n);
                    nameLines.add(i);
                }
                if (!jp || !Kana.hasRubyTarget(text)) { sentenceCache.put(text, Collections.emptyList()); continue; }
                String r = null;
                if (!roma.isEmpty()) {
                    if (byIndex && Math.abs((Long) roma.get(i)[1] - start) < 1500) r = (String) roma.get(i)[0];
                    else {
                        // 行数对不上时按开始时间找最近的一句（2 秒内）
                        long best = 2000;
                        for (Object[] x : roma) {
                            long d = Math.abs((Long) x[1] - start);
                            if (d < best) { best = d; r = (String) x[0]; }
                        }
                    }
                }
                if (r != null && r.trim().isEmpty()) r = null;
                // 开头的“歌名 - 歌手”行：歌名按括号分段，是日文的段才标；歌手部分只按艺人名单标实际读音
                if (i < 3) {
                    int dash = text.indexOf(" - ");
                    if (dash > 0) {
                        for (String n : NameLookup.candidates(text.substring(dash + 3))) if (!who.contains(n)) who.add(n);
                        nameLines.add(i);
                        List<Furigana.Ruby> tl = titleLine(text, dash);
                        sentenceCache.put(text, titled(text, tl));
                        done++;
                        continue;
                    }
                }
                // 没有假名的纯汉字行：含简体专用字的当作中文跳过。
                // 署名行除外：职务名常是简体（“词：内澤崇仁”），只标冒号后面名单里的日文人名，不受影响
                if (!Furigana.isCredit(text) && !Kana.looksJapanese(text) && (Kana.hasChineseOnly(text) || r == null && Kana.chineseText(text))) { sentenceCache.put(text, Collections.emptyList()); continue; }
                lineRoma.put(text, r == null ? "" : r);
                songRoma.put(text, r == null ? "" : r);
                int miss = Furigana.romaMismatch;
                List<Furigana.Ruby> rb = Furigana.annotate(text, r, true);
                if (r != null) {
                    if (miss == Furigana.romaMismatch) sure.add(text);
                    withRoma++;
                    // 只为统计“校正了几句”再算一遍无罗马音的结果；这一遍记下的待查词不算（这句有罗马音，不用查）
                    java.util.Set<String> keep = new java.util.HashSet<>(Furigana.pendingWords.get());
                    List<Furigana.Ruby> plain = Furigana.annotateRaw(text, null, true);
                    Furigana.pendingWords.get().retainAll(keep);
                    if (!plain.toString().equals(rb.toString())) fixed++;
                }
                sentenceCache.put(text, rb);
                done++;
            }
            // 歌名里的词按这首歌里唱的读（泡沫 唱 うたかた，歌名 花泡沫 就读 はなうたかた）
            final java.util.Map<String, String> sung = Furigana.sungWords(sure, sentenceCache);
            for (int k : nameLines) {
                String t = (String) lines.get(k)[0];
                int dash = t.indexOf(" - ");
                if (k >= 3 || dash <= 0 || !Furigana.rawCache.containsKey(t)) continue;
                List<Furigana.Ruby> tl = Furigana.withSung(t, dash, Furigana.rawCache.get(t), sung);
                sentenceCache.put(t, titled(t, tl));
            }
            currentSentences = texts;
            pushRecent(texts);
            headerTitle(texts);
            if (controlRuby && jp) ControlRuby.save(recentSongs, sentenceCache);
            final List<String> words = new ArrayList<>(Furigana.pendingWords.get());
            Furigana.pendingWords.get().clear();
            // 有词还没查过读音：等查完再存。先存下的话，这次没网，以后放这首歌都直接用缓存，再也不会去查
            final boolean settled = NameLookup.settled(words);
            if (settled) SongCache.save(lines, roma, jp, sentenceCache);
            lineCache.clear();
            if (!who.isEmpty() || !words.isEmpty()) {
                final List<String> mine = texts;
                lookup.execute(() -> {
                    // 先查词：コトバンク 国内连得上，很快就有结果；查人名要试好几个来源，连不上的每个要白等十来秒
                    // 词典不认识、又没有罗马音可核对的词（如“銀花”），去コトバンク查读音
                    boolean gotWord = !words.isEmpty() && NameLookup.resolveWords(words);
                    boolean known = NameLookup.settled(words);
                    if (gotWord || !settled && known) recompute(lines, roma, jp, mine, nameLines, lineRoma, words, sung, false, gotWord, known);
                    if (who.isEmpty() || !NameLookup.resolve(who)) return;
                    PlayerTitle.namesFound();
                    recompute(lines, roma, jp, mine, nameLines, lineRoma, words, sung, true, false, known);
                });
            }
            Log.i(TAG, (jp ? "日文歌（" : "非日文歌（") + kana + "/" + cjk + " 行带假名）首句：" + texts.get(0));
            Log.i(TAG, "整首注音完成：" + done + " 句，罗马音 " + roma.size() + " 句，配上 " + withRoma + " 句，对不上 " + Furigana.romaMismatch + " 句，校正 " + fixed + " 句");
        } catch (Throwable e) {
            Log.e(TAG, "整首注音失败", e);
        }
    }

    /**
     * 查到读音后回到注音线程重算：和整首注音用同一个线程，不会两边同时占着词典，用完也会按时释放。
     * 只要这首歌还在最近加载的几份歌词里就重算（QQ音乐加载完原文后常紧接着加载别的歌词）。
     * done：歌词里的词都查清了，可以存进按歌的缓存
     */
    private static void recompute(List<Object[]> lines, List<Object[]> roma, boolean jp, List<String> mine, List<Integer> nameLines, java.util.Map<String, String> lineRoma,
                                  List<String> words, java.util.Map<String, String> sung, boolean gotName, boolean gotWord, boolean done) {
        worker.execute(() -> {
            boolean live = false;
            for (List<String> x : recentSongs) if (x == mine) live = true;
            if (!live) return;
            if (gotName) for (int k : nameLines) {
                String t = (String) lines.get(k)[0];
                int dash = t.indexOf(" - ");
                sentenceCache.put(t, k < 3 && dash > 0 ? titled(t, Furigana.withSung(t, dash, titleLine(t, dash), sung)) : Furigana.annotate(t, null, true));
            }
            if (gotWord) for (java.util.Map.Entry<String, String> e : lineRoma.entrySet()) {
                boolean has = false;
                for (String w : words) if (e.getKey().contains(w)) has = true;
                if (has) sentenceCache.put(e.getKey(), Furigana.annotate(e.getKey(), e.getValue().isEmpty() ? null : e.getValue(), true));
            }
            Furigana.pendingWords.get().clear();
            lineCache.clear();
            if (controlRuby && jp) ControlRuby.save(recentSongs, sentenceCache);
            if (done) SongCache.save(lines, roma, jp, sentenceCache);
            if (!(gotName || gotWord)) return; // 都查过了、没有新读音：只补存缓存
            refreshLyrics();
            scheduleRelease();
        });
    }

    /** 现场查人名读音用的单独线程（联网慢，不挡注音）。 */
    private static final java.util.concurrent.ExecutorService lookup = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        // 联网查读音：低优先级、守护线程，不和界面抢 CPU，也不拖住进程退出
        Thread t = new Thread(r, "ReQQMusic-lookup");
        t.setUncaughtExceptionHandler(LOG_ONLY);
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        return t;
    });

    /** “歌名 - 歌手”行的注音。 */
    static List<Furigana.Ruby> titleLine(String text, int dash) {
        List<Furigana.Ruby> out = new ArrayList<>();
        // 歌名：按括号拆段（“ラブレター (情书)”里括号内常是中文译名），每段单独判断是不是日文
        int segStart = 0;
        for (int k = 0; k <= dash; k++) {
            char c = k < dash ? text.charAt(k) : '(';
            if ("()（）[]【】「」『』".indexOf(c) < 0) continue;
            String seg = text.substring(segStart, k);
            if (Kana.hasKanji(seg) && !Kana.chineseText(seg)) {
                // 括号里只有汉字的是译名、说明：砂の惑星 (砂之行星)
                boolean note = segStart > 1 && "(（[【".indexOf(text.charAt(segStart - 1)) >= 0 && !Kana.hasKana(seg);
                // 带假名，或纯汉字但没有日文里不存在的字（整首已判定为日文歌）：当作日文
                if (!note) for (Furigana.Ruby r : Furigana.annotate(seg, null, true))
                    for (Furigana.Ruby x : Furigana.splitWords(seg, r)) out.add(new Furigana.Ruby(x.start + segStart, x.end + segStart, x.reading));
            }
            segStart = k + 1;
        }
        // 歌手：只标名单里有的名字
        out.addAll(Furigana.nameRubies(text, dash + 3, text.length(), null));
        return out;
    }

    /** 当前歌是否日文歌；还没加载过歌词时为 null（退回逐行判断）。 */
    static volatile Boolean songJapanese;

    /** 歌词加载后等多久再开始整首注音（让切歌的封面、动画先完成） */
    private static final long SONG_START_DELAY_MS = 1500;
    /** 整首注音已排上但还没做完：这期间单行不自己算（算了也会被整首的结果替换，还会提前加载词典） */
    private static volatile boolean songPending;

    private static volatile long lastUse;
    /** 主线程 Handler：用时再建（类在 zygote 里加载时还没有主线程 Looper，提前建会让整个模块加载失败） */
    private static android.os.Handler main;

    /** 词典约占 150MB：最后一次使用 30 秒后释放，下首歌再加载。 */
    static void scheduleRelease() {
        final long mark = lastUse = System.currentTimeMillis();
        if (main == null) main = new android.os.Handler(android.os.Looper.getMainLooper());
        main.postDelayed(() -> worker.execute(() -> {
            if (lastUse == mark) {
                Furigana.release();
                Log.i(TAG, "已释放词典");
            }
        }), 30000);
    }

    /** 查一行文字的注音；没有就后台计算，本次先不画。 */
    static List<Furigana.Ruby> rubiesForLine(String line) {
        List<Furigana.Ruby> r = lineCache.get(line);
        if (r != null) return r;
        r = fromSongs(line);
        if (r != null) {
            lineCache.put(line, r);
            return r;
        }
        lineCache.put(line, Collections.emptyList());
        // 当前歌已判定为非日文歌时，它自己的歌词行（含折行片段）一律不标
        if (Boolean.FALSE.equals(songJapanese)) {
            for (String s : currentSentences) if (s.contains(line)) return Collections.emptyList();
        }
        if (Kana.hasRubyTarget(line) && Kana.looksJapanese(line)) {
            if (songPending) return Collections.emptyList();
            worker.execute(() -> {
                try {
                    // 歌词刚加载时，整首注音还没做完，界面就已经在画了，这些行会先排队单独计算。
                    // 但队列里整首注音排在前面：轮到这里时整首（带罗马音校正）的结果已经有了，
                    // 必须用整首的，不能再用单独硬标的结果把它盖掉（否则 私 会变回 わたくし、銀花 会丢注音）。
                    List<Furigana.Ruby> song = fromSongs(line);
                    lineCache.put(line, song != null ? song : Furigana.annotate(line, null));
                    refreshLyrics();
                    scheduleRelease();
                } catch (Throwable e) {
                    Log.w(TAG, "注音失败: " + e);
                }
            });
        }
        return Collections.emptyList();
    }

    /** 当前这首歌每句对应的罗马音（没有为空串）；注音纠错重算一句时用 */
    private static final Map<String, String> songRoma = Collections.synchronizedMap(new java.util.HashMap<>());

    /** 命中共享缓存、没走整首注音时，也把每句的罗马音记下来（按开始时间对应，和整首注音的规则一样） */
    private static void rememberRoma(List<Object[]> lines, List<Object[]> roma) {
        songRoma.clear();
        if (roma.isEmpty()) return;
        boolean byIndex = roma.size() == lines.size();
        for (int i = 0; i < lines.size(); i++) {
            long start = (Long) lines.get(i)[1];
            String r = null;
            if (byIndex && Math.abs((Long) roma.get(i)[1] - start) < 1500) r = (String) roma.get(i)[0];
            else {
                long best = 2000;
                for (Object[] x : roma) {
                    long d = Math.abs((Long) x[1] - start);
                    if (d < best) { best = d; r = (String) x[0]; }
                }
            }
            if (r != null) songRoma.put((String) lines.get(i)[0], r);
        }
    }

    /** 歌词开头“歌名 - 歌手”行的注音：记下没套用户修改的结果（改了又恢复时用），再套上用户的修改 */
    private static List<Furigana.Ruby> titled(String line, List<Furigana.Ruby> raw) {
        Furigana.rawCache.put(line, raw);
        return RubyFix.apply(line, raw);
    }

    /** 第一次改这一句（或这个歌名）之前：记下现在的读音，歌词开头的“歌名 - 歌手”行也记 */
    static void rememberRaw(String text) {
        List<String> ls = new ArrayList<>();
        ls.add(text);
        for (List<String> song : recentSongs)
            for (int i = 0; i < Math.min(3, song.size()); i++) if (isHeadOf(song.get(i), text)) ls.add(song.get(i));
        for (String t : ls) {
            List<Furigana.Ruby> r = sentenceCache.get(t);
            if (r != null && !Furigana.rawCache.containsKey(t) && RubyFix.fixesIn(t).isEmpty()) Furigana.rawCache.put(t, r);
        }
    }

    /** line 是不是这个歌名的“歌名 - 歌手”行 */
    private static boolean isHeadOf(String line, String title) {
        int dash = line == null ? -1 : line.indexOf(" - ");
        if (dash <= 0) return false;
        String head = line.substring(0, dash).trim();
        return head.equals(title) || head.startsWith(title + " (");
    }

    /** 用户改了播放页歌名的读音：歌词开头的“歌名 - 歌手”行和播放控件跟着改。在注音线程里调用。 */
    static void titleFixed(String title) {
        if (sentenceCache.get(title) != null) fixChanged(title); // 歌词里也有和歌名一模一样的一句
        for (List<String> song : recentSongs)
            for (int i = 0; i < Math.min(3, song.size()); i++) {
                String t = song.get(i);
                if (!isHeadOf(t, title) || sentenceCache.get(t) == null) continue; // 后一种：没注过音的歌
                if (Furigana.rawCache.get(t) == null) { titled(t, titleLine(t, t.indexOf(" - "))); scheduleRelease(); }
                fixChanged(t);
            }
    }

    /** 用户在“注音纠错”里改了这一句：按改后的读音重算这一句，刷新歌词页和播放控件。在注音线程里调用。 */
    static void fixChanged(String line) {
        List<Furigana.Ruby> raw = Furigana.rawCache.get(line);
        if (raw == null) {
            // 没有原始结果（命中共享缓存、或缓存已淘汰）：带上这句的罗马音重算
            String r = songRoma.get(line);
            raw = Furigana.annotate(line, r == null || r.isEmpty() ? null : r, !Boolean.FALSE.equals(songJapanese));
            scheduleRelease();
        } else raw = RubyFix.apply(line, raw);
        sentenceCache.put(line, raw);
        lineCache.clear();
        if (controlRuby) ControlRuby.save(recentSongs, sentenceCache);
        refreshLyrics();
    }

    /** 整句的注音（折行用：看折行点有没有落在词中间）；还没算好返回 null */
    static List<Furigana.Ruby> wholeRubies(String sentence) {
        return sentence == null ? null : sentenceCache.get(sentence);
    }

    private static final Map<List<String>, Boolean> kanaSongs = Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** 这段文字是不是日文歌词里的（整句或折行后的一部分）：给只有汉字的行判断用日文字体还是中文字体 */
    static boolean japaneseLine(String s) {
        if (s == null || s.isEmpty()) return false;
        List<Furigana.Ruby> r = sentenceCache.get(s);
        if (r != null && !r.isEmpty()) return true;
        boolean found = false;
        for (List<String> song : recentSongs) {
            boolean has = false;
            for (String x : song) if (x != null && (x.equals(s) || (s.length() >= 2 && x.contains(s)))) { has = true; break; }
            if (!has) continue;
            found = true;
            if (kanaSong(song)) return true;
        }
        // QQ音乐 画卡拉OK歌词时常把一句拆成一两个字一段（“見”“融”），在哪首歌里都能找到或都找不到：
        // 这时看当前这首歌（最近加载的歌词）是不是日文歌
        if (!found || s.length() <= 2) {
            List<String> cur = recentSongs.isEmpty() ? null : recentSongs.get(0);
            return cur != null && kanaSong(cur);
        }
        return false;
    }

    private static boolean kanaSong(List<String> song) {
        Boolean kana = kanaSongs.get(song);
        if (kana == null) {
            int n = 0;
            for (String x : song) if (Fonts.detect(x, false) == Fonts.JA) n++;
            kanaSongs.put(song, kana = n * 5 >= song.size()); // 五分之一以上的句子有假名：日文歌
        }
        return kana;
    }

    /** 在整首注音的结果里找这一行（整句，或折行后的一部分）；找不到返回 null。 */
    private static List<Furigana.Ruby> fromSongs(String line) {
        List<Furigana.Ruby> r = sentenceCache.get(line);
        if (r == null) {
            // 折行后的一部分：在最近加载的几份歌词的句子里找。同一首歌里优先找以它开头或结尾的句子
            // （折行切出来的头尾两半），找不到再找中间含有它的；否则“日も”会被认成别的句子里的“一日も”
            search:
            for (List<String> song : recentSongs) for (int pass = 0; pass < 2; pass++) for (String s : song) {
                if (s.length() == line.length()) continue;
                int off;
                if (pass == 0) off = s.startsWith(line) ? 0 : s.endsWith(line) ? s.length() - line.length() : -1;
                else off = s.indexOf(line);
                if (off < 0) continue;
                List<Furigana.Ruby> whole = sentenceCache.get(s);
                if (whole == null) continue;
                List<Furigana.Ruby> part = new ArrayList<>();
                for (Furigana.Ruby x : whole) {
                    if (x.start >= off && x.end <= off + line.length())
                        part.add(new Furigana.Ruby(x.start - off, x.end - off, x.reading));
                    else if (x.start < off + line.length() && x.end > off) {
                        // 折行正好把一个词切开：分段读音对得上整词读音，这一半里放得下的各段照标；
                        // 对不上（熟字訓 今日 きょう 不能拆成 今+日）就两半都不标。一般折行会避开词（见 WordWrap），只有避不开时才会这样
                        List<Furigana.Ruby> ps = Furigana.alignedParts(x);
                        if (ps != null)
                            for (Furigana.Ruby y : ps)
                                if (y.start >= off && y.end <= off + line.length())
                                    part.add(new Furigana.Ruby(y.start - off, y.end - off, y.reading));
                    }
                }
                r = part;
                break search;
            }
        }
        return r;
    }

    // ---------------- 绘制 ----------------

    private void hookLineDraw(ClassLoader cl, String cls, String textField) {
        Class<?> c = XposedHelpers.findClassIfExists(cls, cl);
        if (c == null) {
            Log.w(TAG, "找不到 " + cls);
            return;
        }
        XC_MethodHook h = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                Object t = XposedHelpers.getObjectField(p.thisObject, textField);
                // 嵌套调用时保存外层，after 里恢复（Vector 的旧 API 没有 setObjectExtra，自己用栈）
                lineStack.get().push(drawingLine.get() == null ? NONE : drawingLine.get());
                if (transLines.contains(p.thisObject)) drawingLine.set(TRANS);
                else drawingLine.set(t instanceof String ? (String) t : null);
            }

            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                java.util.ArrayDeque<String> st = lineStack.get();
                String prev = st.isEmpty() ? NONE : st.pop();
                drawingLine.set(prev == NONE ? null : prev);
            }
        };
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            Class<?>[] ps = m.getParameterTypes();
            if (Modifier.isStatic(m.getModifiers()) || Modifier.isAbstract(m.getModifiers())) continue;
            if (ps.length > 0 && ps[0] == Canvas.class) {
                XposedBridge.hookMethod(m, h);
                n++;
            }
        }
        Log.i(TAG, "已挂钩 " + cls + " 的 " + n + " 个绘制方法");
    }

    /** 歌词控件绘制前，把它的翻译歌词（trLyric，原文下面那一行行翻译）的行对象记进 transLines。 */
    private void hookTransOwner(ClassLoader cl, String cls) {
        Class<?> c = XposedHelpers.findClassIfExists(cls, cl);
        if (c == null) return;
        final java.lang.reflect.Field tf;
        try {
            tf = c.getDeclaredField("trLyric");
            tf.setAccessible(true);
        } catch (Throwable e) {
            Log.w(TAG, cls + " 找不到 trLyric: " + e);
            return;
        }
        XposedBridge.hookAllMethods(c, "onDraw", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    markTrans(tf.get(p.thisObject));
                } catch (Throwable e) {
                    if (DEBUG) Log.w(TAG, "取翻译行失败", e);
                }
            }
        });
    }

    /** 歌词 k.e（句子列表）、句子 u.e / u.f（两种行对象列表：旧 v / 新 SentenceUI20）。每帧都要读，字段只反射一次。 */
    private static java.lang.reflect.Field lyricSentences, sentenceLinesOld, sentenceLinesNew;

    /** 记下翻译歌词里所有句子的行对象。每帧都会调用：先只算签名，行数或末行对象变了（重新排版）才收集。 */
    private static void markTrans(Object tr) throws IllegalAccessException {
        if (tr == null) return;
        if (lyricSentences == null) lyricSentences = field(tr.getClass(), "e");
        Object list = lyricSentences.get(tr);
        if (!(list instanceof List) || ((List<?>) list).isEmpty()) return;
        List<?> sentences = (List<?>) list;
        if (sentenceLinesNew == null) {
            Class<?> u = sentences.get(0).getClass();
            sentenceLinesOld = field(u, "e");
            sentenceLinesNew = field(u, "f");
        }
        int sig = 1;
        for (Object u : sentences) {
            sig = sig(sig, sentenceLinesOld.get(u));
            sig = sig(sig, sentenceLinesNew.get(u));
        }
        Integer old = transSig.get(tr);
        if (old != null && old == sig) return;
        transSig.put(tr, sig);
        for (Object u : sentences) {
            Object a = sentenceLinesOld.get(u), b = sentenceLinesNew.get(u);
            if (a instanceof List) transLines.addAll((List<?>) a);
            if (b instanceof List) transLines.addAll((List<?>) b);
        }
    }

    private static java.lang.reflect.Field field(Class<?> c, String name) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try {
                java.lang.reflect.Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new IllegalStateException(c.getName() + " 没有字段 " + name);
    }

    private static int sig(int sig, Object l) {
        if (!(l instanceof List)) return sig;
        List<?> ls = (List<?>) l;
        sig = sig * 31 + ls.size();
        return ls.isEmpty() ? sig : sig * 31 + System.identityHashCode(ls.get(ls.size() - 1));
    }

    private void hookCanvas() {
        XC_MethodHook h = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                String line = drawingLine.get();
                if (line == TRANS) return;
                BitmapLine[] bh = bitmapText.get();
                if (line == null && bh != null && bh[0] == null && p.args[0] instanceof String) {
                    bh[0] = new BitmapLine((String) p.args[0], (Float) p.args[1], (Float) p.args[2], new Paint((Paint) p.args[3]));
                    return;
                }
                if (line == null || inRuby.get() != null) return;
                if (deferred.get() != null) childDrew.set(Boolean.TRUE);
                try {
                    inRuby.set(Boolean.TRUE);
                    drawRuby((Canvas) p.thisObject, (String) p.args[0], (Float) p.args[1], (Float) p.args[2], (Paint) p.args[3], line);
                } catch (Throwable e) {
                    if (DEBUG) Log.w(TAG, "画注音出错", e);
                } finally {
                    inRuby.remove();
                }
            }
        };
        // 硬件加速时实际是 RecordingCanvas，它在 BaseRecordingCanvas 里重写了 drawText，只挂 Canvas 抓不到
        for (String cn : new String[]{"android.graphics.BaseCanvas", "android.graphics.Canvas", "android.graphics.BaseRecordingCanvas", "android.graphics.RecordingCanvas"}) {
            try {
                Class<?> c = Class.forName(cn);
                Method m = c.getDeclaredMethod("drawText", String.class, float.class, float.class, Paint.class);
                XposedBridge.hookMethod(m, h);
                Log.i(TAG, "已挂钩 " + cn + ".drawText");
            } catch (Throwable ignored) {
            }
        }
    }

    /** 每个封面歌词控件：注音需要的顶部空间、上下渐隐带的宽度（上一帧算出，这一帧开图层时用） */
    private static final Map<Object, Float> feedRoom = Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final Map<Object, Float> feedBand = Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final Map<Object, Float> feedPitch = Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /** 每个封面歌词控件的滚动状态：{上一帧 scrollY, 静止时的 scrollY, 上次滚动的时间} */
    private static final Map<Object, long[]> feedScroll = Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /** 图层上下各多留的高度（控件高度的倍数），够渐隐带用 */
    private static final float FEED_WIDE = 0.5f;
    /** 滚到两行正中间时，渐隐带向窗口里面加宽多少（控件高度的倍数） */
    private static final float FEED_IN = 0.7f;

    /**
     * 封面那行的上下渐隐（文字和注音一起）：不透明的范围 = 注音顶端到这一行底部。
     * 静止时相邻两行之间只有一小条空隙，渐隐带只能窄（否则会露出上下行）；
     * 换句滚动时渐隐带随离静止位置的距离向窗口里面加宽（外沿不动，不会盖到上面的歌手名），
     * 旧句从头顶开始慢慢淡出，新句从下面慢慢淡入。
     */
    private static void feedMask(Canvas c, android.view.View v) {
        int side = feedSide(v);
        int sx = v.getScrollX(), sy = v.getScrollY(), h = v.getHeight();
        float room = feedRoom.containsKey(v) ? feedRoom.get(v) : 0f;
        float base = feedBand.containsKey(v) ? feedBand.get(v) : h * 0.2f;
        float pitch = feedPitch.containsKey(v) ? feedPitch.get(v) : h * 1.5f;
        // 静止时上下相邻两行之间的空隙只有一小条：渐隐带不超过它的六成，免得露出上下行的边
        float gap = pitch - h - room;
        base = gap > 0 ? Math.min(base, gap * 0.6f) : Math.min(base, 2f); // 没有空隙时上一行底部紧挨着窗口：不留渐隐带
        long now = android.os.SystemClock.uptimeMillis();
        long[] st = feedScroll.get(v);
        if (st == null) feedScroll.put(v, st = new long[]{sy, sy, 0});
        if (st[0] != sy) { st[0] = sy; st[2] = now; }
        if (now - st[2] > 150) st[1] = sy; // 停住一会儿了：记为静止位置
        float off = Math.abs(sy - st[1]) % pitch;
        float m = Math.min(1f, Math.min(off, pitch - off) / (pitch / 2f)); // 0 = 静止，1 = 两行正中间
        float wide = h * FEED_WIDE, in = h * FEED_IN * m;
        float y0 = sy - room - wide, y3 = sy + h + wide, tot = y3 - y0;
        if (tot <= 1) return;
        // 换句滚动时上沿的外边也往里收：往上滑走的上一句尽早淡出，不等新句停稳还剩一截
        float a = (wide - base * (1f - m) + in * 0.5f) / tot, b = (wide + in) / tot, c2 = (wide + room + h - in) / tot, d = (wide + room + h + base) / tot;
        if (b > c2) b = c2 = (b + c2) / 2f;
        // 平滑的渐变（两端缓、中间快），比直线渐变更不显边
        int[] col = {0x00FFFFFF, 0x00FFFFFF, 0x26FFFFFF, 0x80FFFFFF, 0xD9FFFFFF, 0xFFFFFFFF, 0xFFFFFFFF, 0xD9FFFFFF, 0x80FFFFFF, 0x26FFFFFF, 0x00FFFFFF, 0x00FFFFFF};
        float[] pos = {0f, a, a + (b - a) * 0.25f, a + (b - a) * 0.5f, a + (b - a) * 0.75f, b, c2, c2 + (d - c2) * 0.25f, c2 + (d - c2) * 0.5f, c2 + (d - c2) * 0.75f, d, 1f};
        for (int i = 1; i < pos.length; i++) pos[i] = Math.max(pos[i], pos[i - 1]);
        Paint mk = new Paint();
        mk.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN));
        mk.setShader(new android.graphics.LinearGradient(0, y0, 0, y3, col, pos, android.graphics.Shader.TileMode.CLAMP));
        // 遮罩画得比图层大一圈：图层边界会取整，边上残留的一条也要被擦掉
        c.drawRect(sx - side - 4, y0 - 4, sx + v.getWidth() + side + 4, y3 + 4, mk);
        // 上面那个控件（歌手名）的下沿以上全透明，往下在它和注音顶端之间渐显
        float lim = feedLimit(v);
        if (!Float.isNaN(lim) && sy + lim > y0) {
            float l0 = sy + lim, ramp = Math.max(2f, Math.min(h * 0.25f, -room - lim));
            Paint m2 = new Paint();
            m2.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN));
            m2.setShader(new android.graphics.LinearGradient(0, l0, 0, l0 + ramp, 0x00FFFFFF, 0xFFFFFFFF, android.graphics.Shader.TileMode.CLAMP));
            c.drawRect(sx - side - 4, y0 - 4, sx + v.getWidth() + side + 4, l0 + ramp, m2);
        }
    }

    /** 封面歌词的注音左右可以伸出控件多少（像素） */
    private static int feedSide(android.view.View v) { return Math.round(v.getHeight() * 0.4f); }

    /** 每个封面歌词控件上方紧挨着的控件（歌手名那一行），第一次用时找 */
    private static final Map<Object, java.lang.ref.WeakReference<android.view.View>> feedAbove =
            Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final int[] locA = new int[2], locB = new int[2];

    /**
     * 上方控件的下沿相对这个歌词控件顶边的位置（负数，像素）；找不到返回 NaN。
     * 往上找几层容器，在同一层里取位于歌词上方、横向有重叠、看得见的控件里下沿最低的那个。
     */
    private static float feedLimit(android.view.View v) {
        try {
            java.lang.ref.WeakReference<android.view.View> ref = feedAbove.get(v);
            android.view.View above = ref != null ? ref.get() : null;
            if (above == null && ref == null) {
                android.view.View cur = v;
                for (int depth = 0; depth < 4 && above == null; depth++) {
                    if (!(cur.getParent() instanceof android.view.ViewGroup)) break;
                    android.view.ViewGroup g = (android.view.ViewGroup) cur.getParent();
                    int best = Integer.MIN_VALUE;
                    for (int i = 0; i < g.getChildCount(); i++) {
                        android.view.View ch = g.getChildAt(i);
                        if (ch == cur || ch.getVisibility() != android.view.View.VISIBLE || ch.getHeight() <= 0) continue;
                        if (ch instanceof android.widget.Space) continue;
                        if (ch.getBottom() > cur.getTop() + 1) continue;
                        if (ch.getRight() <= cur.getLeft() || ch.getLeft() >= cur.getRight()) continue;
                        if (ch.getBottom() > best) { best = ch.getBottom(); above = ch; }
                    }
                    cur = g;
                }
                feedAbove.put(v, new java.lang.ref.WeakReference<>(above));
            }
            if (above == null || !above.isAttachedToWindow() || above.getVisibility() != android.view.View.VISIBLE) return Float.NaN;
            synchronized (locA) {
                above.getLocationInWindow(locA);
                v.getLocationInWindow(locB);
                float lim = locA[1] + above.getHeight() - locB[1] + 1;
                return lim < 0 ? lim : Float.NaN;
            }
        } catch (Throwable e) {
            return Float.NaN;
        }
    }

    /** 封面那行：把记下的注音补画进同一个图层（位置跟着歌词一起滚动，和文字一起被上下渐隐） */
    private static void drawFeedRuby(Canvas c, android.view.View v, List<Deferred> list) {
        // 里面的歌词这一帧没重画（只是滚动）时没有新记录，沿用上次记下的
        if (list != null && (!list.isEmpty() || Boolean.TRUE.equals(childDrew.get()))) deferCache.put(v, list);
        else list = deferCache.get(v);
        childDrew.remove();
        if (list == null) return;
        android.graphics.Matrix entry = c.getMatrix();
        float winTop = 0, winBottom = v.getHeight();
        // 静止时当前行（字完整落在窗口里）的基线位置，用来算注音刚好需要的顶部空间
        for (Deferred d : list) {
            float t0 = d.top - v.getScrollY(), b0 = d.bottom - v.getScrollY();
            if (t0 >= -1 && b0 <= winBottom + 1) { restBase.put(v, b0); break; }
        }
        Float rb = restBase.get(v);
        float base = rb != null ? rb : winBottom * 0.8f;
        // 注音静止时的顶边（窗口坐标，再留 2px）和渐隐带宽度，给下一帧的窗口用
        float room = 0f, band = 0f;
        for (Deferred d : list) {
            room = Math.max(room, d.shift + Math.max(d.paint.getTextSize() * 0.95f, -d.paint.ascent()) - base + 2f);
            band = Math.max(band, d.paint.getTextSize() / RUBY_SCALE * 0.3f);
        }
        feedRoom.put(v, room);
        if (band > 0) feedBand.put(v, band);
        // 行距：相邻两行（基线）之间最小的正距离
        float pitch = Float.MAX_VALUE;
        for (int i = 1; i < list.size(); i++) {
            float dd = list.get(i).bottom - list.get(i - 1).bottom;
            if (dd > 1 && dd < pitch) pitch = dd;
        }
        if (pitch < Float.MAX_VALUE) feedPitch.put(v, pitch);
        for (Deferred d : list) {
            int save = c.save();
            android.graphics.Matrix old = null;
            try {
                // 注音和文字共用一个窗口（外层图层 + 上下渐隐），这里只跳过离窗口很远的
                float t = d.top - v.getScrollY(), b = d.bottom - v.getScrollY();
                if (b <= winTop - d.shift || t >= winBottom + d.shift) continue;
                c.setMatrix(entry);
                android.graphics.Matrix m = new android.graphics.Matrix(d.matrix);
                m.postConcat(entry);
                c.setMatrix(m);
                // 卡拉OK 高亮那一遍是用左右裁剪只露出已唱部分：注音也只在同样的左右范围里画
                c.clipRect(d.clipLeft, -100000f, d.clipRight, 100000f);
                if (d.shader != null) {
                    old = new android.graphics.Matrix();
                    if (!d.shader.getLocalMatrix(old)) old.reset();
                    d.shader.setLocalMatrix(d.shaderMatrix);
                }
                c.drawText(d.text, d.x, d.y, d.paint);
            } catch (Throwable e) {
                if (DEBUG) Log.w(TAG, "补画注音出错", e);
            } finally {
                if (old != null) d.shader.setLocalMatrix(old);
                c.restoreToCount(save);
            }
        }
    }

    static final class BitmapLine {
        final String text;
        final float x, y;
        final Paint paint;

        BitmapLine(String text, float x, float y, Paint paint) {
            this.text = text;
            this.x = x;
            this.y = y;
            this.paint = paint;
        }
    }

    private static final ThreadLocal<Integer> clipSave = new ThreadLocal<>();
    private static final ThreadLocal<List<Deferred>> deferred = new ThreadLocal<>();
    private static final ThreadLocal<android.graphics.Matrix> entryInverse = new ThreadLocal<>();
    private static final ThreadLocal<Canvas> entryCanvas = new ThreadLocal<>();
    private static final ThreadLocal<android.view.View> entryView = new ThreadLocal<>();
    private static final Map<Object, Float> restBase = Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final ThreadLocal<Boolean> innerOwned = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> childDrew = new ThreadLocal<>();
    private static final Map<Object, List<Deferred>> deferCache = Collections.synchronizedMap(new java.util.WeakHashMap<>());

    static final class Deferred {
        final android.graphics.Matrix matrix, shaderMatrix;
        final String text;
        final float x, y, top, bottom, shift, clipLeft, clipRight;
        final Paint paint;
        final android.graphics.Shader shader;

        Deferred(android.graphics.Matrix matrix, float clipLeft, float clipRight, float top, float bottom, float shift, String text, float x, float y, Paint paint, android.graphics.Shader shader, android.graphics.Matrix shaderMatrix) {
            this.matrix = matrix;
            this.top = top;
            this.bottom = bottom;
            this.shift = shift;
            this.clipLeft = clipLeft;
            this.clipRight = clipRight;
            this.text = text;
            this.x = x;
            this.y = y;
            this.paint = paint;
            this.shader = shader;
            this.shaderMatrix = shaderMatrix;
        }
    }
    private static final ThreadLocal<BitmapLine[]> bitmapText = new ThreadLocal<>();
    private static final Map<android.graphics.Bitmap, BitmapLine> bitmapLines = Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private void hookDrawBitmap() {
        XC_MethodHook h = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                if (bitmapLines.isEmpty() || inRuby.get() != null) return;
                android.graphics.Bitmap bmp = (android.graphics.Bitmap) p.args[0];
                BitmapLine bl = bitmapLines.get(bmp);
                android.graphics.RectF dst = (android.graphics.RectF) p.args[2];
                if (bl == null || dst == null || bmp.getWidth() <= 0 || bmp.getHeight() <= 0) return;
                Canvas c = (Canvas) p.thisObject;
                Paint drawPaint = (Paint) p.args[3];
                int save = c.save();
                try {
                    inRuby.set(Boolean.TRUE);
                    c.translate(dst.left, dst.top);
                    c.scale(dst.width() / bmp.getWidth(), dst.height() / bmp.getHeight());
                    Paint paint = bl.paint;
                    if (drawPaint != null && drawPaint.getAlpha() < 255) {
                        paint = new Paint(bl.paint);
                        paint.setAlpha(bl.paint.getAlpha() * drawPaint.getAlpha() / 255);
                    }
                    drawRuby(c, bl.text, bl.x, bl.y, paint, bl.text);
                } catch (Throwable e) {
                    if (DEBUG) Log.w(TAG, "位图补画注音出错", e);
                } finally {
                    c.restoreToCount(save);
                    inRuby.remove();
                }
            }
        };
        for (String cn : new String[]{"android.graphics.BaseCanvas", "android.graphics.Canvas", "android.graphics.BaseRecordingCanvas", "android.graphics.RecordingCanvas"}) {
            try {
                Method m = Class.forName(cn).getDeclaredMethod("drawBitmap", android.graphics.Bitmap.class, android.graphics.Rect.class, android.graphics.RectF.class, Paint.class);
                XposedBridge.hookMethod(m, h);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void drawRuby(Canvas c, String s, float x, float y, Paint p, String line) {
        if (s == null || s.isEmpty() || p == null) return;
        List<Furigana.Ruby> rubies = rubiesForLine(line);
        if (rubies.isEmpty()) return;
        int off = line.startsWith(s) ? 0 : line.indexOf(s);
        if (off < 0) return;
        int end = off + s.length();

        float left = x;
        Paint.Align align = p.getTextAlign();
        if (align == Paint.Align.CENTER) left = x - p.measureText(s) / 2f;
        else if (align == Paint.Align.RIGHT) left = x - p.measureText(s);

        float size = p.getTextSize();
        Paint rp = rubyPaint.get();
        rp.set(p);
        rp.setTextAlign(Paint.Align.CENTER);
        rp.setTextSize(size * RUBY_SCALE);
        if (p.getStyle() != Paint.Style.FILL) rp.setStrokeWidth(p.getStrokeWidth() * RUBY_SCALE);
        // 正文字形顶部约在基线上方 0.88 个字号处，注音基线再往上留一点空隙
        float baseline = y - size * 0.92f;
        // 换了字体时字形高低不同（圆体的假名偏低、汉字偏高）：按实际字形再算一次，取更高的那个，注音不压到汉字
        if (Fonts.lyricOn) {
            try {
                android.graphics.Rect tb = new android.graphics.Rect(), rb = new android.graphics.Rect();
                // 用实际画出来的歌词字体量（正在唱的那句换画笔时，这支画笔上可能还是 QQ 原字体，量出来偏矮，注音会压到字上）
                Paint q = new Paint(p);
                android.graphics.Typeface cur = p.getTypeface();
                android.graphics.Typeface song = Fonts.lineTypeface(s, cur == null ? 400 : cur.getWeight(), cur != null && cur.isItalic());
                if (song != null) q.setTypeface(song);
                q.getTextBounds(s, 0, s.length(), tb);
                StringBuilder all = new StringBuilder();
                for (Furigana.Ruby r : rubies) if (r.start >= off && r.start < end) all.append(r.reading);
                if (all.length() > 0 && !tb.isEmpty()) {
                    rp.getTextBounds(all.toString(), 0, all.length(), rb);
                    baseline = Math.min(baseline, y + tb.top - size * 0.05f - rb.bottom);
                }
            } catch (Throwable ignored) {
            }
        }
        // 画笔若带渐变（封面页单行歌词是竖直渐变，只覆盖正文那一行），注音会落进透明区：
        // 画注音期间把渐变往上平移同样距离，画完恢复。
        android.graphics.Shader sh = p.getShader();
        android.graphics.Matrix saved = null;
        if (sh != null) {
            saved = new android.graphics.Matrix();
            boolean has = sh.getLocalMatrix(saved);
            if (!has) saved.reset();
            android.graphics.Matrix m = new android.graphics.Matrix(saved);
            // 竖直方向的渐变（淡入淡出）若按位置套到注音上，注音会上浅下深。
            // 把整段注音的高度压到正文中线附近的一条细线上取色：注音整体是正文中间那一处的颜色；
            // 横向的卡拉OK渐变不受竖直缩放影响。
            float textMid = y - size * 0.35f, rubyMid = baseline - size * RUBY_SCALE * 0.35f;
            m.postTranslate(0, -textMid);
            m.postScale(1f, 100f);
            m.postTranslate(0, rubyMid);
            sh.setLocalMatrix(m);
        }

        // 先算每段注音的位置和宽度：每段始终在自己的汉字正上方居中，相邻挤在一起时只压窄并留小空隙
        int n = 0;
        float[] cx = new float[rubies.size()], w = new float[rubies.size()], sx = new float[rubies.size()];
        String[] txt = new String[rubies.size()];
        float gap = size * RUBY_SCALE * 0.15f;
        for (Furigana.Ruby r : rubies) {
            if (r.start < off || r.start >= end) continue;
            int bEnd = Math.min(r.end, line.length());
            float bx = left + p.measureText(s, 0, r.start - off);
            float bw = p.measureText(line, r.start, bEnd);
            float rw = rp.measureText(r.reading);
            float avail = bw + size * 0.25f;
            float scale = rw > avail ? Math.max(0.6f, avail / rw) : 1f;
            cx[n] = bx + bw / 2f;
            sx[n] = scale;
            w[n] = rw * scale;
            txt[n] = r.reading;
            n++;
        }
        // 相邻两段挤在一起时只横向压窄、不挪位置：每段注音始终在自己的汉字正上方居中
        for (int i = 1; i < n; i++) {
            float space = cx[i] - cx[i - 1] - gap; // 两段中心之间可用的宽度（扣掉空隙）
            float need = w[i - 1] / 2f + w[i] / 2f;
            if (need <= space || space <= 0) continue;
            float k = space / need;
            for (int j : new int[]{i - 1, i}) {
                w[j] *= k;
                sx[j] *= k;
            }
        }
        List<Deferred> defer = deferred.get();
        android.graphics.Matrix rel = null;
        float[] ys = null;
        if (defer != null) {
            // 记成单行控件内容坐标里的位置（画布进入 draw 时已含滚动偏移），滚动时可直接沿用
            rel = c.getMatrix();
            if (c == entryCanvas.get()) rel.postConcat(entryInverse.get());
            else {
                // 硬件加速：里面的歌词 View 用自己的画布（以它自己的左上角为原点），换算到外层内容坐标
                android.view.View outer = entryView.get();
                if (outer instanceof android.view.ViewGroup && ((android.view.ViewGroup) outer).getChildCount() > 0) {
                    android.view.View inner = ((android.view.ViewGroup) outer).getChildAt(0);
                    rel.postTranslate(inner.getLeft(), inner.getTop());
                }
            }
            ys = new float[]{0, y - size * 0.88f, 0, y, 0, baseline};
            rel.mapPoints(ys);
        }
        for (int i = 0; i < n; i++) {
            rp.setTextScaleX(sx[i]);
            if (deferred.get() != null) {
                if (rel != null) {
                    android.graphics.Matrix sm = null;
                    if (sh != null) {
                        sm = new android.graphics.Matrix();
                        if (!sh.getLocalMatrix(sm)) sm.reset();
                    }
                    android.graphics.Rect cb = c.getClipBounds();
                    // 裁剪框若就是控件左右边缘（不是卡拉OK的进度裁剪），就不限制左右，免得行首注音伸出左边时被切
                    android.view.View ov = entryView.get();
                    int vw = ov != null ? ov.getWidth() : Integer.MAX_VALUE;
                    float cl = cb.left <= 0 ? -100000f : cb.left, cr = cb.right >= vw ? 100000f : cb.right;
                    defer.add(new Deferred(rel, cl, cr, ys[1], ys[3], ys[3] - ys[5], txt[i], cx[i], baseline, new Paint(rp), sh, sm));
                }
            } else c.drawText(txt[i], cx[i], baseline, rp);
        }
        if (sh != null) sh.setLocalMatrix(saved);
    }

    private static <K, V> Map<K, V> lru(int max) {
        return new LinkedHashMap<K, V>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> e) {
                return size() > max;
            }
        };
    }
}
