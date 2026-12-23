package com.tvplay.fold;

import android.content.Context;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Plays YouTube videos on a Chromecast TV through the TV's own YouTube app, the same way YouTube's
 * "Play on TV" works: Cast starts the YouTube app and tells us its screen id, then YouTube's Lounge
 * service is asked to play (or queue) a video on that screen.
 *
 * The Lounge service isn't a public, documented API (open-source tools such as ytlounge, ytcast and
 * casttube use it the same way), so YouTube could change it; if that happens TV Play says so.
 */
final class YouTubeCast {
    private YouTubeCast() {}

    static final String APP = "233637DE";                         // YouTube's Cast receiver app
    static final String NS_MDX = "urn:x-cast:com.google.youtube.mdx";

    /** youtube.com, replaced in tests by a local fake. */
    static volatile String base = "https://www.youtube.com";

    private static final Pattern ID = Pattern.compile("^[A-Za-z0-9_-]{11}$");

    // ------------------------------------------------------------------ links

    /** The video id in a YouTube link (watch, youtu.be, shorts, live, embed), or null. */
    static boolean isId(String id) { return id != null && ID.matcher(id).matches(); }

    static String videoId(String url) {
        if (url == null) return null;
        Uri u;
        try { u = Uri.parse(url.trim()); } catch (RuntimeException e) { return null; }
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
        if (!"https".equals(u.getScheme()) && !"http".equals(u.getScheme())) return null;
        List<String> seg = u.getPathSegments();
        String id = null;
        if (host.equals("youtu.be")) {
            id = seg.isEmpty() ? null : seg.get(0);
        } else if (host.equals("youtube.com") || host.endsWith(".youtube.com")) {
            if (!seg.isEmpty() && "watch".equals(seg.get(0))) {
                try { id = u.getQueryParameter("v"); } catch (RuntimeException ignored) {}
            } else if (seg.size() >= 2 && ("shorts".equals(seg.get(0)) || "live".equals(seg.get(0)) || "embed".equals(seg.get(0)))) {
                id = seg.get(1);
            }
        }
        return id != null && ID.matcher(id).matches() ? id : null;
    }

    static boolean isYouTube(String url) {
        if (url == null) return false;
        String h = Uri.parse(url).getHost();
        h = h == null ? "" : h.toLowerCase(Locale.ROOT);
        return h.equals("youtube.com") || h.endsWith(".youtube.com") || h.equals("youtu.be");
    }

    // ------------------------------------------------------------------ Lounge

    static final class Lounge {
        final String token, sid, gsessionid;
        int rid = 1;
        Lounge(String token, String sid, String gsessionid) { this.token = token; this.sid = sid; this.gsessionid = gsessionid; }
    }

    /** Connects to the TV's YouTube app (by its screen id). Doesn't change what's playing. Network: call off the main thread. */
    static Lounge connect(Context c, String screenId) throws IOException {
        if (screenId == null || screenId.isEmpty() || screenId.length() > 200) throw new IOException("no screen id");
        JSONObject tokens = json(post(base + "/api/lounge/pairing/get_lounge_token_batch", null, form(map("screen_ids", screenId)), null));
        String token = null;
        JSONArray screens = tokens.optJSONArray("screens");
        for (int i = 0; screens != null && i < screens.length(); i++) {
            JSONObject s = screens.optJSONObject(i);
            if (s != null && screenId.equals(s.optString("screenId"))) token = s.optString("loungeToken", null);
        }
        if (token == null || token.isEmpty()) throw new IOException("YouTube gave no token for this TV");
        Map<String, String> q = map("CVER", "1", "RID", "1", "VER", "8", "app", "youtube-desktop", "device", "REMOTE_CONTROL",
                "id", remoteId(c), "loungeIdToken", token, "name", "TV Play");
        String body = post(base + "/api/lounge/bc/bind", q, new byte[0], token);
        String sid = null, gsid = null;
        for (Object m : frames(body)) {
            if (!(m instanceof JSONArray)) continue;
            JSONArray ev = ((JSONArray) m).optJSONArray(1);
            if (ev == null || ev.length() < 2) continue;
            if ("c".equals(ev.optString(0))) sid = ev.optString(1, null);
            if ("S".equals(ev.optString(0))) gsid = ev.optString(1, null);
        }
        if (sid == null || gsid == null || sid.isEmpty() || gsid.isEmpty()) throw new IOException("YouTube didn't open a session");
        return new Lounge(token, sid, gsid);
    }

    /** Plays [videoId] now (replacing the TV's YouTube queue), from [startSeconds]. */
    static void play(Lounge l, String videoId, int startSeconds) throws IOException {
        command(l, "setPlaylist", map("currentIndex", "0", "currentTime", String.valueOf(Math.max(0, startSeconds)),
                "videoId", checkId(videoId), "videoIds", videoId));
    }

    /** Adds [videoId] to the end of the TV's YouTube queue, without interrupting what's playing. */
    static void add(Lounge l, String videoId) throws IOException {
        command(l, "addVideo", map("videoId", checkId(videoId)));
    }

    /** "play" or "pause" (Chromecast TVs do these through Cast instead). */
    static void control(Lounge l, String name) throws IOException { command(l, name, map()); }

