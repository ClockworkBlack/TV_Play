package com.tvplay.fold;

import java.io.ByteArrayOutputStream;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Video hidden in an image's pixels: some servers send each video piece as a real PNG picture (a square of colour
 * noise) whose pixel bytes, once the image is decoded, are the piece itself. Decoding is what any image viewer
 * does: join the IDAT chunks, inflate them (zlib), and undo each row's PNG filter. In front of the video there's a
 * small header, a 4-letter tag and the video's length (big-endian), e.g. "KWP1" + 00 19 9B 08; padding fills the
 * last row. Without a header, video lined up within the first bytes is taken as it is.
 */
final class PngVideo {
    private PngVideo() {}

    /** The largest decoded image looked at (a 4096×4096 RGBA picture): pieces are a few MB. */
    static final long MAX_PIXELS_BYTES = 64L * 1024 * 1024;

    /** What [png] carries in its pixels as TS video, or null if it isn't a PNG carrying video. [how]: what was found. */
    static byte[] decode(byte[] png, StringBuilder how) {
        byte[] px = pixels(png);
        if (px == null) return null;
        // A header: 4 letters or digits, then the length of what follows.
        if (px.length >= 8 + 188 && tag(px) && (px[8] & 0xFF) == 0x47) {
            long n = (px[4] & 0xFFL) << 24 | (px[5] & 0xFFL) << 16 | (px[6] & 0xFFL) << 8 | (px[7] & 0xFFL);
            if (n >= 188 && n <= px.length - 8) {
                if (how != null) how.append("video in the image's pixels, behind a \"").append(new String(px, 0, 4, java.nio.charset.StandardCharsets.ISO_8859_1)).append("\" header (").append(n / 1024).append(" KB)");
                return java.util.Arrays.copyOfRange(px, 8, 8 + (int) n);
            }
        }
        // No header: video that lines up near the start, up to the last whole packet.
        int at = TsCheck.findSync(px, 0, Math.min(px.length, 1024));
        if (at < 0 || px.length - at < 3 * 188) return null;
        TsCheck.Report r = TsCheck.inspect(px, at, Math.min(px.length - at, 64 * 188));
        if (r.coverage() < 0.95) return null;
        int end = at;
        while (end + 188 <= px.length && (px[end] & 0xFF) == 0x47) end += 188;
        if (how != null) how.append("video in the image's pixels, from byte ").append(at).append(" (").append((end - at) / 1024).append(" KB)");
        return java.util.Arrays.copyOfRange(px, at, end);
    }

    private static boolean tag(byte[] b) {
        for (int i = 0; i < 4; i++) {
            int c = b[i] & 0xFF;
            if (!(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9')) return false;
        }
        return true;
    }

    /** The decoded pixel bytes of an 8-bit PNG (rows unfiltered, one after another), or null. */
    static byte[] pixels(byte[] b) {
        if (b == null || b.length < 33 || (b[0] & 0xFF) != 0x89 || b[1] != 'P' || b[2] != 'N' || b[3] != 'G') return null;
        int p = 8, width = 0, height = 0, bpp = 0;
        Inflater inf = new Inflater();
        ByteArrayOutputStream raw = null;
        byte[] buf = new byte[65536];
        try {
            while (p + 12 <= b.length) {
                long n = (b[p] & 0xFFL) << 24 | (b[p + 1] & 0xFFL) << 16 | (b[p + 2] & 0xFFL) << 8 | (b[p + 3] & 0xFFL);
                if (n > b.length - p - 12) return null;
                String type = new String(b, p + 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
                int data = p + 8;
                if (type.equals("IHDR") && n >= 13) {
                    width = readInt(b, data);
                    height = readInt(b, data + 4);
                    int depth = b[data + 8] & 0xFF, color = b[data + 9] & 0xFF, interlace = b[data + 12] & 0xFF;
                    int channels = color == 0 ? 1 : color == 2 ? 3 : color == 4 ? 2 : color == 6 ? 4 : 0;
                    if (depth != 8 || channels == 0 || interlace != 0 || width <= 0 || height <= 0) return null;
                    bpp = channels;
                    long size = (long) height * (1L + (long) width * bpp);
                    if (size > MAX_PIXELS_BYTES) return null;
                    raw = new ByteArrayOutputStream((int) size);
                } else if (type.equals("IDAT")) {
                    if (raw == null) return null;
                    inf.setInput(b, data, (int) n);
                    int k;
                    while ((k = inf.inflate(buf)) > 0) {
                        raw.write(buf, 0, k);
                        if (raw.size() > MAX_PIXELS_BYTES) return null;
                    }
                } else if (type.equals("IEND")) {
                    break;
                }
                p = data + (int) n + 4;
            }
            if (raw == null) return null;
            return unfilter(raw.toByteArray(), width, height, bpp);
        } catch (DataFormatException | RuntimeException e) {
            return null;
        } finally {
            inf.end();
        }
    }

    private static int readInt(byte[] b, int p) {
        return (b[p] & 0xFF) << 24 | (b[p + 1] & 0xFF) << 16 | (b[p + 2] & 0xFF) << 8 | (b[p + 3] & 0xFF);
    }

    /** Undoes each row's PNG filter (None, Sub, Up, Average, Paeth). Null if the data is short or a filter unknown. */
    static byte[] unfilter(byte[] raw, int width, int height, int bpp) {
        int stride = width * bpp;
        if ((long) raw.length < (long) height * (stride + 1)) return null;
        byte[] out = new byte[height * stride];
        for (int y = 0; y < height; y++) {
            int f = raw[y * (stride + 1)] & 0xFF, in = y * (stride + 1) + 1, o = y * stride, up = o - stride;
            for (int x = 0; x < stride; x++) {
                int v = raw[in + x] & 0xFF;
                int a = x >= bpp ? out[o + x - bpp] & 0xFF : 0;
                int bUp = y > 0 ? out[up + x] & 0xFF : 0;
                int c = x >= bpp && y > 0 ? out[up + x - bpp] & 0xFF : 0;
                switch (f) {
                    case 0: break;
                    case 1: v += a; break;
                    case 2: v += bUp; break;
                    case 3: v += (a + bUp) >> 1; break;
                    case 4: {
                        int pp = a + bUp - c, pa = Math.abs(pp - a), pb = Math.abs(pp - bUp), pc = Math.abs(pp - c);
                        v += pa <= pb && pa <= pc ? a : pb <= pc ? bUp : c;
                        break;
                    }
                    default: return null;
                }
                out[o + x] = (byte) v;
            }
        }
        return out;
    }
}
