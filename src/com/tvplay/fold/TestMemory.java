package com.tvplay.fold;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * What the server tester found in the last minutes, per page and server: a few numbers of each test (pieces tried,
 * how many were trouble, whether it kept up), and which server was picked. A test times only a handful of pieces, so
 * testing again adds to what's known instead of starting over, and two servers within a few points of each other
 * don't swap places from one test to the next.
 *
 * No addresses are kept: pages and stream servers appear as short one-way fingerprints only. Tests older than
 * KEEP_MS are forgotten; at most RUNS tests a server, MAX_PAGES pages. Kept with the Cast settings, cleared by
 * "Clear data → Chromecast".
 */
final class TestMemory {
    private TestMemory() {}

    static final String PREF = "test.mem";
    static final long KEEP_MS = 30 * 60 * 1000;
    static final int RUNS = 3, MAX_PAGES = 40;

    /** A short one-way fingerprint of [s] (an address isn't kept, and can't be read back from this). */
    static String mark(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 6; i++) b.append(String.format("%02x", d[i]));
            return b.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /** The page without what changes from visit to visit (query, fragment). */
    private static String page(String pageUrl) {
        if (pageUrl == null) return null;
        int q = pageUrl.indexOf('?'), f = pageUrl.indexOf('#');
        int cut = q < 0 ? f : f < 0 ? q : Math.min(q, f);
        return mark(cut < 0 ? pageUrl : pageUrl.substring(0, cut));
    }

    /** Whose stream it is: its server family (edge servers of one site count as one), else its host. */
    private static String site(String streamUrl) {
        String h = TvHistory.host(streamUrl);
        if (h == null) return null;
        String g = TvHistory.group(h);
        return mark(g == null ? h : g);
    }

    /**
     * The tests of [label] on [pageUrl] in the last KEEP_MS, newest first; none if its video now comes from another
     * site than then (the button leads somewhere else: what was measured isn't this).
     */
    static List<StreamProbe.Earlier> earlier(Context c, String pageUrl, String label, String streamUrl) {
        List<StreamProbe.Earlier> out = new ArrayList<>();
        String pk = page(pageUrl), site = site(streamUrl);
        if (c == null || pk == null || site == null || label == null) return out;
        JSONObject pg = load(c).optJSONObject(pk);
        JSONObject servers = pg == null ? null : pg.optJSONObject("s");
        JSONArray runs = servers == null ? null : servers.optJSONArray(label);
        if (runs == null) return out;
        long now = System.currentTimeMillis();
        for (int i = 0; i < runs.length() && out.size() < RUNS; i++) {
            JSONObject o = runs.optJSONObject(i);
            if (o == null || !site.equals(o.optString("site"))) break;
            long age = now - o.optLong("at");
            if (age < 0 || age > KEEP_MS) break;
            StreamProbe.Earlier e = new StreamProbe.Earlier();
            e.pieces = o.optInt("n");
            e.troubles = o.optInt("t");
            e.consistency = o.optInt("c");
            e.slow = o.optBoolean("slow");
            e.corsChecked = o.has("cors");
            e.corsOk = o.optBoolean("cors");
            if (e.pieces > 0) out.add(e);
        }
        return out;
    }

    /** Keeps what this test found ([streams]: each server's video address, only to tell whose it is), and its pick. */
    static synchronized void note(Context c, String pageUrl, Map<String, StreamProbe.Result> results, Map<String, String> streams, String best) {
        String pk = page(pageUrl);
        if (c == null || pk == null) return;
        try {
            JSONObject all = load(c);
            long now = System.currentTimeMillis();
            JSONObject pg = all.optJSONObject(pk);
            if (pg == null) pg = new JSONObject();
            JSONObject servers = pg.optJSONObject("s");
            if (servers == null) servers = new JSONObject();
            for (Map.Entry<String, StreamProbe.Result> en : results.entrySet()) {
                StreamProbe.Result r = en.getValue();
                String site = site(streams == null ? null : streams.get(en.getKey()));
                if (r == null || !r.ok || site == null) continue;
                StreamProbe.Earlier e = r.snapshot();
                JSONObject o = new JSONObject().put("at", now).put("site", site).put("n", e.pieces).put("t", e.troubles)
                        .put("c", e.consistency);
                if (e.slow) o.put("slow", true);
                if (e.corsChecked) o.put("cors", e.corsOk);
                JSONArray runs = new JSONArray().put(o);
                JSONArray old = servers.optJSONArray(en.getKey());
                for (int i = 0; old != null && i < old.length() && runs.length() < RUNS; i++) {
                    JSONObject x = old.optJSONObject(i);
                    if (x != null && now - x.optLong("at") <= KEEP_MS) runs.put(x);
                }
                servers.put(en.getKey(), runs);
            }
            pg.put("s", servers).put("at", now);
            if (best != null) pg.put("best", best); else pg.remove("best");
            all.put(pk, pg);
            // Forget pages not tested for a while, then the oldest beyond MAX_PAGES.
            List<String> drop = new ArrayList<>();
            for (Iterator<String> it = all.keys(); it.hasNext(); ) {
                String k = it.next();
                JSONObject x = all.optJSONObject(k);
                if (x == null || now - x.optLong("at") > KEEP_MS) drop.add(k);
            }
            for (String k : drop) all.remove(k);
            while (all.length() > MAX_PAGES) {
                String oldest = null;
                long t = Long.MAX_VALUE;
                for (Iterator<String> it = all.keys(); it.hasNext(); ) {
                    String k = it.next();
                    long kt = all.optJSONObject(k).optLong("at");
                    if (kt < t) { t = kt; oldest = k; }
                }
                if (oldest == null) break;
                all.remove(oldest);
            }
            Prefs.sp(c).edit().putString(PREF, all.toString()).apply();
        } catch (JSONException ignored) {
        }
    }

    /** The server the last test of [pageUrl] picked (in the last KEEP_MS), or null. */
    static String best(Context c, String pageUrl) {
        String pk = page(pageUrl);
        if (c == null || pk == null) return null;
        JSONObject pg = load(c).optJSONObject(pk);
        if (pg == null || System.currentTimeMillis() - pg.optLong("at") > KEEP_MS) return null;
        String b = pg.optString("best", "");
        return b.isEmpty() ? null : b;
    }

    private static JSONObject load(Context c) {
        try { return new JSONObject(Prefs.sp(c).getString(PREF, "{}")); } catch (JSONException e) { return new JSONObject(); }
    }

    static void clear(Context c) { if (c != null) Prefs.sp(c).edit().remove(PREF).apply(); }
}
