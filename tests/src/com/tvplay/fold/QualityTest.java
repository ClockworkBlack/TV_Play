package com.tvplay.fold;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlertDialog;
import android.app.Application;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.webkit.WebView;

import com.sun.net.httpserver.HttpServer;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowLooper;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.SocketFactory;

/**
 * Picking the best stream: quality, steadiness, what the TV's player needs (CORS, the piece format), what the TV
 * did before; streams whose address doesn't say so; silence on the hidden page; several channels at once.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@LooperMode(LooperMode.Mode.PAUSED)
public class QualityTest {
    Application app;
    HttpServer cdn;
    String base;
    final AtomicInteger seq = new AtomicInteger(100);
    final Map<String, AtomicInteger> fetches = new java.util.concurrent.ConcurrentHashMap<>();

    static byte[] ts(int size) {
        byte[] b = new byte[size];
        for (int i = 0; i < size; i += 188) b[i] = 0x47;
        return b;
    }

    static byte[] fmp4(int size) {
        byte[] b = new byte[size];
        System.arraycopy(new byte[]{0, 0, 0, 24, 's', 't', 'y', 'p'}, 0, b, 0, 8);
        return b;
    }

    @Before public void setUp() throws Exception {
        app = RuntimeEnvironment.getApplication();
        Prefs.sp(app).edit().clear().putBoolean("d.notifask", true).putBoolean(GoogleHome.HINT_PREF, true).commit();
        Chromecast.testSockets = SocketFactory.getDefault();
        ServerJobs.reset();
        Servers.SECOND_LOOK_AFTER_MS = 300;
        StreamProbe.REFRESH_MIN_MS = 200;
        StreamProbe.REFRESH_MAX_MS = 400;
        StreamProbe.Result.STALL_AFTER_PIECES = 0;
        StreamProbe.forget();
        StreamProbe.testAllowHttp = true;
        TvLog.init(app);
        TvLog.clear();
        cdn = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        cdn.createContext("/", ex -> {
            String p = ex.getRequestURI().getPath();
            String origin = ex.getRequestHeaders().getFirst("Origin");
            if (origin != null && !p.startsWith("/nocors/")) ex.getResponseHeaders().add("Access-Control-Allow-Origin", "*");
            byte[] body;
            int n = fetches.computeIfAbsent(p, k -> new AtomicInteger()).incrementAndGet();
            if (p.startsWith("/claims/") && p.endsWith("/master.m3u8")) {
                // A playlist that claims far more than its pieces carry (40 Mbps; the pieces: 1.2).
                body = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=40000000,RESOLUTION=1920x1080\nhigh.m3u8\n".getBytes();
            } else if (p.endsWith("/master.m3u8")) {
                body = ("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360\nlow.m3u8\n"
                        + "#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,FRAME-RATE=59.940,CODECS=\"avc1.64001f,mp4a.40.2\"\nhigh.m3u8\n").getBytes();
            } else if (p.endsWith("high.m3u8") || p.endsWith("low.m3u8") || p.endsWith("media.m3u8")) {
                // A live playlist that moves on with every fetch (or not, under /stalled/; slow to refresh at first
                // under /late/; moving once, then stopped, under /froze/).
                int s = p.startsWith("/stalled/") ? 100 : p.startsWith("/late/") ? (n <= 2 ? 100 : 100 + n)
                        : p.startsWith("/froze/") ? (n == 1 ? 100 : 101) : seq.incrementAndGet();
                StringBuilder b = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:" + s + "\n");
                if (p.startsWith("/cmaf/")) b.append("#EXT-X-MAP:URI=\"init.mp4\"\n");
                for (int i = 0; i < 4; i++) b.append("#EXTINF:1.0,\n").append(p.startsWith("/cmaf/") ? "seg" : "s").append(s + i).append(p.startsWith("/cmaf/") ? ".m4s" : ".ts").append("\n");
                body = b.toString().getBytes();
            } else if (p.endsWith(".m4s") || p.endsWith("init.mp4")) {
                body = fmp4(120_000);
            } else if (p.endsWith(".ts") || p.startsWith("/sh/access/")) {
                body = ts(150_000);
            } else if (p.startsWith("/jsonlive/") && p.endsWith(".json")) {
                // A player's own JSON playlist (pieces listed with their numbers, lengths and addresses).
                int s0 = 100 + n;
                StringBuilder b = new StringBuilder("{\"schema_version\":1,\"stream_id\":\"x\",\"sequence\":" + s0 + ",\"target_duration\":1,\"segments\":[");
                for (int i = 0; i < 4; i++) b.append(i == 0 ? "" : ",").append("{\"sn\":").append(s0 + i).append(",\"cc\":0,\"duration\":1.0,\"url\":\"s").append(s0 + i).append(".ts\"}");
                body = b.append("]}").toString().getBytes();
                ex.getResponseHeaders().add("Content-Type", "application/json");
            } else if (p.startsWith("/guarded/") && ex.getRequestHeaders().getFirst("Referer") == null) {
                // Refuses anything that doesn't come from a page (hotlink protection).
                ex.sendResponseHeaders(403, -1);
                ex.close();
                return;
            } else if (p.startsWith("/guarded/")) {
                body = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1.0,\nseg7.js\n".getBytes();
            } else if (p.startsWith("/live/") && p.endsWith("/1234.js")) {
                // A playlist dressed up as a script, as some sites do; its pieces too.
                body = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1.0,\nseg7.js\n".getBytes();
            } else if (p.startsWith("/live/") && p.matches(".*/seg\\d+\\.js")) {
                body = ts(150_000);
            } else if (p.startsWith("/m/") || p.startsWith("/api/")) {
                body = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1.0,\nhttps://x/a.ts\n".getBytes();
            } else {
                body = "<html></html>".getBytes();
                ex.getResponseHeaders().add("Content-Type", "text/html");
            }
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(body); }
        });
        cdn.start();
        base = "http://127.0.0.1:" + cdn.getAddress().getPort();
    }

    @After public void tearDown() {
        Servers.RELOAD_SETTLE_MS = 7000;
        StreamProbe.Result.STALL_AFTER_PIECES = 1.5;
        ServerJobs.reset();
        Chromecast.stop();
        Chromecast.testSockets = null;
        StreamProbe.testAllowHttp = false;
        cdn.stop(0);
    }

    // ------------------------------------------------------------------ measuring

    @Test public void deepMeasure_readsQualityFormatAndSteadiness() {
        StreamProbe.Result r = StreamProbe.measureForTv(base + "/a/master.m3u8", null);
        assertTrue(r.error, r.ok);
        assertTrue(r.playsOnTv());
        assertEquals(720, r.height);
        assertEquals(59.94, r.fps, 0.01);
        assertEquals("avc1.64001f,mp4a.40.2", r.codecs);
        assertEquals(2, r.variants);
        assertEquals(3.0, r.needMbps, 0.001);
        assertEquals("ts", r.format);
        assertTrue(r.live);
        assertTrue("checked the live playlist moved on", r.refreshChecked);
        assertTrue(r.advancing);
        assertEquals("several pieces timed", 3, r.okSamples());
        assertEquals("720p60", r.quality());
        assertTrue(r.summary(), r.summary().contains("📺 plays on the TV"));
        assertTrue(r.summary(), r.summary().contains("720p60"));
        String d = r.details();
        assertTrue(d, d.contains("2 quality levels") && d.contains("playlist moving") && d.contains("slowest/avg/fastest")
                && d.contains("CORS *") && d.contains("avc1.64001f"));
        // A second look later adds pieces (steadiness over time).
        int before = r.samples.size();
        StreamProbe.lookAgain(r);
        assertEquals(2, r.looks);
        assertTrue(r.samples.size() > before);
        assertTrue(r.advancing);
    }

    @Test public void stalledLivePlaylist_isntSteady_andRanksBelow() {
        StreamProbe.Result moving = StreamProbe.measureForTv(base + "/a/media.m3u8", null);
        StreamProbe.Result stalled = StreamProbe.measureForTv(base + "/stalled/media.m3u8", null);
        assertTrue(moving.ok);
        assertTrue(stalled.ok);
        assertTrue(stalled.refreshChecked);
        assertFalse(stalled.advancing);
        assertFalse(stalled.steady());
        assertTrue(stalled.details(), stalled.details().contains("playlist STALLED"));
        assertTrue(stalled.summary().contains("live playlist stalled"));
        assertTrue(moving.score() > stalled.score());
    }

    @Test public void livePlaylist_theNewestCheckDecides_andAStalledOneRanksLow() throws Exception {
        // Slow to refresh at first, moving since: alive.
        StreamProbe.Result late = StreamProbe.measureForTv(base + "/late/media.m3u8", null);
        assertTrue(late.error, late.ok);
        assertTrue(late.stalled());
        StreamProbe.lookAgain(late);
        assertTrue(late.advancing);
        assertFalse(late.stalled());
        assertTrue(late.details(), late.details().contains("playlist moving"));
        // Moving at first, stopped since: stalled, and for how long is told.
        StreamProbe.Result froze = StreamProbe.measureForTv(base + "/froze/media.m3u8", null);
        assertTrue(froze.advancing);
        Thread.sleep(1100);
        StreamProbe.lookAgain(froze);
        assertTrue(froze.stalled());
        assertTrue(froze.details(), froze.details().contains("playlist STALLED (unchanged for "));
        assertTrue(froze.summary(), froze.summary().contains("live playlist stalled (no new piece in "));
        // The TV would play the few pieces listed, then stop: below a server that keeps going, even through the phone.
        StreamProbe.Result phone = made(false, true, 720, 3, 3);
        phone.relayOn = true;
        assertTrue(phone.viaPhone());
        assertTrue(froze.direct());
        assertTrue(phone.score() > froze.score());
        Map<String, StreamProbe.Result> res = new LinkedHashMap<>();
        res.put("Server 3", froze);
        assertEquals("Best for the TV now: Server 3 · its live playlist stopped moving",
                Servers.title(res, java.util.Collections.singletonList("Server 3")));
    }

    /** A piece cut short after 3 s of download at [mbps] (its full size not given), after [ttfb] ms. */
    static StreamProbe.Sample cut(double mbps, long ttfb, double seconds) {
        StreamProbe.Sample s = new StreamProbe.Sample();
        s.ok = true; s.mbps = mbps; s.ms = 3000; s.ttfbMs = ttfb; s.segSeconds = seconds;
        s.bytes = (long) (mbps * 1e6 / 8 * 3); s.length = -1; s.complete = false;
        return s;
    }

    @Test public void keepingUp_isJudgedByTimeNotByAveragedSpeeds() {
        // Like a slow server's second look: one fast piece lifts the averaged speed above the bitrate, but getting the
        // pieces (first byte waits included) takes far longer than playing them.
        StreamProbe.Result r = new StreamProbe.Result();
        r.ok = true; r.tvOk = true; r.needMbps = 5.5;
        for (double m : new double[]{1.7, 4, 5, 10, 13.8}) r.samples.add(cut(m, 1500, 6));
        r.stats();
        assertTrue("averaged speed looks fine", r.mbps > r.needMbps);
        assertTrue(r.keepUpRatio() > 1.5);
        assertTrue(r.cantKeepUp());
        assertTrue(r.steadiness(), r.steadiness().startsWith("✗ too slow to keep up (getting its pieces takes"));
        // One slow answer among quick ones is a hiccup, not a slow server.
        StreamProbe.Result hiccup = new StreamProbe.Result();
        hiccup.ok = true; hiccup.tvOk = true; hiccup.needMbps = 6.9;
        hiccup.samples.add(cut(11.8, 6300, 4));
        hiccup.samples.add(cut(30, 300, 4));
        hiccup.samples.add(cut(40, 200, 4));
        hiccup.stats();
        assertFalse(hiccup.cantKeepUp());
    }

    @Test public void steadiness_weighsALittleMoreThanPictureQuality() {
        // Both steady and on the TV: 540p that arrives very evenly vs 720p that arrives in fits and starts.
        StreamProbe.Result even540 = made(true, true, 540, 1.8, 6);
        StreamProbe.Result jumpy720 = made(true, true, 720, 7.0, 1.6);
        for (int i = 0; i < 3; i++) jumpy720.samples.get(i).mbps = 7.0 * (i == 0 ? 1.6 : i == 1 ? 3.5 : 6);
        jumpy720.stats();
        assertTrue(even540.steady() && jumpy720.steady());
        assertTrue(jumpy720.qualityPoints() > even540.qualityPoints());
        assertTrue(even540.consistency() > jumpy720.consistency());
        assertTrue("the steadier one wins by a little", even540.score() > jumpy720.score());
        // But a sharper picture still wins when both are about as steady.
        StreamProbe.Result even720 = made(true, true, 720, 3, 6);
        assertTrue(even720.score() > even540.score());
    }

    @Test public void tooSlowToKeepUp_ranksBelowAServerThroughThePhoneThatKeepsUp() {
        // The TV gets it by itself, but it arrives at a twentieth of its bitrate: it would keep stopping.
        StreamProbe.Result slow = made(true, true, 1080, 8.6, 0.05);
        StreamProbe.Result phone = made(false, true, 1080, 3.7, 4);
        phone.relayOn = true;
        assertTrue(slow.direct());
        assertTrue(slow.cantKeepUp());
        assertTrue(phone.viaPhone());
        assertFalse(phone.cantKeepUp());
        assertTrue("keeping up through the phone beats stopping all the time", phone.score() > slow.score());
        assertTrue(slow.summary(), slow.summary().contains("✗ too slow to keep up (it arrives at 0.5 Mbps on average; it needs 8.6)"));
        String d = slow.details();
        assertTrue(d, d.contains("slowest 0.05×") && d.contains("✗ can't keep up"));
        // Slower than it plays at its slowest, but faster on average: it may buffer, it isn't hopeless.
        StreamProbe.Result shaky = made(true, true, 1080, 4, 0.9);
        shaky.samples.get(2).mbps = 8;
        shaky.stats();
        assertFalse(shaky.cantKeepUp());
        assertTrue(shaky.steadiness(), shaky.steadiness().contains("may buffer"));
        // When it's all there is, the title says what to expect.
        Map<String, StreamProbe.Result> res = new LinkedHashMap<>();
        res.put("Server 4", slow);
        assertEquals("Best for the TV now: Server 4 · too slow: expect pauses", Servers.title(res, java.util.Collections.singletonList("Server 4")));
    }

    @Test public void bitrateClaim_setAsideWhenThePiecesCarryFarLess() {
        StreamProbe.Result r = StreamProbe.measureForTv(base + "/claims/master.m3u8", null);
        assertTrue(r.error, r.ok);
        assertEquals(40.0, r.claimedMbps, 0.001);
        assertEquals("what the pieces carry: 150 KB a second", 1.2, r.needMbps, 0.01);
        assertTrue(r.claimSetAside());
        assertTrue(r.details(), r.details().contains("needs 1.2 Mbps (what its pieces carry; its playlist claims 40.0)"));
        assertTrue("it keeps up easily with what it really needs", r.steady());
        // A claim within reason (a playlist names its peak) stays.
        StreamProbe.Result fair = StreamProbe.measureForTv(base + "/a/master.m3u8", null);
        assertEquals(3.0, fair.needMbps, 0.001);
        assertFalse(fair.claimSetAside());
    }

    @Test public void ranking_playsOnTv_thenSteady_thenQuality() {
        StreamProbe.Result steady540 = made(true, true, 540, 3, 2.0), shaky1080 = made(true, true, 1080, 6, 0.9),
                browser1080 = made(false, false, 1080, 3, 5), steady1080 = made(true, true, 1080, 4, 3), noCors = made(true, false, 1080, 4, 3);
        assertTrue(steady540.steady());
        assertFalse(shaky1080.steady());
        assertTrue("steady beats sharper but buffering", steady540.score() > shaky1080.score());
        assertTrue("the TV can play it beats anything browser-only", shaky1080.score() > browser1080.score());
        assertTrue("among steady ones, the sharper wins", steady1080.score() > steady540.score());
        assertTrue("the TV's player allowed (CORS) beats not allowed", steady1080.score() > noCors.score());
        // What the TV did before counts: a server it keeps refusing drops.
        StreamProbe.Result refusedBefore = made(true, true, 1080, 4, 3);
        refusedBefore.tvFailed = 2;
        assertTrue(steady540.score() > refusedBefore.score());
        assertTrue(refusedBefore.summary().contains("on your TV before: refused 2×"));
        Map<String, StreamProbe.Result> res = new LinkedHashMap<>();
        res.put("Server 1", browser1080);
        res.put("Server 2", steady540);
        List<String> rk = new ArrayList<>(res.keySet());
        rk.sort((a, b) -> Double.compare(res.get(b).score(), res.get(a).score()));
        assertEquals("Server 2", Servers.best(res, rk));
    }

    /** A hand-made result: slowest piece [minHeadroom]× what a [need] Mbps stream needs. */
    static StreamProbe.Result made(boolean tvOk, boolean cors, int height, double need, double minHeadroom) {
        StreamProbe.Result r = new StreamProbe.Result();
        r.ok = true;
        r.tvOk = tvOk;
        r.corsChecked = true;
        r.corsOk = cors;
        r.cors = cors ? "*" : "none";
        r.height = height;
        r.needMbps = need;
        for (int i = 0; i < 3; i++) {
            StreamProbe.Sample s = new StreamProbe.Sample();
            s.ok = true;
            s.mbps = need * minHeadroom * (1 + i * 0.1);
            s.segSeconds = 4;
            s.ms = 500;
            s.complete = true;
            r.samples.add(s);
        }
        r.stats();
        r.startMs = 800;
        return r;
    }

    // ------------------------------------------------------------------ the TV's player: format, CORS, history

    @Test public void fmp4Stream_theTvIsToldItsFormat() throws Exception {
        assertEquals("ts", StreamProbe.sniffFormat(ts(400)));
        assertEquals("fmp4", StreamProbe.sniffFormat(fmp4(64)));
        assertEquals("aac", StreamProbe.sniffFormat(new byte[]{'I', 'D', '3', 4, 0, 0, 0, 0}));
        assertEquals("webm", StreamProbe.sniffFormat(new byte[]{0x1A, 0x45, (byte) 0xDF, (byte) 0xA3, 0, 0, 0, 0}));
        assertNull(StreamProbe.sniffFormat("hello world".getBytes()));

        String url = base + "/cmaf/master.m3u8";
        StreamProbe.Info in = StreamProbe.inspect(url);
        assertNull(in.refused);
        assertEquals("fmp4", in.format);
        assertTrue(in.corsOk);
        JSONObject media = new JSONObject(Chromecast.loadJson(url, CastMedia.HLS, "x", 1)).getJSONObject("media");
        assertEquals("fmp4", media.getString("hlsSegmentFormat"));
        assertEquals("fmp4", media.getString("hlsVideoSegmentFormat"));
        // TS streams stay "ts", as before.
        StreamProbe.inspect(base + "/a/master.m3u8");
        assertEquals("ts", new JSONObject(Chromecast.loadJson(base + "/a/master.m3u8", CastMedia.HLS, "x", 1)).getJSONObject("media").getString("hlsSegmentFormat"));
        assertTrue(TvLog.text().contains("tvcheck") && TvLog.text().contains("format fmp4"));

        // Casting an fMP4 stream: the check runs with the cast and the TV's LOAD says fmp4.
        StreamProbe.forget();
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        Chromecast.cast(app, new Chromecast.Device("Den TV", "127.0.0.1", tv.ss.getLocalPort(), null), url, CastMedia.HLS, "");
        JSONObject load = tv.next("LOAD");
        assertEquals("fmp4", load.getJSONObject("media").getString("hlsSegmentFormat"));
        assertTrue(TvLog.text().contains("telling the TV the pieces are fmp4"));
    }

    @Test public void tvHistory_remembersWhatPlayedAndWhatTheTvRefused() throws Exception {
        TvRelay.setEnabled(app, false); // without the phone relay (RelayTest covers it)
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        final Chromecast.Session s = Chromecast.cast(app, new Chromecast.Device("Den TV", "127.0.0.1", tv.ss.getLocalPort(), null),
                "https://good.example/live/index.m3u8", CastMedia.HLS, "");
        tv.next("LOAD");
        ChromecastTest.waitFor(() -> "PLAYING".equals(s.state.playerState));
        ChromecastTest.waitFor(() -> TvHistory.of(app, "https://good.example/other.m3u8")[0] == 1);
        // Another stream from a server the TV refuses.
        s.switchTo("https://bad.example/live/index.m3u8", CastMedia.HLS);
        int id = tv.next("LOAD").getInt("requestId");
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"LOAD_FAILED\",\"requestId\":" + id + "}");
        // Its pieces' format was unknown: one more try without naming it; refused again.
        id = tv.next("LOAD").getInt("requestId");
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"LOAD_FAILED\",\"requestId\":" + id + "}");
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"MEDIA_STATUS\",\"status\":[{\"mediaSessionId\":4,\"playerState\":\"IDLE\",\"idleReason\":\"ERROR\"}]}");
        ChromecastTest.waitFor(() -> TvHistory.of(app, "https://bad.example/x.m3u8")[1] == 1);
        assertEquals("counted once, though the TV reports it twice", 1, TvHistory.of(app, "https://bad.example/x.m3u8")[1]);
        assertTrue(TvLog.text(), TvLog.text().contains("tvhistory: bad.example: refused"));
        // Clear data → Chromecast forgets it.
        PrivacyTools.forgetChromecast(app);
        assertEquals(0, TvHistory.of(app, "https://good.example/x")[0]);
    }

    @Test public void tvHistory_countsForTheSameSitesOtherEdgeServers() {
        TvHistory.failed(app, "https://prod-e2.edgecdn.example/hmk/a/index.m3u8", "LOAD_FAILED");
        TvHistory.failed(app, "https://prod-e3.edgecdn.example/hmk/b/index.m3u8", "LOAD_FAILED");
        int[] h = TvHistory.of(app, "https://prod-e5.edgecdn.example/hmk/c/index.m3u8");
        assertEquals("never played", 0, h[0]);
        assertEquals("refused twice by the site's servers", 2, h[1]);
        assertEquals("from the family", 1, h[2]);
        assertTrue(TvHistory.refusedOnly(app, "https://prod-e9.edgecdn.example/x.m3u8", 2));
        // A host's own record wins over its family's.
        TvHistory.played(app, "https://prod-e5.edgecdn.example/hmk/c/index.m3u8");
        assertArrayEquals(new int[]{1, 0, 0}, TvHistory.of(app, "https://prod-e5.edgecdn.example/other.m3u8"));
        // Shared names (dynamic DNS) aren't one family.
        assertNull(TvHistory.group("someone.sytes.net"));
        assertNull(TvHistory.group("example.com"));
        assertEquals("~edgecdn.example", TvHistory.group("prod-e2.edgecdn.example"));
        // The tester ranks a server the TV keeps refusing below the ones that play.
        StreamProbe.Result r = new StreamProbe.Result();
        r.ok = true; r.tvOk = true; r.tvFailed = 2; r.tvFamily = true;
        assertTrue(r.tvLine(), r.tvLine().contains("refused this server 2×"));
        StreamProbe.Result good = new StreamProbe.Result();
        good.ok = true; good.tvOk = true;
        assertTrue(good.score() > r.score() + 800);
    }

    @Test public void hiddenPage_outOfSight_keepsAViewport_andActsVisible() {
        ServerJobs jobs = ServerJobs.get(app);
        jobs.detach();
        android.widget.FrameLayout box = new android.widget.FrameLayout(app);
        StreamFinder f = new StreamFinder(app, box);
        f.listServers("https://streams.example/game", s -> {});
        assertEquals("a TV-sized viewport though on no screen", 1280, f.web.getMeasuredWidth());
        assertEquals(720, f.web.getMeasuredHeight());
        String js = Servers.clickJs("Server 2");
        assertTrue(js.startsWith(Servers.AWAKE_JS));
        assertTrue(js.contains("visibilityState") && js.contains("loading='eager'"));
        assertTrue(Servers.stateJs("Server 2").contains("button found"));
        f.stop();
    }

    @Test public void pieces_describedForTheLog_evenWhenDisguised() {
        byte[] ts = new byte[600];
        for (int i = 0; i < 3; i++) ts[i * 188] = 0x47;
        assertEquals("TS", StreamProbe.describePiece(ts, "video/mp2t"));
        byte[] png = new byte[700];
        png[0] = (byte) 0x89; png[1] = 'P'; png[2] = 'N'; png[3] = 'G';
        for (int i = 0; i < 3; i++) png[70 + i * 188] = 0x47;
        assertEquals(70, StreamProbe.tsStart(png));
        assertEquals("TS after 70 bytes (disguised as PNG), served as image/png", StreamProbe.describePiece(png, "image/png"));
        assertTrue(StreamProbe.describePiece(new byte[]{1, 2, 3, 4, 5}, null).startsWith("unknown: starts 01 02 03 04 05"));
        assertEquals("Let's Encrypt", StreamProbe.dnPart("CN=R11,O=Let's Encrypt,C=US"));
        assertEquals("Root CA", StreamProbe.dnPart("CN=Root CA"));
    }

    @Test public void contentChecks_sendTheBrowsersIdentity() {
        Map<String, String> h = new java.util.HashMap<>();
        h.put("Referer", "https://player.example/embed/1");
        Map<String, String> x = StreamSniff.browserExtras("https://cdn.example/m/token", h, "Mozilla/5.0 (Linux; Android 16) Chrome");
        assertEquals("Mozilla/5.0 (Linux; Android 16) Chrome", x.get("User-Agent"));
        assertEquals("https://player.example", x.get("Origin"));
        // Same host: no Origin (a browser wouldn't send one); a listed User-Agent is kept.
        h.put("User-Agent", "Page UA");
        x = StreamSniff.browserExtras("https://player.example/m/token", h, "Mozilla/5.0");
        assertTrue(x.toString(), x.isEmpty());
    }

    // ------------------------------------------------------------------ hidden addresses, silence

    static android.webkit.WebResourceRequest req(String url, String accept) {
        return new android.webkit.WebResourceRequest() {
            @Override public Uri getUrl() { return Uri.parse(url); }
            @Override public boolean isForMainFrame() { return false; }
            @Override public boolean isRedirect() { return false; }
            @Override public boolean hasGesture() { return false; }
            @Override public String getMethod() { return "GET"; }
            @Override public Map<String, String> getRequestHeaders() {
                Map<String, String> m = new java.util.HashMap<>();
                m.put("Accept", accept);
                m.put("Referer", "https://player.example/embed/1");
                return m;
            }
        };
    }

    @Test public void hiddenPage_recognizesPlaylistsByContent_andRefusesAnythingThatWouldMakeSound() {
        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        StreamFinder f = rc.get().finder;
        f.listServers("https://streams.example/game", s -> {});
        android.webkit.WebViewClient c = f.web.getWebViewClient();
        // A playlist behind an address that doesn't say so (like ".../m/<token>"): recognized, and let through.
        assertNull(c.shouldInterceptRequest(f.web, req(base + "/m/abc123token", "*/*")));
        assertEquals(base + "/m/abc123token", f.lastStream);
        assertTrue(TvLog.text().contains("a playlist without a playlist address"));
        // Video without a file extension (like ".../sh/access/<code>"): refused, so nothing plays out loud.
        android.webkit.WebResourceResponse v = c.shouldInterceptRequest(f.web, req(base + "/sh/access/c29tZWNvZGU", "*/*"));
        assertNotNull(v);
        assertEquals(404, v.getStatusCode());
        assertEquals(1, f.silenced.get());
        // Scripts, styles, images and page documents aren't touched.
        assertNull(c.shouldInterceptRequest(f.web, req(base + "/player.js", "*/*")));
        assertNull(c.shouldInterceptRequest(f.web, req(base + "/frame", "text/html,application/xhtml+xml")));
        assertNull(c.shouldInterceptRequest(f.web, req(base + "/pic", "image/avif,image/webp")));
        rc.pause().stop().destroy();
    }

    @Test public void tester_aStuckPage_isLoadedAfreshOnce_andTheServerTriedAgain() throws Exception {
        Servers.RELOAD_SETTLE_MS = 500;
        Servers.forgetSeen();
        final boolean[] reloaded = {false};
        final String[] last = {null};
        final long[] at = {0};
        final List<String> clicks = new ArrayList<>();
        // A page whose buttons do nothing until it's loaded afresh; then Server 2 plays.
        Servers.Page page = new Servers.Page() {
            @Override public void eval(String js, android.webkit.ValueCallback<String> cb) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("var l=\"(Server \\d)\"").matcher(js);
                if (m.find()) {
                    clicks.add(m.group(1) + (js.contains("pointerdown") ? " (finger)" : ""));
                    if (reloaded[0] && m.group(1).equals("Server 2")) { last[0] = base + "/a/media.m3u8"; at[0] = android.os.SystemClock.uptimeMillis(); }
                }
                if (cb != null) cb.onReceiveValue("\"ok\"");
            }
            @Override public void open(String url) {}
            @Override public String lastStream() { return last[0]; }
            @Override public long lastStreamAt() { return at[0]; }
            @Override public Map<String, String> lastStreamHeaders() { return null; }
            @Override public String pageUrl() { return "https://streams.example/game"; }
            @Override public android.content.Context context() { return app; }
            @Override public void startVideo() {}
            @Override public void reload() { reloaded[0] = true; }
            @Override public String where() { return "out of sight"; }
        };
        final Map<String, StreamProbe.Result>[] done = new Map[1];
        Servers.test(page, FinderTest.srv("Server 1", "Server 2"), new Servers.Progress() {
            @Override public void step(String label, int index, int count) {}
            @Override public void done(Map<String, StreamProbe.Result> results, List<String> ranked) { done[0] = results; }
        });
        for (int k = 0; k < 3000 && done[0] == null; k++) { ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS); Thread.sleep(2); }
        assertNotNull("the test finished", done[0]);
        assertTrue(reloaded[0]);
        String log = TvLog.text();
        assertTrue(log, log.contains("Server 1: nothing came of the clicks (the page seems stuck, out of sight); loading it afresh"));
        assertTrue("the second try presses like a finger", clicks.contains("Server 1 (finger)"));
        assertEquals("loaded afresh once only", 1, log.split("loading it afresh", -1).length - 1);
        assertTrue(done[0].get("Server 1").error, done[0].get("Server 1").error.startsWith("no video started"));
        assertTrue("after loading afresh, the next server plays", done[0].get("Server 2").ok);
    }

    @Test public void contentCheck_refusedWithoutAReferer_asksAgainAsThePlayersFrame() {
        String[] why = new String[1];
        Map<String, String> none = new java.util.HashMap<>();
        assertNull(StreamSniff.kind(base + "/guarded/live/1234.js", none, "Mozilla/5.0", why));
        assertTrue(why[0], why[0].startsWith("HTTP 403 (sent User-Agent"));
        assertEquals(StreamSniff.HLS, StreamSniff.kind(base + "/guarded/live/1234.js", none, "Mozilla/5.0", why, "https://player.example/embed/1"));
        // A request that had its Referer isn't asked again.
        Map<String, String> ref = new java.util.HashMap<>();
        ref.put("Referer", "https://player.example/embed/1");
        assertEquals(StreamSniff.HLS, StreamSniff.kind(base + "/guarded/live/1234.js", ref, null, why, null));
    }

    @Test public void livePlaylist_unchangedForLessThanAPieceAndAHalf_isntCalledStalled() {
        StreamProbe.Result.STALL_AFTER_PIECES = 1.5;
        StreamProbe.Result r = new StreamProbe.Result();
        r.ok = true; r.live = true; r.targetDuration = 7;
        long t0 = 1_000_000_000L;
        r.changedAt = t0;
        r.noteRefresh(false, t0 + 6_000_000_000L);    // 6 s on 7 s pieces: too soon to tell
        assertFalse(r.refreshChecked);
        assertFalse(r.stalled());
        r.noteRefresh(false, t0 + 45_000_000_000L);   // 45 s: stalled
        assertTrue(r.stalled());
        assertEquals(45, r.stillSeconds());
        r.noteRefresh(true, t0 + 50_000_000_000L);
        assertFalse(r.stalled());
    }

    @Test public void jsonAnswers_tellTheirKeysNotTheirValues() {
        String h = StreamSniff.jsonHint("{\"schema\":2,\"src\":\"https://x.example/live/a.m3u8\",\"token\":\"SECRET\"}".getBytes());
        assertEquals("; keys schema, src, token; names an .m3u8", h);
        assertFalse(h.contains("SECRET"));
        assertEquals("", StreamSniff.jsonHint("<html>".getBytes()));
    }

    @Test public void jsonPlaylist_isTurnedIntoHls_andGoesThroughThePhone() {
        String m = JsonPlaylist.toM3u8("{\"target_duration\":4,\"sequence\":7,\"segments\":[{\"sn\":7,\"cc\":0,\"duration\":4,\"url\":\"a/7.ts\"},"
                + "{\"sn\":8,\"cc\":1,\"duration\":3.5,\"url\":\"https://cdn.example/8.ts\"}]}", "https://h.example/cdn/hls/list.json");
        assertEquals("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:7\n#EXTINF:4.000,\nhttps://h.example/cdn/hls/a/7.ts\n"
                + "#EXT-X-DISCONTINUITY\n#EXTINF:3.500,\nhttps://cdn.example/8.ts\n", m);
        assertNull(JsonPlaylist.toM3u8("{\"a\":1}", "https://h.example/x.json"));
        assertNull(JsonPlaylist.toM3u8("#EXTM3U", "https://h.example/x.m3u8"));
        assertEquals("content checks recognize it", StreamSniff.HLS, StreamSniff.kindOf("{\"schema_version\":1,\"segments\":[{\"url\":\"a.ts\"".getBytes(), "application/json"));
        // The tester measures it as the playlist it stands for: live and moving, but not for the TV by itself.
        StreamProbe.Result r = StreamProbe.measureForTv(base + "/jsonlive/list.json", null);
        assertTrue(r.error, r.ok);
        assertTrue(r.jsonPlaylist);
        assertTrue(r.live && r.advancing);
        assertFalse(r.direct());
        assertFalse(r.playsOnTv());
        assertTrue(r.tvLine(), r.tvLine().contains("JSON") && r.tvLine().contains("TV can't read it"));
        r.relayOn = true;
        assertTrue(r.viaPhone());
        assertTrue(r.tvLine(), r.tvLine().startsWith("📡 plays through your phone (its playlist is its player's own JSON"));
        assertTrue(StreamProbe.inspect(base + "/jsonlive/list.json").json);
    }

    @Test public void clicks_pickTheButtonOnShow() {
        String js = Servers.clickJs("Server 2", true);
        assertTrue(js.contains("getBoundingClientRect") && js.contains("pointerdown") && js.contains("touchstart"));
        assertFalse(Servers.clickJs("Server 2").contains("pointerdown"));
        assertTrue(Servers.stateJs("Server 2").contains("on show"));
    }

    @Test public void hiddenPage_findsAPlaylistDressedAsAScript_andSilencesPiecesDressedSo() {
        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        StreamFinder f = rc.get().finder;
        f.listServers("https://streams.example/game", s -> {});
        android.webkit.WebViewClient c = f.web.getWebViewClient();
        String list = base + "/live/game1080p/1234.js?t=1";
        assertNull(c.shouldInterceptRequest(f.web, req(list, "*/*")));
        assertEquals(list, f.lastStream);
        // Its pieces, dressed up the same way: refused (silence); the next ones from that folder without another check.
        assertEquals(404, c.shouldInterceptRequest(f.web, req(base + "/live/game1080p/seg7.js", "*/*")).getStatusCode());
        int checks = f.sniffs.get();
        assertEquals(404, c.shouldInterceptRequest(f.web, req(base + "/live/game1080p/seg8.js", "*/*")).getStatusCode());
        assertEquals("no second check for that folder", checks, f.sniffs.get());
        // The playlist itself, fetched again, still goes through.
        assertNull(c.shouldInterceptRequest(f.web, req(base + "/live/game1080p/1234.js?t=2", "*/*")));
        // A picture loaded as a picture, or a script off video-like paths, isn't touched.
        assertNull(c.shouldInterceptRequest(f.web, req(base + "/live/game1080p/poster.png", "image/avif,image/webp")));
        assertNull(c.shouldInterceptRequest(f.web, req(base + "/player.js", "*/*")));
        rc.pause().stop().destroy();
    }

    @Test public void visiblePage_findsAPlaylistDressedAsAScript() throws Exception {
        Intent i = new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, "https://streams.example/game")
                .putExtra(TvBrowserActivity.EXTRA_CAST, true).putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true);
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, i).setup();
        TvBrowserActivity b = bc.get();
        WebView web = (WebView) SmokeTest.findType(b.getWindow().getDecorView(), WebView.class);
        android.webkit.WebViewClient c = web.getWebViewClient();
        assertNull("this page plays as usual", c.shouldInterceptRequest(web, req(base + "/live/game1080p/1234.js?t=1", "*/*")));
        ServerTest.until(() -> !b.foundMedia().isEmpty());
        assertEquals(base + "/live/game1080p/1234.js?t=1", b.bestMedia().url);
        bc.pause().stop().destroy();
    }

    @Test public void log_keepsTheEndOfLongAddresses() {
        String token = new String(new char[200]).replace('\0', 'A');
        String s = TvLog.url("https://cdn.example/sh/access/" + token + "/seg12.ts?token=SECRET");
        assertTrue(s, s.startsWith("https://cdn.example/sh/access/AAAA"));
        assertTrue(s, s.endsWith("AAAA/seg12.ts?…"));
        assertFalse(s.contains("SECRET"));
        assertTrue(s, s.length() <= 145);
        assertEquals("https://cdn.example/live/a.m3u8?…", TvLog.url("https://cdn.example/live/a.m3u8?token=SECRET"));
    }

    @Test public void visiblePage_findsAPlaylistWithoutAPlaylistAddress_whenVideoPiecesArrive() throws Exception {
        Intent i = new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, "https://streams.example/game")
                .putExtra(TvBrowserActivity.EXTRA_CAST, true).putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true);
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, i).setup();
        TvBrowserActivity b = bc.get();
        WebView web = (WebView) SmokeTest.findType(b.getWindow().getDecorView(), WebView.class);
        android.webkit.WebViewClient c = web.getWebViewClient();
        // The player fetched its playlist from an API address, then video pieces: the playlist is found by content.
        assertNull(c.shouldInterceptRequest(web, req(base + "/api/stream?id=7", "*/*")));
        assertNull("this page plays as usual: nothing blocked", c.shouldInterceptRequest(web, req(base + "/live/seg1.ts", "*/*")));
        ServerTest.until(() -> !b.foundMedia().isEmpty());
        assertEquals(base + "/api/stream?id=7", b.bestMedia().url);
        bc.pause().stop().destroy();
    }

    // ------------------------------------------------------------------ several channels; "Use" only saves

    static ServerJobs.ChannelResult result(String url, String name, StreamProbe.Result... rs) {
        ServerJobs.ChannelResult cr = new ServerJobs.ChannelResult(url, name);
        cr.results = new LinkedHashMap<>();
        for (int k = 0; k < rs.length; k++) cr.results.put("Server " + (k + 1), rs[k]);
        cr.ranked = new ArrayList<>(cr.results.keySet());
        cr.ranked.sort((a, b) -> Double.compare(cr.results.get(b).score(), cr.results.get(a).score()));
        return cr;
    }

    @Test public void results_useOnlySaves_andUseBestForAll() {
        Prefs.addChannel(app, "One", "https://one.example/live");
        Prefs.addChannel(app, "Two", "https://two.example/live");
        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity r = rc.get();
        ServerJobs jobs = ServerJobs.get(app);
        jobs.batch.add(result("https://one.example/live", "CH 1", made(false, false, 720, 3, 3), made(true, true, 540, 2, 3)));
        jobs.batch.add(result("https://two.example/live", "CH 2", made(true, true, 1080, 5, 3), made(true, true, 720, 3, 3)));
        jobs.batchSize = 2;
        jobs.unseen = true;
        assertTrue(jobs.status(), jobs.status().contains("2 channels tested: 2 with a server for the TV"));
        jobs.showResults(r);
        AlertDialog o = (AlertDialog) ShadowDialog.getLatestDialog();
        assertEquals("2 channels tested", shadowOf(o).getTitle().toString());
        assertTrue(o.getListView().getAdapter().getItem(0).toString().contains("CH 1  ·  best: Server 2"));
        // One channel's list: "Use" saves it; nothing plays, the hidden page isn't loaded.
        shadowOf(o).clickOnItem(1);
        AlertDialog one = (AlertDialog) ShadowDialog.getLatestDialog();
        assertTrue(shadowOf(one).getTitle().toString().startsWith("CH 2 · Best for the TV now: Server 1"));
        one.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        ShadowLooper.idleMainLooper();
        assertEquals("Server 1", Prefs.channelServer(app, "https://two.example/live"));
        assertNull("nothing cast", Chromecast.session());
        assertFalse("no channel opened", r.finder.busy());
        assertNull(shadowOf(r).getNextStartedActivity());
        // Back to the overview: use the best for all.
        jobs.showResults(r);
        AlertDialog o2 = (AlertDialog) ShadowDialog.getLatestDialog();
        o2.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        ShadowLooper.idleMainLooper();
        assertEquals("Server 2", Prefs.channelServer(app, "https://one.example/live"));
        assertEquals("Server 1", Prefs.channelServer(app, "https://two.example/live"));
        assertNull(Chromecast.session());
        rc.pause().stop().destroy();
    }

    @Test public void testChannels_pickSomeOrAll_runOneAfterAnother() {
        Prefs.addChannel(app, "One", "https://one.example/live");
        Prefs.addChannel(app, "Two", "https://two.example/live");
        Prefs.addChannel(app, "Three", "https://three.example/live");
        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity r = rc.get();
        r.getWindow().getDecorView().findViewWithTag("ch:testmany").performClick();
        AlertDialog d = (AlertDialog) ShadowDialog.getLatestDialog();
        assertEquals("Test which channels?", shadowOf(d).getTitle().toString());
        assertEquals(3, d.getListView().getAdapter().getCount());
        d.getButton(DialogInterface.BUTTON_NEUTRAL).performClick(); // Select all
        assertTrue(d.isShowing());
        assertEquals("Select none", d.getButton(DialogInterface.BUTTON_NEUTRAL).getText().toString());
        for (int k = 0; k < 3; k++) assertTrue(d.getListView().isItemChecked(k));
        d.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        ShadowLooper.idleMainLooper();
        ServerJobs jobs = ServerJobs.get(app);
        assertTrue(jobs.running);
        assertEquals(3, jobs.batchSize);
        assertEquals("https://one.example/live", jobs.url);
        assertEquals(2, jobs.queue.size());
        assertTrue(jobs.status(), jobs.status().contains("CH 1's servers (1 of 3)"));
        assertTrue("its page is loading out of sight", jobs.finder.busy());
        // A channel already waiting isn't added twice; a new one joins the queue.
        List<String[]> more = new ArrayList<>();
        more.add(new String[]{"https://three.example/live", "CH 3"});
        more.add(new String[]{"https://four.example/live", "CH 4"});
        jobs.startMany(app, more);
        assertEquals(3, jobs.queue.size());
        jobs.stop();
        assertFalse(jobs.running);
        rc.pause().stop().destroy();
    }
    // ------------------------------------------------------------------ the same answer when tested again

    /** A test of a server that plays on the TV: its pieces' speeds (0 = a piece that failed) and waits for the first byte. */
    static StreamProbe.Result look(int height, double need, double seg, double[] mbps, long[] ttfb) {
        StreamProbe.Result r = new StreamProbe.Result();
        r.ok = true; r.tvOk = true; r.corsChecked = true; r.corsOk = true; r.cors = "*";
        r.height = height; r.needMbps = need; r.live = true; r.targetDuration = seg;
        for (int i = 0; i < mbps.length; i++) {
            StreamProbe.Sample s = new StreamProbe.Sample();
            s.ok = mbps[i] > 0;
            if (s.ok) {
                s.mbps = mbps[i];
                s.segSeconds = seg;
                s.bytes = (long) (need * seg / 8 * 1e6);
                s.ms = (long) (s.bytes * 8 / 1e6 / mbps[i] * 1000);
                s.ttfbMs = ttfb == null ? 100 : ttfb[i];
                s.complete = true;
            }
            r.samples.add(s);
        }
        r.stats();
        r.startMs = 800;
        return r;
    }

    /** [now] judged together with the tests before it ([before]: newest first). */
    static StreamProbe.Result after(StreamProbe.Result now, StreamProbe.Result... before) {
        for (StreamProbe.Result b : before) now.earlier.add(b.snapshot());
        return now;
    }

    @Test public void testedAgain_theScoresAndThePickHold_likeThreeTestsInARow() {
        // Three tests of one page within minutes. A sharp server (7 Mbps): fine, then one piece fails, then one
        // piece waits 2.7 s for its first byte. A plain one (1.5 Mbps): fine all along.
        double[][] sharpMbps = {{38, 45, 50, 23, 55}, {13, 22, 28, 46, 0}, {13, 32, 52, 29, 18}};
        long[][] sharpWait = {null, null, {100, 100, 100, 2694, 100}};
        double[][] plainMbps = {{42, 55, 65, 20, 30}, {27, 32, 39, 19, 25}, {34, 36, 37, 21, 61}};
        double[] plainNeed = {1.49, 1.52, 1.58};
        StreamProbe.Result[] sharp = new StreamProbe.Result[3], plain = new StreamProbe.Result[3], sharpAlone = new StreamProbe.Result[3];
        for (int k = 0; k < 3; k++) {
            sharpAlone[k] = look(0, 7, 4, sharpMbps[k], sharpWait[k]);
            sharp[k] = look(0, 7, 4, sharpMbps[k], sharpWait[k]);
            plain[k] = look(0, plainNeed[k], 7, plainMbps[k], null);
            for (int j = k - 1; j >= 0; j--) { sharp[k].earlier.add(sharp[j].snapshot()); plain[k].earlier.add(plain[j].snapshot()); }
        }
        // One failed piece of five isn't a cliff any more: something is lost, not the whole 300 of "steady".
        assertFalse(sharpAlone[1].steady());
        double lost = sharpAlone[0].score() - sharpAlone[1].score();
        assertTrue("a hiccup costs something: " + lost, lost > 60);
        assertTrue("…but not everything: " + lost, lost < 250);
        // Judged with the tests before, the scores move far less than each test alone.
        double swingAlone = spread(sharpAlone), swing = spread(sharp);
        assertTrue(swing + " < " + swingAlone, swing < swingAlone * 0.75);
        assertTrue("a server that's fine every time scores the same every time: " + spread(plain), spread(plain) <= 12);
        // The same picture gets the same quality points, measured at 1.49 Mbps or 1.58.
        assertTrue(Math.abs(plain[0].qualityPoints() - plain[2].qualityPoints()) <= 2);
        // The pick: the sharp one at first (clearly ahead); once it hiccups, the plain one, and it stays: the sharp
        // one's hiccups are remembered, so a good test right after doesn't swing it back.
        Map<String, StreamProbe.Result> res = new java.util.LinkedHashMap<>();
        String pick = null;
        String[] picks = new String[3];
        for (int k = 0; k < 3; k++) {
            res.put("Sharp", sharp[k]);
            res.put("Plain", plain[k]);
            pick = Servers.rank(res, pick).get(0);
            picks[k] = pick;
        }
        assertEquals("Sharp", picks[0]);
        assertEquals("Plain", picks[1]);
        assertEquals("Plain", picks[2]);
        // After its hiccups, with nothing wrong for a while, a server is steady again.
        StreamProbe.Result fine = look(0, 7, 4, sharpMbps[0], null);
        assertTrue(after(fine, look(0, 7, 4, sharpMbps[0], null), sharpAlone[1]).steady());
        assertTrue(fine.steadiness(), fine.steadiness().contains("trouble with 1 of 15 pieces over 3 tests"));
    }

    static double spread(StreamProbe.Result[] rs) {
        double lo = Double.MAX_VALUE, hi = 0;
        for (StreamProbe.Result r : rs) { lo = Math.min(lo, r.score()); hi = Math.max(hi, r.score()); }
        return hi - lo;
    }

    @Test public void aTie_keepsThePickFromBefore_aRealLeadChangesIt() {
        StreamProbe.Result a = made(true, true, 720, 3, 6), b = made(true, true, 720, 3, 6);
        b.startMs = 2800; // a hair behind (10 points)
        Map<String, StreamProbe.Result> res = new java.util.LinkedHashMap<>();
        res.put("A", a);
        res.put("B", b);
        assertTrue(a.score() - b.score() > 0 && a.score() - b.score() <= Servers.TIE);
        assertEquals("no pick before: the higher score", "A", Servers.rank(res, null).get(0));
        List<String> kept = Servers.rank(res, "B");
        assertEquals("B was the pick and is within a tie: it stays", "B", kept.get(0));
        assertTrue(Servers.keptPick(res, kept));
        String[] lines = Servers.lines(res, kept);
        assertTrue(lines[0], lines[0].startsWith("⭐  B  ·  score " + Math.round(b.score()) + "\nstays your pick: A is within " + Servers.TIE + " points"));
        assertTrue("every server shows its score", lines[1].startsWith("A  ·  score " + Math.round(a.score()) + "\n"));
        assertTrue(lines[1], lines[1].endsWith("quality " + a.qualityPoints() + " · steadiness " + a.consistency()));
        // Clearly behind: the pick changes.
        res.put("B", made(true, true, 360, 3, 6));
        assertEquals("A", Servers.rank(res, "B").get(0));
        assertEquals("a server that's gone isn't kept", "A", Servers.rank(res, "C").get(0));
        // A failed server shows no score.
        StreamProbe.Result dead = new StreamProbe.Result();
        dead.error = "no video started in 10 s";
        res.put("B", dead);
        assertEquals("B\n✗ no video started in 10 s", Servers.lines(res, Servers.rank(res, null))[1]);
    }

    @Test public void quality_fromTheBitrate_isOneSmoothScale() {
        int last = 5;
        for (double m = 0.1; m <= 20; m += 0.1) {
            int q = StreamProbe.Result.bitratePoints(m);
            assertTrue(m + " Mbps: " + q + " after " + last, q >= last && q - last <= 4);
            last = q;
        }
        assertEquals(80, last);
        // About what each resolution gets: 540p's 2 Mbps, 720p's 4-7, 1080p's 10 and more.
        assertEquals(45, StreamProbe.Result.bitratePoints(2));
        assertTrue(Math.abs(StreamProbe.Result.bitratePoints(5.5) - 60) <= 3);
        assertTrue(StreamProbe.Result.bitratePoints(12) >= 70);
    }

    @Test public void tooSlowEveryOtherTest_isTooSlow_untilItKeepsUpForAWhile() {
        double[] crawl = {0.6, 2.0, 3.0, 1.5, 2.5}, fair = {8.5, 14, 17, 9, 18};
        StreamProbe.Result bad = look(0, 6, 6, crawl, new long[]{4000, 1200, 900, 1500, 2000});
        assertTrue(bad.cantKeepUp());
        // A minute later it happens to keep up: by that test alone it would be back among the good ones.
        StreamProbe.Result lucky = look(0, 6, 6, fair, null);
        assertFalse(lucky.cantKeepUp());
        double alone = lucky.score();
        after(lucky, bad);
        assertTrue("too slow a minute ago: it has to keep up twice in a row", lucky.cantKeepUp());
        assertFalse(lucky.cantKeepUpNow());
        assertTrue(lucky.steadiness(), lucky.steadiness().startsWith("✗ too slow to keep up in the test before this one"));
        assertTrue(lucky.score() < alone - 800);
        // What's remembered of that test is that it kept up by itself, so the next one that does is clear.
        assertFalse(lucky.snapshot().slow);
        assertTrue(bad.snapshot().slow);
        StreamProbe.Result third = after(look(0, 6, 6, fair, null), look(0, 6, 6, fair, null), bad);
        assertFalse(third.steadiness(), third.cantKeepUp());
    }

    @Test public void aPlayerAllowedOnlySomeOfTheTime_isSaid_andScoresBetweenAllowedAndNot() {
        StreamProbe.Result yes = made(true, true, 720, 3, 6), no = made(true, false, 720, 3, 6);
        StreamProbe.Result varies = after(made(true, true, 720, 3, 6), no);
        assertTrue(varies.corsVaries());
        assertTrue(varies.tvLine(), varies.tvLine().startsWith("📺? may not always play on the TV"));
        assertTrue(varies.score() < yes.score() && varies.score() > no.score());
        StreamProbe.Result back = after(made(true, false, 720, 3, 6), yes);
        assertEquals("whichever answer came this time", varies.score(), back.score(), 0.5);
        assertFalse(after(made(true, true, 720, 3, 6), yes).corsVaries());
    }

    @Test public void memory_keepsAFewNumbersPerServer_noAddresses_andForgets() {
        String page = "https://streams.example/game/1234?utm=x";
        Map<String, StreamProbe.Result> res = new java.util.LinkedHashMap<>();
        Map<String, String> streams = new java.util.HashMap<>();
        res.put("Server 1", look(0, 7, 4, new double[]{13, 22, 28, 46, 0}, null));
        streams.put("Server 1", "https://edge-7.videos.example/secret-token/live/index.m3u8");
        StreamProbe.Result dead = new StreamProbe.Result();
        res.put("Server 2", dead);
        assertTrue(TestMemory.earlier(app, page, "Server 1", streams.get("Server 1")).isEmpty());
        TestMemory.note(app, page, res, streams, "Server 1");
        // The next test of the page (its address differing only in what follows the "?"): what was found counts.
        List<StreamProbe.Earlier> e = TestMemory.earlier(app, "https://streams.example/game/1234", "Server 1", "https://edge-9.videos.example/other-token/live/index.m3u8");
        assertEquals(1, e.size());
        assertEquals(5, e.get(0).pieces);
        assertEquals(1, e.get(0).troubles);
        assertEquals(res.get("Server 1").consistencyNow(), e.get(0).consistency);
        assertTrue(e.get(0).corsChecked && e.get(0).corsOk);
        assertFalse(e.get(0).slow);
        assertEquals("Server 1", TestMemory.best(app, page));
        // Nothing for a server that didn't play, another page, or a button that now leads to another site.
        assertTrue(TestMemory.earlier(app, page, "Server 2", "https://edge-7.videos.example/x.m3u8").isEmpty());
        assertTrue(TestMemory.earlier(app, "https://streams.example/game/5678", "Server 1", streams.get("Server 1")).isEmpty());
        assertTrue(TestMemory.earlier(app, page, "Server 1", "https://elsewhere.example/live/index.m3u8").isEmpty());
        // What's kept: numbers and fingerprints, no page, no server name, no token.
        String kept = Prefs.sp(app).getString(TestMemory.PREF, "");
        assertFalse(kept, kept.contains("example") || kept.contains("secret") || kept.contains("game") || kept.contains("token"));
        // At most three tests a server, newest first.
        for (int k = 0; k < 4; k++) TestMemory.note(app, page, res, streams, null);
        assertEquals(TestMemory.RUNS, TestMemory.earlier(app, page, "Server 1", streams.get("Server 1")).size());
        assertNull("the last test picked none", TestMemory.best(app, page));
        // "Clear data → Chromecast" forgets it.
        PrivacyTools.forgetChromecast(app);
        assertTrue(TestMemory.earlier(app, page, "Server 1", streams.get("Server 1")).isEmpty());
    }

    @Test public void aStreamsOtherPlaylists_stillReloadingAfterASwitch_arentTheNextServers() throws Exception {
        assertTrue(Servers.sameStream("https://v.example/t0k/ch/index.m3u8", "https://v.example/t0k/ch/tracks-v1a1/mono.m3u8?x=1"));
        assertTrue(Servers.sameStream("https://v.example/t0k/ch/tracks-v1a1/mono.m3u8", "https://v.example/t0k/ch/index.m3u8"));
        assertFalse("another token: another load", Servers.sameStream("https://v.example/t0k/ch/index.m3u8", "https://v.example/t1k/ch/tracks-v1a1/mono.m3u8"));
        assertFalse("side by side may be two streams", Servers.sameStream("https://v.example/hls/one.m3u8", "https://v.example/hls/two.m3u8"));
        assertFalse("a whole site isn't one stream", Servers.sameStream("https://v.example/one.m3u8", "https://v.example/live/two.m3u8"));
        Servers.forgetSeen();
        // Server 1 is playing as the test starts: so far the page asked for its master playlist only. Its quality
        // level's playlist follows, and keeps reloading after Server 2 is clicked, until Server 2's own video comes.
        final String master = base + "/one/master.m3u8", level = base + "/one/v1/media.m3u8", two = base + "/two/media.m3u8";
        final String[] last = {master};
        final long[] at = {android.os.SystemClock.uptimeMillis()};
        final long[] clicked2 = {0};
        Servers.Page page = new Servers.Page() {
            @Override public void eval(String js, android.webkit.ValueCallback<String> cb) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("var l=\"(Server \\d)\"").matcher(js);
                if (m.find() && m.group(1).equals("Server 2") && clicked2[0] == 0) clicked2[0] = android.os.SystemClock.uptimeMillis();
                if (cb != null) cb.onReceiveValue("\"ok\"");
            }
            @Override public void open(String url) {}
            @Override public String lastStream() { tick(); return last[0]; }
            @Override public long lastStreamAt() { tick(); return at[0]; }
            void tick() {
                long now = android.os.SystemClock.uptimeMillis();
                if (clicked2[0] == 0) { if (!last[0].equals(level) && now - at[0] > 300) { last[0] = level; at[0] = now; } return; }
                long since = now - clicked2[0];
                if (since > 4000) { if (!last[0].equals(two)) { last[0] = two; at[0] = now; } }
                else if (since > 1000) { last[0] = level; at[0] = now; }   // Server 1's player, still reloading
            }
            @Override public Map<String, String> lastStreamHeaders() { return null; }
            @Override public String pageUrl() { return "https://streams.example/game"; }
            @Override public android.content.Context context() { return app; }
            @Override public void startVideo() {}
        };
        List<Servers.Server> servers = FinderTest.srv("Server 1", "Server 2");
        final Map<String, StreamProbe.Result>[] done = new Map[1];
        Servers.test(page, servers, new Servers.Progress() {
            @Override public void step(String label, int index, int count) {}
            @Override public void done(Map<String, StreamProbe.Result> results, List<String> ranked) { done[0] = results; }
        });
        for (int k = 0; k < 3000 && done[0] == null; k++) { ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS); Thread.sleep(2); }
        assertNotNull("the test finished", done[0]);
        String log = TvLog.text();
        assertTrue(log, log.contains("Server 1: video " + TvLog.url(master)));
        assertTrue("Server 2 got its own video, not Server 1's still reloading: " + log, log.contains("Server 2: video " + TvLog.url(two)));
        assertFalse(log, log.contains("Server 2: video " + TvLog.url(level)));
        // The test is remembered: the next one of this page counts it in.
        assertEquals(1, TestMemory.earlier(app, "https://streams.example/game", "Server 2", two).size());
        assertNotNull(TestMemory.best(app, "https://streams.example/game"));
    }

    @Test public void lateAgainAndAgain_cantKeepUp_evenWithItsWorstPieceSetAside() {
        // Three of five pieces took longer to get than to play; two fast ones pull the total near real time, and
        // without the slowest it would look fine.
        StreamProbe.Result r = look(0, 5.8, 6, new double[]{2.3, 6.8, 4.5, 41, 30}, new long[]{1191, 1389, 1000, 100, 100});
        assertTrue(r.keepUpRatio(true) < 1);
        assertEquals(3, r.latePieces());
        assertTrue(r.details(), r.cantKeepUp());
        // One late piece among quick ones is still a hiccup.
        StreamProbe.Result once = look(0, 5.8, 6, new double[]{2.3, 30, 35, 41, 30}, new long[]{1191, 100, 100, 100, 100});
        assertEquals(1, once.latePieces());
        assertFalse(once.cantKeepUp());
    }
}
