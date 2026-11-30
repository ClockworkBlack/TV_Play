package com.tvplay.fold;

import static org.junit.Assert.*;

import org.junit.Test;

import java.io.ByteArrayOutputStream;

/** A close look at TS video pieces: what the TV's player would trip over, and what the phone can clean. */
public class TsCheckTest {

    /** One 188-byte packet of [pid] carrying [data] (padded with an adaptation field), [start] for a new unit. */
    static byte[] packet(int pid, boolean start, byte[] data, int scrambling) {
        byte[] p = new byte[188];
        p[0] = 0x47;
        p[1] = (byte) ((start ? 0x40 : 0) | (pid >> 8 & 0x1F));
        p[2] = (byte) pid;
        int room = 184, n = Math.min(data.length, room);
        if (n < room) {
            p[3] = (byte) (scrambling << 6 | 0x30);
            int af = room - n - 1;
            p[4] = (byte) af;
            if (af > 0) { p[5] = 0; for (int i = 6; i < 5 + af; i++) p[i] = (byte) 0xFF; }
            System.arraycopy(data, 0, p, 5 + af, n);
        } else {
            p[3] = (byte) (scrambling << 6 | 0x10);
            System.arraycopy(data, 0, p, 4, n);
        }
        return p;
    }

    static byte[] section(int table, byte[] body) {
        int len = body.length + 5 + 4; // after the length field: id(2) version(1) section numbers(2) body crc(4)
        byte[] s = new byte[3 + len];
        s[0] = (byte) table;
        s[1] = (byte) (0xB0 | (len >> 8 & 0x0F));
        s[2] = (byte) len;
        s[3] = 0; s[4] = 1; s[5] = (byte) 0xC1; s[6] = 0; s[7] = 0;
        System.arraycopy(body, 0, s, 8, body.length);
        int crc = 0xFFFFFFFF;
        for (int i = 0; i < s.length - 4; i++) {
            crc ^= (s[i] & 0xFF) << 24;
            for (int k = 0; k < 8; k++) crc = (crc & 0x80000000) != 0 ? (crc << 1) ^ 0x04C11DB7 : crc << 1;
        }
        s[s.length - 4] = (byte) (crc >>> 24); s[s.length - 3] = (byte) (crc >>> 16); s[s.length - 2] = (byte) (crc >>> 8); s[s.length - 1] = (byte) crc;
        byte[] withPointer = new byte[s.length + 1];
        System.arraycopy(s, 0, withPointer, 1, s.length);
        return withPointer;
    }

    static byte[] pes(int streamId, long pts, byte[] es) {
        byte[] h = {0, 0, 1, (byte) streamId, 0, 0, (byte) 0x80, (byte) 0x80, 5,
                (byte) (0x21 | (pts >> 29 & 0x0E)), (byte) (pts >> 22), (byte) (0x01 | (pts >> 14 & 0xFE)), (byte) (pts >> 7), (byte) (0x01 | (pts << 1 & 0xFE))};
        byte[] o = new byte[h.length + es.length];
        System.arraycopy(h, 0, o, 0, h.length);
        System.arraycopy(es, 0, o, h.length, es.length);
        return o;
    }

