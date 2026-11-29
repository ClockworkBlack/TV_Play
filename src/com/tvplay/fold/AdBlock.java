package com.tvplay.fold;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Ad blocker for the TV Browser. Three layers, all checked in microseconds:
 *
 * 1. Ad & tracker hosts: StevenBlack/hosts (MIT), exact host match.
 * 2. Pop-up / pop-under ad domains: HaGeZi "Pop-Up Ads" (GPL-3.0), matches the domain and all subdomains,
 *    plus a short built-in list of ad networks.
 * 3. Learned sites: when a page throws a pop-up or a forced redirect at you, the site it tried to send
 *    you to is added automatically, so its ads are blocked from then on, on every site.
 *
 * Both lists ship inside the app. They are only updated when you tap "Update block list"; never on their own.
 */
final class AdBlock {
    private AdBlock() {}

    /** Bundled file, where "Update block list" downloads it from, and whether entries cover subdomains. */
    private static final String[][] SOURCES = {
            {"adhosts.txt", "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts", "exact"},
            {"popuphosts.txt", "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/popupads-onlydomains.txt", "wildcard"},
    };

    /** Ad, pop-under and tracker networks; also block their subdomains. */
    private static final String[] NETWORKS = {
            "doubleclick.net", "googlesyndication.com", "googleadservices.com", "googletagservices.com",
            "google-analytics.com", "googletagmanager.com", "adservice.google.com", "2mdn.net", "admob.com",
            "adnxs.com", "adsrvr.org", "criteo.com", "criteo.net", "rubiconproject.com", "pubmatic.com",
            "openx.net", "casalemedia.com", "taboola.com", "outbrain.com", "mgid.com", "revcontent.com",
            "amazon-adsystem.com", "moatads.com", "scorecardresearch.com", "quantserve.com", "adform.net",
            "smartadserver.com", "yieldmo.com", "sharethrough.com", "teads.tv", "media.net", "zedo.com",
            "popads.net", "popcash.net", "popmyads.com", "propellerads.com", "propellerclick.com",
            "propu.sh", "onclickads.net", "onclkds.com", "onclasrv.com", "adsterra.com", "adsterratech.com",
            "exoclick.com", "exosrv.com", "exdynsrv.com", "juicyads.com", "trafficjunky.net", "trafficjunky.com",
            "hilltopads.net", "hilltopads.com", "clickadu.com", "clickadilla.com", "adcash.com", "admaven.com",
            "ad-maven.com", "monetag.com", "richads.com", "richpush.co", "evadav.com", "galaksion.com",
            "a-ads.com", "adspyglass.com", "bidvertiser.com", "trafficstars.com", "tsyndicate.com",
            "pushwoosh.com", "pushengage.com", "push.house", "notix.io", "roller-ads.com", "rollerads.com",
            "coinzilla.com", "coinzillatag.com", "bitmedia.io", "adskeeper.com", "adskeeper.co.uk",
            "histats.com", "statcounter.com", "mc.yandex.ru", "hotjar.com",
            "dtscout.com", "dtscdn.com", "acint.net", "acscdn.com", "betteradsystem.com", "whos.amung.us",
            "aclib.net", "tapioni.com", "highperformanceformat.com", "effectivegatecpm.com",
            "profitabledisplaynetwork.com", "profitablegatecpm.com", "displaycontentnetwork.com",
            "highrevenuegate.com", "toprevenuegate.com", "alternativecpmgate.com", "creativedisplayformat.com",
    };

    /** Never learned or blocked by mistake: the web would break without these. */
    private static final Set<String> NEVER = new java.util.HashSet<>(Arrays.asList(
            "google.com", "youtube.com", "youtu.be", "googleapis.com", "gstatic.com", "googlevideo.com", "ytimg.com",
            "cloudflare.com", "cloudflare.net", "jsdelivr.net", "unpkg.com", "jquery.com", "bootstrapcdn.com",
            "cloudfront.net", "amazonaws.com", "akamaihd.net", "akamaized.net", "fastly.net", "jwplayer.com",
            "jwpcdn.com", "github.com", "githubusercontent.com", "microsoft.com", "apple.com", "facebook.com",
            "instagram.com", "x.com", "twitter.com", "reddit.com", "discord.com", "discord.gg", "twitch.tv",
            "espn.com", "netflix.com", "hulu.com", "disneyplus.com", "max.com", "paramountplus.com", "peacocktv.com",
            "amazon.com", "primevideo.com", "wikipedia.org", "samsung.com", "recaptcha.net", "hcaptcha.com"));

