package com.tvplay.fold;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Measures how well a video stream would play right now, the way a player loads it: the playlist, then (for HLS)
 * the best-quality variant, then one recent piece of video. From that: how long it takes to start, how fast the
 * server sends, and whether that's comfortably faster than the stream needs.
 *
 * Only https; at most a few MB per test; nothing is kept.
 */
final class StreamProbe {
    private StreamProbe() {}

    static final int CONNECT_MS = 4000, READ_MS = 5000;
    /** A speed reading needs a few seconds of data at most; stop downloading after this. */
    static final long SEGMENT_TIME_MS = 3000;
    /** Tests only: let a local plain-http fake server be measured. */
    static volatile boolean testAllowHttp;

    static boolean secure(String url) { return url != null && (url.startsWith("https://") || testAllowHttp && url.startsWith("http://127.0.0.1")); }
    static final int MAX_PLAYLIST = 512 * 1024, MAX_SEGMENT = 2 * 1024 * 1024;

    static final class Result {
        boolean ok;
        String error;
        /** Time until the first video bytes arrived (playlist + variant + segment start), ms. */
        long startMs;
        /** How fast the video piece downloaded, megabits per second. */
        double mbps;
        /** What the stream needs, megabits per second (0 if unknown). */
        double needMbps;
        /** The server answers a request like a Chromecast's (no page Referer/Origin): it can play on the TV. */
        boolean tvOk;
        /** Why the TV-style request was refused, when only the browser-style one worked. */
        String tvError;

        /** Download speed divided by what the stream needs (0 if unknown). */
        double headroom() { return needMbps > 0 ? mbps / needMbps : 0; }

        /** Higher is better: a stream that keeps up beats one that starts fast, then the faster start wins. */
        double score() {
            if (!ok) return -1;
            double keepUp = needMbps > 0 ? Math.min(headroom(), 4) : Math.min(mbps / 5, 4);
            return keepUp * 10 - startMs / 1000.0 + (tvOk ? 100 : 0); // the TV can play it: always ahead
        }

        String summary() {
            if (!ok) return "✗ " + (error == null ? "didn't play" : error);
            String s = (tvOk ? "📺 plays on the TV · " : "⚠ browser only (TV refused" + (tvError == null ? "" : ": " + tvError) + ") · ")
                    + String.format(Locale.US, "starts in %.1f s · %.1f Mbps", startMs / 1000.0, mbps);
            if (needMbps > 0) {
                double h = headroom();
                s += String.format(Locale.US, " for a %.1f Mbps stream", needMbps)
                        + (h >= 1.5 ? " ✓ smooth" : h >= 1.0 ? " · may buffer" : " ✗ too slow");
            }
            return s;
        }
    }

    static final class Fetched {
        byte[] body;
        long firstByteMs, totalMs;
        boolean complete;
        String finalUrl;
    }

    /**
     * What a Chromecast sends: no Referer or Origin from the site's page (the TV's own player fetches the video).
     * Servers that need the page's headers refuse the TV.
     */
    static Map<String, String> tvHeaders() {
        Map<String, String> m = new java.util.HashMap<>();
        m.put("User-Agent", "Mozilla/5.0 (X11; Linux aarch64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/114.0.0.0 Safari/537.36 CrKey/1.56.500000");
        m.put("Accept", "*/*");
        return m;
    }

    /**
     * Measures [url] as the TV would ask for it; if the server refuses that, as the page's player asked for it
     * ([browserHeaders], the request headers the page really sent), so you know it works only in the browser.
     */
    static Result measureForTv(String url, Map<String, String> browserHeaders) {
        Result tv = measure(url, tvHeaders());
        if (tv.ok) { tv.tvOk = true; return tv; }
        if (browserHeaders == null || browserHeaders.isEmpty()) return tv;
        Result br = measure(url, browserHeaders);
        if (!br.ok) return tv.error != null && tv.error.equals(br.error) ? tv : br;
        br.tvOk = false;
        br.tvError = tv.error;
        return br;
    }

    /**
     * Quick check before sending a video to the TV: can a TV-style request get its playlist? Null if yes (or if it
     * can't tell, e.g. no network), else why not ("server said 403").
     */
    static String tvRefuses(String url) {
        if (!secure(url)) return null;
        try {
            Fetched f = fetch(url, tvHeaders(), 64 * 1024, false);
            return f.body.length == 0 ? "empty answer" : null;
        } catch (IOException e) {
            String m = e.getMessage();
            return m != null && m.startsWith("HTTP 4") ? "server said " + m.substring(5) : null;
        }
    }

