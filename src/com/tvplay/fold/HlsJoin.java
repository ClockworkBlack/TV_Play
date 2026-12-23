package com.tvplay.fold;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns an HLS stream (a playlist of pieces, what most websites use) into one continuous video, for TVs whose
 * network player only takes a plain video file, as most DLNA TVs do. The phone picks a quality such a TV can decode,
 * fetches the pieces one after another as the website's player would, decrypts and unwraps them, and passes them on.
 * Nothing is re-encoded, so it costs little battery and the picture is the original.
 */
final class HlsJoin {
    private HlsJoin() {}

    static final int MAX_PIECE = 48 * 1024 * 1024, MAX_INIT = 4 * 1024 * 1024;
    /** A live stream with nothing new for this long has ended. */
    static final long LIVE_GONE_MS = 90_000;

    static final class Seg {
        String url, key, map;
        byte[] iv;
        long seq, from = -1, len = -1, mapFrom = -1, mapLen = -1;
        double dur;
    }

    static final class Media {
        final List<Seg> segs = new ArrayList<>();
        boolean end;
        double target = 6;
        String unsupported;
        double duration() { double d = 0; for (Seg s : segs) d += s.dur; return d; }
    }

    static final class Plan {
        String playlist, format, error;
        Map<String, String> headers;
        boolean live;
        double duration;
        Media media;

        /** The start of the piece that holds second [at]. */
        double startOf(double at) {
            double t = 0;
            for (Seg s : media.segs) { if (t + s.dur > at) return t; t += s.dur; }
            return 0;
        }
    }

    /** The stream's server refused (an HTTP status). */
    static final class Status extends IOException {
        private static final long serialVersionUID = 1L;
        final int code;
        Status(int code) { super("server said " + code); this.code = code; }
    }

    private static Plan no(Plan p, String why) { p.error = why; return p; }

    /** Looks at the stream: which quality, live or not, what its pieces are. Network: not on the main thread. */
    static Plan plan(String url, Map<String, String> headers) {
        Plan p = new Plan();
        p.headers = headers;
        p.playlist = url;
        try {
            String[] t = playlist(url, headers);
            if (t[0].contains("#EXT-X-STREAM-INF")) {
                String[] v = variant(t[0], t[1]);
                if (v == null) return no(p, "The stream lists no video.");
                if (v[1] != null) return no(p, "This stream sends its sound separately from the picture, which this TV can't put together.");
                p.playlist = v[0];
                t = playlist(v[0], headers);
            }
            Media m = parse(t[0], t[1]);
            if (m.unsupported != null) return no(p, "The stream is copy-protected (" + m.unsupported + ").");
            if (m.segs.isEmpty()) return no(p, "The stream has nothing to play right now.");
            p.media = m;
            p.live = !m.end;
            p.duration = m.end ? m.duration() : 0;
            Seg first = m.segs.get(p.live ? Math.max(0, m.segs.size() - 3) : 0);
            p.format = first.map != null ? "fmp4" : StreamProbe.sniffFormat(piece(first, headers, new HashMap<String, byte[]>()));
            if (p.format == null) return no(p, "The stream's pieces don't read as video.");
            return p;
        } catch (Status e) {
            return no(p, "The video's server refused your phone (" + e.getMessage() + ").");
        } catch (IOException | RuntimeException e) {
            return no(p, "Couldn't read the stream (" + e.getMessage() + ").");
        }
    }

    // ------------------------------------------------------------------ playlists

    private static final Pattern ATTR = Pattern.compile("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)");

    static Map<String, String> attributes(String line) {
        Map<String, String> m = new HashMap<>();
        Matcher x = ATTR.matcher(line.substring(line.indexOf(':') + 1));
        while (x.find()) {
            String v = x.group(2);
            m.put(x.group(1), v.startsWith("\"") && v.length() >= 2 ? v.substring(1, v.length() - 1) : v);
        }
        return m;
    }

    private static long number(String s, long otherwise) {
        try { return s == null ? otherwise : Long.parseLong(s.trim()); } catch (NumberFormatException e) { return otherwise; }
    }

