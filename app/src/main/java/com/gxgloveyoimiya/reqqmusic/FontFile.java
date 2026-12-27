package com.gxgloveyoimiya.reqqmusic;

import android.graphics.Canvas;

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

    /**
     * 复制一份字体，把假名从“每个字占一整格”改成按字形实际宽窄排（比例宽度）：只改宽度表，字形不动，
     * 所以量字、逐字变色、换行用的都是同一套宽度。两侧留白按笔画形状定：竖笔（ド り に）多留，斜笔和尖角（ル く）少留。
     * 只支持 TrueType 轮廓的字体；假名本来就不是整格宽的、没有假名的、别的格式，都返回 false（照用原字体）
     */
    static boolean copyWithKana(File src, int ttcIndex, File out) {
        File tmp = new File(out.getPath() + "." + android.os.Process.myPid() + ".tmp");
        try (RandomAccessFile in = new RandomAccessFile(src, "r")) {
            long base = 0;
            if (in.readInt() == 0x74746366) {
                in.seek(12 + 4L * ttcIndex);
                base = in.readInt() & 0xFFFFFFFFL;
            }
            in.seek(base + 4);
            int tables = in.readUnsignedShort();
            long head = -1, hhea = -1, maxp = -1, cmap = -1, hmtx = -1, hmtxDir = -1;
            boolean glyf = false;
            for (int i = 0; i < tables; i++) {
                long at = base + 12 + 16L * i;
                in.seek(at);
                int t = in.readInt();
                in.readInt();
                long off = in.readInt() & 0xFFFFFFFFL;
                if (t == 0x68656164) head = off;
                else if (t == 0x68686561) hhea = off;
                else if (t == 0x6D617870) maxp = off;
                else if (t == 0x636D6170) cmap = off;
                else if (t == 0x676C7966) glyf = true;
                else if (t == 0x686D7478) { hmtx = off; hmtxDir = at; }
            }
            if (!glyf || head < 0 || hhea < 0 || maxp < 0 || cmap < 0 || hmtx < 0) return false;
            in.seek(head + 18);
            int em = in.readUnsignedShort();
            in.seek(maxp + 4);
            int glyphs = in.readUnsignedShort();
            in.seek(hhea + 34);
            int full = in.readUnsignedShort();
            if (full < 1 || full > glyphs) return false;
            // 展开成每个字都有自己的宽度（原表末尾同宽的字可能只记了一次）
            byte[] raw = new byte[full * 4 + (glyphs - full) * 2];
            in.seek(hmtx);
            in.readFully(raw);
            java.nio.ByteBuffer rb = java.nio.ByteBuffer.wrap(raw), nb = java.nio.ByteBuffer.allocate(glyphs * 4);
            for (int g = 0; g < glyphs; g++) {
                nb.putShort(rb.getShort(Math.min(g, full - 1) * 4));
                nb.putShort(rb.getShort(g < full ? g * 4 + 2 : full * 4 + (g - full) * 2));
            }
            android.graphics.Typeface tf = new android.graphics.Typeface.Builder(src).setTtcIndex(ttcIndex).build();
            if (tf == null) return false;
            android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            p.setTypeface(tf);
            KanaShape shape = new KanaShape(p);
            int changed = 0;
            for (int u = 0x3041; u <= 0x30FE; u++) {
                if (u > 0x3096 && u < 0x309D || u == 0x309F || u == 0x30A0 || u == 0x30FB) continue; // 单独的浊点、间隔号等不动
                int g = glyph(in, cmap, u);
                if (g <= 0 || g >= glyphs || (nb.getShort(g * 4) & 0xFFFF) != em) continue; // 本来就不是整格宽
                float[] m = shape.margins(u);
                if (m == null) continue;
                nb.putShort(g * 4, (short) Math.round(Math.min(1f, m[0] + m[1] + m[2]) * em));
                nb.putShort(g * 4 + 2, (short) Math.round(m[0] * em));
                changed++;
            }
            if (changed == 0) return false;
            java.nio.file.Files.copy(src.toPath(), tmp.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            try (RandomAccessFile r = new RandomAccessFile(tmp, "rw")) {
                long at = (r.length() + 3) & ~3L; // 新宽度表接在文件最后
                r.seek(at);
                r.write(nb.array());
                r.seek(hmtxDir + 8);
                r.writeInt((int) at);
                r.writeInt(glyphs * 4);
                r.seek(hhea + 34);
                r.writeShort(glyphs);
            }
            return tmp.renameTo(out);
        } catch (Throwable e) {
            android.util.Log.w(Hook.TAG, "改假名宽度失败 " + src.getName() + ": " + e);
            return false;
        } finally {
            tmp.delete();
        }
    }

    /** 量假名的字形：墨迹宽度和两侧该留多少白（都按一个字号的比例） */
    private static final class KanaShape {
        private static final int Z = 100, W = Z * 2;
        private final android.graphics.Paint p;
        private final android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(W, W, android.graphics.Bitmap.Config.ARGB_8888);
        private final Canvas c = new Canvas(bmp);
        private final int[] px = new int[W * W];

        KanaShape(android.graphics.Paint p) { this.p = p; p.setColor(0xFF000000); }

        /** {左边留白, 墨迹宽度, 右边留白} */
        float[] margins(int u) {
            String s = String.valueOf((char) u);
            android.graphics.Rect b = new android.graphics.Rect();
            p.setTextSize(1000);
            p.getTextBounds(s, 0, 1, b);
            if (b.isEmpty()) return null;
            float ink = b.width() / 1000f;
            if (u == 0x30FC) return new float[]{0.08f, ink, 0.08f}; // 长音符
            p.setTextSize(Z);
            bmp.eraseColor(0);
            c.drawText(s, Z / 2f, Z * 1.4f, p);
            bmp.getPixels(px, 0, W, 0, 0, W, W);
            int x0 = W, x1 = -1;
            int[] l = new int[W], r = new int[W];
            for (int y = 0; y < W; y++) {
                l[y] = W; r[y] = -1;
                for (int x = 0; x < W; x++) if ((px[y * W + x] >>> 24) > 127) { l[y] = Math.min(l[y], x); r[y] = x; }
                x0 = Math.min(x0, l[y]); x1 = Math.max(x1, r[y]);
            }
            if (x1 < 0) return null;
            // 每一行的笔画离字的边缘多远（最多算 1/4 字宽），按整个字高平均：竖笔接近 0，斜笔大
            float far = Z * 0.25f, suml = 0, sumr = 0;
            int from = Math.round(Z * 0.53f), to = Math.round(Z * 1.38f);
            for (int y = from; y < to; y++) {
                suml += r[y] < 0 ? far : Math.min(far, l[y] - x0);
                sumr += r[y] < 0 ? far : Math.min(far, x1 - r[y]);
            }
            float n = (to - from) * Z;
            return new float[]{Math.max(0.035f, 0.2f - 0.6f * suml / n), ink, Math.max(0.035f, 0.2f - 0.6f * sumr / n)};
        }
    }

    /** cmap 表里查一个字（基本平面）的字形序号；没有返回 0 */
    private static int glyph(RandomAccessFile r, long cmap, int u) throws java.io.IOException {
        r.seek(cmap + 2);
        int n = r.readUnsignedShort();
        for (int i = 0; i < n; i++) {
            r.seek(cmap + 4 + 8L * i);
            int plat = r.readUnsignedShort(), enc = r.readUnsignedShort();
            long sub = cmap + (r.readInt() & 0xFFFFFFFFL);
            if (!(plat == 0 && enc != 5 || plat == 3 && (enc == 1 || enc == 10))) continue;
            r.seek(sub);
            int fmt = r.readUnsignedShort();
            if (fmt == 12) {
                r.seek(sub + 12);
                int groups = r.readInt(), lo = 0, hi = groups - 1;
                while (lo <= hi) {
                    int mid = (lo + hi) >>> 1;
                    r.seek(sub + 16 + 12L * mid);
                    int a = r.readInt(), b = r.readInt(), g = r.readInt();
                    if (u < a) hi = mid - 1; else if (u > b) lo = mid + 1; else return g + u - a;
                }
            } else if (fmt == 4) {
                r.seek(sub + 6);
                int seg = r.readUnsignedShort() / 2;
                for (int k = 0; k < seg; k++) {
                    r.seek(sub + 14 + 2L * k);
                    if (r.readUnsignedShort() < u) continue;
                    r.seek(sub + 16 + 2L * seg + 2L * k);
                    int start = r.readUnsignedShort();
                    if (start > u) break;
                    r.seek(sub + 16 + 4L * seg + 2L * k);
                    int delta = r.readUnsignedShort();
                    long ro = sub + 16 + 6L * seg + 2L * k;
                    r.seek(ro);
                    int range = r.readUnsignedShort();
                    if (range == 0) return (u + delta) & 0xFFFF;
                    r.seek(ro + range + 2L * (u - start));
                    int g = r.readUnsignedShort();
                    return g == 0 ? 0 : (g + delta) & 0xFFFF;
                }
            }
        }
        return 0;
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
