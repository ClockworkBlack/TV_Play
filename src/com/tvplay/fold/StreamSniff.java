package com.tvplay.fold;

import android.net.Uri;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Tells what a page's request really is by its first bytes, not its address: many stream sites hide their playlist
 * behind addresses like ".../m/&lt;token&gt;" or ".../access/&lt;code&gt;", and fetch video pieces without a file
 * extension. Used to recognize those streams, and (on the hidden page) to refuse anything that is audio or video,
 * so a server test never makes sound.
 */
final class StreamSniff {
    private StreamSniff() {}

    static final int CONNECT_MS = 3000, READ_MS = 3000, HEAD_BYTES = 4096;

    /** Addresses that are surely not video or playlists (scripts, styles, fonts, page documents, images, data). */
    private static final Pattern STATIC = Pattern.compile(
            "(?i).*\\.(js|mjs|css|json|html?|xml|woff2?|ttf|otf|eot|wasm|map|svg|ico|gif|jpe?g|png|webp|avif|bmp)$");

    /** The kinds a request can turn out to be. */
    static final String HLS = "hls", DASH = "dash", MEDIA = "media", OTHER = "other";

    /**
     * Worth checking: a GET from a frame (not the page itself), fetched by a script or the video player (not an image,
     * a style or a document), with an address that doesn't say what it is, or one that says "script" or "picture"
     * under a video-like path (some sites dress their playlist up so: ".../live/&lt;game&gt;/1234.js").
     */
    static boolean candidate(WebResourceRequest r) {
        if (r.isForMainFrame() || !"GET".equalsIgnoreCase(r.getMethod())) return false;
        Uri u = r.getUrl();
        String scheme = u.getScheme();
        if (!"https".equals(scheme) && !"http".equals(scheme)) return false;
        Map<String, String> h = r.getRequestHeaders();
        String accept = h == null ? null : h.get("Accept");
        if (accept != null) {
            String a = accept.toLowerCase(Locale.ROOT);
            if (a.contains("text/html") || a.startsWith("image/") || a.contains("text/css")) return false;
        }
        return !looksStatic(u) || Servers.videoish(u);
    }

    /** An address whose name says script, style, font or picture. */
    static boolean looksStatic(Uri u) { return STATIC.matcher(u.getPath() == null ? "" : u.getPath()).matches(); }

