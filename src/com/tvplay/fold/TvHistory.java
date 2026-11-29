package com.tvplay.fold;

import android.content.Context;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.Locale;

/**
 * What really happened on your TV, per stream server (host name only): how often a video from it played, and how
 * often the TV refused it. The server tester counts this in, because nothing predicts the TV better than the TV.
 *
 * Kept on the phone with the other Cast settings (at most 40 servers), cleared by "Clear data → Chromecast".
 */
final class TvHistory {
    private TvHistory() {}

    static final String PREF = "tv.hist";
    static final int MAX = 40;

    static String host(String url) {
        String h = url == null ? null : Uri.parse(url).getHost();
        return h == null ? null : h.toLowerCase(Locale.ROOT);
    }

    static void played(Context c, String url) { bump(c, url, 0, null); }

    static void failed(Context c, String url, String why) { bump(c, url, 1, why); }

    /** {played, refused} for [url]'s server. */
    static int[] of(Context c, String url) {
        String h = host(url);
        if (c == null || h == null) return new int[]{0, 0};
        try {
            JSONArray a = load(c).optJSONArray(h);
            return a == null ? new int[]{0, 0} : new int[]{a.optInt(0), a.optInt(1)};
        } catch (RuntimeException e) {
            return new int[]{0, 0};
        }
    }

    private static synchronized void bump(Context c, String url, int which, String why) {
        String h = host(url);
        if (c == null || h == null) return;
        try {
            JSONObject o = load(c);
            JSONArray a = o.optJSONArray(h);
            if (a == null) a = new JSONArray().put(0).put(0).put(0L);
            a.put(which, a.optInt(which) + 1);
            a.put(2, System.currentTimeMillis());
            o.put(h, a);
            while (o.length() > MAX) {
                String oldest = null;
                long t = Long.MAX_VALUE;
                for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                    String k = it.next();
                    long kt = o.optJSONArray(k) == null ? 0 : o.optJSONArray(k).optLong(2);
                    if (kt < t) { t = kt; oldest = k; }
                }
                if (oldest == null) break;
                o.remove(oldest);
            }
            Prefs.sp(c).edit().putString(PREF, o.toString()).apply();
            TvLog.i("tvhistory", h + ": " + (which == 0 ? "played" : "refused" + (why == null ? "" : " (" + why + ")"))
                    + " · now played " + a.optInt(0) + "×, refused " + a.optInt(1) + "×");
        } catch (JSONException ignored) {
        }
    }

    private static JSONObject load(Context c) {
        try { return new JSONObject(Prefs.sp(c).getString(PREF, "{}")); } catch (JSONException e) { return new JSONObject(); }
    }

    static void clear(Context c) { Prefs.sp(c).edit().remove(PREF).apply(); }
}