    private static volatile long[] exact = new long[0];
    private static volatile long[] wild = new long[0];
    private static final long[] networks;
    private static final Set<String> learned = ConcurrentHashMap.newKeySet();
    private static volatile boolean loaded, loading, updating;
    static final AtomicInteger blocked = new AtomicInteger();
    static final AtomicInteger learnedNow = new AtomicInteger();

    static {
        long[] n = new long[NETWORKS.length];
        for (int i = 0; i < n.length; i++) n[i] = hash(NETWORKS[i]);
        Arrays.sort(n);
        networks = n;
    }

    /** FNV-1a 64-bit. */
    static long hash(CharSequence s) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < s.length(); i++) {
            h ^= s.charAt(i);
            h *= 0x100000001b3L;
        }
        return h;
    }

    static int size() { return exact.length + wild.length + NETWORKS.length + learned.size(); }

    static boolean ready() { return loaded; }

    private static SharedPreferences sp(Context c) { return Prefs.sp(c); }

    /**
     * Loads the lists in the background (once): the last ones you downloaded with "Update block list",
     * otherwise the ones bundled with the app. Never downloads anything by itself.
     */
    static void init(final Context ctx) {
        final Context c = ctx.getApplicationContext();
        if (loaded) return;
        if (loading) return;
        loading = true;
        loadLearned(c);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    for (String[] src : SOURCES) {
                        long[] l = null;
                        File f = new File(c.getFilesDir(), src[0]);
                        if (f.length() > 100_000) {
                            try (InputStream in = new FileInputStream(f)) { l = parse(in); } catch (Throwable ignored) {}
                        }
                        if (l == null || l.length < 10_000) {
                            try (InputStream in = c.getAssets().open(src[0])) { l = parse(in); } catch (Throwable ignored) {}
                        }
                        if (l != null) set(src, l);
                    }
                } finally {
                    loaded = true;
                    loading = false;
                }
            }
        }, "tvplay-adblock").start();
    }

    private static void set(String[] src, long[] l) {
        if ("wildcard".equals(src[2])) wild = l; else exact = l;
    }

    static final int MAX_ENTRIES = 2_000_000;

    /** Accepts plain "domain" lines or hosts-file lines ("0.0.0.0 domain"). */
    static long[] parse(InputStream in) throws java.io.IOException {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 1 << 16);
        long[] out = new long[100_000];
        int n = 0;
        String line;
        while ((line = r.readLine()) != null) {
            if (line.isEmpty() || line.charAt(0) == '#' || line.charAt(0) == '!') continue;
            String host = line;
            if (line.startsWith("0.0.0.0 ") || line.startsWith("127.0.0.1 ")) {
                int sp = line.indexOf(' ');
                int end = line.indexOf(' ', sp + 1);
                int hashAt = line.indexOf('#', sp + 1);
                if (hashAt >= 0 && (end < 0 || hashAt < end)) end = hashAt;
                host = (end < 0 ? line.substring(sp + 1) : line.substring(sp + 1, end)).trim();
            } else {
                host = line.trim();
                if (host.startsWith("*.")) host = host.substring(2);
                if (host.indexOf(' ') >= 0 || host.indexOf('/') >= 0) continue;
            }
            if (host.indexOf('.') < 0 || host.equals("0.0.0.0") || host.startsWith("localhost")) continue;
            if (n == MAX_ENTRIES) break; // a list this big isn't a real blocklist; don't run out of memory
            if (n == out.length) out = Arrays.copyOf(out, Math.min(n * 2, MAX_ENTRIES));
            out[n++] = hash(host.toLowerCase(Locale.ROOT));
        }
        out = Arrays.copyOf(out, n);
        Arrays.sort(out);
        return out;
    }

    /** Is this host an ad/tracker/pop-up host? Safe to call from any thread. */
    static boolean isAdHost(String host) {
        if (host == null || host.isEmpty()) return false;
        String h = host.toLowerCase(Locale.ROOT);
        if (NEVER.contains(site(h))) return false;
        if (Arrays.binarySearch(exact, hash(h)) >= 0) return true;
        // Domain lists: check the host and each parent (a.b.popads.net -> b.popads.net -> popads.net).
        String s = h;
        while (true) {
            long x = hash(s);
            if (Arrays.binarySearch(wild, x) >= 0 || Arrays.binarySearch(networks, x) >= 0 || learned.contains(s)) return true;
            int dot = s.indexOf('.');
            if (dot < 0 || s.indexOf('.', dot + 1) < 0) return false;
            s = s.substring(dot + 1);
        }
    }

    // ------------------------------------------------------------------ learning

    private static void loadLearned(Context c) {
        learned.clear();
        try {
            JSONArray a = new JSONArray(sp(c).getString("ad.learned", "[]"));
            for (int i = 0; i < a.length(); i++) learned.add(a.getString(i));
        } catch (Throwable ignored) {
        }
    }

    private static void saveLearned(Context c) {
        List<String> l = new ArrayList<>(learned);
        Collections.sort(l);
        sp(c).edit().putString("ad.learned", new JSONArray(l).toString()).apply();
    }

    /**
     * Remember [host]'s site as an ad site. Only called when that site tried to open a pop-up or take
     * over the page without you clicking a link to it. Returns true if it was new.
     */
    static boolean learn(Context c, String host, String pageSite) {
        if (host == null) return false;
        String s = site(host);
        if (s.isEmpty() || s.indexOf('.') < 0 || s.equals(pageSite) || NEVER.contains(s) || s.matches("[0-9.]+")) return false;
        if (learned.size() >= 3000 || !learned.add(s)) return false;
        learnedNow.incrementAndGet();
        saveLearned(c.getApplicationContext());
        return true;
    }

    /** "That wasn't an ad": forget it. */
    static void unlearn(Context c, String host) {
        if (host != null && learned.remove(site(host))) saveLearned(c.getApplicationContext());
    }

    static void clearLearned(Context c) {
        learned.clear();
        saveLearned(c.getApplicationContext());
    }

    static int learnedCount() { return learned.size(); }

    static List<String> learnedList() {
        List<String> l = new ArrayList<>(learned);
        Collections.sort(l);
        return l;
    }

    /** Block a site by hand (from "Block more ads on this page"). */
    static void block(Context c, String site) {
        if (site == null || NEVER.contains(site)) return;
        if (learned.add(site)) saveLearned(c.getApplicationContext());
    }

    static boolean isSafeSite(String site) { return NEVER.contains(site); }

    // ------------------------------------------------------------------ sites

    private static final String[] TWO_PART_TLDS = {"co.uk", "com.au", "co.jp", "com.br", "co.nz", "co.in",
            "com.mx", "co.za", "com.tr", "com.ar", "org.uk", "ac.uk", "gov.uk", "com.sg", "com.hk", "co.kr"};

    /** The "site" a host belongs to, e.g. m.youtube.com -> youtube.com. Good enough to tell sites apart. */
    static String site(String host) {
        if (host == null) return "";
        String h = host.toLowerCase(Locale.ROOT);
        if (h.startsWith("www.")) h = h.substring(4);
        String[] p = h.split("\\.");
        if (p.length <= 2) return h;
        if (h.matches("[0-9.]+")) return h; // IP address
        String last2 = p[p.length - 2] + "." + p[p.length - 1];
        for (String t : TWO_PART_TLDS) if (t.equals(last2)) return p[p.length - 3] + "." + last2;
        return last2;
    }

    static boolean sameSite(String a, String b) {
        return a != null && b != null && site(a).equals(site(b));
    }

    // ------------------------------------------------------------------ updates

    interface Done { void done(boolean ok, int count); }

    static long lastUpdate(Context c) { return sp(c).getLong("ad.updated", 0L); }

    /** True while a download you started is running. */
    static boolean isUpdating() { return updating; }

    /** Downloads the newest lists. Only called when you tap "Update block list". [cb] (may be null) runs on the main thread. */
    static void update(final Context ctx, final Done cb) {
        final Context c = ctx.getApplicationContext();
        final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        if (updating) {
            if (cb != null) main.post(new Runnable() { @Override public void run() { cb.done(false, size()); } });
            return;
        }
        updating = true;
        new Thread(new Runnable() {
            @Override public void run() {
                int ok = 0;
                for (String[] src : SOURCES) if (download(c, src)) ok++;
                if (ok > 0) sp(c).edit().putLong("ad.updated", System.currentTimeMillis()).apply();
                updating = false;
                final boolean fok = ok == SOURCES.length;
                main.post(new Runnable() { @Override public void run() { if (cb != null) cb.done(fok, size()); } });
            }
        }, "tvplay-adblock-update").start();
    }

    /**
     * Sent instead of Android's default User-Agent, which names the phone model and its exact Android build
     * ("Dalvik/2.1.0 (Linux; U; Android 14; SM-F946B Build/...)"). Every TV Play looks the same to GitHub.
     */
    static final String USER_AGENT = "TVPlay";
    /** A download bigger than this isn't a real blocklist: it's refused, not cut short and used. */
    static final long MAX_BYTES = 40_000_000;

    /** The connection "Update block list" uses (not connected yet). */
    static HttpURLConnection connection(String url) throws java.io.IOException {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(15000);
        con.setReadTimeout(30000);
        con.setUseCaches(false);
        con.setRequestProperty("User-Agent", USER_AGENT);
        return con;
    }

    /** Copies [in] to [out]; false (stop) as soon as it's more than [max] bytes. */
    static boolean copyAtMost(InputStream in, OutputStream out, long max) throws java.io.IOException {
        byte[] buf = new byte[1 << 16];
        long total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > max) return false;
            out.write(buf, 0, n);
        }
        return true;
    }

    private static boolean download(Context c, String[] src) {
        File tmp = new File(c.getFilesDir(), src[0] + ".tmp");
        HttpURLConnection con = null;
        try {
            con = connection(src[1]);
            if (con.getResponseCode() != 200) return false;
            try (InputStream in = con.getInputStream(); OutputStream out = new FileOutputStream(tmp)) {
                if (!copyAtMost(in, out, MAX_BYTES)) return false; // keep the old list
            }
            long[] l;
            try (InputStream in = new FileInputStream(tmp)) { l = parse(in); }
            if (l.length < 10_000) return false; // doesn't look like a real list; keep the old one
            File f = new File(c.getFilesDir(), src[0]);
            if (!(tmp.renameTo(f) || (f.delete() && tmp.renameTo(f)))) return false;
            set(src, l);
            loaded = true;
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (con != null) con.disconnect();
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    /**
     * Hides the usual ad boxes on a page and removes "allow notifications" nags.
     * Deliberately conservative so it doesn't break normal pages.
     */
    static final String COSMETIC_JS = "(function(){if(window.__tvpAd)return;window.__tvpAd=1;"
            + "var css='ins.adsbygoogle,[id^=\"google_ads_\"],[id^=\"div-gpt-ad\"],[id^=\"taboola-\"],[class^=\"taboola\"],"
            + ".OUTBRAIN,[data-ad-slot],[data-ad-client],iframe[src*=\"doubleclick.net\"],iframe[src*=\"googlesyndication\"],"
            + "iframe[id^=\"aswift_\"],[id^=\"adngin-\"],.ad-banner,.adsbox,.ad-container,.ad-wrapper,.ad-slot,.adslot,"
            + "#ad-banner,#ads-banner,[class*=\"sponsored-ad\"]{display:none!important;visibility:hidden!important;height:0!important;}';"
            + "var s=document.createElement('style');s.textContent=css;(document.head||document.documentElement).appendChild(s);"
            + "try{if(window.Notification){Notification.requestPermission=function(){return Promise.resolve('denied');};}}catch(e){}"
            + "})()";
}
