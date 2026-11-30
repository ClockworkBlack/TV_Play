package com.tvplay.fold;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.webkit.ValueCallback;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A page's server buttons ("Server 1", "Mirror 2"…) and the server tester, for any page TV Play drives: the page
 * you see, or the hidden one the channel screen uses to switch channels without showing the website.
 *
 * Servers come in two kinds: buttons that swap the player in place (clicked), and links that load another page
 * (opened). After a page reload, buttons are found again by their text.
 */
final class Servers {
    private Servers() {}

    /** What the tester needs from a page. */
    interface Page {
        void eval(String js, ValueCallback<String> cb);
        /** Opens [url] in this page (a server that's a link). */
        void open(String url);
        /** The last video address the page asked for, and when (uptime ms); repeats count. */
        String lastStream();
        long lastStreamAt();
        /** The request headers the page's player sent for lastStream (Referer etc.), or null. */
        Map<String, String> lastStreamHeaders();
        /** The page's address (sent as Referer when measuring). */
        String pageUrl();
        android.content.Context context();
        /** Tries to start the page's video (its video element, or a tap on the player). */
        void startVideo();
        /** Loads the page afresh (it stopped reacting to its server buttons). */
        default void reload() {}
        /** Where the page is shown, for the log ("on a screen", "off screen"). */
        default String where() { return ""; }
    }

    static final class Server {
        final String label;
        /** For links: where it goes; null for buttons. */
        final String href;
        /** The page shows this one as the server in use. */
        boolean active;
        Server(String label, String href) { this.label = label; this.href = href; }
        @Override public String toString() { return label; }
    }

    static final String RE = "^(server|srv|mirror|source|link|stream|player|option|backup|alt|feed|channel|hd|sd|fhd)\\s*[#:\\-]?\\s*\\d{0,2}$";

    /** Finds server buttons and links; returns JSON [{t:label,h:href or ""}]. Marks them for clicking. */
    static final String FIND_JS = "(function(){var re=new RegExp(" + JSONObject.quote(RE) + ",'i');"
            + "var out=[],seen={},els=document.querySelectorAll('button,a,li,span,div,[role=button],option');"
            + "for(var i=0;i<els.length&&out.length<12;i++){var e=els[i];if(e.children.length>2)continue;"
            + "var t=(e.innerText||e.textContent||'').trim().replace(/\\s+/g,' ');if(!t||t.length>20||!re.test(t))continue;"
            + "var r=e.getBoundingClientRect();if(r.width<8||r.height<8)continue;var k=t.toLowerCase();if(seen[k])continue;seen[k]=1;"
            + "var a=e.closest?e.closest('a[href]'):null,h='';"
            + "if(a){var hr=a.getAttribute('href')||'';if(hr&&hr.charAt(0)!='#'&&hr.indexOf('javascript:')!=0)h=a.href;}"
            + "var c=((e.className||'')+' '+((e.parentElement&&e.parentElement.className)||'')).toString().toLowerCase();"
            + "var on=/(^|[\\s_-])(active|selected|current|on)([\\s_-]|$)/.test(c)||e.getAttribute('aria-pressed')==='true'||e.getAttribute('aria-selected')==='true';"
            + "e.setAttribute('data-tvp-srv',t);out.push({t:t,h:h,a:on?1:0});}return JSON.stringify(out);})()";

    /** Clicks the server labelled [label]: the marked element, or (after a reload) the element with that text. */
    /**
     * Run before each click on a hidden page: it acts as if on screen (some players wait for animation frames or a
     * visible page, which never come out of sight) and its frames load at once instead of lazily.
     */
    static final String AWAKE_JS = "(function(){try{if(!window.__tvpAwake){window.__tvpAwake=1;"
            + "var raf=function(f){return setTimeout(function(){f(performance.now())},16)};"
            + "if(document.hidden){window.requestAnimationFrame=raf;window.cancelAnimationFrame=function(i){clearTimeout(i)};}"
            + "try{Object.defineProperty(document,'hidden',{get:function(){return false},configurable:true});"
            + "Object.defineProperty(document,'visibilityState',{get:function(){return 'visible'},configurable:true});}catch(e){}}"
            + "var fs=document.querySelectorAll('iframe[loading]');for(var i=0;i<fs.length;i++)fs[i].loading='eager';}catch(e){}})();";