    /** The screen id of the TV's YouTube app started with [pairing], a random code of ours; null while it isn't up yet. */
    static String screenFor(String pairing) {
        try {
            JSONObject s = json(post(base + "/api/lounge/pairing/get_screen", null, form(map("pairing_code", pairing)), null)).optJSONObject("screen");
            String id = s == null ? null : s.optString("screenId", null);
            return id == null || id.isEmpty() || id.length() > 200 ? null : id;
        } catch (IOException e) {
            return null;
        }
    }

    private static String checkId(String id) throws IOException {
        if (id == null || !ID.matcher(id).matches()) throw new IOException("not a YouTube video id");
        return id;
    }

    private static void command(Lounge l, String name, Map<String, String> fields) throws IOException {
        Map<String, String> q = map("CVER", "1", "RID", String.valueOf(++l.rid), "SID", l.sid, "VER", "8",
                "gsessionid", l.gsessionid, "loungeIdToken", l.token);
        Map<String, String> data = map("count", "1", "req0__sc", name);
        for (Map.Entry<String, String> e : fields.entrySet()) data.put("req0_" + e.getKey(), e.getValue());
        post(base + "/api/lounge/bc/bind", q, form(data), l.token);
    }

    /** Where 2.7 and 2.8 kept a permanent remote id; removed so it can't follow the phone around. */
    static final String OLD_ID_PREF = "yt.id";
    private static volatile String sessionRemoteId;

    /**
     * A random id for TV Play as a YouTube remote. New each time TV Play starts and never saved: a saved one would let
     * YouTube recognise this phone across every cast, forever (it isn't cleared with your data, either).
     */
    static String remoteId(Context c) {
        if (Prefs.sp(c).contains(OLD_ID_PREF)) Prefs.sp(c).edit().remove(OLD_ID_PREF).apply();
        String id = sessionRemoteId;
        if (id == null) {
            id = java.util.UUID.randomUUID().toString();
            sessionRemoteId = id;
        }
        return id;
    }

    // ------------------------------------------------------------------ HTTP

    static final int MAX_RESPONSE = 512 * 1024;

    private static String post(String url, Map<String, String> query, byte[] body, String loungeToken) throws IOException {
        StringBuilder u = new StringBuilder(url);
        if (query != null && !query.isEmpty()) u.append('?').append(new String(form(query), StandardCharsets.UTF_8));
        HttpURLConnection h = (HttpURLConnection) new URL(u.toString()).openConnection();
        try {
            h.setConnectTimeout(10_000);
            h.setReadTimeout(15_000);
            h.setInstanceFollowRedirects(false);
            h.setRequestMethod("POST");
            h.setDoOutput(true);
            h.setRequestProperty("Origin", "https://www.youtube.com");
            h.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            h.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/96.0.4664.45 Safari/537.36");
            h.setFixedLengthStreamingMode(body.length); // the service requires a Content-Length, even for empty bodies
            try (OutputStream o = h.getOutputStream()) { o.write(body); }
            int code = h.getResponseCode();
            if (code != 200) throw new IOException("YouTube answered " + code);
            try (InputStream in = h.getInputStream()) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    b.write(buf, 0, n);
                    if (b.size() > MAX_RESPONSE) throw new IOException("answer too large");
                }
                return new String(b.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            h.disconnect();
        }
    }

    private static JSONObject json(String s) throws IOException {
        try { return new JSONObject(s); } catch (JSONException e) { throw new IOException("unexpected answer from YouTube"); }
    }

    /** The bind answer: frames of "<length>\n<json array>", each array holding [index, [event, data...]] messages. */
    static List<Object> frames(String body) throws IOException {
        List<Object> out = new ArrayList<>();
        int pos = 0;
        while (pos < body.length()) {
            int nl = body.indexOf('\n', pos);
            if (nl < 0) break;
            String len = body.substring(pos, nl).trim();
            if (len.isEmpty()) { pos = nl + 1; continue; }
            int n;
            try { n = Integer.parseInt(len); } catch (NumberFormatException e) { throw new IOException("bad frame"); }
            int start = nl + 1, end = Math.min(body.length(), start + n);
            if (n < 0 || n > MAX_RESPONSE) throw new IOException("bad frame");
            try {
                JSONArray a = new JSONArray(body.substring(start, end));
                for (int i = 0; i < a.length(); i++) out.add(a.get(i));
            } catch (JSONException e) {
                throw new IOException("bad frame");
            }
            pos = end;
        }
        return out;
    }

    private static Map<String, String> map(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private static byte[] form(Map<String, String> m) {
        StringBuilder s = new StringBuilder();
        try {
            for (Map.Entry<String, String> e : m.entrySet()) {
                if (s.length() > 0) s.append('&');
                s.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=').append(URLEncoder.encode(e.getValue(), "UTF-8"));
            }
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
        return s.toString().getBytes(StandardCharsets.UTF_8);
    }

    static String mdxStatusRequest() { return "{\"type\":\"getMdxSessionStatus\"}"; }

    /** The screen id from the TV YouTube app's status message, or null. */
    static String screenIdFrom(String payload) {
        try {
            JSONObject j = new JSONObject(payload);
            if (!"mdxSessionStatus".equals(j.optString("type"))) return null;
            JSONObject d = j.optJSONObject("data");
            String id = d == null ? null : d.optString("screenId", null);
            return id == null || id.isEmpty() || id.length() > 200 ? null : id;
        } catch (JSONException e) {
            return null;
        }
    }
}
