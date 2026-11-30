package com.tvplay.fold;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Some players get their live stream as a JSON document of their own making instead of an HLS playlist: a target
 * piece length, a sequence number and a list of pieces ({sn, cc, duration, url}). The TV's player only reads HLS, so
 * such a stream goes through the phone, which turns the document into a plain live playlist, piece for piece.
 */
final class JsonPlaylist {
    private JsonPlaylist() {}

    /** Quick look at a response's first bytes: a JSON document that lists pieces with their addresses. */
    static boolean looksLike(String head) {
        String t = head == null ? "" : head.trim();
        return t.startsWith("{") && t.contains("\"segments\"") && t.contains("\"url\"");
    }

    /**
     * [text] as an HLS live playlist, piece addresses resolved against [base]; null if it isn't such a document (or
     * lists no piece).
     */
    static String toM3u8(String text, String base) {
        if (text == null || !text.trim().startsWith("{")) return null;
        try {
            JSONObject o = new JSONObject(text);
            JSONArray segs = o.optJSONArray("segments");
            if (segs == null || segs.length() == 0) return null;
            StringBuilder body = new StringBuilder();
            double longest = 0;
            long firstSn = -1;
            int firstCc = -1, cc = -1, n = 0;
            for (int i = 0; i < segs.length(); i++) {
                JSONObject s = segs.optJSONObject(i);
                if (s == null) continue;
                String url = s.optString("url", "");
                double d = s.optDouble("duration", 0);
                if (url.isEmpty() || !(d > 0)) continue;
                long sn = s.has("sn") ? s.optLong("sn", -1) : -1;
                int c = s.optInt("cc", 0);
                if (n == 0) { firstSn = sn; firstCc = c; }
                else if (c != cc) body.append("#EXT-X-DISCONTINUITY\n");
                cc = c;
                longest = Math.max(longest, d);
                body.append(String.format(Locale.US, "#EXTINF:%.3f,\n", d)).append(StreamProbe.resolve(base, url)).append('\n');
                n++;
            }
            if (n == 0) return null;
            double target = Math.max(o.optDouble("target_duration", 0), longest);
            long seq = firstSn >= 0 ? firstSn : o.optLong("sequence", 0);
            StringBuilder m = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n")
                    .append("#EXT-X-TARGETDURATION:").append((long) Math.ceil(target)).append('\n')
                    .append("#EXT-X-MEDIA-SEQUENCE:").append(Math.max(seq, 0)).append('\n');
            if (firstCc > 0) m.append("#EXT-X-DISCONTINUITY-SEQUENCE:").append(firstCc).append('\n');
            m.append(body);
            if (o.optBoolean("ended", false) || o.optBoolean("endlist", false)) m.append("#EXT-X-ENDLIST\n");
            return m.toString();
        } catch (JSONException | RuntimeException e) {
            return null;
        }
    }
}