    /** A small TS piece like a live stream's: PAT, PMT (H.264 + AAC), a key frame, audio, more video. */
    static byte[] piece(boolean withSps, boolean badPat, int scrambling, int level) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] pat = section(0x00, new byte[]{0, 1, (byte) 0xE1, 0x00});
        if (badPat) pat[pat.length - 1] ^= 1;
        o.write(packet(0, true, pat, 0), 0, 188);
        byte[] pmt = section(0x02, new byte[]{(byte) 0xE1, 0x01, (byte) 0xF0, 0x00,
                0x1B, (byte) 0xE1, 0x01, (byte) 0xF0, 0x00,
                0x0F, (byte) 0xE1, 0x02, (byte) 0xF0, 0x00});
        o.write(packet(0x100, true, pmt, 0), 0, 188);
        byte[] es = withSps
                ? new byte[]{0, 0, 0, 1, 0x09, (byte) 0xF0, 0, 0, 0, 1, 0x67, 100, 0, (byte) level, 1, 2, 0, 0, 0, 1, 0x68, 1, 2, 0, 0, 1, 0x65, 9, 9, 9}
                : new byte[]{0, 0, 0, 1, 0x09, (byte) 0xF0, 0, 0, 1, 0x41, 9, 9, 9};
        o.write(packet(0x101, true, pes(0xE0, 900000, es), scrambling), 0, 188);
        o.write(packet(0x102, true, pes(0xC0, 900000, new byte[]{(byte) 0xFF, (byte) 0xF1, 0x50, (byte) 0x80, 1, 2}), 0), 0, 188);
        for (int k = 1; k <= 10; k++) o.write(packet(0x101, true, pes(0xE0, 900000 + k * 36000L, new byte[]{0, 0, 1, 0x41, 7}), scrambling), 0, 188);
        return o.toByteArray();
    }

    @Test public void aCleanPiece_readsAsPlayable_withWhatItCarries() {
        byte[] b = piece(true, false, 0, 42);
        TsCheck.Report r = TsCheck.inspect(b, 0, b.length);
        assertTrue(r.summary(), r.playable());
        assertEquals(14, r.packets);
        assertTrue(r.patOk && r.patFirst && r.pmtOk);
        assertEquals("H.264", r.video());
        assertEquals(100, r.profile);
        assertEquals(42, r.level);
        assertTrue(r.sps && r.pps && r.idr && r.adtsOk);
        assertEquals(4.0, r.videoSeconds, 0.01);
        assertEquals("2 KB, 14 packets · PAT first · PMT ok · streams H.264@257 AAC@258 · H.264 High level 4.2 · SPS/PPS, key frame · AAC ok · 4.0 s of video", r.summary());
        assertFalse(r.fixable());
    }

    @Test public void whatWouldStopAPlayer_isNamed() {
        byte[] noSps = piece(false, false, 0, 40);
        TsCheck.Report r = TsCheck.inspect(noSps, 0, noSps.length);
        assertFalse(r.playable());
        assertTrue(r.summary(), r.summary().contains("NO SPS first/NO PPS, no key frame"));
        byte[] badPat = piece(true, true, 0, 40);
        r = TsCheck.inspect(badPat, 0, badPat.length);
        assertFalse(r.playable());
        assertTrue(r.summary(), r.summary().contains("PAT checksum WRONG · no PMT"));
        byte[] scrambled = piece(true, false, 2, 40);
        r = TsCheck.inspect(scrambled, 0, scrambled.length);
        assertFalse(r.playable());
        assertTrue(r.summary(), r.summary().contains("11 SCRAMBLED"));
    }

    @Test public void bytesThatArentPackets_areCountedAndLeftOut() {
        byte[] clean = piece(true, false, 0, 40);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(new byte[]{1, 2, 3, 4, 5}, 0, 5);             // in front
        o.write(clean, 0, 188 * 5);
        o.write(new byte[]{0x47, 9, 9}, 0, 3);                // between
        o.write(clean, 188 * 5, clean.length - 188 * 5);
        o.write(new byte[]{(byte) 0xAE, 0x42, 0x60, (byte) 0x82, 0x47}, 0, 5); // behind (an image's last bytes)
        byte[] dirty = o.toByteArray();
        TsCheck.Report r = TsCheck.inspect(dirty, 0, dirty.length);
        assertEquals(5, r.leading);
        assertEquals(1, r.badSync);
        assertEquals(5, r.trailing);
        assertTrue(r.fixable());
        assertArrayEquals(clean, TsCheck.clean(dirty, 0, dirty.length));
        assertTrue(TsCheck.inspect(TsCheck.clean(dirty, 0, dirty.length), 0, clean.length).playable());
    }

    @Test public void notTsAtAll_isNoPackets() {
        byte[] junk = new byte[4000];
        for (int i = 0; i < junk.length; i++) junk[i] = (byte) (i * 7);
        TsCheck.Report r = TsCheck.inspect(junk, 0, junk.length);
        assertEquals(0, r.packets);
        assertFalse(r.playable());
    }

    /** A small real PNG (signature, IHDR, IDAT, IEND). */
    static byte[] png(int data) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A}, 0, 8);
        chunk(o, "IHDR", new byte[13]);
        byte[] d = new byte[data];
        for (int k = 0; k < d.length; k++) d[k] = (byte) (k * 13 + 5 == 0x47 ? 1 : k * 13 + 5);
        chunk(o, "IDAT", d);
        chunk(o, "IEND", new byte[0]);
        return o.toByteArray();
    }

    static void chunk(ByteArrayOutputStream o, String type, byte[] data) {
        int n = data.length;
        o.write(new byte[]{(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n}, 0, 4);
        o.write(type.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), 0, 4);
        o.write(data, 0, n);
        o.write(new byte[4], 0, 4);
    }

    @Test public void imagesWovenIntoThePiece_areTakenOut_andThePiecePlays() {
        // The video cut at odd places, with an image between the parts (and one behind), as a server might.
        byte[] ts = piece(true, false, 0, 42);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(ts, 0, 300);
        byte[] img = png(900);
        o.write(img, 0, img.length);
        o.write(ts, 300, 1000);
        o.write(img, 0, img.length);
        o.write(ts, 1300, ts.length - 1300);
        byte[] tail = png(5000);
        o.write(tail, 0, tail.length);
        byte[] woven = o.toByteArray();
        TsCheck.Report r = TsCheck.inspect(woven, 0, woven.length);
        assertFalse(r.playable());
        assertEquals(3, r.pngs);
        assertTrue(r.layout(), r.layout().contains("gap 1: 89 50 4E 47") || r.layout().contains("|.PNG"));
        StringBuilder how = new StringBuilder();
        byte[] fixed = TsCheck.repair(woven, 0, woven.length, r, how);
        assertArrayEquals(how.toString(), ts, fixed);
        assertTrue(how.toString(), how.toString().startsWith("took the images out, then kept the TS packets"));
        assertTrue(TsCheck.inspect(fixed, 0, fixed.length).playable());
        // A clean piece is left as it is.
        TsCheck.Report clean = TsCheck.inspect(ts, 0, ts.length);
        assertNull(TsCheck.repair(ts, 0, ts.length, clean, new StringBuilder()));
    }

    @Test public void theLayout_saysWhereThePacketsAreAndWhatsBetween() {
        byte[] ts = piece(true, false, 0, 42);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(ts, 0, 188 * 4);
        o.write(new byte[]{'J', 'U', 'N', 'K', 1, 2, 3}, 0, 7);
        o.write(ts, 188 * 4, ts.length - 188 * 4);
        byte[] b = o.toByteArray();
        TsCheck.Report r = TsCheck.inspect(b, 0, b.length);
        String l = r.layout();
        assertTrue(l, l.startsWith("100% packets · starts 47 40 00"));
        assertTrue(l, l.contains("runs 4pk@0+7 10pk@759+0"));
        assertTrue(l, l.contains("gap 1: 4A 55 4E 4B 01 02 03 47"));
        assertTrue(l, l.contains("PIDs 0×1 256×1 257×11(PES E0) 258×1(PES C0)"));
    }

    /** A PNG (RGB, [width] wide) whose pixel bytes are [payload] then 0xFF padding, rows filtered in turn with all 5 filters. */
    static byte[] pixelPng(byte[] payload, int width) throws Exception {
        int stride = width * 3, rows = (payload.length + stride - 1) / stride;
        byte[] px = new byte[rows * stride];
        java.util.Arrays.fill(px, (byte) 0xFF);
        System.arraycopy(payload, 0, px, 0, payload.length);
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        for (int y = 0; y < rows; y++) {
            int f = y % 5;
            raw.write(f);
            for (int x = 0; x < stride; x++) {
                int v = px[y * stride + x] & 0xFF;
                int a = x >= 3 ? px[y * stride + x - 3] & 0xFF : 0;
                int b = y > 0 ? px[(y - 1) * stride + x] & 0xFF : 0;
                int c = x >= 3 && y > 0 ? px[(y - 1) * stride + x - 3] & 0xFF : 0;
                int pred = f == 0 ? 0 : f == 1 ? a : f == 2 ? b : f == 3 ? (a + b) >> 1 : paeth(a, b, c);
                raw.write((v - pred) & 0xFF);
            }
        }
        java.util.zip.Deflater d = new java.util.zip.Deflater();
        d.setInput(raw.toByteArray());
        d.finish();
        ByteArrayOutputStream z = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        while (!d.finished()) { int n = d.deflate(buf); z.write(buf, 0, n); }
        byte[] zd = z.toByteArray();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A}, 0, 8);
        java.nio.ByteBuffer ih = java.nio.ByteBuffer.allocate(13).putInt(width).putInt(rows).put((byte) 8).put((byte) 2).put((byte) 0).put((byte) 0).put((byte) 0);
        chunk(o, "IHDR", ih.array());
        for (int at = 0; at < zd.length; at += 8192) chunk(o, "IDAT", java.util.Arrays.copyOfRange(zd, at, Math.min(zd.length, at + 8192)));
        chunk(o, "IEND", new byte[0]);
        return o.toByteArray();
    }

    static int paeth(int a, int b, int c) {
        int p = a + b - c, pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c);
        return pa <= pb && pa <= pc ? a : pb <= pc ? b : c;
    }

    @Test public void videoInAPicturesPixels_isDecoded_withItsHeader_orWithout() throws Exception {
        ByteArrayOutputStream ts = new ByteArrayOutputStream();
        for (int k = 0; k < 20; k++) { byte[] pc = piece(true, false, 0, 42); ts.write(pc, 0, pc.length); }
        byte[] video = ts.toByteArray();
        ByteArrayOutputStream withHeader = new ByteArrayOutputStream();
        withHeader.write(new byte[]{'K', 'W', 'P', '1'}, 0, 4);
        withHeader.write(java.nio.ByteBuffer.allocate(4).putInt(video.length).array(), 0, 4);
        withHeader.write(video, 0, video.length);
        byte[] png = pixelPng(withHeader.toByteArray(), 61);
        StringBuilder how = new StringBuilder();
        assertArrayEquals(video, PngVideo.decode(png, how));
        assertTrue(how.toString(), how.toString().startsWith("video in the image's pixels, behind a \"KWP1\" header ("));
        // In the raw file the video doesn't line up (it's compressed): only decoding finds it.
        assertTrue(TsCheck.inspect(png, 0, png.length).coverage() < 0.5);
        // Without a header: the packets from where they start.
        assertArrayEquals(video, PngVideo.decode(pixelPng(video, 47), new StringBuilder()));
        // Not video, or not a PNG at all: nothing.
        assertNull(PngVideo.decode(pixelPng(new byte[5000], 40), new StringBuilder()));
        assertNull(PngVideo.decode(video, new StringBuilder()));
        byte[] cut = java.util.Arrays.copyOf(png, png.length / 2);
        assertNull("a picture cut short", PngVideo.decode(cut, new StringBuilder()));
    }
}