    /**
     * {address, "separate sound" or null} of the best quality an older TV decodes: H.264 up to 1080p with its sound
     * inside, the highest bitrate of those; others only when there's nothing else.
     */
    static String[] variant(String text, String base) {
        Set<String> apart = new HashSet<>();
        for (String l : text.split("\r?\n")) {
            if (!l.startsWith("#EXT-X-MEDIA:")) continue;
            Map<String, String> a = attributes(l);
            if ("AUDIO".equals(a.get("TYPE")) && a.get("URI") != null) apart.add(a.get("GROUP-ID"));
        }
        String best = null, sound = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        Map<String, String> inf = null;
        for (String raw : text.split("\r?\n")) {
            String l = raw.trim();
            if (l.startsWith("#EXT-X-STREAM-INF")) { inf = attributes(l); continue; }
            if (l.isEmpty() || l.startsWith("#") || inf == null) continue;
            String codecs = inf.get("CODECS") == null ? "" : inf.get("CODECS").toLowerCase(Locale.ROOT);
            String res = inf.get("RESOLUTION");
            long height = res == null || res.indexOf('x') < 0 ? 0 : number(res.substring(res.indexOf('x') + 1), 0);
            boolean split = inf.get("AUDIO") != null && apart.contains(inf.get("AUDIO"));
            boolean audioOnly = !codecs.isEmpty() && res == null && !codecs.matches(".*(avc|hvc|hev|av01|vp0?9|dvh).*");
            double score = number(inf.get("BANDWIDTH"), 0) / 1e9;
            if (split) score -= 1000;
            if (audioOnly) score -= 500;
            if (codecs.matches(".*(hvc1|hev1|av01|vp0?9|dvh).*")) score -= 100;
            if (height > 1080) score -= 10;
            if (score > bestScore) { bestScore = score; best = StreamProbe.resolve(base, l); sound = split ? "separate sound" : null; }
            inf = null;
        }
        return best == null ? null : new String[]{best, sound};
    }

    static Media parse(String text, String base) {
        Media m = new Media();
        long seq = 0, from = -1, len = -1, lastEnd = 0;
        double dur = 0;
        String key = null, map = null;
        byte[] iv = null;
        long mapFrom = -1, mapLen = -1;
        for (String raw : text.split("\r?\n")) {
            String l = raw.trim();
            if (l.startsWith("#EXT-X-MEDIA-SEQUENCE:")) seq = number(l.substring(22), 0);
            else if (l.startsWith("#EXT-X-TARGETDURATION:")) m.target = Math.max(1, number(l.substring(22), 6));
            else if (l.startsWith("#EXT-X-ENDLIST")) m.end = true;
            else if (l.startsWith("#EXTINF:")) {
                int c = l.indexOf(',');
                try { dur = Double.parseDouble(l.substring(8, c < 0 ? l.length() : c).trim()); } catch (NumberFormatException e) { dur = m.target; }
            } else if (l.startsWith("#EXT-X-BYTERANGE:")) {
                String[] r = l.substring(17).split("@");
                len = number(r[0], -1);
                from = r.length > 1 ? number(r[1], 0) : lastEnd;
            } else if (l.startsWith("#EXT-X-KEY:")) {
                Map<String, String> a = attributes(l);
                String method = a.get("METHOD");
                key = null;
                iv = null;
                if ("AES-128".equals(method) && a.get("URI") != null) {
                    key = StreamProbe.resolve(base, a.get("URI"));
                    iv = hex(a.get("IV"));
                } else if (!"NONE".equals(method)) {
                    m.unsupported = String.valueOf(method);
                }
            } else if (l.startsWith("#EXT-X-MAP:")) {
                Map<String, String> a = attributes(l);
                map = a.get("URI") == null ? null : StreamProbe.resolve(base, a.get("URI"));
                mapFrom = mapLen = -1;
                if (a.get("BYTERANGE") != null) {
                    String[] r = a.get("BYTERANGE").split("@");
                    mapLen = number(r[0], -1);
                    mapFrom = r.length > 1 ? number(r[1], 0) : 0;
                }
            } else if (!l.isEmpty() && !l.startsWith("#")) {
                Seg s = new Seg();
                s.url = StreamProbe.resolve(base, l);
                s.seq = seq++;
                s.dur = dur > 0 ? dur : m.target;
                s.key = key; s.iv = iv; s.map = map; s.mapFrom = mapFrom; s.mapLen = mapLen; s.from = from; s.len = len;
                if (len >= 0) lastEnd = from + len;
                from = len = -1;
                m.segs.add(s);
            }
        }
        return m;
    }