    /** For the log when a page doesn't react: is it visible, loaded, how many frames, does the button exist. */
    static String stateJs(String label) {
        return "(function(){var n=0,b=0,v=0,l=" + JSONObject.quote(label) + ";try{n=document.querySelectorAll('iframe').length;"
                + "var all=document.querySelectorAll('button,a,li,span,div,[role=button],[data-tvp-srv]');for(var i=0;i<all.length;i++){"
                + "var t=(all[i].innerText||all[i].textContent||'').trim().replace(/\\s+/g,' ');if(t===l||all[i].getAttribute('data-tvp-srv')===l){b++;"
                + "var r=all[i].getBoundingClientRect();if(r.width>=8&&r.height>=8)v++;}}}catch(e){}"
                + "return 'page '+document.readyState+', '+(window.innerWidth||0)+'x'+(window.innerHeight||0)+', '+n+' frames, button found '+b+'x ('+v+' on show)';})()";
    }

    static String clickJs(String label) { return clickJs(label, false); }

    /**
     * Clicks the server labelled [label]: of the marked elements and those with that text, one that's on show (a page
     * may keep a hidden copy of its server bar for another screen size). [finger]: the whole press a finger makes
     * (pointer, mouse and touch events, then the click), for pages that listen to those rather than to clicks.
     */
    static String clickJs(String label, boolean finger) {
        return AWAKE_JS + "(function(){var l=" + JSONObject.quote(label) + ",c=[],e=null;"
                + "var vis=function(x){var r=x.getBoundingClientRect();return r.width>=8&&r.height>=8&&getComputedStyle(x).visibility!='hidden';};"
                + "var es=document.querySelectorAll('[data-tvp-srv]');"
                + "for(var i=0;i<es.length;i++)if(es[i].getAttribute('data-tvp-srv')===l)c.push(es[i]);"
                + "var all=document.querySelectorAll('button,a,li,span,div,[role=button]');"
                + "for(var j=0;j<all.length;j++){var x=all[j];if(x.children.length>2)continue;"
                + "if((x.innerText||x.textContent||'').trim().replace(/\\s+/g,' ')===l)c.push(x);}"
                + "for(var k=0;k<c.length&&!e;k++)if(vis(c[k]))e=c[k];"
                + "if(!e&&c.length)e=c[0];"
                + "if(!e)return 'gone';e.scrollIntoView({block:'center'});"
                + (finger ? "var r=e.getBoundingClientRect(),o={bubbles:true,cancelable:true,view:window,clientX:r.left+r.width/2,clientY:r.top+r.height/2,button:0};"
                        + "var fire=function(t,k){try{e.dispatchEvent(new k(t,o));}catch(x){}};"
                        + "fire('pointerdown',window.PointerEvent||MouseEvent);fire('mousedown',MouseEvent);"
                        + "try{if(window.Touch&&window.TouchEvent){var tc=new Touch({identifier:1,target:e,clientX:o.clientX,clientY:o.clientY});"
                        + "e.dispatchEvent(new TouchEvent('touchstart',{bubbles:true,cancelable:true,touches:[tc],targetTouches:[tc],changedTouches:[tc]}));"
                        + "e.dispatchEvent(new TouchEvent('touchend',{bubbles:true,cancelable:true,touches:[],targetTouches:[],changedTouches:[tc]}));}}catch(x){}"
                        + "fire('pointerup',window.PointerEvent||MouseEvent);fire('mouseup',MouseEvent);" : "")
                + "e.click();return c.length>1?'ok ('+c.length+' matches)':'ok';})()";
    }

    static List<Server> parse(String r) {
        List<Server> out = new ArrayList<>();
        if (r == null || r.equals("null") || r.isEmpty()) return out;
        try {
            String s = r.startsWith("\"") ? new JSONArray("[" + r + "]").getString(0) : r;
            JSONArray a = new JSONArray(s);
            for (int i = 0; i < a.length() && i < 12; i++) {
                Object o = a.get(i);
                if (o instanceof JSONObject) {
                    JSONObject j = (JSONObject) o;
                    String h = j.optString("h", "");
                    Server sv = new Server(j.optString("t"), h.startsWith("https://") || h.startsWith("http://") ? h : null);
                    sv.active = j.optInt("a", 0) == 1;
                    out.add(sv);
                } else {
                    out.add(new Server(String.valueOf(o), null));
                }
            }
        } catch (JSONException e) {
            TvLog.w("servers", "couldn't read the page's server list: " + e.getMessage());
        }
        return out;
    }

