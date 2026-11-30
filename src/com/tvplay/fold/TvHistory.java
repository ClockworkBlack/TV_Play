package com.tvplay.fold;

import android.content.Context;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.Locale;

/**
 * What really happened on your TV, per stream server (host name only) and server family: how often a video from it played, and how
 * often the TV refused it. The server tester counts this in, because nothing predicts the TV better than the TV.
 *
 * Streams sent through the phone ("Through the phone") are counted apart, for the stream's own server: the TV refusing
 * a server by itself says nothing about how it plays through the phone, and the other way round.
 *
 * Kept on the phone with the other Cast settings (at most 80 servers and server families), cleared by "Clear data → Chromecast".
 */
final class TvHistory {
    private TvHistory() {}

    static final String PREF = "tv.hist";
    static final int MAX = 80;
    /** Keys of plays through the phone start with this. */
    static final String PHONE = "phone:";

    static String host(String url) {
        String h = url == null ? null : Uri.parse(url).getHost();
        return h == null ? null : h.toLowerCase(Locale.ROOT);
    }

    /** Shared names where the part before them belongs to unrelated people (dynamic DNS, hosting, big CDNs). */
    private static final String[] SHARED = {"sytes.net", "ddns.net", "no-ip.org", "no-ip.biz", "hopto.org", "zapto.org",
            "duckdns.org", "info.pl", "com.pl", "net.pl", "github.io", "pages.dev", "workers.dev", "r2.dev", "netlify.app",
            "vercel.app", "herokuapp.com", "appspot.com", "web.app", "firebaseapp.com", "cloudfront.net", "akamaized.net",
            "b-cdn.net", "azureedge.net", "fastly.net", "blogspot.com", "co.uk", "com.au", "com.br", "co.in"};

    /**
     * The server family a host belongs to: its numbered or edge parts dropped (prod-e3.example.st → example.st), so a
     * refusal on one edge server counts for the next one the site hands out. Null if the host is its own family.
     */
    static String group(String host) {
        if (host == null) return null;
        String[] p = host.split("\\.");
        if (p.length < 3 || host.matches("[0-9.]+")) return null;
        String rest = host.substring(host.indexOf('.') + 1);
        for (String sh : SHARED) if (rest.equals(sh)) return null;
        return "~" + rest;
    }

    static void played(Context c, String url) { bump(c, url, 0, null); }

    static void failed(Context c, String url, String why) { bump(c, url, 1, why); }

    /**
     * {played, refused, from} for [url]'s server: its own record if it has one (from 0), else its server family's
     * (from 1). Sent to the TV by itself (not through the phone).
     */
    static int[] of(Context c, String url) { return of(c, url, ""); }

    /** The same, for [url]'s server's streams sent through the phone. */
    static int[] ofPhone(Context c, String url) { return of(c, url, PHONE); }

    private static int[] of(Context c, String url, String prefix) {
        String h = host(url);
        if (c == null || h == null) return new int[]{0, 0, 0};
        try {
            JSONObject o = load(c);
            JSONArray a = o.optJSONArray(prefix + h);
            if (a != null && (a.optInt(0) > 0 || a.optInt(1) > 0)) return new int[]{a.optInt(0), a.optInt(1), 0};
            String g = group(h);
            JSONArray b = g == null ? null : o.optJSONArray(prefix + g);
            return b == null ? new int[]{0, 0, 0} : new int[]{b.optInt(0), b.optInt(1), 1};
        } catch (RuntimeException e) {
            return new int[]{0, 0, 0};
        }
    }

    /** The TV refused [url]'s server (or its family) at least [times] times and never played it. */
    static boolean refusedOnly(Context c, String url, int times) {
        int[] h = of(c, url);
        return h[0] == 0 && h[1] >= times;
    }

    private static synchronized void bump(Context c, String url, int which, String why) {
        String prefix = "";
        if (TvRelay.isRelay(url)) {
            // Through the phone: counted for the stream's own server, apart from what the TV did with it by itself.
            url = TvRelay.original(url);
            prefix = PHONE;
        } else if (TvRelay.looksLikeRelay(url)) {
            return; // a relay address from before: whose stream it was isn't known any more
        }
        String h = host(url);
        if (c == null || h == null) return;
        try {
            JSONObject o = load(c);
            JSONArray a = add(o, prefix + h, which);
            String g = group(h);
            if (g != null) add(o, prefix + g, which);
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
            JSONArray ga = g == null ? null : o.optJSONArray(prefix + g);
            TvLog.i("tvhistory", h + (prefix.isEmpty() ? "" : " through the phone") + ": "
                    + (which == 0 ? "played" : "refused" + (why == null ? "" : " (" + why + ")"))
                    + " · now played " + a.optInt(0) + "×, refused " + a.optInt(1) + "×"
                    + (ga == null ? "" : " · all of " + g.substring(1) + ": played " + ga.optInt(0) + "×, refused " + ga.optInt(1) + "×"));
        } catch (JSONException ignored) {
        }
    }

    private static JSONArray add(JSONObject o, String key, int which) throws JSONException {
        JSONArray a = o.optJSONArray(key);
        if (a == null) a = new JSONArray().put(0).put(0).put(0L);
        a.put(which, a.optInt(which) + 1);
        a.put(2, System.currentTimeMillis());
        o.put(key, a);
        return a;
    }

    private static JSONObject load(Context c) {
        JSONObject o;
        try { o = new JSONObject(Prefs.sp(c).getString(PREF, "{}")); } catch (JSONException e) { o = new JSONObject(); }
        // Before 4.12 a cast from the browser screens went through the phone without the player's headers, so its
        // refusals were the phone's, not the TV's: those records are dropped once.
        if (!Prefs.sp(c).getBoolean(PREF + ".v412", false)) {
            java.util.List<String> drop = new java.util.ArrayList<>();
            for (Iterator<String> it = o.keys(); it.hasNext(); ) { String k = it.next(); if (k.startsWith(PHONE)) drop.add(k); }
            for (String k : drop) o.remove(k);
            Prefs.sp(c).edit().putString(PREF, o.toString()).putBoolean(PREF + ".v412", true).apply();
        }
        // Before 4.20 the phone couldn't decode video hidden in pictures' pixels, so the TV refused those streams
        // through the phone for the phone's fault: refusal-only records through the phone are dropped once.
        if (!Prefs.sp(c).getBoolean(PREF + ".v420", false)) {
            java.util.List<String> drop = new java.util.ArrayList<>();
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                JSONArray a = o.optJSONArray(k);
                if (k.startsWith(PHONE) && a != null && a.optInt(0) == 0) drop.add(k);
            }
            for (String k : drop) o.remove(k);
            Prefs.sp(c).edit().putString(PREF, o.toString()).putBoolean(PREF + ".v420", true).apply();
        }
        return o;
    }

    static void clear(Context c) { Prefs.sp(c).edit().remove(PREF).apply(); }
}
