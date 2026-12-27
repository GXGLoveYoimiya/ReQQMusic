package com.gxgloveyoimiya.reqqmusic

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.fonts.FontFamily
import android.graphics.fonts.SystemFonts
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily as ComposeFontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Create
import top.yukonga.miuix.kmp.icon.extended.Album
import top.yukonga.miuix.kmp.icon.extended.Image
import top.yukonga.miuix.kmp.icon.extended.Music
import top.yukonga.miuix.kmp.icon.extended.Ok
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import java.util.Locale

/** 一个可选的字体：写法（见 Fonts）、显示名、支持的语言、预览用字体 */
private data class FontItem(val spec: String, val name: String, val langs: List<Int>, val preview: Typeface?, val imported: Boolean)

/** 各语言的检查字（有这个字形 = 支持这种语言），顺序同 Fonts 的常量（默认那项不查） */
// 日文要有日文写法的常用汉字（简体、繁体字体常缺这些），中文各取几个简繁不同的常用字
private val PROBE = arrayOf("", "あア終円駅広気", "这们说时国", "這們說時國", "Aa", "한국어")
private val LANG_NAMES = intArrayOf(
    R.string.font_lang_default, R.string.font_lang_ja, R.string.font_lang_zh_hans,
    R.string.font_lang_zh_hant, R.string.font_lang_latin, R.string.font_lang_ko,
)

/**
 * 模块设置文件所在目录（LSPosed 把全局可读的设置放在 /data/misc/…/prefs/包名/，QQ音乐 和系统界面都能读）。
 * 导入的字体复制到它下面的 fonts/。模块没启用时拿不到这个目录，返回 null。
 */
private fun fontDir(ctx: Context): File? {
    var c: Context = ctx.applicationContext
    while (c is ContextWrapper && c.baseContext != null) c = c.baseContext
    val prefsFile = try {
        c.javaClass.getMethod("getSharedPreferencesPath", String::class.java).invoke(c, SettingsActivity.PREFS) as? File
    } catch (_: Throwable) {
        null
    } ?: return null
    val parent = prefsFile.parentFile ?: return null
    if (!parent.path.startsWith("/data/misc/")) return null
    return File(parent, Fonts.DIR)
}

/** 只含这一个字体、没有系统备用字体的 Typeface：用来准确判断它自己有哪些字 */
private fun bare(file: File, idx: Int): Typeface? = try {
    val font = android.graphics.fonts.Font.Builder(file).setTtcIndex(idx).build()
    Typeface.CustomFallbackBuilder(FontFamily.Builder(font).build()).build()
} catch (_: Throwable) {
    null
}

/** 这个字体自己有哪些语言的字：排版检查字，看每个字形是不是出自它本身（hasGlyph 会把系统备用字体也算进去） */
private fun coverage(t: Typeface?, file: File): List<Int> {
    if (t == null) return emptyList()
    val p = Paint().apply { typeface = t; textSize = 32f }
    return (1 until Fonts.LANGS).filter { lang ->
        try {
            val s = PROBE[lang]
            val g = android.graphics.text.TextRunShaper.shapeTextRun(s, 0, s.length, 0, s.length, 0f, 0f, false, p)
            g.glyphCount() > 0 && (0 until g.glyphCount()).all { g.getGlyphId(it) != 0 && g.getFont(it).file == file }
        } catch (_: Throwable) {
            false
        }
    }
}

private fun preview(file: File, idx: Int): Typeface? = try {
    Typeface.Builder(file).setTtcIndex(idx).build()
} catch (_: Throwable) {
    null
}

