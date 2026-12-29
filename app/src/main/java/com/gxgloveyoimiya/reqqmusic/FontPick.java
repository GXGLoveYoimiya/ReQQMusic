package com.gxgloveyoimiya.reqqmusic;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.fonts.SystemFonts;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 播放页长按歌词 →“歌词字体”：在 QQ音乐 里直接选这首歌语言对应的歌词字体。
 * 选好立即生效（重新排版、重画歌词），同时发给模块保存，下次启动和设置页里都是新的选择。
 */
final class FontPick {
    private FontPick() {}

    static final String ACTION = "com.gxgloveyoimiya.reqqmusic.SET_LYRIC_FONT";

    /** 各语言的检查字（同 FontPrefs） */
    private static final String[] PROBE = {"", "あア終円駅広気", "这们说时国", "這們說時國", "Aa", "한국어"};
    private static final int[] LANG_NAMES = {
            R.string.font_lang_default, R.string.font_lang_ja, R.string.font_lang_zh_hans,
            R.string.font_lang_zh_hant, R.string.font_lang_latin, R.string.font_lang_ko,
    };

    private static final class Item {
        final String spec, name;
        final boolean[] langs;
        final Typeface preview;
        Item(String spec, String name, boolean[] langs, Typeface preview) {
            this.spec = spec; this.name = name; this.langs = langs; this.preview = preview;
        }
        boolean covers(int lang) {
            if (lang <= 0) { for (int i = 1; i < langs.length; i++) if (langs[i]) return true; return false; }
            return langs[lang];
        }
    }

    /** 读一次就留着（系统字体不会变；导入的字体在模块里改了要重启 QQ音乐 才看得到） */
    private static volatile List<Item> all;

    static void show(Activity a, String sample) {
        final int lang = Fonts.songLang;
        MatchUi.Pal p = new MatchUi.Pal(MatchUi.night(a));
        LinearLayout root = MatchUi.sheetRoot(a, p);

        TextView title = MatchUi.text(a, 19, p.text, true);
        title.setText(MatchUi.t(R.string.font_pick_lyric_title, MatchUi.t(LANG_NAMES[lang])));
        root.addView(title);
        TextView hint = MatchUi.text(a, 13, p.sub, false);
        hint.setText(MatchUi.t(lang == Fonts.DEFAULT ? R.string.font_pick_lyric_hint_default : R.string.font_pick_lyric_hint,
                MatchUi.t(LANG_NAMES[lang])));
        hint.setLineSpacing(dp(a, 3), 1f);
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hl.topMargin = dp(a, 8);
        root.addView(hint, hl);

        ScrollView scroll = new ScrollView(a);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout list = new LinearLayout(a);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        int maxH = (int) (a.getResources().getDisplayMetrics().heightPixels * 0.6f);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxH);
        sl.topMargin = dp(a, 12);
        root.addView(scroll, sl);

        Dialog dlg = MatchUi.sheet(a, root);
        String cur = Fonts.lyric[lang] == null ? "" : Fonts.lyric[lang];
        String sampleText = sample == null || sample.trim().isEmpty() ? PROBE[lang == 0 ? 1 : lang] : sample.trim();