    /** The folder of [u] (scheme, host and path up to its last "/"), to remember where video pieces come from. */
    static String folder(Uri u) {
        String p = u.getPath() == null ? "/" : u.getPath();
        return u.getScheme() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "") + p.substring(0, p.lastIndexOf('/') + 1);
    }

    /**
     * Fetches the first few KB of [url] the way the page asked for it (its headers and cookies) and says what it is:
     * HLS, DASH, MEDIA (audio or video), OTHER; null if it couldn't be fetched.
     */
    static String kind(String url, Map<String, String> headers) { return kind(url, headers, null, null); }

    /**
     * Same, sending the browser's [userAgent] when the page's request didn't list one (the WebView doesn't hand it
     * over), and an Origin for requests to another site (as the browser would). [why], if given, gets what went wrong.
     */
    static String kind(String url, Map<String, String> headers, String userAgent, String[] why) { return kind(url, headers, userAgent, why, null); }

    /**
     * Same; refused (403) without a Referer, it asks once more as from [frame] (the player's frame, which the WebView
     * doesn't always name), the way the browser would have.
     */
    static String kind(String url, Map<String, String> headers, String userAgent, String[] why, String frame) {
        if (!StreamProbe.secure(url)) { if (why != null) why[0] = "not https"; return null; }
        String[] w = new String[1];
        int[] code = new int[1];
        String k = fetchKind(url, headers, userAgent, w, code);
        if (k == null && code[0] == 403 && frame != null && !has(headers, "Referer") && !frame.equals(url)) {
            Map<String, String> h = new java.util.LinkedHashMap<>();
            if (headers != null) h.putAll(headers);
            h.put("Referer", frame);
            String[] w2 = new String[1];
            String k2 = fetchKind(url, h, userAgent, w2, code);
            if (k2 != null) { if (why != null) why[0] = w2[0]; return k2; }
            w[0] = w[0] + ", also with the player frame as Referer";
        }
        if (why != null) why[0] = w[0];
        return k;
    }

    private static boolean has(Map<String, String> h, String name) {
        if (h != null) for (String k : h.keySet()) if (k.equalsIgnoreCase(name)) return true;
        return false;
    }

    private static String fetchKind(String url, Map<String, String> headers, String userAgent, String[] why, int[] status) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(CONNECT_MS);
            c.setReadTimeout(READ_MS);
            c.setInstanceFollowRedirects(true);
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) {
                if (!e.getKey().equalsIgnoreCase("Range")) c.setRequestProperty(e.getKey(), e.getValue());
            }
            Map<String, String> extra = browserExtras(url, headers, userAgent);
            for (Map.Entry<String, String> e : extra.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
            boolean cookie = false;
            try {
                String ck = CookieManager.getInstance().getCookie(url);
                if (ck != null && !ck.isEmpty()) { c.setRequestProperty("Cookie", ck); cookie = true; }
            } catch (RuntimeException ignored) {}
            int code = c.getResponseCode();
            status[0] = code;
            if (code / 100 != 2) {
                // Which headers went along, for the log (names only).
                StringBuilder sent = new StringBuilder();
                for (String n : new String[]{"Referer", "Origin", "User-Agent"}) if (has(headers, n) || extra.containsKey(n)) sent.append(sent.length() == 0 ? "" : ", ").append(n);
                if (cookie) sent.append(sent.length() == 0 ? "" : ", ").append("Cookie");
                why[0] = "HTTP " + code + " (sent " + (sent.length() == 0 ? "no Referer, Origin or cookies" : sent) + ")";
                return null;
            }
            String type = c.getContentType() == null ? "" : c.getContentType().toLowerCase(Locale.ROOT);
            byte[] head = new byte[HEAD_BYTES];
            int got = 0;
            try (InputStream in = c.getInputStream()) {
                int n;
                while (got < head.length && (n = in.read(head, got, head.length - got)) > 0) got += n;
            }
            byte[] b = java.util.Arrays.copyOf(head, got);
            String k = kindOf(b, type);
            if (OTHER.equals(k)) why[0] = (type.isEmpty() ? "no type" : type) + ", starts " + hex(b, 8) + jsonHint(b);
            return k;
        } catch (IOException | RuntimeException e) {
            why[0] = StreamProbe.why(e);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static final Pattern JSON_KEY = Pattern.compile("\"([A-Za-z_][A-Za-z0-9_]{0,24})\"\\s*:");

    /**
     * For a JSON answer, its key names (never their values) and whether it mentions a playlist: some players get
     * their stream as a JSON document of their own making. Empty for anything else.
     */
    static String jsonHint(byte[] b) {
        String t = headText(b).trim();
        if (!t.startsWith("{") && !t.startsWith("[")) return "";
        java.util.LinkedHashSet<String> keys = new java.util.LinkedHashSet<>();
        java.util.regex.Matcher m = JSON_KEY.matcher(t);
        while (m.find() && keys.size() < 20) keys.add(m.group(1));
        String l = t.toLowerCase(Locale.ROOT);
        String says = l.contains("#extm3u") ? "; holds a playlist" : l.contains(".m3u8") ? "; names an .m3u8" : l.contains(".ts\"") || l.contains(".ts?") ? "; names .ts pieces" : "";
        return keys.isEmpty() ? says : "; keys " + String.join(", ", keys) + says;
    }

    /** What [b] (a response's first bytes) with content type [type] is. */
    static String kindOf(byte[] b, String type) {
        String text = StreamProbe.text(b);
        if (text.startsWith("#EXTM3U") || JsonPlaylist.looksLike(text)) return HLS;
        if (text.contains("<MPD")) return DASH;
        if (StreamProbe.sniffFormat(b) != null) return MEDIA;
        String t = type == null ? "" : type;
        if (t.startsWith("video/") || t.startsWith("audio/") || t.contains("mp2t")) return MEDIA;
        if (t.contains("mpegurl")) return HLS;
        if (t.contains("dash+xml")) return DASH;
        return OTHER;
    }

    /** Headers a browser sends that the WebView doesn't report: User-Agent; Origin when the request goes to another site. */
    static Map<String, String> browserExtras(String url, Map<String, String> headers, String userAgent) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        boolean hasUa = false, hasOrigin = false;
        String referer = null;
        if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase("User-Agent")) hasUa = true;
            if (e.getKey().equalsIgnoreCase("Origin")) hasOrigin = true;
            if (e.getKey().equalsIgnoreCase("Referer")) referer = e.getValue();
        }
        if (!hasUa && userAgent != null && !userAgent.isEmpty()) out.put("User-Agent", userAgent);
        if (!hasOrigin && referer != null) {
            Uri r = Uri.parse(referer), u = Uri.parse(url);
            if (r.getScheme() != null && r.getHost() != null && u.getHost() != null && !r.getHost().equalsIgnoreCase(u.getHost())) {
                out.put("Origin", r.getScheme() + "://" + r.getHost() + (r.getPort() > 0 ? ":" + r.getPort() : ""));
            }
        }
        return out;
    }

    /** The first [n] bytes as hex ("89 50 4e 47"), for the log. */
    static String hex(byte[] b, int n) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < Math.min(n, b == null ? 0 : b.length); i++) s.append(i == 0 ? "" : " ").append(String.format(Locale.US, "%02x", b[i] & 0xFF));
        return s.length() == 0 ? "(empty)" : s.toString();
    }

    /** "hls" → the cast type for it. */
    static String castType(String kind) { return DASH.equals(kind) ? CastMedia.DASH : CastMedia.HLS; }

    static String headText(byte[] b) { return new String(b, StandardCharsets.UTF_8); }
}
