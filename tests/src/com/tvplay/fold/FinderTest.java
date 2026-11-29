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
        TvLog.init(app);
        TvLog.clear();
    }

    @After public void tearDown() {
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

    @Test public void segments_andAds_neverPlayInTheHiddenPage() {
        assertTrue(StreamFinder.isSegment(Uri.parse("https://cdn.example/a/seg12.ts?x=1")));
        assertTrue(StreamFinder.isSegment(Uri.parse("https://cdn.example/a/chunk.m4s")));
        assertFalse(StreamFinder.isSegment(Uri.parse("https://cdn.example/a/index.m3u8")));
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

    @Test public void channelOptions_testServersOutOfSight_makeBestTheChannels() throws Exception {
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
            r.testChannelServers("https://streams.example/game", null);
            StreamFinder f = r.finder;
            f.serversFound(srv("Server 1", "Server 2"));
            ShadowLooper.idleMainLooper(StreamFinder.SERVER_LOOKS[StreamFinder.SERVER_LOOKS.length - 1] + 600, TimeUnit.MILLISECONDS);
            assertNotNull("testing", f.currentTest);
            // Server 1 → a bad stream; Server 2 → a good one.
            ShadowLooper.idleMainLooper(Servers.SETTLE_MS + 100, TimeUnit.MILLISECONDS);
            f.lastStream = base + "/bad/x.m3u8";
            f.lastStreamAt = android.os.SystemClock.uptimeMillis();
            ShadowLooper.idleMainLooper(Servers.POLL_MS + 50, TimeUnit.MILLISECONDS); // picked up; on to Server 2
            ShadowLooper.idleMainLooper(Servers.SETTLE_MS + 300, TimeUnit.MILLISECONDS);
            f.lastStream = base + "/good/master.m3u8";
            f.lastStreamAt = android.os.SystemClock.uptimeMillis();
            ServerTest.until(() -> !f.busy());
            AlertDialog res = (AlertDialog) ShadowDialog.getLatestDialog();
            assertEquals("Best now: Server 2", shadowOf(res).getTitle().toString());
            res.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            ShadowLooper.idleMainLooper();
            assertEquals("Server 2", Prefs.channelServer(app, "https://streams.example/game"));
            assertTrue(TvLog.text().contains("tester: Server 1:"));
            rc.pause().stop().destroy();
        } finally {
            cdn.stop(0);
        }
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