    static List<String> labels(List<Server> l) {
        List<String> out = new ArrayList<>();
        for (Server s : l) out.add(s.label);
        return out;
    }

    /** Switches [page] to [s]: opens its link, or clicks its button. */
    /** When a server was last switched to (uptime ms): each server gets its own content-check budget. */
    static volatile long switchedAt;

    static void select(final Page page, final Server s) { select(page, s, false); }

    /** [finger]: click with the whole press a finger makes (a second try, when the page didn't react). */
    static void select(final Page page, final Server s, boolean finger) {
        switchedAt = SystemClock.uptimeMillis();
        if (s.href != null && !BrowserActivity.samePage(s.href, page.pageUrl() == null ? "" : page.pageUrl())) {
            TvLog.i("servers", "open " + s.label + " (link) " + TvLog.url(s.href));
            page.open(s.href);
            return;
        }
        page.eval(clickJs(s.label, finger), new ValueCallback<String>() {
            @Override public void onReceiveValue(String r) {
                TvLog.i("servers", "click " + s.label + " → " + r);
            }
        });
    }

    // ------------------------------------------------------------------ tester

    /** How long to wait for a server's video, and how long after switching before a video counts as its own. */
    static final long WAIT_MS = 10000, SETTLE_MS = 800, POLL_MS = 250;
    static final long[] PLAY_AT = {1500, 4000, 7000};
    /** After loading a stuck page afresh: time for it to load (and play its own default video) before trying again. */
    static volatile long RELOAD_SETTLE_MS = 7000;

    private static String where(Page page) {
        String w = page.where();
        return w == null || w.isEmpty() ? "" : ", " + w;
    }

    /** How long the server already in use gets to load something new before its current video is used. */
    static final long INITIAL_WAIT_MS = 2500;

    // What pages load, for the log when a server shows no video: its frames, and addresses that look video-ish.
    private static final java.util.ArrayDeque<Object[]> seen = new java.util.ArrayDeque<>();
    private static final java.util.regex.Pattern VIDEOISH = java.util.regex.Pattern.compile(
            "(?i)(m3u|\\.mpd|manifest|playlist|chunklist|/hls/|/dash/|\\.ts$|\\.m4s$|\\.flv|\\.mkv|/live/|/stream)");

    /** An address that looks like video or a playlist (by its words), without saying m3u8. */
    static boolean videoish(android.net.Uri u) {
        return VIDEOISH.matcher(u.getPath() == null ? "" : u.getPath()).find();
    }

    /** When the driven page last asked for anything / for a frame (uptime ms). */
    static volatile long lastRequestAt, lastFrameAt;
    /** The frame the driven page loaded last (its player, usually): a Referer for content checks that lack one. */
    static volatile String lastFrameUrl;
    /** A server whose frames are still loading when the wait ends gets up to this long (slow connections). */
    static final long MAX_WAIT_MS = 20000, RECLICK_AT_MS = 4000, STILL_LOADING_MS = 5000;

    /** Called for every request a driven page makes (any thread). */
    static void noteRequest(android.webkit.WebResourceRequest r) {
        if (r.isForMainFrame()) return;
        String accept = r.getRequestHeaders() == null ? null : r.getRequestHeaders().get("Accept");
        boolean frame = accept != null && accept.contains("text/html");
        long nowUp = SystemClock.uptimeMillis();
        lastRequestAt = nowUp;
        String u = r.getUrl().toString();
        if (frame) { lastFrameAt = nowUp; lastFrameUrl = u; }
        if (!frame && !VIDEOISH.matcher(r.getUrl().getPath() == null ? "" : r.getUrl().getPath()).find()) return;
        synchronized (seen) {
            seen.addLast(new Object[]{SystemClock.uptimeMillis(), (frame ? "frame " : "maybe-video ") + TvLog.url(u)});
            while (seen.size() > 60) seen.removeFirst();
        }
    }

    /** A request that was looked at more closely, and what it turned out to be ("HTTP 403", "blocked as an ad"…). */
    static void noteCheck(android.net.Uri u, String outcome) {
        synchronized (seen) {
            seen.addLast(new Object[]{SystemClock.uptimeMillis(), "checked " + TvLog.url(u.toString()) + " → " + outcome});
            while (seen.size() > 60) seen.removeFirst();
        }
    }

