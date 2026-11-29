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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.net.SocketFactory;

/** The log, the hidden channel page (direct channel change, servers, tester), Find channels, and "Open the page". */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@LooperMode(LooperMode.Mode.PAUSED)
public class FinderTest {
    Application app;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        Prefs.sp(app).edit().clear().putBoolean("d.notifask", true).putBoolean(GoogleHome.HINT_PREF, true).commit();
        Chromecast.testSockets = SocketFactory.getDefault();
        ServerJobs.reset();
        Servers.SECOND_LOOK_AFTER_MS = 300;
        StreamProbe.REFRESH_MIN_MS = 200;
        StreamProbe.REFRESH_MAX_MS = 400;
        StreamProbe.forget();
        TvLog.init(app);
        TvLog.clear();
    }

    @After public void tearDown() {
        ServerJobs.reset();
        Chromecast.stop();
        Chromecast.testSockets = null;
        StreamProbe.testAllowHttp = false;
    }

    static List<Servers.Server> srv(String... labels) {
        List<Servers.Server> l = new ArrayList<>();
        for (String s : labels) l.add(new Servers.Server(s, null));
        return l;
    }

    // ------------------------------------------------------------------ log

    @Test public void log_keepsWhatHappened_withoutLinkTokens_andClears() {
        TvLog.i("cast", "to Den TV: " + TvLog.url("https://cdn.example/live/a.m3u8?token=SECRET123#x"));
        TvLog.error("tester", "failed fetching https://x.example/p?sig=ABC", new java.io.IOException("HTTP 403 for https://x.example/p?sig=ABC"));
        String t = TvLog.text();
        assertTrue(t, t.contains("cast: to Den TV: https://cdn.example/live/a.m3u8?…"));
        assertFalse("tokens never logged", t.contains("SECRET123") || t.contains("sig=ABC"));
        assertTrue(t.contains("IOException"));
        for (int i = 0; i < TvLog.MAX_LINES + 50; i++) TvLog.i("x", "line " + i);
        assertEquals(TvLog.MAX_LINES, TvLog.size());
        TvLog.clear();
        assertEquals(0, TvLog.size());
        assertFalse(new java.io.File(app.getFilesDir(), TvLog.FILE).exists());

        // Tools → Log shows it.
        TvLog.i("test", "hello");
        ActivityController<MainActivity> mc = Robolectric.buildActivity(MainActivity.class).setup();
        mc.get().getWindow().getDecorView().findViewWithTag("tool:log").performClick();
        AlertDialog d = (AlertDialog) ShadowDialog.getLatestDialog();
        assertEquals("TV Play log", shadowOf(d).getTitle().toString());
        TextView body = (TextView) d.findViewById(android.R.id.content).findViewWithTag("log:text");
        assertTrue(body.getText().toString().contains("test: hello"));
        mc.pause().stop().destroy();
    }

    // ------------------------------------------------------------------ hidden page

    @Test public void finder_usesTheChannelsServer_ignoresTheVideoBeforeTheSwitch_andTimesOut() {
        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        StreamFinder f = rc.get().finder;
        final CastMedia.Found[] got = {null};
        final String[] failed = {null};
        f.find("https://streams.example/game", "Server 2", new StreamFinder.FindListener() {
            @Override public void status(String text) {}
            @Override public void found(CastMedia.Found x, List<Servers.Server> s) { got[0] = x; }
            @Override public void failed(String why) { failed[0] = why; }
        });
        WebView web = f.web;
        assertEquals("https://streams.example/game", shadowOf(web).getLastLoadedUrl());
        assertTrue("pop-ups go to onCreateWindow, which refuses them", web.getSettings().supportMultipleWindows());
        assertFalse(web.getSettings().getAllowFileAccess());
        f.serversFound(srv("Server 1", "Server 2"));
        assertTrue(shadowOf(web).getLastEvaluatedJavascript().contains("\"Server 2\""));
        // Server 1's video arrives late, from before the switch → only after the switch's own video does it deliver.
        f.sawMedia(new CastMedia.Found("https://cdn.example/s2.m3u8", CastMedia.HLS));
        ShadowLooper.idleMainLooper(StreamFinder.PICK_DELAY_MS + 50, TimeUnit.MILLISECONDS);
        assertEquals("https://cdn.example/s2.m3u8", got[0].url);
        assertNull(f.web);

        // Nothing ever plays: it gives up with a reason (and logs it).
        got[0] = null;
        f.find("https://streams.example/other", null, new StreamFinder.FindListener() {
            @Override public void status(String text) {}
            @Override public void found(CastMedia.Found x, List<Servers.Server> s) { got[0] = x; }
            @Override public void failed(String why) { failed[0] = why; }
        });
        ShadowLooper.idleMainLooper(StreamFinder.FIND_TIMEOUT_MS + 100, TimeUnit.MILLISECONDS);
        assertNull(got[0]);
        assertTrue(failed[0], failed[0].contains("No video"));
        assertTrue(TvLog.text().contains("no video after"));
        rc.pause().stop().destroy();
    }

    static android.webkit.WebResourceRequest req(final String url) {
        return new android.webkit.WebResourceRequest() {
            @Override public Uri getUrl() { return Uri.parse(url); }
            @Override public boolean isForMainFrame() { return false; }
            @Override public boolean isRedirect() { return false; }
            @Override public boolean hasGesture() { return false; }
            @Override public String getMethod() { return "GET"; }
            @Override public java.util.Map<String, String> getRequestHeaders() {
                java.util.Map<String, String> m = new java.util.HashMap<>();
                m.put("Referer", "https://player.example/embed/9");
                return m;
            }
        };
    }

    @Test public void hiddenPage_letsPlaylistsThrough_soServerButtonsKeepWorking_butNeverPlays() {
        assertTrue(StreamFinder.isSegment(Uri.parse("https://cdn.example/a/seg12.ts?x=1")));
        assertTrue(StreamFinder.isSegment(Uri.parse("https://cdn.example/a/chunk.m4s")));
        assertFalse(StreamFinder.isSegment(Uri.parse("https://cdn.example/a/index.m3u8")));

        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        StreamFinder f = rc.get().finder;
        f.listServers("https://streams.example/game", new StreamFinder.ServersListener() {
            @Override public void servers(List<Servers.Server> s) {}
        });
        android.webkit.WebViewClient c = f.web.getWebViewClient();
        // The playlist loads (blocking it killed the page's player, and then its server buttons did nothing) …
        assertNull(c.shouldInterceptRequest(f.web, req("https://cdn.example/live/index.m3u8")));
        assertEquals("https://cdn.example/live/index.m3u8", f.lastStream);
        assertEquals("the player's own request headers are kept for the tester", "https://player.example/embed/9", f.lastStreamHeaders.get("Referer"));
        // … but the pieces of video and whole video files never do: silent, almost no data.
        assertEquals(404, c.shouldInterceptRequest(f.web, req("https://cdn.example/live/seg1.ts")).getStatusCode());
        assertEquals(404, c.shouldInterceptRequest(f.web, req("https://cdn.example/movie.mp4")).getStatusCode());
        assertNull(c.shouldInterceptRequest(f.web, req("https://streams.example/app.js")));
        rc.pause().stop().destroy();
    }

    @Test public void directChannel_tvCantPlayTheStream_triesTheNextServerByItself() throws Exception {
        TvRelay.setEnabled(app, false); // without the phone relay (RelayTest covers it)
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        Prefs.addChannel(app, "Game", "https://streams.example/game");
        Prefs.setChannelTarget(app, "cc", new Chromecast.Device("Den TV", "127.0.0.1", tv.ss.getLocalPort(), null));
        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity r = rc.get();
        r.getWindow().getDecorView().findViewWithTag("ch:1").performClick();
        StreamFinder f = r.finder;
        f.serversFound(srv("Server 1", "Server 2"));
        f.sawMedia(new CastMedia.Found("https://cdn.example/a.m3u8", CastMedia.HLS));
        ShadowLooper.idleMainLooper(StreamFinder.PICK_DELAY_MS + 100, TimeUnit.MILLISECONDS);
        ServerTest.until(() -> tv.got.stream().anyMatch(j -> "LOAD".equals(j.optString("type"))));
        int id = tv.next("LOAD").getInt("requestId");
        // The TV says it can't play it (as in the log), also when asked again without a format hint.
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"LOAD_FAILED\",\"requestId\":" + id + ",\"detailedErrorCode\":104}");
        id = tv.next("LOAD").getInt("requestId");
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"LOAD_FAILED\",\"requestId\":" + id + ",\"detailedErrorCode\":104}");
        ServerTest.until(() -> f.busy());
        assertTrue(TvLog.text(), TvLog.text().contains("the TV answered LOAD_FAILED code=104"));
        assertTrue(TvLog.text().contains("the TV couldn't play the default server"));
        TextView status = (TextView) r.getWindow().getDecorView().findViewWithTag("ch:status");
        assertEquals(View.VISIBLE, status.getVisibility());
        // The next server is opened by itself.
        f.serversFound(srv("Server 1", "Server 2"));
        assertTrue(shadowOf(f.web).getLastEvaluatedJavascript().contains("\"Server 1\""));
        rc.pause().stop().destroy();
    }

    @Test public void channelOptions_pickTheStartServerFromTheServersFound() {
        Prefs.addChannel(app, "Game", "https://streams.example/game");
        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity r = rc.get();
        r.getWindow().getDecorView().findViewWithTag("ch:1").performLongClick();
        AlertDialog m = (AlertDialog) ShadowDialog.getLatestDialog();
        assertTrue(m.getListView().getAdapter().getItem(1).toString().contains("page's default"));
        shadowOf(m).clickOnItem(1);
        assertEquals("looking out of sight", "https://streams.example/game", shadowOf(r.finder.web).getLastLoadedUrl());
        r.finder.serversFound(srv("Server 1", "Server 2", "Server 3"));
        ShadowLooper.idleMainLooper(StreamFinder.SERVERS_TIMEOUT_MS + 100, TimeUnit.MILLISECONDS);
        AlertDialog pick = (AlertDialog) ShadowDialog.getLatestDialog();
        assertEquals("Start CH 1 on", shadowOf(pick).getTitle().toString());
        assertEquals(4, pick.getListView().getAdapter().getCount());
        shadowOf(pick).clickOnItem(3);
        assertEquals("Server 3", Prefs.channelServer(app, "https://streams.example/game"));
        rc.pause().stop().destroy();
    }

    @Test public void backgroundTest_keepsGoingWhenYouLeave_resultInNotificationAndMenu() throws Exception {
        HttpServer cdn = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        cdn.createContext("/", ex -> {
            byte[] body = ex.getRequestURI().getPath().endsWith(".m3u8")
                    ? "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\nm.m3u8\n".getBytes() : new byte[200_000];
            if (ex.getRequestURI().getPath().endsWith("m.m3u8")) body = "#EXTM3U\n#EXTINF:4,\na.ts\n#EXTINF:4,\nb.ts\n#EXTINF:4,\nc.ts\n".getBytes();
            int code = ex.getRequestURI().getPath().startsWith("/bad") ? 500 : 200;
            ex.sendResponseHeaders(code, body.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(body); }
        });
        cdn.start();
        StreamProbe.testAllowHttp = true;
        String base = "http://127.0.0.1:" + cdn.getAddress().getPort();
        try {
            Prefs.addChannel(app, "Game", "https://streams.example/game");
            ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
            BrowserActivity r = rc.get();
            android.app.Dialog before = ShadowDialog.getLatestDialog();
            r.testChannelServers("https://streams.example/game", null);
            assertSame("no pop-up to sit through", before, ShadowDialog.getLatestDialog());
            final ServerJobs jobs = ServerJobs.get(app);
            StreamFinder f = jobs.finder;
            assertSame("its page borrows this screen's hidden space", jobs.box.getParent(), ((View) f.web.getParent()).getParent());
            f.serversFound(srv("Server 1", "Server 2"));
            f.lastStream = base + "/bad/x.m3u8"; // Server 1 (in use) is the bad one
            f.lastStreamAt = android.os.SystemClock.uptimeMillis();
            ShadowLooper.idleMainLooper(1600, TimeUnit.MILLISECONDS);
            assertNotNull(f.currentTest);

            // You leave the screen (Home, another app, another menu): the test carries on off-screen.
            rc.pause().stop();
            assertNull("off-screen now", jobs.box.getParent());
            assertTrue(jobs.running);
            assertNotNull("its page is still loaded", f.web);
            ShadowLooper.idleMainLooper(Servers.INITIAL_WAIT_MS + 300, TimeUnit.MILLISECONDS);
            ShadowLooper.idleMainLooper(Servers.SETTLE_MS + 300, TimeUnit.MILLISECONDS);
            f.lastStream = base + "/good/master.m3u8";
            f.lastStreamAt = android.os.SystemClock.uptimeMillis();
            ServerTest.until(() -> !jobs.running);
            assertTrue(jobs.status(), jobs.status().contains("CH 1: Best for the TV now: Server 2"));
            assertTrue("the notification keeps TV Play running for it", ServerJobs.hasNews());
            assertTrue(TvLog.text().contains("tester: Server 1:"));

            // Back in the menu (or from the notification): the result is there; Use makes it the channel's server.
            rc.start().resume();
            TextView line = (TextView) r.getWindow().getDecorView().findViewWithTag("job:status");
            assertEquals(View.VISIBLE, line.getVisibility());
            assertTrue(line.getText().toString().contains("Server 2"));
            r.onNewIntent(new Intent(app, BrowserActivity.class).putExtra(BrowserActivity.EXTRA_TEST_RESULTS, true));
            AlertDialog res = (AlertDialog) ShadowDialog.getLatestDialog();
            assertTrue(shadowOf(res).getTitle().toString().contains("Best for the TV now: Server 2"));
            res.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            ShadowLooper.idleMainLooper();
            assertEquals("Server 2", Prefs.channelServer(app, "https://streams.example/game"));
            assertFalse("seen: nothing left to tell", ServerJobs.hasNews());
            rc.pause().stop().destroy();
        } finally {
            cdn.stop(0);
        }
    }

    /** A video server like the ones in the log: 403 for one kind of request. */
    static HttpServer picky() throws Exception {
        HttpServer cdn = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        cdn.createContext("/", ex -> {
            String p = ex.getRequestURI().getPath();
            boolean fromPage = ex.getRequestHeaders().getFirst("Referer") != null;
            // /tvok/: refuses a page Referer it doesn't expect (the real player is in another site's frame);
            // /pageonly/: refuses anything without the page's Referer (so the TV).
            boolean refuse = p.startsWith("/tvok/") || p.startsWith("/nocors/") ? fromPage : p.startsWith("/pageonly/") && !fromPage;
            // The TV's player needs CORS: /tvok/ allows it, /nocors/ doesn't say.
            String origin = ex.getRequestHeaders().getFirst("Origin");
            if (p.startsWith("/tvok/") && origin != null) ex.getResponseHeaders().add("Access-Control-Allow-Origin", origin);
            byte[] body = p.endsWith(".m3u8") ? "#EXTM3U\n#EXTINF:4,\na.ts\n#EXTINF:4,\nb.ts\n#EXTINF:4,\nc.ts\n".getBytes() : new byte[150_000];
            if (refuse) body = "no".getBytes();
            ex.sendResponseHeaders(refuse ? 403 : 200, body.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(body); }
        });
        cdn.start();
        return cdn;
    }

    @Test public void probe_asksLikeTheTv_thenLikeThePage() throws Exception {
        HttpServer cdn = picky();
        StreamProbe.testAllowHttp = true;
        String base = "http://127.0.0.1:" + cdn.getAddress().getPort();
        try {
            java.util.Map<String, String> page = new java.util.HashMap<>();
            page.put("Referer", "https://player.example/embed/1");
            // The case in the log: a page Referer gets 403, the TV's plain request plays.
            StreamProbe.Result a = StreamProbe.measureForTv(base + "/tvok/index.m3u8", page);
            assertTrue(a.error, a.ok);
            assertTrue(a.tvOk);
            assertTrue(a.summary(), a.summary().contains("📺 plays on the TV"));
            assertTrue("the TV's player is allowed", a.corsOk);
            assertTrue(a.playsOnTv());
            // Same server without the CORS permission: may not play on the TV, and ranks below.
            StreamProbe.Result c = StreamProbe.measureForTv(base + "/nocors/index.m3u8", page);
            assertTrue(c.ok);
            assertTrue(c.tvOk);
            assertFalse(c.corsOk);
            assertFalse(c.playsOnTv());
            assertTrue(c.summary(), c.summary().contains("may not play on the TV"));
            assertTrue(c.details(), c.details().contains("CORS none"));
            assertTrue(a.score() > c.score());
            assertNull(StreamProbe.tvRefuses(base + "/tvok/index.m3u8"));
            // Only the page's own request works: it can't play on the TV, and says so.
            StreamProbe.Result b = StreamProbe.measureForTv(base + "/pageonly/index.m3u8", page);
            assertTrue(b.ok);
            assertFalse(b.tvOk);
            assertEquals("server said 403", b.tvError);
            assertTrue(b.summary(), b.summary().contains("browser only"));
            assertTrue("the TV-playable one ranks first", a.score() > b.score());
            assertEquals("server said 403", StreamProbe.tvRefuses(base + "/pageonly/index.m3u8"));
            java.util.Map<String, StreamProbe.Result> res = new java.util.LinkedHashMap<>();
            res.put("Server 1", b);
            assertNull("browser-only isn't 'best for the TV'", Servers.best(res, Arrays.asList("Server 1")));
            assertEquals("None plays on the TV (browser only)", Servers.title(res, Arrays.asList("Server 1")));
        } finally {
            cdn.stop(0);
        }
    }

    @Test public void directChannel_serverThatRefusesTheTv_triesTheNextOne_andRemembersIt() throws Exception {
        TvRelay.setEnabled(app, false); // without the phone relay: the next server
        HttpServer cdn = picky();
        StreamProbe.testAllowHttp = true;
        String base = "http://127.0.0.1:" + cdn.getAddress().getPort();
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        try {
            Prefs.addChannel(app, "Game", "https://streams.example/game");
            Prefs.setChannelTarget(app, "cc", new Chromecast.Device("Den TV", "127.0.0.1", tv.ss.getLocalPort(), null));
            ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
            BrowserActivity r = rc.get();
            r.getWindow().getDecorView().findViewWithTag("ch:1").performClick();
            StreamFinder f = r.finder;
            f.serversFound(srv("Server 1", "Server 2"));
            // The page's default server: refuses the TV.
            f.sawMedia(new CastMedia.Found(base + "/pageonly/a.m3u8", CastMedia.HLS));
            ShadowLooper.idleMainLooper(StreamFinder.PICK_DELAY_MS + 100, TimeUnit.MILLISECONDS);
            ServerTest.until(() -> f.busy() && f.web != null && "https://streams.example/game".equals(shadowOf(f.web).getLastLoadedUrl()) && TvLog.text().contains("refuses the TV"));
            // Server 1: refuses too.
            f.serversFound(srv("Server 1", "Server 2"));
            f.sawMedia(new CastMedia.Found(base + "/pageonly/b.m3u8", CastMedia.HLS));
            ShadowLooper.idleMainLooper(StreamFinder.PICK_DELAY_MS + 100, TimeUnit.MILLISECONDS);
            ServerTest.until(() -> TvLog.text().contains("Server 1 refuses the TV"));
            // Server 2: plays on the TV.
            ServerTest.until(() -> f.busy());
            f.serversFound(srv("Server 1", "Server 2"));
            f.sawMedia(new CastMedia.Found(base + "/tvok/c.m3u8", CastMedia.HLS));
            ShadowLooper.idleMainLooper(StreamFinder.PICK_DELAY_MS + 100, TimeUnit.MILLISECONDS);
            ServerTest.until(() -> Chromecast.session() != null);
            assertEquals(base + "/tvok/c.m3u8", tv.next("LOAD").getJSONObject("media").getString("contentId"));
            assertEquals("remembered", "Server 2", Prefs.channelServer(app, "https://streams.example/game"));
            rc.pause().stop().destroy();
        } finally {
            cdn.stop(0);
        }
    }

    @Test public void directChannel_serverThatRefusesTheTv_goesThroughThePhone() throws Exception {
        HttpServer cdn = picky();
        StreamProbe.testAllowHttp = true;
        String base = "http://127.0.0.1:" + cdn.getAddress().getPort();
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        try {
            Prefs.addChannel(app, "Game", "https://streams.example/game");
            Prefs.setChannelTarget(app, "cc", new Chromecast.Device("Den TV", "127.0.0.1", tv.ss.getLocalPort(), null));
            ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
            BrowserActivity r = rc.get();
            r.getWindow().getDecorView().findViewWithTag("ch:1").performClick();
            StreamFinder f = r.finder;
            f.serversFound(srv("Server 1", "Server 2"));
            f.sawMedia(new CastMedia.Found(base + "/pageonly/a.m3u8", CastMedia.HLS));
            ShadowLooper.idleMainLooper(StreamFinder.PICK_DELAY_MS + 100, TimeUnit.MILLISECONDS);
            ServerTest.until(() -> Chromecast.session() != null);
            String sent = tv.next("LOAD").getJSONObject("media").getString("contentId");
            assertTrue(sent, TvRelay.isRelay(sent));
            assertEquals(base + "/pageonly/a.m3u8", TvRelay.original(sent));
            assertTrue(TvLog.text(), TvLog.text().contains("refuses the TV") && TvLog.text().contains("through the phone"));
            rc.pause().stop().destroy();
        } finally {
            TvRelay.stop();
            cdn.stop(0);
        }
    }

    @Test public void tileButtons_pickAndTestServers_withoutPlaying() {
        Prefs.addChannel(app, "Game", "https://streams.example/game");
        Prefs.setChannelServer(app, "https://streams.example/game", "Server 2");
        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity r = rc.get();
        TextView srvB = (TextView) r.getWindow().getDecorView().findViewWithTag("ch:srv:1");
        assertEquals("🛰 Server 2", srvB.getText().toString());
        srvB.performClick();
        assertEquals(2, r.finder.mode); // listing servers, not playing
        r.finder.serversFound(srv("Server 1", "Server 2", "Server 3"));
        ShadowLooper.idleMainLooper(StreamFinder.SERVERS_TIMEOUT_MS + 100, TimeUnit.MILLISECONDS);
        AlertDialog pick = (AlertDialog) ShadowDialog.getLatestDialog();
        assertTrue(pick.getListView().getAdapter().getItem(2).toString().startsWith("●"));
        shadowOf(pick).clickOnItem(1);
        assertEquals("Server 1", Prefs.channelServer(app, "https://streams.example/game"));
        assertEquals("🛰 Server 1", ((TextView) r.getWindow().getDecorView().findViewWithTag("ch:srv:1")).getText().toString());
        assertNull("nothing cast", Chromecast.session());

        r.getWindow().getDecorView().findViewWithTag("ch:test:1").performClick();
        assertTrue("testing in the background", ServerJobs.get(app).running);
        assertEquals(3, ServerJobs.get(app).finder.mode);
        assertEquals("⚡ Testing…", ((TextView) r.getWindow().getDecorView().findViewWithTag("ch:test:1")).getText().toString());
        assertEquals(View.VISIBLE, r.getWindow().getDecorView().findViewWithTag("job:status").getVisibility());
        assertNull(Chromecast.session());
        rc.pause().stop().destroy();
    }

    @Test public void whileCasting_switchServerFromTheRemote_evenWithThePageClosed() throws Exception {
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        Prefs.addChannel(app, "Game", "https://streams.example/game");
        Chromecast.Session s = Chromecast.cast(app, new Chromecast.Device("Den TV", "127.0.0.1", tv.ss.getLocalPort(), null),
                "https://cdn.example/s1.m3u8", CastMedia.HLS, "Game");
        tv.next("LOAD");
        s.pageUrl = "https://streams.example/game";
        ChromecastTest.waitFor(() -> "PLAYING".equals(s.state.playerState));
        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity r = rc.get();
        ShadowLooper.idleMainLooper();
        // The cast's title still opens its page.
        TextView status = (TextView) r.getWindow().getDecorView().findViewWithTag("cc:status");
        assertTrue(status.getText().toString().contains("Tap to open its page"));
        // 🛰 Switch server: found out of sight, no page opened.
        r.getWindow().getDecorView().findViewWithTag("cc:server").performClick();
        assertNull(shadowOf(r).getNextStartedActivity());
        assertEquals(2, r.finder.mode);
        r.finder.serversFound(srv("Server 1", "Server 2"));
        ShadowLooper.idleMainLooper(StreamFinder.SERVERS_TIMEOUT_MS + 100, TimeUnit.MILLISECONDS);
        AlertDialog pick = (AlertDialog) ShadowDialog.getLatestDialog();
        assertEquals("Switch the TV to", shadowOf(pick).getTitle().toString());
        assertTrue(pick.getListView().getAdapter().getItem(2).toString().contains("Test"));
        shadowOf(pick).clickOnItem(1);
        assertEquals("kept for the channel", "Server 2", Prefs.channelServer(app, "https://streams.example/game"));
        assertEquals("finding Server 2's video", 1, r.finder.mode);
        r.finder.serversFound(srv("Server 1", "Server 2"));
        assertTrue(shadowOf(r.finder.web).getLastEvaluatedJavascript().contains("\"Server 2\""));
        r.finder.sawMedia(new CastMedia.Found("https://cdn.example/s2.m3u8", CastMedia.HLS));
        ShadowLooper.idleMainLooper(StreamFinder.PICK_DELAY_MS + 100, TimeUnit.MILLISECONDS);
        ServerTest.until(() -> tv.got.stream().anyMatch(j -> "LOAD".equals(j.optString("type"))));
        assertEquals("https://cdn.example/s2.m3u8", tv.next("LOAD").getJSONObject("media").getString("contentId"));
        assertSame("same cast", s, Chromecast.session());
        rc.pause().stop().destroy();
    }

    // ------------------------------------------------------------------ find channels

    @Test public void findChannels_picksStreamLinks_unwrapsSearchResults_andAddsPicks() {
        String json = "[{\"t\":\"Lions vs Tigers\",\"h\":\"https://streams.example/game/123\"},"
                + "{\"t\":\"Join our Discord\",\"h\":\"https://discord.gg/abc\"},"
                + "{\"t\":\"Privacy policy\",\"h\":\"https://streams.example/privacy\"},"
                + "{\"t\":\"NBA live\",\"h\":\"https://streams.example/nba\"},"
                + "{\"t\":\"Home\",\"h\":\"https://streams.example/\"},"
                + "{\"t\":\"Bears at Wolves - Watch\",\"h\":\"https://duckduckgo.com/l/?uddg=https%3A%2F%2Fother.example%2Fwatch%2Fbears\"}]";
        List<String[]> l = StreamFinder.parseLinks(json, "https://streams.example/");
        List<String> titles = new ArrayList<>();
        for (String[] x : l) titles.add(x[0]);
        assertTrue(titles.toString(), titles.contains("Lions vs Tigers"));
        assertTrue(titles.contains("NBA live"));
        assertFalse(titles.contains("Join our Discord"));
        assertFalse(titles.contains("Privacy policy"));
        assertFalse(titles.contains("Home"));
        String[] bears = null;
        for (String[] x : l) if (x[0].startsWith("Bears")) bears = x;
        assertEquals("search redirect unwrapped", "https://other.example/watch/bears", bears[1]);
        assertTrue("a 'vs' game ranks high", titles.indexOf("Lions vs Tigers") < titles.indexOf("NBA live"));
        assertEquals(1, ChannelPicker.filter(l, "tigers").size());
        assertEquals("https://streams.example", StreamFinder.scanUrl("streams.example"));
        assertTrue(StreamFinder.scanUrl("tigers game").startsWith("https://html.duckduckgo.com/html/?q=tigers%20game"));

        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity r = rc.get();
        ChannelPicker.show(r, l, null);
        AlertDialog d = (AlertDialog) ShadowDialog.getLatestDialog();
        assertEquals("Pick streams to add as channels", shadowOf(d).getTitle().toString());
        d.getListView().performItemClick(d.getListView().getAdapter().getView(0, null, d.getListView()), 0, 0);
        d.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        ShadowLooper.idleMainLooper();
        assertEquals(1, Prefs.pages(app).size());
        assertEquals(l.get(0)[1], Prefs.pages(app).get(0)[1]);

        // The 🔍 button opens the search, which reads the site out of sight.
        r.getWindow().getDecorView().findViewWithTag("ch:find").performClick();
        AlertDialog s = (AlertDialog) ShadowDialog.getLatestDialog();
        ((android.widget.EditText) s.findViewById(android.R.id.content).findViewWithTag("find:site")).setText("streams.example");
        s.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        ShadowLooper.idleMainLooper();
        assertEquals("https://streams.example", shadowOf(r.finder.web).getLastLoadedUrl());
        rc.pause().stop().destroy();
    }

    // ------------------------------------------------------------------ open the page

    @Test public void openThePage_justBrowses_andNeverTouchesTheTv() throws Exception {
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        // A page cast is on, from a page that's open on the phone.
        Intent i = new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, "https://one.example/live")
                .putExtra(TvBrowserActivity.EXTRA_CAST, true).putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true);
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, i).setup();
        TvBrowserActivity b = bc.get();
        b.noteMedia(Uri.parse("https://cdn.example/one.m3u8"));
        ShadowLooper.idleMainLooper();
        Chromecast.cast(app, new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null), "https://cdn.example/one.m3u8", CastMedia.HLS, "");
        tv.next("LOAD");
        final Chromecast.Session s = Chromecast.session();
        ChromecastTest.waitFor(() -> "PLAYING".equals(s.state.playerState));
        b.castStarted();

        // Show on TV (no TV screen) → Open the page.
        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity r = rc.get();
        android.widget.EditText e = (android.widget.EditText) SmokeTest.findType(r.getWindow().getDecorView(), android.widget.EditText.class);
        e.setText("news.example");
        tv.got.clear();
        r.getWindow().getDecorView().findViewWithTag("browser:show").performClick();
        AlertDialog ch = (AlertDialog) ShadowDialog.getLatestDialog();
        assertEquals("No TV screen connected", shadowOf(ch).getTitle().toString());
        ch.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        ShadowLooper.idleMainLooper();
        Intent open = shadowOf(r).getNextStartedActivity();
        assertEquals("https://news.example", open.getStringExtra(TvBrowserActivity.EXTRA_URL));
        assertTrue(open.getBooleanExtra(TvBrowserActivity.EXTRA_BROWSE, false));
        bc.get().onNewIntent(open);
        WebView web = (WebView) SmokeTest.findType(b.getWindow().getDecorView(), WebView.class);
        assertEquals("the website opens", "https://news.example", shadowOf(web).getLastLoadedUrl());
        b.noteMedia(Uri.parse("https://cdn.example/news-video.m3u8"));
        ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS);
        Thread.sleep(300);
        for (org.json.JSONObject j : tv.got) assertFalse("TV untouched: " + j, "LOAD".equals(j.optString("type")));
        assertSame(s, Chromecast.session());
        assertEquals("https://cdn.example/one.m3u8", s.url);
        assertFalse(b.channelSwitchArmed());
        rc.pause().stop().destroy();
        bc.pause().stop().destroy();
    }
}