/** 列出可选字体：先列导入的，再列系统字体（同一家族只列一项，取最接近常规字重的那个文件） */
private fun loadFonts(ctx: Context): List<FontItem> {
    val loc = ctx.resources.configuration.locales[0] ?: Locale.getDefault()
    val out = ArrayList<FontItem>()
    // 目录要让 QQ音乐 能列出（长按歌词选字体时用）
    fontDir(ctx)?.takeIf { it.exists() }?.let { it.setReadable(true, false); it.setExecutable(true, false) }
    fontDir(ctx)?.listFiles()?.sortedBy { it.name.lowercase() }?.forEach { f ->
        val ff = FontFile.read(f, 0, loc) ?: return@forEach
        out += FontItem(Fonts.IMP + f.name, ff.family, coverage(bare(f, 0), f), preview(f, 0), true)
    }
    class Cand(val file: File, val idx: Int, val weight: Int)
    val families = LinkedHashMap<String, Cand>()
    try {
        for (font in SystemFonts.getAvailableFonts()) {
            val f = font.file ?: continue
            if (font.style.slant != android.graphics.fonts.FontStyle.FONT_SLANT_UPRIGHT) continue
            val ff = FontFile.read(f, font.ttcIndex, loc) ?: continue
            val w = font.style.weight
            val old = families[ff.family]
            if (old == null || kotlin.math.abs(w - 400) < kotlin.math.abs(old.weight - 400)) families[ff.family] = Cand(f, font.ttcIndex, w)
        }
    } catch (_: Throwable) {
    }
    val sys = ArrayList<FontItem>()
    for ((name, c) in families) {
        val langs = coverage(bare(c.file, c.idx), c.file)
        if (langs.isEmpty()) continue // 只有符号、表情或其他文字的字体不列
        sys += FontItem(Fonts.SYS + c.file.path + "#" + c.idx, name, langs, preview(c.file, c.idx), false)
    }
    sys.sortBy { it.name.lowercase() }
    return out + sys
}

/** 把选中的文件复制进字体目录；成功返回新写法，失败返回 null */
private fun importFont(ctx: Context, uri: Uri): String? {
    val dir = fontDir(ctx) ?: return null
    var name = "font.ttf"
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0)?.let { name = it }
    }
    name = name.replace(Regex("[^\\w.\\-() ]"), "_").take(80)
    if (!dir.exists()) dir.mkdirs()
    dir.setReadable(true, false)
    dir.setExecutable(true, false)
    val dst = File(dir, name)
    val tmp = File(dir, ".$name.tmp")
    try {
        ctx.contentResolver.openInputStream(uri)?.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } } ?: return null
        if (FontFile.read(tmp, 0, null) == null || bare(tmp, 0) == null) {
            tmp.delete()
            return null
        }
        if (!tmp.renameTo(dst)) {
            dst.delete()
            if (!tmp.renameTo(dst)) return null
        }
        dst.setReadable(true, false)
        return Fonts.IMP + dst.name
    } catch (_: Throwable) {
        tmp.delete()
        return null
    }
}

/**
 * 字体设置：三个独立开关（默认都关）。
 * 界面字体 → 一项字体；歌词字体 → 默认 + 五种语言各一项；播放控件字体 → 一项（默认跟随歌词字体）。
 */
/** 一套搭配好的歌词字体：名字 + 各语言的字体写法（顺序同 Fonts 的常量） */
private class Preset(val name: String, val specs: List<String>)

/** 系统字体文件（HyperOS 放在 /system/fonts 或 /product/fonts） */
private fun sysFont(name: String): File? =
    listOf("/system/fonts/", "/product/fonts/").map { File(it + name) }.firstOrNull { it.canRead() }

/** 字体集（.ttc）里英文名以 suffix 结尾的那个字体的序号；找不到返回 -1 */
private fun ttcIndexOf(f: File, suffix: String): Int {
    for (i in 0 until 8) {
        val ff = FontFile.read(f, i, Locale.ENGLISH) ?: return -1
        if (ff.family.endsWith(suffix)) return i
    }
    return -1
}