    /** Tests only: forgets what pages loaded. */
    static void forgetSeen() {
        synchronized (seen) { seen.clear(); }
        lastRequestAt = 0;
        lastFrameAt = 0;
        lastFrameUrl = null;
    }

    /** What pages loaded since [since] (uptime ms), for the log. */
    static String seenSince(long since) {
        StringBuilder b = new StringBuilder();
        java.util.Set<String> once = new java.util.LinkedHashSet<>();
        synchronized (seen) { for (Object[] o : seen) if ((Long) o[0] >= since) once.add((String) o[1]); }
        int n = 0;
        for (String s : once) { if (n++ == 12) { b.append(" …"); break; } b.append(n == 1 ? "" : "; ").append(s); }
        return n == 0 ? "nothing video-like loaded" : b.toString();
    }

    interface Progress {
        void step(String label, int index, int count);
        /** What the test is doing besides trying a server ("measuring Server 2", "second look"). */
        default void phase(String text) {}
        void done(Map<String, StreamProbe.Result> results, List<String> ranked);
    }

    /**
     * Measurements run one at a time, so they never share the connection (each server's speeds are its own), while
     * the page goes on to the next server.
     */
    private static final java.util.concurrent.ExecutorService MEASURE = java.util.concurrent.Executors.newSingleThreadExecutor();
    /** The second look at each playable server comes at least this long after its first. */
    static volatile long SECOND_LOOK_AFTER_MS = 15000; // tests shorten this

    /** A running test; stop() ends it early. */
    static final class Test {
        volatile boolean stopped;
        final Map<String, StreamProbe.Result> results = Collections.synchronizedMap(new LinkedHashMap<String, StreamProbe.Result>());
        int measuring;
        /** The video playing when the test began, and the server it belongs to. */
        String initialStream, initialOf;
        /** The video of the server tested just before (its playlist keeps reloading for a moment after a switch). */
        String previousStream;
        /** When each server's first measurement finished (for spacing the second look). */
        final Map<String, Long> measuredAt = new java.util.HashMap<>();
        boolean secondLookDone;
        /** Videos the page was already getting when the server now tried was clicked: not that server's. */
        final java.util.Set<String> before = new java.util.HashSet<>();
        /** Every video address the page was seen getting since the last click (they become "before" at the next one). */
        final java.util.Set<String> heard = new java.util.HashSet<>();
        /** Each server's video address (to tell, next time, whether its button still leads to the same site). */
        final Map<String, String> streams = Collections.synchronizedMap(new java.util.HashMap<String, String>());
        /** Times the page was loaded afresh because it stopped reacting (at most once a test). */
        int reloads;
        void stop() { stopped = true; }
    }

    /**
     * Tries each server in turn: switches to it, waits for its video (starting it if needed), and measures that
     * video in the background while the next server loads. Calls [p] on the main thread.
     */
    static Test test(final Page page, final List<Server> servers, final Progress p) {
        final Test t = new Test();
        final Handler h = new Handler(Looper.getMainLooper());
        // What the page is playing as the test starts belongs to the server it shows as in use (else the first).
        t.initialStream = page.lastStream();
        int active = -1, count = 0;
        for (int i = 0; i < servers.size(); i++) if (servers.get(i).active) { active = i; count++; }
        t.initialOf = count == 1 ? servers.get(active).label : servers.isEmpty() ? null : servers.get(0).label;
        TvLog.i("tester", "testing " + servers.size() + " servers on " + TvLog.url(page.pageUrl())
                + (t.initialStream != null ? " · playing now (" + t.initialOf + "): " + TvLog.url(t.initialStream) : ""));
        next(page, servers, 0, t, h, p);
        return t;
    }

