package com.gxgloveyoimiya.reqqmusic;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 读字体文件（TTF / OTF / TTC）表头里的两样东西：字体名（name 表）和有没有字重轴（fvar 表的 wght）。
 * 设置页列字体时显示名字；挂钩那边按字重取字体时，可变字体直接设字重轴，不靠合成粗体。
 */
final class FontFile {
    final String family;   // 按当前语言挑的名字（没有对应语言就用英文）
    final boolean weightAxis;

    private FontFile(String family, boolean weightAxis) {
        this.family = family;
        this.weightAxis = weightAxis;
    }

    /** 读不了（不是字体、文件坏了）返回 null */
    static FontFile read(File f, int ttcIndex, Locale want) {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long base = 0;
            int tag = r.readInt();
            if (tag == 0x74746366) { // 'ttcf'：字体集，按序号找到其中一个字体的表头
                r.readInt(); // 版本
                int n = r.readInt();
                if (ttcIndex < 0 || ttcIndex >= n) ttcIndex = 0;
                r.seek(12 + 4L * ttcIndex);
                base = r.readInt() & 0xFFFFFFFFL;
                r.seek(base);
                tag = r.readInt();
            }
            if (tag != 0x00010000 && tag != 0x4F54544F && tag != 0x74727565) return null; // 1.0 / 'OTTO' / 'true'
            int tables = r.readUnsignedShort();
            r.skipBytes(6);
            long nameOff = -1, fvarOff = -1;
            for (int i = 0; i < tables; i++) {
                int t = r.readInt();
                r.readInt(); // 校验和
                long off = r.readInt() & 0xFFFFFFFFL;
                r.readInt(); // 长度
                if (t == 0x6E616D65) nameOff = off;      // 'name'
                else if (t == 0x66766172) fvarOff = off; // 'fvar'
            }
            boolean wght = false;
            if (fvarOff >= 0) {
                r.seek(fvarOff + 4);
                int axesOff = r.readUnsignedShort();
                r.skipBytes(2);
                int axes = r.readUnsignedShort(), size = r.readUnsignedShort();
                for (int i = 0; i < axes && !wght; i++) {
                    r.seek(fvarOff + axesOff + (long) i * size);
                    if (r.readInt() == 0x77676874) wght = true; // 'wght'
                }
            }
            String name = nameOff >= 0 ? pickName(r, nameOff, want) : null;
            if (name == null) name = f.getName().replaceFirst("\\.[^.]+$", "");
            return new FontFile(name, wght);
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 复制一份字体，把里面的行高数值改成给定的（按一个字号的比例，都是正数）；字形一点不动。
     * 系统量行高只看这几个数值，改过的字体在任何控件里占的高度都和系统字体一样。失败返回 false
     */
    static boolean copyWithMetrics(File src, int ttcIndex, File out, float ascent, float descent, float gap, float top, float bottom) {
        File tmp = new File(out.getPath() + "." + android.os.Process.myPid() + ".tmp");
        try {
            java.nio.file.Files.copy(src.toPath(), tmp.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            try (RandomAccessFile r = new RandomAccessFile(tmp, "rw")) {
                long base = 0;
                if (r.readInt() == 0x74746366) {
                    r.seek(12 + 4L * ttcIndex);
                    base = r.readInt() & 0xFFFFFFFFL;
                }
                r.seek(base + 4);
                int tables = r.readUnsignedShort();
                long head = -1, hhea = -1, os2 = -1, mvar = -1;
                for (int i = 0; i < tables; i++) {
                    long at = base + 12 + 16L * i;
                    r.seek(at);
                    int t = r.readInt();
                    r.readInt();
                    long off = r.readInt() & 0xFFFFFFFFL;
                    if (t == 0x68656164) head = off;      // 'head'
                    else if (t == 0x68686561) hhea = off; // 'hhea'
                    else if (t == 0x4F532F32) os2 = off;  // 'OS/2'
                    else if (t == 0x4D564152) mvar = at;  // 'MVAR'：可变字体按字重再调行高
                }
                if (head < 0 || hhea < 0) return false;
                r.seek(head + 18);
                int em = r.readUnsignedShort();
                int a = Math.round(ascent * em), d = Math.round(descent * em), g = Math.round(gap * em);
                r.seek(head + 38);
                r.writeShort(-Math.round(bottom * em)); // yMin
                r.seek(head + 42);
                r.writeShort(Math.round(top * em));     // yMax
                r.seek(hhea + 4);
                r.writeShort(a);
                r.writeShort(-d);
                r.writeShort(g);
                if (os2 >= 0) {
                    r.seek(os2 + 68);
                    r.writeShort(a);
                    r.writeShort(-d);
                    r.writeShort(g);
                    r.writeShort(a);
                    r.writeShort(d);
                }
                if (mvar >= 0) { // 改掉表名，让系统不认这张表
                    r.seek(mvar);
                    r.writeInt(0x4D564153);
                }
            }
            return tmp.renameTo(out);
        } catch (Throwable e) {
            android.util.Log.w(Hook.TAG, "改字体行高失败 " + src.getName() + ": " + e);
            return false;
        } finally {
            tmp.delete();
        }
    }

    /** name 表里挑家族名：优先 16（排版用家族名），其次 1；语言按 want 匹配，没有就用英文，再没有就随便一个 */
    private static String pickName(RandomAccessFile r, long off, Locale want) throws java.io.IOException {
        r.seek(off + 2);
        int count = r.readUnsignedShort(), strOff = r.readUnsignedShort();
        int wantId = winLang(want);
        String best = null;
        int bestScore = -1;
        for (int i = 0; i < count; i++) {
            r.seek(off + 6 + 12L * i);
            int platform = r.readUnsignedShort(), enc = r.readUnsignedShort(), lang = r.readUnsignedShort(), id = r.readUnsignedShort();
            int len = r.readUnsignedShort(), so = r.readUnsignedShort();
            if (id != 1 && id != 16) continue;
            boolean win = platform == 3 && (enc == 1 || enc == 10);
            boolean mac = platform == 1 && enc == 0 && lang == 0;
            if (!win && !mac) continue;
            int score = (id == 16 ? 4 : 0) + (win && lang == wantId ? 8 : win && lang == 0x0409 ? 2 : mac ? 1 : 0);
            if (score <= bestScore) continue;
            byte[] b = new byte[len];
            r.seek(off + strOff + so);
            r.readFully(b);
            String s = (win ? new String(b, StandardCharsets.UTF_16BE) : new String(b, StandardCharsets.ISO_8859_1)).trim();
            if (s.isEmpty()) continue;
            best = s;
            bestScore = score;
        }
        return best;
    }

    private static int winLang(Locale l) {
        if (l == null) return 0x0409;
        String lang = l.getLanguage(), script = l.getScript(), country = l.getCountry();
        switch (lang) {
            case "ja": return 0x0411;
            case "ko": return 0x0412;
            case "zh":
                if ("Hant".equals(script) || "TW".equals(country)) return 0x0404;
                if ("HK".equals(country) || "MO".equals(country)) return 0x0C04;
                return 0x0804;
            default: return 0x0409;
        }
    }
}