/** 手机上有的预设（缺文件的不列） */
private fun loadPresets(ctx: Context): List<Preset> {
    val out = ArrayList<Preset>()
    fun sys(f: File?, idx: Int = 0) = if (f == null || idx < 0) null else Fonts.SYS + f.path + "#" + idx
    // MiSans：小米系统字体，各语言都有
    run {
        val sc = sys(sysFont("MiSansVF.ttf")); val ja = sys(sysFont("MiSansJapaneseVF.ttf"))
        val tc = sys(sysFont("MiSansTCVF.ttf")); val la = sys(sysFont("MiSansLatinVF.ttf")); val ko = sys(sysFont("MiSansKoreanVF.ttf"))
        if (sc != null && ja != null) out += Preset("MiSans", listOf(sc, ja, sc, tc ?: "", la ?: "", ko ?: ""))
    }
    // 思源黑体、思源宋体（Noto Sans / Serif CJK）：一个字体集里按语言分几套字形
    for ((file, latin, name) in listOf(
        Triple("NotoSansCJK-Regular.ttc", null, R.string.font_preset_noto_sans),
        Triple("NotoSerifCJK-Regular.ttc", "NotoSerif-Regular.ttf", R.string.font_preset_noto_serif),
    )) {
        val f = sysFont(file) ?: continue
        val ja = sys(f, ttcIndexOf(f, "JP")) ?: continue
        val sc = sys(f, ttcIndexOf(f, "SC")) ?: ja
        val tc = sys(f, ttcIndexOf(f, "TC")) ?: ""
        val ko = sys(f, ttcIndexOf(f, "KR")) ?: ""
        val la = latin?.let { sys(sysFont(it)) } ?: ""
        out += Preset(ctx.getString(name), listOf(sc, ja, sc, tc, la, ko))
    }
    return out
}

/** 预览用的几行字：各语言一行（顺序同 Fonts 的常量，默认那行用中文） */
private val SAMPLE = arrayOf("晴天 · 夜曲", "夜に駆ける · 群青", "晴天 · 稻香", "晴天 · 說好不哭", "Shape of You", "봄날 · 밤편지")