    private static byte[] hex(String s) {
        if (s == null || !s.matches("0[xX][0-9a-fA-F]{1,32}")) return null;
        byte[] n = new java.math.BigInteger(s.substring(2), 16).toByteArray(), out = new byte[16];
        for (int i = 0; i < Math.min(16, n.length); i++) out[15 - i] = n[n.length - 1 - i];
        return out;
    }

    // ------------------------------------------------------------------ fetching

    /** {text, address it finally came from}. */
    private static String[] playlist(String url, Map<String, String> headers) throws IOException {
        String[] from = {url};
        String t = StreamProbe.text(fetch(url, headers, -1, -1, TvRelay.MAX_PLAYLIST, from));
        String json = JsonPlaylist.toM3u8(t, from[0]);
        if (json != null) t = json;
        if (!t.startsWith("#EXTM3U")) throw new IOException("not a playlist");
        return new String[]{t, from[0]};
    }

    private static byte[] fetch(String url, Map<String, String> headers, long from, long len, int max, String[] finalUrl) throws IOException {
        if (!StreamProbe.secure(url)) throw new IOException("not a secure (https) address");
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        try {
            h.setConnectTimeout(TvRelay.CONNECT_MS);
            h.setReadTimeout(TvRelay.READ_MS);
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) h.setRequestProperty(e.getKey(), e.getValue());
            if (len >= 0) h.setRequestProperty("Range", "bytes=" + from + "-" + (from + len - 1));
            int code = h.getResponseCode();
            if (code / 100 != 2) throw new Status(code);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            try (InputStream in = h.getInputStream()) {
                while ((n = in.read(buf)) > 0) {
                    b.write(buf, 0, n);
                    if (b.size() > max) throw new IOException("larger than expected");
                }
            }
            if (finalUrl != null) finalUrl[0] = h.getURL().toString();
            byte[] all = b.toByteArray();
            // A server that ignores Range sends the whole file: cut the part out here.
            if (len >= 0 && code == 200 && all.length >= from + len) all = java.util.Arrays.copyOfRange(all, (int) from, (int) (from + len));
            return all;
        } finally {
            h.disconnect();
        }
    }

    /** One piece as plain video: decrypted, taken out of any picture it hides in, repaired. */
    static byte[] piece(Seg s, Map<String, String> headers, Map<String, byte[]> keys) throws IOException {
        byte[] b = fetch(s.url, headers, s.from, s.len, MAX_PIECE, null);
        if (s.key != null) {
            byte[] k = keys.get(s.key);
            if (k == null) {
                k = fetch(s.key, headers, -1, -1, 4096, null);
                if (k.length != 16) throw new IOException("unexpected key");
                keys.put(s.key, k);
            }
            byte[] iv = s.iv;
            if (iv == null) iv = java.nio.ByteBuffer.allocate(16).putLong(0).putLong(s.seq).array();
            try {
                javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
                c.init(javax.crypto.Cipher.DECRYPT_MODE, new javax.crypto.spec.SecretKeySpec(k, "AES"), new javax.crypto.spec.IvParameterSpec(iv));
                b = c.doFinal(b);
            } catch (java.security.GeneralSecurityException e) {
                throw new IOException("couldn't decrypt a piece");
            }
        }
        if ("PNG".equals(StreamProbe.imageKind(b))) {
            byte[] v = PngVideo.decode(b, new StringBuilder());
            if (v != null) b = v;
        }
        int skip = StreamProbe.payloadStart(b, true);
        if (skip > 0) b = java.util.Arrays.copyOfRange(b, skip, b.length);
        if ("ts".equals(StreamProbe.sniffFormat(b))) {
            byte[] fixed = TsCheck.repair(b, 0, b.length, TsCheck.inspect(b, 0, b.length), new StringBuilder());
            if (fixed != null) b = fixed;
        }
        return b;
    }

    // ------------------------------------------------------------------ the continuous video

    /** Reads ahead by a couple of pieces on its own thread; next() hands them over in order. Close when done. */
    static final class Reader {
        private static final byte[] END = new byte[0];
        private final Plan p;
        private final double at;
        private final ArrayBlockingQueue<byte[]> ready = new ArrayBlockingQueue<>(2);
        private final Map<String, byte[]> keys = new HashMap<>();
        private volatile boolean closed;
        private final Thread thread;
        private String map;

        Reader(Plan p, double at) {
            this.p = p;
            this.at = at;
            thread = new Thread(new Runnable() { @Override public void run() { work(); } }, "tvplay-join");
            thread.setDaemon(true);
            thread.start();
        }

        /** The next part of the video, or null at its end. */
        byte[] next() throws IOException {
            try {
                while (!closed) {
                    byte[] b = ready.poll(500, TimeUnit.MILLISECONDS);
                    if (b == END) return null;
                    if (b != null) return b;
                }
            } catch (InterruptedException e) {
                throw new IOException("stopped");
            }
            return null;
        }

        void close() { closed = true; thread.interrupt(); }

        private void work() {
            try {
                if (p.live) live(); else recorded();
                if (!closed) ready.put(END);
            } catch (InterruptedException ignored) {
            } catch (RuntimeException e) {
                TvLog.error("relay", "joining the stream", e);
                try { ready.put(END); } catch (InterruptedException ignored) {}
            }
        }

        private void recorded() throws InterruptedException {
            double t = 0;
            int lost = 0;
            for (Seg s : p.media.segs) {
                if (closed || lost >= 5) return;
                t += s.dur;
                if (t <= at) continue;
                lost = pass(s) ? 0 : lost + 1;
            }
        }

        private void live() throws InterruptedException {
            long next = -1, newsAt = System.nanoTime();
            while (!closed && (System.nanoTime() - newsAt) / 1_000_000L < LIVE_GONE_MS) {
                Media m = null;
                try {
                    String[] t = playlist(p.playlist, p.headers);
                    m = parse(t[0], t[1]);
                } catch (IOException e) {
                    TvLog.w("relay", "live playlist: " + e.getMessage());
                }
                boolean news = false;
                if (m != null && !m.segs.isEmpty()) {
                    long first = m.segs.get(0).seq, last = m.segs.get(m.segs.size() - 1).seq;
                    // Start three pieces from the end; also after falling behind (a long pause) or a restarted count.
                    if (next < first || next > last + 1 + m.segs.size()) next = Math.max(first, last - 2);
                    for (Seg s : m.segs) {
                        if (closed) return;
                        if (s.seq < next) continue;
                        pass(s);
                        next = s.seq + 1;
                        news = true;
                    }
                    if (m.end) return;
                }
                if (news) newsAt = System.nanoTime();
                else Thread.sleep((long) Math.max(500, Math.min(5000, p.media.target * 500)));
            }
        }

        private boolean pass(Seg s) throws InterruptedException {
            for (int go = 0; go < 3 && !closed; go++) {
                try {
                    byte[] init = null;
                    String id = s.map == null ? null : s.map + "@" + s.mapFrom;
                    if (id != null && !id.equals(map)) init = fetch(s.map, p.headers, s.mapFrom, s.mapLen, MAX_INIT, null);
                    byte[] b = piece(s, p.headers, keys);
                    if (init != null) { ready.put(init); map = id; }
                    if (b.length > 0) ready.put(b);
                    return true;
                } catch (IOException e) {
                    if (go == 2) TvLog.w("relay", "left out a piece: " + e.getMessage());
                    else Thread.sleep(400);
                }
            }
            return false;
        }
    }
}
