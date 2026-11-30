package com.tvplay.fold;

import android.annotation.SuppressLint;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A page you don't see: loads a channel's website behind the channel screen, picks its server, starts its video
 * and catches the video's address, so the TV can switch channel without the website taking over the phone.
 *
 * The video's playlist loads (so the page's player keeps working), but its pieces of video and audio never do, so
 * this hidden copy makes no sound and uses almost no data. It also lists a page's servers, tests them, and lists its links (to find
 * channels). Ads are blocked, pop-ups never open, and the page can't leave its site on its own.
 */
final class StreamFinder implements Servers.Page {
    static final long FIND_TIMEOUT_MS = 25000, SERVERS_TIMEOUT_MS = 12000, LINKS_TIMEOUT_MS = 15000, PICK_DELAY_MS = 900;
    static final long[] SERVER_LOOKS = {1200, 4000, 8000};
    static final long[] PLAY_TRIES = {2000, 5000, 9000, 14000};

    interface FindListener {
        void status(String text);
        void found(CastMedia.Found f, List<Servers.Server> servers);
        void failed(String why);
    }

    interface ServersListener { void servers(List<Servers.Server> servers); }

    interface LinksListener { void links(List<String[]> titleAndUrl); }

    private final android.content.Context a;
    private final FrameLayout box;
    private final Handler h = new Handler(Looper.getMainLooper());
    WebView web;
    private String target, targetSite = "";
    private final List<String> allowedNav = new CopyOnWriteArrayList<>();
    final List<CastMedia.Found> media = new CopyOnWriteArrayList<>();
    volatile String lastStream;
    volatile long lastStreamAt;
    volatile java.util.Map<String, String> lastStreamHeaders;
    List<Servers.Server> servers = new ArrayList<>();
    /** What it's doing: 0 nothing, 1 finding a stream, 2 listing servers, 3 testing, 4 listing links. */
    int mode;
    private int generation;
    private FindListener findListener;
    private String wantServer;
    private boolean serverApplied, delivered;

    StreamFinder(android.content.Context a, FrameLayout box) {
        this.a = a;
        this.box = box;
        watchServiceWorkers();
    }

    private static volatile boolean swWatched;

    /**
     * Requests a page's service worker makes never reach shouldInterceptRequest; this notes the video-like ones for
     * the server tester's log (so "no video started" can say a worker fetched the stream). Changes nothing.
     */
    static void watchServiceWorkers() {
        if (swWatched) return;
        swWatched = true;
        try {
            android.webkit.ServiceWorkerController.getInstance().setServiceWorkerClient(new android.webkit.ServiceWorkerClient() {
                @Override public WebResourceResponse shouldInterceptRequest(WebResourceRequest r) {
                    Uri u = r.getUrl();
                    if (CastMedia.classify(u) != null || Servers.videoish(u)) Servers.noteCheck(u, "fetched by the page's service worker");
                    return null;
                }
            });
        } catch (RuntimeException ignored) {
        }
    }

    boolean busy() { return mode != 0; }

    // ------------------------------------------------------------------ jobs