@Composable
internal fun FontPrefs(prefs: SharedPreferences, onChange: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // 预览要读导入的字体：画第一帧之前就设好目录（Fonts 会把读不到的结果缓存住）
    remember { if (Fonts.dir == null) Fonts.dir = fontDir(ctx); 0 }
    var uiOn by remember { mutableStateOf(prefs.getBoolean(SettingsActivity.KEY_FONT_UI, false)) }
    var lyricOn by remember { mutableStateOf(prefs.getBoolean(SettingsActivity.KEY_FONT_LYRIC, false)) }
    var ctrlOn by remember { mutableStateOf(prefs.getBoolean(SettingsActivity.KEY_FONT_CTRL, false)) }
    var kanaOn by remember { mutableStateOf(prefs.getBoolean(SettingsActivity.KEY_FONT_KANA, false)) }
    // 各项当前选的字体写法，按键存
    val specs = remember {
        val keys = listOf(SettingsActivity.KEY_FONT_UI_SPEC, SettingsActivity.KEY_FONT_CTRL_SPEC) + SettingsActivity.KEY_FONT_LYRIC_LANG
        mutableStateListOf(*keys.map { it to (prefs.getString(it, "") ?: "") }.toTypedArray())
    }
    fun spec(key: String) = specs.firstOrNull { it.first == key }?.second ?: ""
    fun setSpec(key: String, v: String) {
        val i = specs.indexOfFirst { it.first == key }
        if (i >= 0) specs[i] = key to v
        prefs.edit().putString(key, v).commit()
    }
    fun lyricSpecs() = SettingsActivity.KEY_FONT_LYRIC_LANG.map { spec(it) }
    var fonts by remember { mutableStateOf<List<FontItem>?>(null) }
    var presets by remember { mutableStateOf<List<Preset>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(reload) {
        fonts = withContext(Dispatchers.IO) { loadFonts(ctx) }
    }
    LaunchedEffect(Unit) {
        presets = withContext(Dispatchers.IO) { loadPresets(ctx) }
    }
    var mine by remember { mutableStateOf(prefs.getString(SettingsActivity.KEY_FONT_PRESET_MINE, "") ?: "") }
    /** 正在为哪一项选字体：键、列表第一项的文字（系统默认 / 与默认相同 / 跟随歌词字体）、优先列出支持哪种语言的字体（-1 不限） */
    var picking by remember { mutableStateOf<Triple<String, Int, Int>?>(null) }

    fun nameOf(spec: String, empty: Int): String {
        if (spec.isEmpty()) return ctx.getString(empty)
        fonts?.firstOrNull { it.spec == spec }?.let { return it.name }
        val f = Fonts.file(spec)
        return f?.name?.replaceFirst(Regex("\\.[^.]+$"), "") ?: spec
    }

    fun applyPreset(name: String, list: List<String>) {
        // 现在的搭配不是任何预设时，先存成“我的搭配”，免得自己配的字体被一下覆盖掉
        val now = lyricSpecs()
        if (now.any { it.isNotEmpty() } && presets.none { it.specs == now } && now != list) {
            mine = now.joinToString("\n")
            prefs.edit().putString(SettingsActivity.KEY_FONT_PRESET_MINE, mine).commit()
        }
        val e = prefs.edit()
        SettingsActivity.KEY_FONT_LYRIC_LANG.forEachIndexed { i, k ->
            val v = list.getOrElse(i) { "" }
            val j = specs.indexOfFirst { it.first == k }
            if (j >= 0) specs[j] = k to v
            e.putString(k, v)
        }
        e.putBoolean(SettingsActivity.KEY_FONT_LYRIC, true).commit()
        lyricOn = true
        onChange()
        Toast.makeText(ctx, ctx.getString(R.string.font_preset_applied, name), Toast.LENGTH_SHORT).show()
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = picking
        if (uri == null || target == null) return@rememberLauncherForActivityResult
        if (fontDir(ctx) == null) {
            Toast.makeText(ctx, R.string.font_import_unavailable, Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val s = withContext(Dispatchers.IO) { importFont(ctx, uri) }
            if (s == null) {
                Toast.makeText(ctx, R.string.font_import_failed, Toast.LENGTH_LONG).show()
            } else {
                setSpec(target.first, s)
                Toast.makeText(ctx, ctx.getString(R.string.font_import_done, s.removePrefix(Fonts.IMP)), Toast.LENGTH_SHORT).show()
                picking = null
                reload++
            }
        }
    }

    // ---- 预览：用现在选的字体显示各语言的示例
    @Composable
    fun PreviewRows() {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp)) {
            Text(stringResource(R.string.font_preview), fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            val cur = lyricSpecs()
            for (i in 1 until Fonts.LANGS) {
                val tf = remember(cur, lyricOn, fonts) {
                    if (!lyricOn) null else runCatching { Fonts.loadChain(arrayOf(cur[i], cur[0]), 400, false) }.getOrNull()
                }
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(LANG_NAMES[i]), fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.width(92.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(SAMPLE[i], fontSize = 18.sp, fontFamily = tf?.let { ComposeFontFamily(it) }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }

    // ---- 歌词
    SmallTitle(stringResource(R.string.font_group_lyric))
    FontCard {
        SwitchPreference(
            title = stringResource(R.string.pref_font_lyric),
            summary = stringResource(R.string.pref_font_lyric_summary),
            startAction = { RowIcon(MiuixIcons.Regular.Music) },
            checked = lyricOn,
            onCheckedChange = { v -> lyricOn = v; prefs.edit().putBoolean(SettingsActivity.KEY_FONT_LYRIC, v).commit(); onChange() },
        )
        if (lyricOn) PreviewRows()
    }
    if (lyricOn) {
    // ---- 预设：一键套用一整套歌词字体
    SmallTitle(stringResource(R.string.font_group_presets))
    FontCard {
        val cur = lyricSpecs()
        FontRow(stringResource(R.string.font_system_default), stringResource(R.string.font_preset_system_summary), null,
            lyricOn && cur.all { it.isEmpty() }) {
            applyPreset(ctx.getString(R.string.font_system_default), List(Fonts.LANGS) { "" })
        }
        for (pr in presets) {
            val tf = remember(pr) { runCatching { Fonts.loadChain(arrayOf(pr.specs[1], pr.specs[2], pr.specs[0]), 400, false) }.getOrNull() }
            FontRow(pr.name, SAMPLE[1] + " · " + SAMPLE[2].substringBefore(" ·"), null, lyricOn && cur == pr.specs, summaryFont = tf) {
                applyPreset(pr.name, pr.specs)
            }
        }
        val mineList = if (mine.isEmpty()) null else mine.split('\n').let { l -> List(Fonts.LANGS) { l.getOrElse(it) { "" } } }
        val mineName = stringResource(R.string.font_preset_mine)
        if (mineList != null) {
            val tf = remember(mineList) { runCatching { Fonts.loadChain(arrayOf(mineList[1], mineList[2], mineList[0]), 400, false) }.getOrNull() }
            FontRow(mineName, SAMPLE[1] + " · " + SAMPLE[2].substringBefore(" ·"), null, lyricOn && cur == mineList, summaryFont = tf) {
                applyPreset(mineName, mineList)
            }
        }
        // 把现在的搭配存成“我的搭配”（只有一个，再存就覆盖）
        val savedMsg = stringResource(R.string.font_preset_saved)
        FontRow(stringResource(R.string.font_preset_save), stringResource(R.string.font_preset_save_summary), null, false, accent = true) {
            mine = lyricSpecs().joinToString("\n")
            prefs.edit().putString(SettingsActivity.KEY_FONT_PRESET_MINE, mine).commit()
            Toast.makeText(ctx, savedMsg, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- 按语言指定
    SmallTitle(stringResource(R.string.font_group_langs))
    FontCard {
        for (i in 0 until Fonts.LANGS) {
            val key = SettingsActivity.KEY_FONT_LYRIC_LANG[i]
            val empty = if (i == 0) R.string.font_system_default else R.string.font_same_as_default
            ArrowPreference(
                title = stringResource(if (i == 0) R.string.font_lang_default_long else LANG_NAMES[i]),
                summary = nameOf(spec(key), empty),
                onClick = { picking = Triple(key, empty, if (i == 0) -1 else i) },
            )
        }
    }
    }

    // ---- 排版
    SmallTitle(stringResource(R.string.font_group_spacing))
    FontCard {
        SwitchPreference(
            title = stringResource(R.string.pref_font_kana),
            summary = stringResource(R.string.pref_font_kana_summary),
            startAction = { RowIcon(MiuixIcons.Regular.Create) },
            checked = kanaOn,
            onCheckedChange = { v -> kanaOn = v; prefs.edit().putBoolean(SettingsActivity.KEY_FONT_KANA, v).commit(); onChange() },
        )
    }

    // ---- 播放控件
    SmallTitle(stringResource(R.string.font_group_ctrl))
    FontCard {
        SwitchPreference(
            title = stringResource(R.string.pref_font_ctrl),
            summary = stringResource(R.string.pref_font_ctrl_summary),
            startAction = { RowIcon(MiuixIcons.Regular.Album) },
            checked = ctrlOn,
            onCheckedChange = { v -> ctrlOn = v; prefs.edit().putBoolean(SettingsActivity.KEY_FONT_CTRL, v).commit(); onChange() },
        )
        if (ctrlOn) ArrowPreference(
            title = stringResource(R.string.pref_font_ctrl_pick),
            summary = nameOf(spec(SettingsActivity.KEY_FONT_CTRL_SPEC), R.string.font_follow_lyric),
            onClick = { picking = Triple(SettingsActivity.KEY_FONT_CTRL_SPEC, R.string.font_follow_lyric, -1) },
        )
    }

    // ---- QQ音乐 界面
    SmallTitle(stringResource(R.string.font_group_ui))
    FontCard {
        SwitchPreference(
            title = stringResource(R.string.pref_font_ui),
            summary = stringResource(R.string.pref_font_ui_summary),
            startAction = { RowIcon(MiuixIcons.Regular.Image) },
            checked = uiOn,
            onCheckedChange = { v -> uiOn = v; prefs.edit().putBoolean(SettingsActivity.KEY_FONT_UI, v).commit(); onChange() },
        )
        if (uiOn) ArrowPreference(
            title = stringResource(R.string.pref_font_ui_pick),
            summary = nameOf(spec(SettingsActivity.KEY_FONT_UI_SPEC), R.string.font_system_default),
            onClick = { picking = Triple(SettingsActivity.KEY_FONT_UI_SPEC, R.string.font_system_default, Fonts.HANS) },
        )
    }

    val target = picking
    OverlayDialog(
        show = target != null,
        title = stringResource(R.string.font_pick_title),
        onDismissRequest = { picking = null },
    ) {
        if (target != null) {
            val cur = spec(target.first)
            val list = fonts
            val lang = target.third
            // 支持这种语言的排前面，其余放到“其他字体”下
            val fit = list?.filter { lang < 0 || lang in it.langs }.orEmpty()
            val rest = list?.filter { lang >= 0 && lang !in it.langs }.orEmpty()
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 460.dp)) {
                item {
                    FontRow(stringResource(target.second), null, null, cur.isEmpty()) { setSpec(target.first, ""); picking = null }
                }
                item {
                    FontRow(stringResource(R.string.font_import), stringResource(R.string.font_import_summary), null, false) {
                        importer.launch(arrayOf("font/*", "application/*"))
                    }
                }
                if (list == null) item {
                    Text(
                        stringResource(R.string.font_loading),
                        fontSize = 14.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(16.dp),
                    )
                } else {
                    if (lang >= 0) item { PickHeader(ctx.getString(R.string.font_pick_supported, ctx.getString(LANG_NAMES[lang]))) }
                    items(fit, key = { "a" + it.spec }) { f -> PickRow(ctx, f, cur) { setSpec(target.first, f.spec); picking = null } }
                    if (rest.isNotEmpty()) {
                        item { PickHeader(stringResource(R.string.font_pick_other)) }
                        items(rest, key = { "b" + it.spec }) { f -> PickRow(ctx, f, cur) { setSpec(target.first, f.spec); picking = null } }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            TextButton(text = stringResource(R.string.common_cancel), onClick = { picking = null }, modifier = Modifier.fillMaxWidth())
        }
    }
}

/** 字体页的一组：圆角卡片 */
@Composable
private fun FontCard(content: @Composable () -> Unit) {
    top.yukonga.miuix.kmp.basic.Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp)) { content() }
}

@Composable
private fun PickHeader(text: String) {
    Text(text, fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 14.dp, bottom = 2.dp))
}

@Composable
private fun PickRow(ctx: Context, f: FontItem, cur: String, onClick: () -> Unit) {
    val langs = f.langs.joinToString(" · ") { ctx.getString(LANG_NAMES[it]) }
    val sub = if (f.imported) ctx.getString(R.string.font_imported) + " · " + langs else langs
    FontRow(f.name, sub, f.preview, cur == f.spec, onClick = onClick)
}

@Composable
private fun FontRow(
    title: String, summary: String?, typeface: Typeface?, selected: Boolean,
    summaryFont: Typeface? = null, accent: Boolean = false, onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                fontSize = 17.sp,
                fontFamily = typeface?.let { ComposeFontFamily(it) },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (selected || accent) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
            )
            if (summary != null) Text(
                summary,
                fontSize = if (summaryFont != null) 15.sp else 13.sp,
                fontFamily = summaryFont?.let { ComposeFontFamily(it) },
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Box(Modifier.size(24.dp)) {
            if (selected) Icon(MiuixIcons.Regular.Ok, contentDescription = null, tint = MiuixTheme.colorScheme.primary)
        }
    }
}