    /** Tests [url] (HLS or a plain video file), sending [headers]. Blocking. */
    static Result measure(String url, Map<String, String> headers) {
        Result r = new Result();
        long t0 = System.nanoTime();
        try {
            if (!secure(url)) throw new IOException("not a secure (https) address");
            Fetched f = fetch(url, headers, MAX_PLAYLIST, false);
            String text = new String(f.body, StandardCharsets.UTF_8);
            String segUrl;
            double segSeconds = 0;
            if (text.startsWith("#EXTM3U")) {
                Variant v = bestVariant(text, url);
                if (v != null) {
                    r.needMbps = v.bandwidth / 1e6;
                    f = fetch(v.url, headers, MAX_PLAYLIST, false);
                    text = new String(f.body, StandardCharsets.UTF_8);
                    url = v.url;
                }
                Segment s = pickSegment(text, url);
                if (s == null) throw new IOException("empty playlist");
                segUrl = s.url;
                segSeconds = s.seconds;
            } else {
                // A plain video file: measure its first few MB directly.
                r.startMs = f.firstByteMs;
                r.mbps = f.body.length * 8 / 1e6 / Math.max(0.05, (f.totalMs - f.firstByteMs) / 1000.0);
                r.ok = f.body.length > 0;
                return r;
            }
            long before = (System.nanoTime() - t0) / 1_000_000;
            Fetched seg = fetch(segUrl, headers, MAX_SEGMENT, true);
            if (seg.body.length == 0) throw new IOException("no video data");
            r.startMs = before + seg.firstByteMs;
            double secs = Math.max(0.05, (seg.totalMs - seg.firstByteMs) / 1000.0);
            r.mbps = seg.body.length * 8 / 1e6 / secs;
            // Bitrate from the piece itself, only if it downloaded whole (a cut-off piece would understate it).
            if (r.needMbps <= 0 && segSeconds > 0 && seg.complete) r.needMbps = seg.body.length * 8 / 1e6 / segSeconds;
            r.ok = true;
        } catch (IOException | RuntimeException e) {
            r.ok = false;
            String m = e.getMessage();
            r.error = e instanceof java.net.SocketTimeoutException ? "timed out"
                    : m != null && m.startsWith("HTTP ") ? "server said " + m.substring(5) : m == null ? "failed" : m;
        }
        return r;
    }

    static final class Variant { String url; long bandwidth; }
    static final class Segment { String url; double seconds; }

    /** The highest-bandwidth variant of a master playlist, or null if this is already a media playlist. */
    static Variant bestVariant(String m3u8, String base) {
        Variant best = null;
        String[] lines = m3u8.split("\r?\n");
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i].trim();
            if (!l.startsWith("#EXT-X-STREAM-INF")) continue;
            long bw = 0;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("[:,]BANDWIDTH=(\\d+)").matcher(l);
            if (m.find()) bw = Long.parseLong(m.group(1));
            for (int j = i + 1; j < lines.length; j++) {
                String u = lines[j].trim();
                if (u.isEmpty() || u.startsWith("#")) continue;
                if (best == null || bw > best.bandwidth) {
                    best = new Variant();
                    best.bandwidth = bw;
                    best.url = resolve(base, u);
                }
                break;
            }
        }
        return best;
    }

    /** A recent segment for live streams (a few from the end, surely available), the first one otherwise. */
    static Segment pickSegment(String m3u8, String base) {
        List<Segment> segs = new ArrayList<>();
        double dur = 0;
        boolean ended = false;
        for (String raw : m3u8.split("\r?\n")) {
            String l = raw.trim();
            if (l.startsWith("#EXTINF:")) {
                try { dur = Double.parseDouble(l.substring(8).split(",")[0].trim()); } catch (NumberFormatException e) { dur = 0; }
            } else if (l.startsWith("#EXT-X-ENDLIST")) {
                ended = true;
            } else if (!l.isEmpty() && !l.startsWith("#")) {
                Segment s = new Segment();
                s.url = resolve(base, l);
                s.seconds = dur;
                segs.add(s);
                dur = 0;
            }
        }
        if (segs.isEmpty()) return null;
        return ended ? segs.get(0) : segs.get(Math.max(0, segs.size() - 3));
    }

    static String resolve(String base, String ref) {
        try { return URI.create(base).resolve(ref.replace(" ", "%20")).toString(); } catch (RuntimeException e) { return ref; }
    }

    static Fetched fetch(String url, Map<String, String> headers, int max, boolean binary) throws IOException {
        if (!secure(url)) throw new IOException("not a secure (https) address");
        long t0 = System.nanoTime();
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(CONNECT_MS);
            c.setReadTimeout(READ_MS);
            c.setInstanceFollowRedirects(true); // same-protocol only (https stays https)
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
            int code = c.getResponseCode();
            if (code / 100 != 2) throw new IOException("HTTP " + code);
            Fetched f = new Fetched();
            f.finalUrl = c.getURL().toString();
            try (InputStream in = c.getInputStream()) {
                java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[32768];
                int n = in.read(buf);
                f.firstByteMs = (System.nanoTime() - t0) / 1_000_000;
                while (n > 0) {
                    int take = Math.min(n, max - b.size());
                    b.write(buf, 0, take);
                    if (b.size() >= max) break;
                    if (binary && (System.nanoTime() - t0) / 1_000_000 - f.firstByteMs > SEGMENT_TIME_MS) break; // enough to know the speed
                    n = in.read(buf);
                }
                f.body = b.toByteArray();
                f.complete = n <= 0;
            }
            f.totalMs = (System.nanoTime() - t0) / 1_000_000;
            return f;
        } finally {
            c.disconnect();
        }
    }
}