    private static void next(final Page page, final List<Server> servers, final int i, final Test t, final Handler h, final Progress p) {
        if (t.stopped) return;
        if (i >= servers.size()) { finish(page, servers, t, h, p); return; }
        final Server s = servers.get(i);
        p.step(s.label, i, servers.size());
        final long switchedAt = SystemClock.uptimeMillis();
        // Whatever the page is getting right now belongs to a server before this one.
        t.before.clear();
        t.before.addAll(t.heard);
        t.heard.clear();
        if (page.lastStream() != null) t.before.add(page.lastStream());
        if (t.previousStream != null) t.before.add(t.previousStream);
        if (t.initialStream != null && !s.label.equals(t.initialOf)) t.before.add(t.initialStream);
        select(page, s);
        page.eval("document.querySelectorAll('video').forEach(function(v){v.muted=true;})", null);
        for (long at : PLAY_AT) h.postDelayed(new Runnable() { @Override public void run() { if (!t.stopped && page.lastStreamAt() <= switchedAt + SETTLE_MS) page.startVideo(); } }, at);
        // The page didn't react at all (nothing requested since the click): click once more.
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (t.stopped || t.results.containsKey(s.label) || page.lastStreamAt() > switchedAt + SETTLE_MS) return;
                if (lastRequestAt > switchedAt || s.label.equals(t.initialOf) && t.initialStream != null) return;
                page.eval(stateJs(s.label), new ValueCallback<String>() {
                    @Override public void onReceiveValue(String st) {
                        TvLog.i("tester", s.label + ": the page didn't react (" + (st == null ? "?" : st.replace("\"", "")) + where(page) + "); clicking once more, like a finger");
                    }
                });
                select(page, s, true);
            }
        }, RECLICK_AT_MS);
        h.post(new Runnable() {
            @Override public void run() {
                if (t.stopped) return;
                long now = SystemClock.uptimeMillis();
                if (page.lastStream() != null) t.heard.add(page.lastStream());
                String seen = page.lastStreamAt() > switchedAt + SETTLE_MS ? page.lastStream() : null;
                boolean own = s.label.equals(t.initialOf) && t.initialStream != null;
                // A playlist still reloading from the server before isn't this server's video (its player keeps
                // refreshing it after the switch, and not only the one measured: a stream's master playlist, its
                // quality levels and its audio all reload): never count any of them for this one.
                boolean stale = seen != null && (leftover(seen, t.before) || own && !seen.equals(t.initialStream) && sameStream(seen, t.initialStream));
                // The server already in use doesn't reload when clicked: its video is the one playing at the start.
                if (own && now - switchedAt >= INITIAL_WAIT_MS && (seen == null || stale)) seen = t.initialStream;
                else if (stale) seen = null;
                final String url = seen;
                if (url == null && now - switchedAt < WAIT_MS) { h.postDelayed(this, POLL_MS); return; }
                // Its frames are still loading (a slow connection, a long chain of embeds): a little longer.
                if (url == null && now - switchedAt < MAX_WAIT_MS && lastFrameAt > switchedAt && now - lastFrameAt < STILL_LOADING_MS) {
                    h.postDelayed(this, POLL_MS);
                    return;
                }
                if (url != null) t.previousStream = url;
                // Nothing at all came of the clicks (no frame, nothing video-like): the page itself is stuck, and
                // every later server would fail the same way. Load it afresh once and try this server again.
                if (url == null && t.reloads == 0 && !own && lastFrameAt <= switchedAt && seenSince(switchedAt).startsWith("nothing")) {
                    t.reloads++;
                    TvLog.w("tester", s.label + ": nothing came of the clicks (the page seems stuck" + where(page) + "); loading it afresh and trying again");
                    page.reload();
                    h.postDelayed(new Runnable() {
                        @Override public void run() {
                            if (t.stopped) return;
                            // What the page plays by itself after loading isn't this server's video.
                            t.previousStream = page.lastStream();
                            next(page, servers, i, t, h, p);
                        }
                    }, RELOAD_SETTLE_MS);
                    return;
                }
                if (url == null) {
                    StreamProbe.Result r = new StreamProbe.Result();
                    r.error = "no video started in " + (now - switchedAt) / 1000 + " s";
                    t.results.put(s.label, r);
                    TvLog.w("tester", s.label + ": " + r.error + " · loaded: " + seenSince(switchedAt));
                    next(page, servers, i + 1, t, h, p);
                    return;
                }
                TvLog.i("tester", s.label + ": video " + TvLog.url(url) + " after " + (now - switchedAt) + " ms; measuring");
                t.streams.put(s.label, url);
                final String pageUrl = page.pageUrl();
                final Map<String, String> headers = page.lastStreamHeaders() != null ? new java.util.HashMap<>(page.lastStreamHeaders())
                        : WatchActivity.headersFor(page.context(), url, page.pageUrl());
                final android.content.Context ctx = page.context();
                synchronized (t) { t.measuring++; }
                MEASURE.execute(new Runnable() {
                    @Override public void run() {
                        if (t.stopped) { h.post(new Runnable() { @Override public void run() { synchronized (t) { t.measuring--; } } }); return; }
                        h.post(new Runnable() { @Override public void run() { if (!t.stopped) p.phase("measuring " + s.label); } });
                        final StreamProbe.Result r = StreamProbe.measureForTv(url, headers);
                        int[] hist = TvHistory.of(ctx, url), phone = TvHistory.ofPhone(ctx, url);
                        r.tvPlayed = hist[0];
                        r.tvFailed = hist[1];
                        r.tvFamily = hist[2] == 1;
                        r.phonePlayed = phone[0];
                        r.phoneFailed = phone[1];
                        r.phoneFamily = phone[2] == 1;
                        r.relayOn = TvRelay.enabled(ctx);
                        // What its last tests found (minutes ago) counts too: a handful of pieces proves little.
                        r.earlier.addAll(TestMemory.earlier(ctx, pageUrl, s.label, url));
                        TvLog.i("tester", s.label + ": " + r.details());
                        h.post(new Runnable() {
                            @Override public void run() {
                                t.results.put(s.label, r);
                                t.measuredAt.put(s.label, SystemClock.uptimeMillis());
                                synchronized (t) { t.measuring--; }
                                finish(page, servers, t, h, p); // finishes once every server has a result
                            }
                        });
                    }
                });
                // Measuring runs in the background: move on to the next server now.
                next(page, servers, i + 1, t, h, p);
            }
        });
    }

    /**
     * Steadiness over time: every server that played gets a second look (its newest pieces, and its live playlist
     * still moving) at least SECOND_LOOK_AFTER_MS after its first, one at a time.
     */
    private static void secondLook(final Page page, final List<Server> servers, final Test t, final Handler h, final Progress p) {
        final List<String> again = new ArrayList<>();
        for (Map.Entry<String, StreamProbe.Result> e : t.results.entrySet()) if (e.getValue().ok) again.add(e.getKey());
        if (again.isEmpty()) { finish(page, servers, t, h, p); return; }
        synchronized (t) { t.measuring++; }
        p.phase("a second look at " + again.size() + " server" + (again.size() == 1 ? "" : "s") + " (steadiness over time)");
        final Map<String, Long> at = new java.util.HashMap<>(t.measuredAt);
        MEASURE.execute(new Runnable() {
            @Override public void run() {
                for (String label : again) {
                    if (t.stopped) break;
                    Long first = at.get(label);
                    long wait = first == null ? 0 : first + SECOND_LOOK_AFTER_MS - SystemClock.uptimeMillis();
                    if (wait > 0) { try { Thread.sleep(wait); } catch (InterruptedException e) { break; } }
                    StreamProbe.Result r = t.results.get(label);
                    if (r == null) continue;
                    StreamProbe.lookAgain(r);
                    TvLog.i("tester", label + " (second look): " + r.details());
                }
                h.post(new Runnable() {
                    @Override public void run() {
                        synchronized (t) { t.measuring--; }
                        finish(page, servers, t, h, p);
                    }
                });
            }
        });
    }

    private static boolean allMeasured(Test t, List<Server> servers) {
        synchronized (t) { return t.measuring == 0 && t.results.size() == servers.size(); }
    }

    private static void finish(Page page, final List<Server> servers, final Test t, final Handler h, final Progress p) {
        synchronized (t) {
            if (t.stopped || t.measuring > 0 || t.results.size() < servers.size()) return; // a measurement still running
            if (!t.secondLookDone) { t.secondLookDone = true; secondLook(page, servers, t, h, p); return; }
            t.stopped = true;
        }
        final Map<String, StreamProbe.Result> res = new LinkedHashMap<>(t.results);
        String was = TestMemory.best(page.context(), page.pageUrl());
        List<String> ranked = rank(res, was);
        StringBuilder rk = new StringBuilder();
        for (String l : ranked) rk.append(rk.length() == 0 ? "" : ", ").append(l).append(" (").append(Math.round(res.get(l).score())).append(")");
        TvLog.i("tester", "ranking (plays on the TV → keeps up → steadiness ≥ quality → quick start; judged with each server's earlier tests of the last "
                + TestMemory.KEEP_MS / 60000 + " min): " + rk + (keptPick(res, ranked) ? " · " + ranked.get(0) + " stays the pick: " + ranked.get(1) + " is within " + TIE + " points (a tie)" : ""));
        TestMemory.note(page.context(), page.pageUrl(), res, t.streams, best(res, ranked));
        p.done(res, ranked);
    }

    /** Two servers this close in score are a tie: which is ahead is chance, so the one picked before stays. */
    static final int TIE = 30;

    /**
     * The servers best first, by score. Only if [was], the server picked last time, is just behind the best one (a
     * tie, and as fit for the TV), it stays first: the pick changes when a server is really better, not by chance.
     */
    static List<String> rank(final Map<String, StreamProbe.Result> res, String was) {
        List<String> ranked = new ArrayList<>(res.keySet());
        Collections.sort(ranked, new Comparator<String>() {
            @Override public int compare(String a, String b) { return Double.compare(res.get(b).score(), res.get(a).score()); }
        });
        if (was == null || ranked.size() < 2 || was.equals(ranked.get(0)) || !res.containsKey(was)) return ranked;
        StreamProbe.Result top = res.get(ranked.get(0)), w = res.get(was);
        boolean asFit = w.ok && (w.direct() || w.viaPhone()) && w.direct() == top.direct() && !w.cantKeepUp() && !w.stalled();
        if (asFit && top.score() - w.score() <= TIE) { ranked.remove(was); ranked.add(0, was); }
        return ranked;
    }

    /** The first server is there because it was the pick before and the second is no more than a tie ahead. */
    static boolean keptPick(Map<String, StreamProbe.Result> res, List<String> ranked) {
        return ranked.size() > 1 && res.get(ranked.get(0)).ok && res.get(ranked.get(0)).score() < res.get(ranked.get(1)).score();
    }

    /**
     * The same address, or another playlist of the same stream: one lies in a folder below the other's (a master
     * playlist and its quality levels). Two addresses side by side in one folder may be two streams: not counted.
     */
    static boolean sameStream(String a, String b) {
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        String fa = folder(plain(a)), fb = folder(plain(b));
        return fa != null && fb != null && !fa.equals(fb) && (fa.startsWith(fb) || fb.startsWith(fa));
    }

    /** [url] is one of the videos the page was getting [before], or another playlist of one of them. */
    static boolean leftover(String url, java.util.Collection<String> before) {
        for (String b : before) if (sameStream(url, b)) return true;
        return false;
    }

    private static String plain(String u) {
        int q = u.indexOf('?'), f = u.indexOf('#');
        int cut = q < 0 ? f : f < 0 ? q : Math.min(q, f);
        return cut < 0 ? u : u.substring(0, cut);
    }

    /** The folder of an address (to its last slash); null when that's the site itself (every video of a site lies there). */
    private static String folder(String plain) {
        int host = plain.indexOf("://"), slash = plain.lastIndexOf('/');
        if (host < 0) return null;
        int first = plain.indexOf('/', host + 3);
        return first < 0 || slash <= first ? null : plain.substring(0, slash + 1);
    }

    /** The results as list lines, best first. */
    static String[] lines(Map<String, StreamProbe.Result> res, List<String> ranked) {
        String[] out = new String[ranked.size()];
        for (int k = 0; k < ranked.size(); k++) {
            StreamProbe.Result r = res.get(ranked.get(k));
            out[k] = (k == 0 && r.ok && (r.direct() || r.viaPhone()) ? "⭐  " : "") + ranked.get(k)
                    + (r.ok ? "  ·  score " + Math.round(r.score()) : "")
                    + (k == 0 && keptPick(res, ranked) ? "\nstays your pick: " + ranked.get(1) + " is within " + TIE + " points (a tie)" : "")
                    + "\n" + r.summary() + (r.ok ? "\n" + r.pointsLine() : "");
        }
        return out;
    }

    /** The best server that plays on the TV, or null. */
    static String best(Map<String, StreamProbe.Result> res, List<String> ranked) {
        if (ranked.isEmpty()) return null;
        StreamProbe.Result r = res.get(ranked.get(0));
        return r.ok && (r.direct() || r.viaPhone()) ? ranked.get(0) : null;
    }

    static String title(Map<String, StreamProbe.Result> res, List<String> ranked) {
        String b = best(res, ranked);
        if (b != null) {
            StreamProbe.Result r = res.get(b);
            return "Best for the TV now: " + b + (r.direct() ? "" : " (through your phone)")
                    + (r.cantKeepUp() ? " · too slow: expect pauses" : r.stalled() ? " · its live playlist stopped moving" : "");
        }
        for (StreamProbe.Result r : res.values()) if (r.ok) return "None plays on the TV (browser only)";
        return "No server played";
    }
}