        Runnable fill = () -> {
            list.removeAllViews();
            // 第一项：不单独指定（默认那项就是系统字体）
            String none = MatchUi.t(lang == Fonts.DEFAULT ? R.string.font_system_default : R.string.font_same_as_default);
            list.addView(row(a, p, none, null, sampleText, cur.isEmpty(), () -> { dlg.dismiss(); choose(a, lang, ""); }));
            for (Item it : all) {
                if (!it.covers(lang)) continue;
                list.addView(row(a, p, it.name, it.preview, sampleText, it.spec.equals(cur), () -> { dlg.dismiss(); choose(a, lang, it.spec); }));
            }
        };
        if (all != null) fill.run();
        else {
            TextView loading = MatchUi.text(a, 14, p.sub, false);
            loading.setText(MatchUi.t(R.string.font_loading));
            loading.setPadding(0, dp(a, 16), 0, dp(a, 16));
            list.addView(loading);
            new Thread(() -> {
                List<Item> r;
                try { r = load(a.getResources().getConfiguration().getLocales().get(0)); }
                catch (Throwable t) { Log.w(Hook.TAG, "歌词字体：读取字体列表失败 " + t); r = new ArrayList<>(); }
                all = r;
                a.runOnUiThread(() -> { if (dlg.isShowing()) fill.run(); });
            }, "reqq-fonts").start();
        }
        dlg.show();
    }

    private static View row(Activity a, MatchUi.Pal p, String name, Typeface tf, String sample, boolean selected, Runnable click) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(a, 14), dp(a, 10), dp(a, 14), dp(a, 10));
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(p.divider),
                selected ? MatchUi.round(p.selected, dp(a, 12)) : null, new ColorDrawable(0xFFFFFFFF)));

        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView n = MatchUi.text(a, 16, p.text, false);
        n.setText(name);
        n.setSingleLine(true);
        n.setEllipsize(TextUtils.TruncateAt.END);
        if (tf != null) n.setTypeface(tf);
        col.addView(n);
        TextView s = MatchUi.text(a, 14, p.sub, false);
        s.setText(sample);
        s.setSingleLine(true);
        s.setEllipsize(TextUtils.TruncateAt.END);
        if (tf != null) s.setTypeface(tf);
        LinearLayout.LayoutParams scl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scl.topMargin = dp(a, 3);
        col.addView(s, scl);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (selected) {
            TextView ok = MatchUi.text(a, 16, MatchUi.GREEN, true);
            ok.setText("✓");
            LinearLayout.LayoutParams ol = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ol.leftMargin = dp(a, 12);
            row.addView(ok, ol);
        }
        row.setOnClickListener(v -> {
            try { click.run(); } catch (Throwable t) { Log.w(Hook.TAG, "歌词字体: " + t); }
        });
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rl.topMargin = dp(a, 2);
        row.setLayoutParams(rl);
        return row;
    }

    /** 选中：当场换字体并重新排版，再交给模块保存 */
    private static void choose(Activity a, int lang, String spec) {
        Fonts.lyric[lang] = spec;
        try { WordWrap.rewrapAll(); } catch (Throwable t) { Log.w(Hook.TAG, "歌词字体：重新排版 " + t); }
        Hook.refreshLyrics();
        PlayerTitle.fontChanged();
        try {
            Intent i = new Intent(ACTION)
                    .setClassName(BuildConfig.APPLICATION_ID, BuildConfig.APPLICATION_ID + ".FontReceiver")
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES | Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra("lang", lang)
                    .putExtra("spec", spec);
            a.sendBroadcast(i);
        } catch (Throwable t) {
            Log.w(Hook.TAG, "歌词字体：保存失败 " + t);
        }
        Log.i(Hook.TAG, "歌词字体：" + lang + " → " + (spec.isEmpty() ? "(无)" : spec));
    }

    // ---------------------------------------------------------------- 字体列表（同 FontPrefs.loadFonts）

    private static List<Item> load(Locale loc) {
        List<Item> out = new ArrayList<>();
        File dir = Fonts.dir;
        File[] imp = dir == null ? null : dir.listFiles();
        if (imp != null) {
            java.util.Arrays.sort(imp, (x, y) -> x.getName().compareToIgnoreCase(y.getName()));
            for (File f : imp) {
                FontFile ff = FontFile.read(f, 0, loc);
                if (ff == null) continue;
                out.add(new Item(Fonts.IMP + f.getName(), ff.family, coverage(f, 0), preview(f, 0)));
            }
        }
        // 目录列不出来时（权限不够），至少把设置里已经选用的导入字体列上
        java.util.Set<String> have = new java.util.HashSet<>();
        for (Item it : out) have.add(it.spec);
        java.util.List<String> used = new ArrayList<>(java.util.Arrays.asList(Fonts.lyric));
        used.add(Fonts.ctrlSpec);
        for (String sp : used) {
            if (sp == null || !sp.startsWith(Fonts.IMP) || !have.add(sp)) continue;
            File f = Fonts.file(sp);
            if (f == null || !f.canRead()) continue;
            FontFile ff = FontFile.read(f, 0, loc);
            if (ff != null) out.add(new Item(sp, ff.family, coverage(f, 0), preview(f, 0)));
        }
        final class Cand { File file; int idx, weight; }
        Map<String, Cand> fam = new LinkedHashMap<>();
        try {
            for (android.graphics.fonts.Font font : SystemFonts.getAvailableFonts()) {
                File f = font.getFile();
                if (f == null) continue;
                if (font.getStyle().getSlant() != android.graphics.fonts.FontStyle.FONT_SLANT_UPRIGHT) continue;
                FontFile ff = FontFile.read(f, font.getTtcIndex(), loc);
                if (ff == null) continue;
                int w = font.getStyle().getWeight();
                Cand old = fam.get(ff.family);
                if (old == null || Math.abs(w - 400) < Math.abs(old.weight - 400)) {
                    Cand c = new Cand();
                    c.file = f; c.idx = font.getTtcIndex(); c.weight = w;
                    fam.put(ff.family, c);
                }
            }
        } catch (Throwable ignored) {
        }
        List<Item> sys = new ArrayList<>();
        for (Map.Entry<String, Cand> e : fam.entrySet()) {
            Cand c = e.getValue();
            boolean[] langs = coverage(c.file, c.idx);
            boolean any = false;
            for (boolean b : langs) any |= b;
            if (!any) continue;
            sys.add(new Item(Fonts.SYS + c.file.getPath() + "#" + c.idx, e.getKey(), langs, preview(c.file, c.idx)));
        }
        sys.sort((x, y) -> x.name.compareToIgnoreCase(y.name));
        out.addAll(sys);
        return out;
    }

    /** 这个字体自己有哪些语言的字（只看它本身，不算系统备用字体） */
    private static boolean[] coverage(File file, int idx) {
        boolean[] r = new boolean[Fonts.LANGS];
        Typeface t;
        try {
            android.graphics.fonts.Font font = new android.graphics.fonts.Font.Builder(file).setTtcIndex(idx).build();
            t = new Typeface.CustomFallbackBuilder(new android.graphics.fonts.FontFamily.Builder(font).build()).build();
        } catch (Throwable e) {
            return r;
        }
        Paint p = new Paint();
        p.setTypeface(t);
        p.setTextSize(32f);
        for (int lang = 1; lang < Fonts.LANGS; lang++) {
            try {
                String s = PROBE[lang];
                android.graphics.text.PositionedGlyphs g = android.graphics.text.TextRunShaper.shapeTextRun(s, 0, s.length(), 0, s.length(), 0f, 0f, false, p);
                boolean ok = g.glyphCount() > 0;
                for (int i = 0; ok && i < g.glyphCount(); i++)
                    ok = g.getGlyphId(i) != 0 && file.equals(g.getFont(i).getFile());
                r[lang] = ok;
            } catch (Throwable ignored) {
            }
        }
        return r;
    }

    private static Typeface preview(File f, int idx) {
        try { return new Typeface.Builder(f).setTtcIndex(idx).build(); } catch (Throwable e) { return null; }
    }

    private static int dp(Activity a, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, a.getResources().getDisplayMetrics()));
    }
}