    /** Finds the video of [url] (on [server] if the page has it). */
    void find(String url, String server, FindListener l) {
        start(url, 1);
        findListener = l;
        wantServer = server;
        final int g = generation;
        l.status("Opening the channel…");
        for (long t : PLAY_TRIES) h.postDelayed(new Runnable() { @Override public void run() { if (g == generation && mode == 1 && media.isEmpty()) startVideo(); } }, t);
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (g != generation || mode != 1 || delivered) return;
                if (!media.isEmpty()) { deliver(); return; }
                TvLog.w("finder", "no video after " + FIND_TIMEOUT_MS / 1000 + " s on " + TvLog.url(target) + "; servers " + Servers.labels(servers));
                FindListener fl = findListener;
                stop();
                fl.failed("No video started on the page within " + FIND_TIMEOUT_MS / 1000 + " seconds.");
            }
        }, FIND_TIMEOUT_MS);
    }

    /** Lists [url]'s servers (empty if it has none, or none show up within a few seconds). */
    void listServers(String url, final ServersListener l) {
        start(url, 2);
        final int g = generation;
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (g != generation || mode != 2) return;
                List<Servers.Server> s = new ArrayList<>(servers);
                stop();
                l.servers(s);
            }
        }, SERVERS_TIMEOUT_MS);
    }

    /** Tests [url]'s servers; [l] gets progress and results. */
    void testServers(String url, final Servers.Progress l) {
        start(url, 3);
        final int g = generation;
        final long began = SystemClock.uptimeMillis();
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (g != generation || mode != 3 || currentTest != null) return;
                long waited = SystemClock.uptimeMillis() - began;
                // Start as soon as the servers are there and the page's own video has shown up (or clearly won't).
                boolean ready = servers.size() >= 2 && (lastStream != null || waited >= TEST_START_MAX_MS);
                if (!ready && waited < SERVER_LOOKS[SERVER_LOOKS.length - 1] + 500) { h.postDelayed(this, 300); return; }
                if (servers.size() < 2) {
                    stop();
                    l.done(new java.util.LinkedHashMap<String, StreamProbe.Result>(), new ArrayList<String>());
                    return;
                }
                currentTest = Servers.test(StreamFinder.this, new ArrayList<>(servers), new Servers.Progress() {
                    @Override public void step(String label, int i, int count) { l.step(label, i, count); }
                    @Override public void done(java.util.Map<String, StreamProbe.Result> r, List<String> ranked) { stop(); l.done(r, ranked); }
                });
            }
        }, 1500);
    }

    /** How long a test waits for the page's own video before starting anyway. */
    static final long TEST_START_MAX_MS = 5000;

    Servers.Test currentTest;

    /** The links on [url] that look like streams or games (best first), for picking channels. */
    void listLinks(String url, final LinksListener l) {
        start(url, 4);
        final int g = generation;
        final Runnable read = new Runnable() {
            @Override public void run() {
                if (g != generation || mode != 4 || web == null) return;
                web.evaluateJavascript(LINKS_JS, new ValueCallback<String>() {
                    @Override public void onReceiveValue(String r) {
                        if (g != generation || mode != 4) return;
                        List<String[]> out = parseLinks(r, target);
                        stop();
                        TvLog.i("finder", "links on " + TvLog.url(target) + ": " + out.size());
                        l.links(out);
                    }
                });
            }
        };
        h.postDelayed(read, 3500); // after the page's scripts filled in their lists
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (g != generation || mode != 4) return;
                stop();
                l.links(new ArrayList<String[]>());
            }
        }, LINKS_TIMEOUT_MS);
    }

    /** Stops whatever it's doing and unloads the page. */
    void stop() {
        generation++;
        mode = 0;
        if (currentTest != null) { currentTest.stop(); currentTest = null; }
        h.removeCallbacksAndMessages(null);
        if (web != null) {
            WebView w = web;
            web = null;
            w.stopLoading();
            box.removeView(w);
            w.destroy();
        }
    }

    // ------------------------------------------------------------------ the hidden page

    private void start(String url, int m) {
        stop();
        generation++;
        mode = m;
        target = url;
        targetSite = siteOf(url);
        allowedNav.clear();
        media.clear();
        servers = new ArrayList<>();
        lastStream = null;
        lastStreamAt = 0;
        serverApplied = false;
        delivered = false;
        sniffs.set(0);
        silenced.set(0);
        web = newWebView();
        box.addView(web, 0, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        sizeOffscreen();
        TvLog.i("finder", (m == 1 ? "find" : m == 2 ? "servers" : m == 3 ? "test" : "links") + " " + TvLog.url(url));
        web.loadUrl(url);
    }

    /** Out of sight (no screen), the page still gets a TV-sized viewport, or lazy frames never load. */
    void sizeOffscreen() {
        if (box.isAttachedToWindow()) return;
        box.measure(View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY));
        box.layout(0, 0, 1280, 720);
    }

    static String siteOf(String url) {
        String host = url == null ? null : Uri.parse(url).getHost();
        return host == null ? "" : AdBlock.site(host);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private WebView newWebView() {
        final int g = generation;
        WebView w = new WebView(a);
        w.setTag("finder:web");
        w.setBackgroundColor(Color.BLACK);
        // It works out of sight, also while TV Play is in the background (server tests): keep its page running.
        try {
            w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
            w.onResume();
            w.resumeTimers();
        } catch (RuntimeException ignored) {}
        WebSettings ws = w.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        userAgent = ws.getUserAgentString();
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        ws.setSafeBrowsingEnabled(true);
        ws.setGeolocationEnabled(false);
        ws.setSupportMultipleWindows(true); // so pop-ups come to onCreateWindow, which refuses them
        ws.setJavaScriptCanOpenWindowsAutomatically(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, Prefs.thirdPartyCookies(a));
        w.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onCreateWindow(WebView v, boolean dialog, boolean user, Message m) { return false; }
        });
        w.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                String scheme = u.getScheme();
                if (!("http".equals(scheme) || "https".equals(scheme))) return true;
                if (!r.isForMainFrame() || u.getHost() == null) return false;
                if (AdBlock.isAdHost(u.getHost())) return true;
                // Its own site, a server link we chose, or a redirect on the way: fine. Anywhere else: an ad's trick.
                if (r.isRedirect() || siteOf(u.toString()).equals(targetSite) || allowedNav.contains(u.toString())) return false;
                TvLog.i("finder", "stopped the page leaving for " + TvLog.url(u.toString()));
                return true;
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                // Background thread.
                Uri u = r.getUrl();
                String host = u.getHost();
                if (host != null && !r.isForMainFrame() && AdBlock.isAdHost(host) && !AdBlock.site(host).equals(targetSite)) {
                    if (Servers.videoish(u) || CastMedia.classify(u) != null) Servers.noteCheck(u, "blocked as an ad site");
                    return empty();
                }
                Servers.noteRequest(r);
                final CastMedia.Found f = CastMedia.classify(u);
                if (f != null && (host == null || !AdBlock.isAdHost(host))) {
                    found(f, r, g);
                    // Playlists go through: blocking them kills the page's player, and then its server buttons do
                    // nothing. A whole video file is the sound itself, so that's stopped here.
                    if (CastMedia.MP4.equals(f.type) || CastMedia.WEBM.equals(f.type)) return gone();
                    return null;
                }
                if (r.isForMainFrame()) return null;
                // The pieces of video and audio never load, so the hidden page stays silent and uses almost no
                // data, while its player stays alive (it just keeps retrying) and can switch servers.
                if (isSegment(u)) return gone();
                // Addresses that don't say what they are: look at the content. A playlist is the stream (some sites
                // hide it behind ".../m/<token>"); audio or video is refused, so nothing can play out loud here.
                long sw = Servers.switchedAt;
                if (sw != sniffBudgetAt) { sniffBudgetAt = sw; sniffs.set(0); } // a new server: a new budget
                // Video pieces dressed up as scripts or pictures, from a folder already found to hold video: refused
                // straight away (one check per folder is enough).
                boolean candidate = StreamSniff.candidate(r), dressed = candidate && StreamSniff.looksStatic(u);
                if (dressed && mediaFolders.contains(StreamSniff.folder(u)) && !samePath(u, lastStream)) return gone();
                int n = candidate ? sniffs.incrementAndGet() : 0;
                if (n == MAX_SNIFFS + 1) TvLog.i("finder", "content checks used up (" + MAX_SNIFFS + ") for this server; later unnamed requests aren't looked at");
                if (n > 0 && n <= MAX_SNIFFS) {
                    String[] why = new String[1];
                    String kind = StreamSniff.kind(u.toString(), r.getRequestHeaders(), userAgent, why, Servers.lastFrameUrl);
                    if (kind == null || StreamSniff.OTHER.equals(kind) && Servers.videoish(u)) {
                        Servers.noteCheck(u, kind == null ? "couldn't fetch (" + why[0] + ")" : "not video (" + why[0] + ")");
                    }
                    if (StreamSniff.HLS.equals(kind) || StreamSniff.DASH.equals(kind)) {
                        if (namedPlaylists.add(TvLog.url(u.toString()))) TvLog.i("finder", "a playlist without a playlist address: " + TvLog.url(u.toString()));
                        found(new CastMedia.Found(u.toString(), StreamSniff.castType(kind)), r, g);
                        return null; // the page fetches it itself, as before
                    }
                    if (StreamSniff.MEDIA.equals(kind)) {
                        if (silenced.incrementAndGet() <= 3 || Servers.videoish(u)) Servers.noteCheck(u, "is the video itself, not a playlist (kept silent)");
                        if (dressed) rememberMediaFolder(u);
                        return gone();
                    }
                }
                return null;
            }
            @Override public void onPageFinished(WebView v, String url) {
                if (g != generation) return;
                v.evaluateJavascript("document.querySelectorAll('video,audio').forEach(function(m){m.muted=true;})", null);
                for (long t : SERVER_LOOKS) h.postDelayed(new Runnable() { @Override public void run() { if (g == generation) lookForServers(); } }, t);
            }
            @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                TvLog.w("finder", "the hidden page's renderer stopped");
                if (v == web) {
                    final FindListener fl = mode == 1 ? findListener : null;
                    h.post(new Runnable() { @Override public void run() { stop(); if (fl != null) fl.failed("The page stopped working."); } });
                }
                return true;
            }
        });
        return w;
    }

    /** Playlists found by content already told in the log (a live one is fetched again every few seconds). */
    final java.util.Set<String> namedPlaylists = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /** Checked by content per page load at most (hidden page only). */
    static final int MAX_SNIFFS = 80;
    /** Folders whose "scripts" or "pictures" turned out to be video pieces (hidden page only; the newest 40). */
    final java.util.Set<String> mediaFolders = java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<String>());

    /** [u] is the address [other] (its query aside): a playlist found here, fetched again. */
    static boolean samePath(Uri u, String other) {
        if (other == null) return false;
        Uri o = Uri.parse(other);
        return u.getHost() != null && u.getHost().equals(o.getHost()) && u.getPath() != null && u.getPath().equals(o.getPath());
    }

    private void rememberMediaFolder(Uri u) {
        synchronized (mediaFolders) {
            mediaFolders.add(StreamSniff.folder(u));
            java.util.Iterator<String> it = mediaFolders.iterator();
            while (mediaFolders.size() > 40 && it.hasNext()) { it.next(); it.remove(); }
        }
    }
    private volatile long sniffBudgetAt;
    /** The hidden browser's own User-Agent, sent with content checks (the WebView doesn't report it per request). */
    private volatile String userAgent;
    final java.util.concurrent.atomic.AtomicInteger sniffs = new java.util.concurrent.atomic.AtomicInteger();
    /** Audio/video requests refused by content (they'd have made sound). */
    final java.util.concurrent.atomic.AtomicInteger silenced = new java.util.concurrent.atomic.AtomicInteger();

    /** A stream address seen on the hidden page (background thread). */
    private void found(final CastMedia.Found f, WebResourceRequest r, final int g) {
        if (r.getRequestHeaders() != null) lastStreamHeaders = new java.util.HashMap<>(r.getRequestHeaders());
        Chromecast.noteHeaders(f.url, r.getRequestHeaders());
        lastStream = f.url;
        lastStreamAt = SystemClock.uptimeMillis();
        h.post(new Runnable() { @Override public void run() { if (g == generation) sawMedia(f); } });
    }

    /** Video and audio pieces (not playlists): never needed here; blocking them keeps the hidden page silent. */
    static boolean isSegment(Uri u) {
        String p = u.getPath() == null ? "" : u.getPath().toLowerCase(java.util.Locale.ROOT);
        return p.endsWith(".ts") || p.endsWith(".m4s") || p.endsWith(".aac") || p.endsWith(".m4a") || p.endsWith(".cmfv") || p.endsWith(".cmfa");
    }

    /** "Not found": players treat it as a piece that failed to load and retry, instead of breaking on empty data. */
    private static WebResourceResponse gone() {
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, new ByteArrayInputStream(new byte[0]));
    }

    private static WebResourceResponse empty() {
        return new WebResourceResponse("text/plain", "utf-8", 204, "No Content", null, new ByteArrayInputStream(new byte[0]));
    }

    private void lookForServers() {
        if (web == null) return;
        web.evaluateJavascript(Servers.FIND_JS, new ValueCallback<String>() {
            @Override public void onReceiveValue(String r) { serversFound(Servers.parse(r)); }
        });
    }

    /** Also called by tests. */
    void serversFound(List<Servers.Server> found) {
        if (found.size() < 2) return;
        if (!Servers.labels(found).equals(Servers.labels(servers))) TvLog.i("finder", "servers " + Servers.labels(found));
        servers = new ArrayList<>(found);
        if (mode == 1 && wantServer != null && !serverApplied) {
            for (Servers.Server s : servers) {
                if (!s.label.equals(wantServer)) continue;
                serverApplied = true;
                media.clear(); // the video that counts is this server's
                if (findListener != null) findListener.status("Switching to " + s.label + "…");
                if (s.href != null) allowedNav.add(s.href);
                Servers.select(this, s);
                final int g = generation;
                for (long t : new long[]{1500, 4500}) h.postDelayed(new Runnable() { @Override public void run() { if (g == generation && media.isEmpty()) startVideo(); } }, t);
            }
        }
    }

    /** Also called by tests. */
    void sawMedia(CastMedia.Found f) {
        for (CastMedia.Found o : media) if (o.url.equals(f.url)) return;
        if (!CastMedia.isPart(f, media)) media.add(f);
        if (mode != 1 || delivered) return;
        // Waiting for the saved server's own video: a video from before the switch doesn't count.
        if (wantServer != null && !serverApplied && hasServer(wantServer)) return;
        if (findListener != null) findListener.status("Found the video…");
        final int g = generation;
        h.postDelayed(new Runnable() { @Override public void run() { if (g == generation) deliver(); } }, PICK_DELAY_MS);
    }

    private boolean hasServer(String label) {
        for (Servers.Server s : servers) if (s.label.equals(label)) return true;
        return false;
    }

    private void deliver() {
        if (delivered || mode != 1) return;
        CastMedia.Found f = CastMedia.best(media);
        if (f == null) return;
        delivered = true;
        FindListener l = findListener;
        List<Servers.Server> s = new ArrayList<>(servers);
        TvLog.i("finder", "video " + TvLog.url(f.url) + " (" + f.type + ") on " + TvLog.url(target));
        stop();
        l.found(f, s);
    }

    // ------------------------------------------------------------------ Servers.Page

    @Override public void eval(String js, ValueCallback<String> cb) { if (web != null) { sizeOffscreen(); web.evaluateJavascript(js, cb); } }
    @Override public void open(String url) { if (web != null) { allowedNav.add(url); web.loadUrl(url); } }
    @Override public void reload() {
        if (web == null) return;
        TvLog.i("finder", "loading the page afresh: " + TvLog.url(target));
        sizeOffscreen();
        web.reload();
    }
    @Override public String where() {
        if (web == null) return "";
        return box.isAttachedToWindow() ? "shown in TV Play's screen" : "out of sight, " + web.getWidth() + "x" + web.getHeight() + " px";
    }
    @Override public String lastStream() { return lastStream; }
    @Override public long lastStreamAt() { return lastStreamAt; }
    @Override public java.util.Map<String, String> lastStreamHeaders() { return lastStreamHeaders; }
    @Override public String pageUrl() { return target; }
    @Override public android.content.Context context() { return a; }

    @Override public void startVideo() {
        if (web == null) return;
        web.evaluateJavascript(TvBrowserActivity.PLAY_JS, new ValueCallback<String>() {
            @Override public void onReceiveValue(String r) {
                if (r == null || web == null) return;
                String[] p = r.replace("\"", "").split(",");
                if (p.length < 3) return;
                try {
                    float dpr = Float.parseFloat(p[2]);
                    tap(Float.parseFloat(p[0]) * dpr, Float.parseFloat(p[1]) * dpr);
                } catch (NumberFormatException ignored) {}
            }
        });
    }

    private void tap(final float x, final float y) {
        final WebView w = web;
        if (w == null || x < 0 || y < 0) return;
        final long down = SystemClock.uptimeMillis();
        MotionEvent d = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0);
        d.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        w.dispatchTouchEvent(d);
        d.recycle();
        h.postDelayed(new Runnable() {
            @Override public void run() {
                MotionEvent u = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0);
                u.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                w.dispatchTouchEvent(u);
                u.recycle();
            }
        }, 60);
    }

    // ------------------------------------------------------------------ links (finding channels)

    /** Links with their text: [{t,h}], at most 300. */
    static final String LINKS_JS = "(function(){var out=[],seen={},as=document.querySelectorAll('a[href]');"
            + "for(var i=0;i<as.length&&out.length<300;i++){var a=as[i],h=a.href;if(!h||h.indexOf('http')!==0||seen[h])continue;"
            + "var t=(a.innerText||a.getAttribute('title')||a.getAttribute('aria-label')||'').trim().replace(/\\s+/g,' ');"
            + "if(!t){var im=a.querySelector('img[alt]');if(im)t=im.getAttribute('alt').trim();}"
            + "if(t.length<3)continue;seen[h]=1;out.push({t:t.slice(0,90),h:h});}return JSON.stringify(out);})()";

    static final java.util.regex.Pattern STREAMY = java.util.regex.Pattern.compile(
            "(?i)(\\bvs\\.?\\b|\\bv\\b|\\bat\\b|live|stream|watch|game|match|channel|\\btv\\b|sports?|nfl|nba|mlb|nhl|ncaa|ufc|soccer|football|f1|fight|race)");
    static final java.util.regex.Pattern JUNK = java.util.regex.Pattern.compile(
            "(?i)(discord|facebook|twitter|x\\.com|instagram|tiktok|reddit|telegram|privacy|terms|dmca|contact|about|login|sign ?in|sign ?up|register|faq|cookie|advert)");

    /** Picks the links that look like streams, best first; unwraps search-result redirect links. */
    static List<String[]> parseLinks(String r, String from) {
        List<String[]> scored = new ArrayList<>();
        List<Integer> scores = new ArrayList<>();
        if (r == null || r.equals("null")) return scored;
        try {
            String s = r.startsWith("\"") ? new JSONArray("[" + r + "]").getString(0) : r;
            JSONArray arr = new JSONArray(s);
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String t = o.optString("t").trim(), u = unwrap(o.optString("h"));
                if (u == null || !(u.startsWith("https://") || u.startsWith("http://")) || u.length() > 2000) continue;
                if (BrowserActivity.samePage(u, from == null ? "" : from) || !seen.add(u)) continue;
                Uri uu = Uri.parse(u);
                if (uu.getHost() == null || AdBlock.isAdHost(uu.getHost())) continue;
                String hay = t + " " + uu.getPath();
                if (JUNK.matcher(t).find() || JUNK.matcher(uu.getHost()).find()) continue;
                int score = 0;
                java.util.regex.Matcher m = STREAMY.matcher(hay);
                while (m.find()) score++;
                if (t.matches("(?i).*\\b\\w+\\s+(vs\\.?|v|at|@)\\s+\\w+.*")) score += 3;
                if (uu.getPath() != null && uu.getPath().split("/").length > 2) score++;
                if (score == 0) continue;
                int at = 0;
                while (at < scores.size() && scores.get(at) >= score) at++;
                scores.add(at, score);
                scored.add(at, new String[]{t, u});
            }
        } catch (JSONException e) {
            TvLog.w("finder", "couldn't read the page's links: " + e.getMessage());
        }
        return scored.size() > 80 ? new ArrayList<>(scored.subList(0, 80)) : scored;
    }

    /** Search engines wrap results in redirect links (…/l/?uddg=<real link>): the real link. */
    static String unwrap(String u) {
        if (u == null) return null;
        try {
            Uri p = Uri.parse(u);
            String real = p.getQueryParameter("uddg");
            if (real == null && p.getPath() != null && p.getPath().equals("/url")) real = p.getQueryParameter("q");
            return real != null && (real.startsWith("https://") || real.startsWith("http://")) ? real : u;
        } catch (RuntimeException e) {
            return u;
        }
    }

    /** What to scan for "Find channels": a website, or (for words) a web search for them. */
    static String scanUrl(String typed) {
        String t = typed == null ? "" : typed.trim();
        if (t.isEmpty()) return null;
        if (t.matches("(?i)^https?://.*")) return t;
        if (!t.contains(" ") && t.contains(".") && !t.endsWith(".")) return "https://" + t;
        return "https://html.duckduckgo.com/html/?q=" + Uri.encode(t + " live stream");
    }
}
