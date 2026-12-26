package com.gxgloveyoimiya.reqqmusic

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 接收 QQ音乐 里长按歌词选的歌词字体，写进模块设置（只接受歌词字体这几个键和合法的字体写法） */
class FontReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != FontPick.ACTION) return
        val lang = intent.getIntExtra("lang", -1)
        val spec = intent.getStringExtra("spec") ?: return
        if (lang !in SettingsActivity.KEY_FONT_LYRIC_LANG.indices) return
        if (spec.isNotEmpty() && !spec.startsWith(Fonts.SYS) && !spec.startsWith(Fonts.IMP)) return
        if (spec.length > 512 || spec.contains("..") && spec.startsWith(Fonts.IMP)) return
        val prefs = try {
            context.getSharedPreferences(SettingsActivity.PREFS, Context.MODE_WORLD_READABLE)
        } catch (_: SecurityException) {
            return
        }
        prefs.edit().putString(SettingsActivity.KEY_FONT_LYRIC_LANG[lang], spec).commit()
    }
}
