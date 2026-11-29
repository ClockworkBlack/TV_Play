package com.tvplay.fold;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlertDialog;
import android.app.Application;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.webkit.WebView;
import android.widget.TextView;

import com.sun.net.httpserver.HttpServer;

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
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import javax.net.SocketFactory;

/** Navigation buttons, channels casting by themselves, server switching and the server tester. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@LooperMode(LooperMode.Mode.PAUSED)
public class ServerTest {
    Application app;
    HttpServer cdn;
    String base;

    @Before public void setUp() throws Exception {
        app = RuntimeEnvironment.getApplication();
        Prefs.sp(app).edit().clear().putBoolean("d.notifask", true).putBoolean(GoogleHome.HINT_PREF, true).commit();
        Chromecast.testSockets = SocketFactory.getDefault();
        ServerJobs.reset();
        Servers.SECOND_LOOK_AFTER_MS = 300;
        StreamProbe.REFRESH_MIN_MS = 200;
        StreamProbe.REFRESH_MAX_MS = 400;
        StreamProbe.forget();
        StreamProbe.testAllowHttp = true;
        // A fake video server: a master playlist (2 qualities), a live media playlist, 500 KB segments.
        cdn = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        cdn.createContext("/", ex -> {
            String p = ex.getRequestURI().getPath();
            byte[] body;
            int code = 200;
            if (p.endsWith("master.m3u8")) {
                body = ("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\nlow.m3u8\n"
                        + "#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720\nhigh.m3u8\n").getBytes();
            } else if (p.endsWith("high.m3u8") || p.endsWith("low.m3u8")) {
                StringBuilder b = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:6\n");
                for (int i = 1; i <= 6; i++) b.append("#EXTINF:6.0,\nseg").append(i).append(".ts\n");
                body = b.toString().getBytes();
            } else if (p.endsWith(".ts")) {
                body = new byte[500_000];
            } else {
                code = 404;
                body = "nope".getBytes();
            }
            ex.getResponseHeaders().add("X-Path", p);
            ex.sendResponseHeaders(code, body.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(body); }
        });
        cdn.start();
        base = "http://127.0.0.1:" + cdn.getAddress().getPort();
    }

    @After public void tearDown() {
        ServerJobs.reset();
        Chromecast.stop();
        Chromecast.testSockets = null;
        StreamProbe.testAllowHttp = false;
        cdn.stop(0);
    }

    static void until(Callable<Boolean> c) throws Exception {
        long end = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < end) {
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
            if (c.call()) return;
            Thread.sleep(20);
        }
        fail("timed out");
    }

    TvBrowserActivity page(ActivityController<TvBrowserActivity>[] out, String url, boolean channel, boolean autoCast) {
        Intent i = new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, url)
                .putExtra(TvBrowserActivity.EXTRA_CAST, true).putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true)
                .putExtra(TvBrowserActivity.EXTRA_CHANNEL, channel).putExtra(TvBrowserActivity.EXTRA_AUTOCAST, autoCast);
        out[0] = Robolectric.buildActivity(TvBrowserActivity.class, i).setup();
        return out[0].get();
    }

    // ------------------------------------------------------------------ probe

    @Test public void probe_measuresTheBestQualityLikeAPlayer() {
        StreamProbe.Result r = StreamProbe.measure(base + "/s1/master.m3u8", null);
        assertTrue(r.error, r.ok);
        assertEquals("the best quality's bitrate", 2.0, r.needMbps, 0.001);
        assertTrue(r.mbps > 0);
        assertTrue(r.startMs >= 0);
        assertTrue(r.summary(), r.summary().contains("Mbps"));
        StreamProbe.Result bad = StreamProbe.measure(base + "/s2/missing.m3u8", null);
        assertFalse(bad.ok);
        assertEquals("server said 404", bad.error);
        assertTrue(bad.score() < r.score());
        StreamProbe.testAllowHttp = false;
        assertEquals("not a secure (https) address", StreamProbe.measure(base + "/s1/master.m3u8", null).error);
        assertEquals("not a secure (https) address", StreamProbe.measure("http://example.com/a.m3u8", null).error);
    }

    @Test public void probe_parsesPlaylists() {
        StreamProbe.Variant v = StreamProbe.bestVariant("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=500\na/low.m3u8\n"
                + "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=1,BANDWIDTH=900\nhttps://x.example/hi.m3u8\n", "https://cdn.example/live/master.m3u8");
        assertEquals("https://x.example/hi.m3u8", v.url);
        assertEquals(900, v.bandwidth);
        assertNull(StreamProbe.bestVariant("#EXTM3U\n#EXTINF:6,\na.ts\n", "https://c.example/m.m3u8"));
        String live = "#EXTM3U\n#EXTINF:6,\n1.ts\n#EXTINF:6,\n2.ts\n#EXTINF:6,\n3.ts\n#EXTINF:6,\n4.ts\n";
        assertEquals("https://c.example/p/2.ts", StreamProbe.pickSegment(live, "https://c.example/p/m.m3u8").url);
        assertEquals("https://c.example/p/1.ts", StreamProbe.pickSegment(live + "#EXT-X-ENDLIST\n", "https://c.example/p/m.m3u8").url);
        StreamProbe.Result smooth = new StreamProbe.Result(), slow = new StreamProbe.Result();
        smooth.ok = slow.ok = true;
        smooth.mbps = 12; smooth.needMbps = 4; smooth.startMs = 2500;
        slow.mbps = 3; slow.needMbps = 4; slow.startMs = 300;
        assertTrue("keeping up beats a fast start", smooth.score() > slow.score());
        assertTrue(slow.summary().contains("too slow"));
        assertTrue(smooth.summary().contains("smooth"));
    }

    // ------------------------------------------------------------------ navigation

    @Test public void navigation_pageToMenuToHome_andBackToThePage() {
        @SuppressWarnings("unchecked") ActivityController<TvBrowserActivity>[] pc = new ActivityController[1];
        TvBrowserActivity p = page(pc, "https://streams.example/home", false, false);
        TextView back = (TextView) p.getWindow().getDecorView().findViewWithTag("nav:menu");
        assertEquals(View.VISIBLE, back.getVisibility());
        assertEquals(Ui.NAV_BLUE, back.getCurrentTextColor());
        back.performClick();
        assertEquals(BrowserActivity.class.getName(), shadowOf(p).getNextStartedActivity().getComponent().getClassName());
        assertFalse("the page stays open", p.isFinishing());

        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity r = rc.get();
        View toPage = r.getWindow().getDecorView().findViewWithTag("nav:page");
        assertEquals("toggle back to the open page", View.VISIBLE, toPage.getVisibility());
        toPage.performClick();
        assertEquals(TvBrowserActivity.class.getName(), shadowOf(r).getNextStartedActivity().getComponent().getClassName());
        r.getWindow().getDecorView().findViewWithTag("nav:home").performClick();
        assertEquals(MainActivity.class.getName(), shadowOf(r).getNextStartedActivity().getComponent().getClassName());
        assertTrue(r.isFinishing());
        pc[0].pause().stop().destroy();
        rc.pause().stop().destroy();

        // No page open: no "Back to the page".
        ActivityController<BrowserActivity> rc2 = Robolectric.buildActivity(BrowserActivity.class).setup();
        assertEquals(View.GONE, rc2.get().getWindow().getDecorView().findViewWithTag("nav:page").getVisibility());
        rc2.pause().stop().destroy();
    }

    // ------------------------------------------------------------------ channels cast by themselves

    @Test public void channel_castsByItselfToItsChromecastTv() throws Exception {
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        Prefs.setChannelTarget(app, "cc", new Chromecast.Device("Den TV", "127.0.0.1", tv.ss.getLocalPort(), null));
        Prefs.addChannel(app, "One", "https://one.example/live");
        @SuppressWarnings("unchecked") ActivityController<TvBrowserActivity>[] pc = new ActivityController[1];
        TvBrowserActivity p = page(pc, "https://one.example/live", true, true);
        assertTrue(p.channelSwitchArmed());
        assertNotNull(p.autoCastTv);
        // It tries to start the video itself.
        ShadowLooper.idleMainLooper(TvBrowserActivity.AUTOPLAY_AT[0] + 100, TimeUnit.MILLISECONDS);
        WebView web = (WebView) SmokeTest.findType(p.getWindow().getDecorView(), WebView.class);
        assertEquals(TvBrowserActivity.PLAY_JS, shadowOf(web).getLastEvaluatedJavascript());
        // The video starts: straight to Den TV, no TV list.
        android.app.Dialog before = ShadowDialog.getLatestDialog();
        p.noteMedia(Uri.parse("https://cdn1.example/one.m3u8"));
        ShadowLooper.idleMainLooper();
        assertEquals("https://cdn1.example/one.m3u8", tv.next("LOAD").getJSONObject("media").getString("contentId"));
        assertEquals("Den TV", Chromecast.session().device.name);
        assertSame("no TV picker", before, ShadowDialog.getLatestDialog());
        assertEquals("https://one.example/live", Chromecast.session().pageUrl);
        pc[0].pause().stop().destroy();
    }

    // ------------------------------------------------------------------ servers

    @Test public void servers_switchWithTheTvFollowing_andAChannelRemembersItsServer() throws Exception {
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        Prefs.addChannel(app, "Game", "https://streams.example/game");
        @SuppressWarnings("unchecked") ActivityController<TvBrowserActivity>[] pc = new ActivityController[1];
        TvBrowserActivity p = page(pc, "https://streams.example/game", false, false);
        WebView web = (WebView) SmokeTest.findType(p.getWindow().getDecorView(), WebView.class);
        web.getWebViewClient().doUpdateVisitedHistory(web, "https://streams.example/game", false);
        // Buttons, and links that load another page (kept with where they go).
        List<Servers.Server> parsed = Servers.parse("\"[{\\\"t\\\":\\\"Server 1\\\",\\\"h\\\":\\\"\\\"},{\\\"t\\\":\\\"Server 2\\\",\\\"h\\\":\\\"https://streams.example/game?s=2\\\"}]\"");
        assertEquals(Arrays.asList("Server 1", "Server 2"), Servers.labels(parsed));
        assertNull(parsed.get(0).href);
        assertEquals("https://streams.example/game?s=2", parsed.get(1).href);
        p.serversFound(Arrays.asList("Server 1", "Server 2", "Server 3"));
        View srv = p.getWindow().getDecorView().findViewWithTag("srv:menu");
        assertEquals(View.VISIBLE, srv.getVisibility());

        // Casting Server 1.
        Chromecast.cast(app, new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null), "https://cdn.example/s1.m3u8", CastMedia.HLS, "");
        tv.next("LOAD");
        final Chromecast.Session s = Chromecast.session();
        s.pageUrl = "https://streams.example/game";
        ChromecastTest.waitFor(() -> "PLAYING".equals(s.state.playerState));

        // 🛰 → Server 2: the page clicks it, and the TV follows to its video.
        srv.performClick();
        AlertDialog m = (AlertDialog) ShadowDialog.getLatestDialog();
        assertTrue(m.getListView().getAdapter().getItem(0).toString().startsWith("●"));
        assertTrue(m.getListView().getAdapter().getItem(3).toString(), m.getListView().getAdapter().getItem(3).toString().contains("Test which server"));
        shadowOf(m).clickOnItem(1);
        assertTrue(shadowOf(web).getLastEvaluatedJavascript().contains("\"Server 2\""));
        assertEquals("Server 2", p.currentServer);
        tv.got.clear();
        p.noteMedia(Uri.parse("https://cdn.example/s2.m3u8"));
        // (It first checks the TV may fetch it; this test's address can't be reached, which doesn't stop it.)
        ServerTest.until(() -> tv.got.stream().anyMatch(j -> "LOAD".equals(j.optString("type"))));
        assertEquals("https://cdn.example/s2.m3u8", tv.next("LOAD").getJSONObject("media").getString("contentId"));
        assertSame(s, Chromecast.session());

        // 📌 Always start this channel on Server 2.
        srv.performClick();
        m = (AlertDialog) ShadowDialog.getLatestDialog();
        assertTrue(m.getListView().getAdapter().getItem(4).toString().contains("Always start this channel on Server 2"));
        shadowOf(m).clickOnItem(4);
        assertEquals("Server 2", Prefs.channelServer(app, "https://streams.example/game"));

        // Next time the channel opens, it switches to Server 2 once the buttons show up.
        p.switchChannel("https://streams.example/game");
        assertNull(p.currentServer);
        p.serversFound(Arrays.asList("Server 1", "Server 2", "Server 3"));
        assertEquals("Server 2", p.currentServer);
        assertTrue(shadowOf(web).getLastEvaluatedJavascript().contains("\"Server 2\""));

        // The remote's 🛰 Switch server shows the same list.
        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        rc.get().getWindow().getDecorView().findViewWithTag("cc:server").performClick();
        AlertDialog fromRemote = (AlertDialog) ShadowDialog.getLatestDialog();
        assertEquals("Servers", shadowOf(fromRemote).getTitle().toString());
        rc.pause().stop().destroy();
        pc[0].pause().stop().destroy();
    }

    @Test public void tester_runsInTheBackground_ranksServers_TvUntouched_thenUseBest() throws Exception {
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        @SuppressWarnings("unchecked") ActivityController<TvBrowserActivity>[] pc = new ActivityController[1];
        TvBrowserActivity p = page(pc, "https://streams.example/game", false, false);
        WebView web = (WebView) SmokeTest.findType(p.getWindow().getDecorView(), WebView.class);
        web.getWebViewClient().doUpdateVisitedHistory(web, "https://streams.example/game", false);
        p.serversFound(Arrays.asList("Server 1", "Server 2", "Server 3"));
        Chromecast.cast(app, new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null), base + "/s1/master.m3u8", CastMedia.HLS, "");
        tv.next("LOAD");
        final Chromecast.Session s = Chromecast.session();
        ChromecastTest.waitFor(() -> "PLAYING".equals(s.state.playerState));
        tv.got.clear();

        // Test from the page: it runs on a hidden copy, in the background. No dialog blocks the page.
        android.app.Dialog before = ShadowDialog.getLatestDialog();
        p.testServers(p);
        final ServerJobs jobs = ServerJobs.get(app);
        assertTrue(jobs.running);
        assertSame("nothing in the way", before, ShadowDialog.getLatestDialog());
        assertTrue(jobs.status(), jobs.status().contains("Testing"));
        StreamFinder f = jobs.finder;
        assertEquals("https://streams.example/game", shadowOf(f.web).getLastLoadedUrl());
        // The hidden page shows its servers and is playing Server 1 (the one in use).
        f.serversFound(FinderTest.srv("Server 1", "Server 2", "Server 3"));
        f.lastStream = base + "/s1/master.m3u8";
        f.lastStreamAt = android.os.SystemClock.uptimeMillis();
        ShadowLooper.idleMainLooper(1600, TimeUnit.MILLISECONDS);
        assertNotNull("started as soon as the servers and a video were there", f.currentTest);
        // Server 1 is already playing: its video is used without waiting the full time.
        ShadowLooper.idleMainLooper(Servers.INITIAL_WAIT_MS + 300, TimeUnit.MILLISECONDS);
        until(() -> f.currentTest == null || f.currentTest.results.size() >= 1);
        // Server 2's stream is broken; Server 3 never starts a video.
        ShadowLooper.idleMainLooper(Servers.SETTLE_MS + 200, TimeUnit.MILLISECONDS);
        f.lastStream = base + "/s2/gone.m3u8";
        f.lastStreamAt = android.os.SystemClock.uptimeMillis();
        until(() -> !jobs.running);
        assertTrue(jobs.results.get("Server 1").ok);
        assertTrue("plays on the TV", jobs.results.get("Server 1").tvOk);
        assertEquals("server said 404", jobs.results.get("Server 2").error);
        assertEquals("no video started in 10 s", jobs.results.get("Server 3").error);
        assertTrue(TvLog.text(), TvLog.text().contains("Server 3: no video started in 10 s · loaded:"));
        for (org.json.JSONObject j : tv.got) assertFalse("TV untouched while testing", "LOAD".equals(j.optString("type")));
        assertSame(s, Chromecast.session());
        assertTrue(jobs.status(), jobs.status().contains("Best for the TV now: Server 1"));

        // The result waits for you: 🛰 shows it; Use switches this page.
        jobs.showResults(p);
        AlertDialog res = (AlertDialog) ShadowDialog.getLatestDialog();
        assertTrue(shadowOf(res).getTitle().toString(), shadowOf(res).getTitle().toString().contains("Best for the TV now: Server 1"));
        assertTrue(res.getListView().getAdapter().getItem(0).toString().startsWith("⭐  Server 1"));
        p.currentServer = "Server 3";
        tv.got.clear();
        res.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        ShadowLooper.idleMainLooper();
        // "Use" only saves it as the server to use: the page isn't switched, nothing goes to the TV.
        assertEquals("Server 1", Prefs.channelServer(app, "https://streams.example/game"));
        assertEquals("page left as it was", "Server 3", p.currentServer);
        Thread.sleep(200);
        for (org.json.JSONObject j : tv.got) assertFalse("TV untouched", "LOAD".equals(j.optString("type")));
        assertNull("seen", jobs.status());
        pc[0].pause().stop().destroy();
    }
}
