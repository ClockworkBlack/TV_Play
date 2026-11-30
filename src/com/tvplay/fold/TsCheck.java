package com.tvplay.fold;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A close look at one MPEG-TS video piece, the way the TV's player will read it: whether its 188-byte packets line
 * up from start to end, whether its tables (PAT, PMT) are intact (their checksums), what streams it carries (H.264,
 * HEVC, AAC, AC-3, metadata…), whether any packet is scrambled, and whether the video starts with what a decoder
 * needs first (SPS/PPS, a key frame). For the log, when the TV refuses a stream the phone hands it, and to clean up
 * what can be cleaned (bytes that aren't TS packets).
 */
final class TsCheck {
    static final int PACKET = 188;

    /** What one piece holds. */
    static final class Report {
        int bytes, packets, badSync, trailing, leading, scrambled;
        boolean patOk, patSeen, pmtOk, pmtSeen, patFirst;
        int pmtPid = -1, pcrPid = -1;
        /** PID → stream type, in the PMT's order. */
        final Map<Integer, Integer> streams = new LinkedHashMap<>();
        /** Video: H.264 profile and level (from its SPS), the NAL unit types its first frame brings. */
        int profile = -1, level = -1;
        boolean sps, pps, idr, videoPesSeen, videoHasPts;
        /** HEVC: its SPS, its key frame. */
        boolean hevcParams, hevcKey;
        /** Audio: the first AAC frame's header looked right (ADTS sync). */
        boolean adtsOk, audioPesSeen;
        /** Seconds of video in this piece (first to last PTS), 0 if unknown. */
        double videoSeconds;
        /** PID → {packets, PES stream id seen at a unit start (-1 if none)}. */
        final Map<Integer, int[]> pids = new LinkedHashMap<>();
        /** The first stretches of lined-up packets: {offset, packets, bytes out of line after it}. */
        final List<int[]> runs = new ArrayList<>();
        /** What the first few out-of-line stretches start with (hex and letters). */
        final List<String> gapHeads = new ArrayList<>();
        /** Image signatures inside the piece (PNG, WebP), and PNG chunk names seen. */
        int pngs, webps, chunkNames;
        String head;

        /** The share of the piece that's lined-up packets. */
        double coverage() { return bytes == 0 ? 0 : packets * (double) PACKET / bytes; }

        /** Where the packets are and what's between them, for the log. */
        String layout() {
            StringBuilder b = new StringBuilder();
            b.append(String.format(Locale.US, "%.0f%% packets", coverage() * 100));
            if (head != null) b.append(" · starts ").append(head);
            if (!runs.isEmpty()) {
                b.append(" · runs");
                for (int[] r : runs) b.append(String.format(Locale.US, " %dpk@%d+%d", r[1], r[0], r[2]));
            }
            for (int i = 0; i < gapHeads.size(); i++) b.append(" · gap ").append(i + 1).append(": ").append(gapHeads.get(i));
            if (pngs > 0 || webps > 0 || chunkNames > 0) b.append(String.format(Locale.US, " · inside: %d PNG, %d WebP, %d PNG chunk names", pngs, webps, chunkNames));
            if (!pids.isEmpty()) {
                b.append(" · PIDs");
                int n = 0;
                for (Map.Entry<Integer, int[]> e : pids.entrySet()) {
                    if (n++ == 6) { b.append(" …"); break; }
                    b.append(' ').append(e.getKey()).append('×').append(e.getValue()[0]);
                    if (e.getValue()[1] >= 0) b.append(String.format(Locale.US, "(PES %02X)", e.getValue()[1]));
                }
            }
            return b.toString();
        }

        /** Clean: everything lines up, tables intact, nothing scrambled, the video starts where a decoder can. */
        boolean playable() {
            return packets > 0 && badSync == 0 && scrambled == 0 && patOk && pmtOk && video() != null
                    && (isHevc() ? hevcParams : sps && pps) && videoHasPts;
        }

        /** What the phone can fix by itself: bytes in front, behind or between that aren't TS packets. */
        boolean fixable() { return leading > 0 || trailing > 0 || badSync > 0; }

        String video() {
            for (int t : streams.values()) if (t == 0x1B || t == 0x24 || t == 0x02 || t == 0x10) return name(t);
            return null;
        }

        boolean isHevc() { return streams.containsValue(0x24); }

        /** For the log, in one line. */
        String summary() {
            StringBuilder b = new StringBuilder();
            b.append(String.format(Locale.US, "%d KB, %d packets", bytes / 1024, packets));
            if (leading > 0) b.append(", ").append(leading).append(" bytes in front");
            if (badSync > 0) b.append(", ").append(badSync).append(" out of line");
            if (trailing > 0) b.append(", ").append(trailing).append(" bytes behind");
            if (scrambled > 0) b.append(", ").append(scrambled).append(" SCRAMBLED");
            b.append(!patSeen ? " · no PAT" : patOk ? (patFirst ? " · PAT first" : " · PAT (not first)") : " · PAT checksum WRONG");
            b.append(!pmtSeen ? " · no PMT" : pmtOk ? " · PMT ok" : " · PMT checksum WRONG");
            if (!streams.isEmpty()) {
                b.append(" · streams");
                for (Map.Entry<Integer, Integer> e : streams.entrySet()) b.append(' ').append(name(e.getValue())).append(String.format(Locale.US, "@%d", e.getKey()));
            }
            if (profile >= 0) b.append(String.format(Locale.US, " · H.264 %s level %.1f", profileName(profile), level / 10.0));
            if (video() != null) {
                if (!videoPesSeen) b.append(" · no video data");
                else {
                    if (isHevc()) b.append(hevcParams ? " · VPS/SPS/PPS" : " · NO parameter sets first").append(hevcKey ? ", key frame" : "");
                    else b.append(sps ? " · SPS" : " · NO SPS first").append(pps ? "/PPS" : "/NO PPS").append(idr ? ", key frame" : ", no key frame");
                    if (!videoHasPts) b.append(", NO timestamps");
                }
            }
            if (audioPesSeen && streams.containsValue(0x0F)) b.append(adtsOk ? " · AAC ok" : " · AAC header WRONG");
            if (videoSeconds > 0) b.append(String.format(Locale.US, " · %.1f s of video", videoSeconds));
            return b.toString();
        }
    }

    static String name(int type) {
        switch (type) {
            case 0x1B: return "H.264";
            case 0x24: return "HEVC";
            case 0x02: return "MPEG-2";
            case 0x10: return "MPEG-4";
            case 0x0F: return "AAC";
            case 0x11: return "AAC-LATM";
            case 0x03: case 0x04: return "MP3";
            case 0x81: return "AC-3";
            case 0x87: return "E-AC-3";
            case 0x15: return "ID3";
            case 0x86: return "SCTE-35";
            case 0x06: return "private";
            default: return String.format(Locale.US, "type0x%02X", type);
        }
    }

    static String profileName(int p) {
        switch (p) {
            case 66: return "Baseline";
            case 77: return "Main";
            case 100: return "High";
            case 110: return "High 10";
            case 122: return "High 4:2:2";
            default: return "profile " + p;
        }
    }

    /** Looks at [len] bytes of [b] from [off]: one whole piece. */
    static Report inspect(final byte[] b, int off, int len) {
        final Report r = new Report();
        r.bytes = len;
        int end = off + len;
        int p = off;
        // Bytes in front that aren't packets.
        int first = findSync(b, p, end);
        if (first < 0) return r;
        r.leading = first - p;
        r.head = hex(b, off, end, 12);
        scanImages(b, off, end, r);
        p = first;
        int runStart = p, runPackets = 0;
        boolean firstPacket = true;
        Map<Integer, ByteArrayOutputStream> pes = new LinkedHashMap<>();
        Map<Integer, Boolean> pesDone = new LinkedHashMap<>();
        long firstPts = -1, lastPts = -1;
        int videoPid = -1, audioPid = -1;
        while (p < end) {
            if (end - p < PACKET) { r.trailing += end - p; break; }
            if (!packetAt(b, p, end)) {
                int next = findSync(b, p + 1, end);
                int gap = (next < 0 ? end : next) - p;
                if (r.runs.size() < 10) r.runs.add(new int[]{runStart - off, runPackets, gap});
                if (r.gapHeads.size() < 3) r.gapHeads.add(hex(b, p, end, 16));
                if (next < 0) { r.trailing += end - p; break; }
                r.badSync++;
                p = next;
                runStart = p;
                runPackets = 0;
                continue;
            }
            r.packets++;
            runPackets++;
            int pid = (b[p + 1] & 0x1F) << 8 | (b[p + 2] & 0xFF);
            boolean start = (b[p + 1] & 0x40) != 0;
            int[] pc = r.pids.get(pid);
            if (pc == null && r.pids.size() < 32) { pc = new int[]{0, -1}; r.pids.put(pid, pc); }
            int tsc = (b[p + 3] >> 6) & 3;
            int afc = (b[p + 3] >> 4) & 3;
            if (tsc != 0) r.scrambled++;
            int payload = p + 4;
            if (afc == 2 || afc == 3) payload += 1 + (b[p + 4] & 0xFF);
            if (pc != null) pc[0]++;
            if (afc == 2 || payload >= p + PACKET) { p += PACKET; firstPacket = false; continue; }
            int pl = p + PACKET - payload;
            if (pc != null && start && pc[1] < 0 && pl >= 4 && b[payload] == 0 && b[payload + 1] == 0 && b[payload + 2] == 1) pc[1] = b[payload + 3] & 0xFF;
            if (pid == 0 && start && !r.patSeen) {
                r.patSeen = true;
                r.patFirst = firstPacket;
                final int[] pmt = new int[]{-1};
                r.patOk = section(b, payload, pl, 0x00, new Body() {
                    @Override public void read(int s, int n) {
                        for (int i = s + 8; i + 4 <= s + n - 4; i += 4) {
                            int prog = (b[i] & 0xFF) << 8 | (b[i + 1] & 0xFF);
                            if (prog != 0) { pmt[0] = (b[i + 2] & 0x1F) << 8 | (b[i + 3] & 0xFF); break; }
                        }
                    }
                });
                r.pmtPid = pmt[0];
            } else if (pid == r.pmtPid && start && !r.pmtSeen) {
                r.pmtSeen = true;
                r.pmtOk = section(b, payload, pl, 0x02, new Body() {
                    @Override public void read(int s, int n) {
                        r.pcrPid = (b[s + 8] & 0x1F) << 8 | (b[s + 9] & 0xFF);
                        int info = (b[s + 10] & 0x0F) << 8 | (b[s + 11] & 0xFF);
                        int i = s + 12 + info;
                        while (i + 5 <= s + n - 4) {
                            int type = b[i] & 0xFF;
                            int epid = (b[i + 1] & 0x1F) << 8 | (b[i + 2] & 0xFF);
                            int esInfo = (b[i + 3] & 0x0F) << 8 | (b[i + 4] & 0xFF);
                            r.streams.put(epid, type);
                            i += 5 + esInfo;
                        }
                    }
                });
                for (Map.Entry<Integer, Integer> e : r.streams.entrySet()) {
                    int t = e.getValue();
                    if (videoPid < 0 && (t == 0x1B || t == 0x24 || t == 0x02 || t == 0x10)) videoPid = e.getKey();
                    if (audioPid < 0 && (t == 0x0F || t == 0x11 || t == 0x03 || t == 0x04 || t == 0x81 || t == 0x87)) audioPid = e.getKey();
                }
            } else if (pid == videoPid || pid == audioPid) {
                if (start) {
                    long pts = pts(b, payload, pl);
                    if (pid == videoPid) {
                        if (pts >= 0) { r.videoHasPts = true; if (firstPts < 0) firstPts = pts; lastPts = pts; }
                    }
                    if (!Boolean.TRUE.equals(pesDone.get(pid)) && pes.containsKey(pid)) pesDone.put(pid, true);
                    if (!pes.containsKey(pid)) pes.put(pid, new ByteArrayOutputStream());
                }
                ByteArrayOutputStream o = pes.get(pid);
                if (o != null && !Boolean.TRUE.equals(pesDone.get(pid)) && o.size() < 512 * 1024) o.write(b, payload, pl);
            }
            firstPacket = false;
            p += PACKET;
        }
        if (runPackets > 0 && r.runs.size() < 10) r.runs.add(new int[]{runStart - off, runPackets, 0});
        if (firstPts >= 0 && lastPts > firstPts) r.videoSeconds = (lastPts - firstPts) / 90000.0;
        ByteArrayOutputStream v = videoPid < 0 ? null : pes.get(videoPid);
        if (v != null && v.size() > 0) {
            r.videoPesSeen = true;
            byte[] d = v.toByteArray();
            int h = pesPayload(d);
            if (r.streams.get(videoPid) == 0x24) hevc(d, h, r); else if (r.streams.get(videoPid) == 0x1B) h264(d, h, r);
        }
        ByteArrayOutputStream a = audioPid < 0 ? null : pes.get(audioPid);
        if (a != null && a.size() > 0) {
            r.audioPesSeen = true;
            byte[] d = a.toByteArray();
            int h = pesPayload(d);
            r.adtsOk = h >= 0 && h + 1 < d.length && (d[h] & 0xFF) == 0xFF && (d[h + 1] & 0xF0) == 0xF0;
        }
        return r;
    }

    /** [n] bytes from [p] as hex, then as letters ("89 50 4E 47 |.PNG|"). */
    static String hex(byte[] b, int p, int end, int n) {
        StringBuilder h = new StringBuilder(), t = new StringBuilder();
        for (int i = p; i < Math.min(end, p + n); i++) {
            h.append(String.format(Locale.US, "%02X ", b[i] & 0xFF));
            int c = b[i] & 0xFF;
            t.append(c >= 32 && c < 127 ? (char) c : '.');
        }
        return h.toString().trim() + " |" + t + "|";
    }

    private static final byte[] PNG_SIG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};

    private static boolean at(byte[] b, int p, int end, byte[] what) {
        if (p + what.length > end) return false;
        for (int i = 0; i < what.length; i++) if (b[p + i] != what[i]) return false;
        return true;
    }

    private static boolean ascii4(byte[] b, int p) {
        for (int i = 0; i < 4; i++) { int c = b[p + i] & 0xFF; if (!(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z')) return false; }
        return true;
    }

    /** Counts images (PNG, WebP) and PNG chunk names (IDAT, IEND, tEXt…) inside the piece. */
    private static void scanImages(byte[] b, int off, int end, Report r) {
        for (int i = off; i + 8 <= end; i++) {
            if (b[i] == (byte) 0x89 && at(b, i, end, PNG_SIG)) r.pngs++;
            else if (b[i] == 'R' && b[i + 1] == 'I' && b[i + 2] == 'F' && b[i + 3] == 'F' && i + 12 <= end && b[i + 8] == 'W' && b[i + 9] == 'E' && b[i + 10] == 'B' && b[i + 11] == 'P') r.webps++;
            else if (i >= off + 4 && (b[i] == 'I' || b[i] == 't' || b[i] == 'z' || b[i] == 'i') && i + 4 <= end && ascii4(b, i)) {
                String n = new String(b, i, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
                if (n.equals("IDAT") || n.equals("IEND") || n.equals("IHDR") || n.equals("tEXt") || n.equals("zTXt") || n.equals("iTXt")) r.chunkNames++;
            }
        }
    }

    /**
     * Where an image (PNG to its IEND chunk, or a WebP by its RIFF size) starting at [p] ends, or -1 if none
     * starts there or its sizes don't add up.
     */
    static int imageEnd(byte[] b, int p, int end) {
        if (at(b, p, end, PNG_SIG)) {
            long q = p + 8;
            while (q + 12 <= end) {
                int i = (int) q;
                long n = (b[i] & 0xFFL) << 24 | (b[i + 1] & 0xFFL) << 16 | (b[i + 2] & 0xFFL) << 8 | (b[i + 3] & 0xFFL);
                if (!ascii4(b, i + 4) || n > end) return -1;
                boolean iend = b[i + 4] == 'I' && b[i + 5] == 'E' && b[i + 6] == 'N' && b[i + 7] == 'D';
                q += 12 + n;
                if (iend) return q <= end ? (int) q : -1;
            }
            return -1;
        }
        if (p + 12 <= end && b[p] == 'R' && b[p + 1] == 'I' && b[p + 2] == 'F' && b[p + 3] == 'F' && b[p + 8] == 'W' && b[p + 9] == 'E' && b[p + 10] == 'B' && b[p + 11] == 'P') {
            long size = (b[p + 4] & 0xFFL) | (b[p + 5] & 0xFFL) << 8 | (b[p + 6] & 0xFFL) << 16 | (b[p + 7] & 0xFFL) << 24;
            long e = p + 8 + size + (size & 1);
            return e <= end ? (int) e : -1;
        }
        return -1;
    }

    /** The piece with every whole image inside it (PNG, WebP) taken out. */
    static byte[] withoutImages(byte[] b, int off, int len) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(len);
        int end = off + len, p = off, from = off;
        while (p < end) {
            int e = (b[p] == (byte) 0x89 || b[p] == 'R') ? imageEnd(b, p, end) : -1;
            if (e > p) { o.write(b, from, p - from); p = e; from = e; }
            else p++;
        }
        o.write(b, from, end - from);
        return o.toByteArray();
    }

    /**
     * The piece as the TV's player can best read it: left as it is if it's clean; otherwise whichever of these
     * lines up the most of it as TS packets: only the packets kept (bytes in between left out), or the images
     * inside it taken out first. [how] says what was done. Null when nothing helps (it's left as it is).
     */
    static byte[] repair(byte[] b, int off, int len, Report r, StringBuilder how) {
        if (!r.fixable() && r.pngs == 0 && r.webps == 0) return null;
        byte[] best = null;
        double bestScore = score(r, len);
        if (r.fixable()) {
            byte[] c = clean(b, off, len);
            Report cr = inspect(c, 0, c.length);
            double sc = score(cr, len);
            if (c.length > 0 && sc >= bestScore) { best = c; bestScore = sc; how.setLength(0); how.append("kept only the TS packets (").append(cr.summary()).append(')'); }
        }
        if (r.pngs > 0 || r.webps > 0) {
            byte[] w = withoutImages(b, off, len);
            byte[] c = clean(w, 0, w.length);
            Report cr = inspect(c, 0, c.length);
            double sc = score(cr, len);
            if (c.length > 0 && sc > bestScore) { best = c; bestScore = sc; how.setLength(0); how.append("took the images out, then kept the TS packets (").append(cr.summary()).append(')'); }
        }
        return best;
    }

    /** How much of a piece's [original] bytes ended up as packets, with a bonus for intact tables. */
    private static double score(Report r, int original) {
        double s = original == 0 ? 0 : r.packets * (double) PACKET / original;
        if (r.patOk && r.pmtOk) s += 0.5;
        return s;
    }

    /** The piece with everything that isn't a TS packet left out (bytes in front, between and behind). */
    static byte[] clean(byte[] b, int off, int len) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(len);
        int end = off + len, p = findSync(b, off, end);
        while (p >= 0 && end - p >= PACKET) {
            if (packetAt(b, p, end)) { o.write(b, p, PACKET); p += PACKET; }
            else p = findSync(b, p + 1, end);
        }
        return o.toByteArray();
    }

    /**
     * A packet starts at [p]: its sync byte, and the next packet's right after it (or less than a packet is left).
     * The last packet before something else is one too: in line with the packet before it, with no other packet
     * starting inside it.
     */
    private static boolean packetAt(byte[] b, int p, int end) {
        if ((b[p] & 0xFF) != 0x47) return false;
        int next = p + PACKET;
        if (end - next < PACKET || (b[next] & 0xFF) == 0x47) return true;
        if (p - PACKET < 0 || (b[p - PACKET] & 0xFF) != 0x47) return false;
        int resync = findSync(b, p + 1, end);
        return resync < 0 || resync >= next;
    }

    /** The first offset from [p] where packets line up (three in a row, or as many as are left). */
    static int findSync(byte[] b, int p, int end) {
        for (int i = p; i < end; i++) {
            if ((b[i] & 0xFF) != 0x47) continue;
            int ok = 0;
            for (int k = 1; k <= 2 && i + k * PACKET < end; k++) if ((b[i + k * PACKET] & 0xFF) == 0x47) ok++; else { ok = -1; break; }
            if (ok >= 0 && (ok == 2 || i + (ok + 1) * PACKET >= end)) return i;
        }
        return -1;
    }

    interface Body { void read(int start, int length); }

    /** A PSI section (PAT/PMT) of [table] in a payload: its checksum right? Calls [body] with its start and length. */
    private static boolean section(byte[] b, int payload, int pl, int table, Body body) {
        int pointer = b[payload] & 0xFF;
        int s = payload + 1 + pointer;
        if (s + 3 > payload + pl || (b[s] & 0xFF) != table) return false;
        int n = 3 + ((b[s + 1] & 0x0F) << 8 | (b[s + 2] & 0xFF));
        if (s + n > payload + pl || n < 12) return false;
        if (crc32(b, s, n) != 0) return false;
        try { body.read(s, n); } catch (RuntimeException e) { return false; }
        return true;
    }

    /** MPEG-2's CRC-32 over a section including its checksum: 0 when right. */
    static int crc32(byte[] b, int off, int len) {
        int crc = 0xFFFFFFFF;
        for (int i = off; i < off + len; i++) {
            crc ^= (b[i] & 0xFF) << 24;
            for (int k = 0; k < 8; k++) crc = (crc & 0x80000000) != 0 ? (crc << 1) ^ 0x04C11DB7 : crc << 1;
        }
        return crc;
    }

    /** The PTS of a PES packet starting at [p] (90 kHz), or -1. */
    private static long pts(byte[] b, int p, int len) {
        if (len < 14 || b[p] != 0 || b[p + 1] != 0 || b[p + 2] != 1) return -1;
        if ((b[p + 7] & 0x80) == 0) return -1;
        int q = p + 9;
        return ((long) (b[q] & 0x0E) << 29) | ((b[q + 1] & 0xFF) << 22) | ((b[q + 2] & 0xFE) << 14) | ((b[q + 3] & 0xFF) << 7) | ((b[q + 4] & 0xFF) >> 1);
    }

    /** Where a PES packet's data starts, or -1 if it isn't one. */
    private static int pesPayload(byte[] d) {
        if (d.length < 9 || d[0] != 0 || d[1] != 0 || d[2] != 1) return -1;
        return 9 + (d[8] & 0xFF);
    }

    private static List<Integer> nals(byte[] d, int from) {
        List<Integer> at = new ArrayList<>();
        for (int i = Math.max(from, 0); i + 3 < d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) { at.add(i + 3); i += 2; }
        }
        return at;
    }

    private static void h264(byte[] d, int from, Report r) {
        if (from < 0) return;
        for (int at : nals(d, from)) {
            int type = d[at] & 0x1F;
            if (type == 7 && at + 3 < d.length) { r.sps = true; r.profile = d[at + 1] & 0xFF; r.level = d[at + 3] & 0xFF; }
            else if (type == 8) r.pps = true;
            else if (type == 5) r.idr = true;
        }
    }

    private static void hevc(byte[] d, int from, Report r) {
        if (from < 0) return;
        boolean vps = false, sps = false, pps = false;
        for (int at : nals(d, from)) {
            int type = (d[at] >> 1) & 0x3F;
            if (type == 32) vps = true;
            else if (type == 33) sps = true;
            else if (type == 34) pps = true;
            else if (type >= 16 && type <= 21) r.hevcKey = true;
        }
        r.hevcParams = vps && sps && pps;
    }
}
