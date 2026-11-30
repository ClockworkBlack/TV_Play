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
}
