package com.tvplay.fold;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Intent;
import android.view.View;
import android.webkit.WebView;

import com.sun.net.httpserver.HttpExchange;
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
import org.robolectric.shadows.ShadowLooper;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import javax.net.SocketFactory;

/** YouTube on the TV: link parsing, the "Play on TV" service (faked), the TV's YouTube app (faked), the picker UI. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@LooperMode(LooperMode.Mode.PAUSED)
public class YouTubeTest {
    Application app;
    HttpServer lounge;
    final LinkedBlockingQueue<Map<String, String>> commands = new LinkedBlockingQueue<>();
    volatile ChromecastTest.FakeTv tv;

    @Before public void setUp() throws Exception {
        app = RuntimeEnvironment.getApplication();
        Prefs.sp(app).edit().clear().putBoolean("d.notifask", true).putBoolean(GoogleHome.HINT_PREF, true).commit();
        Chromecast.testSockets = SocketFactory.getDefault();
        lounge = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        lounge.createContext("/api/lounge/pairing/get_lounge_token_batch", ex -> {
            Map<String, String> f = form(body(ex));
            reply(ex, "{\"screens\":[{\"screenId\":\"" + f.get("screen_ids") + "\",\"loungeToken\":\"tok-1\",\"expiration\":\"1999999999999\"}]}");
        });
        lounge.createContext("/api/lounge/bc/bind", ex -> {
            Map<String, String> q = form(ex.getRequestURI().getRawQuery());
            Map<String, String> f = form(body(ex));
            if ("1".equals(q.get("RID"))) {
                assertEquals("tok-1", q.get("loungeIdToken"));
                assertEquals("REMOTE_CONTROL", q.get("device"));
                String frame = "[[0,[\"c\",\"SID-1\",\"\",8]],[1,[\"S\",\"GS-1\"]],[2,[\"playlistModified\",{\"videoIds\":\"\"}]]]";
                reply(ex, frame.length() + "\n" + frame + "\n");
                return;
            }
            f.put("SID", q.get("SID"));
            f.put("gsessionid", q.get("gsessionid"));
            commands.add(f);
            if ("setPlaylist".equals(f.get("req0__sc")) && tv != null) tv.ytPlaying = f.get("req0_videoId");
            reply(ex, "ok");
        });
        lounge.start();
        YouTubeCast.base = "http://127.0.0.1:" + lounge.getAddress().getPort();
    }

    @After public void tearDown() {
        Chromecast.stop();
        Chromecast.testSockets = null;
        YouTubeCast.base = "https://www.youtube.com";
        lounge.stop(0);
    }

    static String body(HttpExchange ex) throws java.io.IOException {
        try (InputStream in = ex.getRequestBody()) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static Map<String, String> form(String s) throws java.io.IOException {
        Map<String, String> m = new HashMap<>();
        if (s == null || s.isEmpty()) return m;
        for (String kv : s.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0) m.put(URLDecoder.decode(kv.substring(0, i), "UTF-8"), URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
        }
        return m;
    }

    static void reply(HttpExchange ex, String s) throws java.io.IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, b.length);
        try (OutputStream o = ex.getResponseBody()) { o.write(b); }
    }

    Map<String, String> nextCommand() throws Exception {
        Map<String, String> c = commands.poll(5, TimeUnit.SECONDS);
        assertNotNull("YouTube service got no command", c);
        return c;
    }

    @Test public void links() {
        assertEquals("dQw4w9WgXcQ", YouTubeCast.videoId("https://m.youtube.com/watch?v=dQw4w9WgXcQ&pp=abc"));
        assertEquals("dQw4w9WgXcQ", YouTubeCast.videoId("https://www.youtube.com/watch?feature=share&v=dQw4w9WgXcQ"));
        assertEquals("dQw4w9WgXcQ", YouTubeCast.videoId("https://youtu.be/dQw4w9WgXcQ?si=xyz"));
        assertEquals("abcdefghijk", YouTubeCast.videoId("https://youtube.com/shorts/abcdefghijk"));
        assertEquals("abcdefghijk", YouTubeCast.videoId("https://www.youtube.com/live/abcdefghijk"));
        assertNull(YouTubeCast.videoId("https://m.youtube.com/"));
        assertNull(YouTubeCast.videoId("https://m.youtube.com/results?search_query=cats"));
        assertNull("not YouTube", YouTubeCast.videoId("https://evil.example/watch?v=dQw4w9WgXcQ"));
        assertNull("not a video id", YouTubeCast.videoId("https://m.youtube.com/watch?v=<script>"));
        assertTrue(YouTubeCast.isYouTube("https://m.youtube.com/feed"));
        assertFalse(YouTubeCast.isYouTube("https://notyoutube.com/"));
    }

    @Test public void playsAndQueuesThroughTheTvsYouTubeApp() throws Exception {
        tv = new ChromecastTest.FakeTv();
        tv.start();
        Chromecast.Device d = new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null);
        final String[] result = {null};
        Chromecast.Session s = Chromecast.castYouTube(app, d, "dQw4w9WgXcQ", "Song", false,
                (ok, msg) -> result[0] = ok + ":" + msg);
        JSONObject launch = tv.next("LAUNCH");
        assertEquals("starts YouTube on the TV", YouTubeCast.APP, launch.getString("appId"));
        tv.next("getMdxSessionStatus");
        Map<String, String> play = nextCommand();
        assertEquals("setPlaylist", play.get("req0__sc"));
        assertEquals("dQw4w9WgXcQ", play.get("req0_videoId"));
        assertEquals("SID-1", play.get("SID"));
        assertEquals("GS-1", play.get("gsessionid"));
        ChromecastTest.waitFor(() -> result[0] != null);
        assertTrue(result[0], result[0].startsWith("true"));
        assertFalse("never sends a page-video LOAD to YouTube", tv.got.stream().anyMatch(j -> "LOAD".equals(j.optString("type"))));
        assertTrue(s.youtube());

        // The TV's YouTube app reports what's playing; our remote controls work through Cast.
        ShadowLooper.idleMainLooper(6, TimeUnit.SECONDS);
        ChromecastTest.waitFor(() -> "PLAYING".equals(s.state.playerState));
        assertEquals("A YouTube video", s.state.title);
        s.togglePause();
        assertEquals(7, tv.next("PAUSE").getInt("mediaSessionId"));

        // Add another video to the TV's queue: same TV, no new launch.
        result[0] = null;
        tv.got.clear();
        Chromecast.castYouTube(app, d, "abcdefghijk", "Next", true, (ok, msg) -> result[0] = ok + ":" + msg);
        Map<String, String> add = nextCommand();
        assertEquals("addVideo", add.get("req0__sc"));
        assertEquals("abcdefghijk", add.get("req0_videoId"));
        ChromecastTest.waitFor(() -> result[0] != null);
        assertTrue(result[0].contains("queue"));
        assertFalse(tv.got.stream().anyMatch(j -> "LAUNCH".equals(j.optString("type"))));
        assertSame(s, Chromecast.session());

        // Stop ends YouTube on the TV.
        Chromecast.stop();
        assertEquals("ys", tv.next("STOP").getString("sessionId"));
    }

    @Test public void youTubeServiceDown_saysSo() throws Exception {
        lounge.stop(0);
        tv = new ChromecastTest.FakeTv();
        tv.start();
        final String[] result = {null};
        Chromecast.castYouTube(app, new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null),
                "dQw4w9WgXcQ", "", false, (ok, msg) -> result[0] = ok + ":" + msg);
        ChromecastTest.waitFor(() -> result[0] != null);
        assertTrue(result[0], result[0].startsWith("false") && result[0].contains("YouTube"));
    }

    @Test public void firstYouTubeCast_showsGoogleHomeTip_onThePickerPage() throws Exception {
        Prefs.sp(app).edit().remove(GoogleHome.HINT_PREF).commit();
        tv = new ChromecastTest.FakeTv();
        tv.start();
        Intent i = new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_YOUTUBE, true)
                .putExtra(TvBrowserActivity.EXTRA_URL, TvBrowserActivity.YOUTUBE_HOME);
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, i).setup();
        TvBrowserActivity b = bc.get();
        WebView web = (WebView) SmokeTest.findType(b.getWindow().getDecorView(), WebView.class);
        web.getWebViewClient().doUpdateVisitedHistory(web, "https://m.youtube.com/watch?v=dQw4w9WgXcQ", false);
        b.getWindow().getDecorView().findViewWithTag("yt:play").performClick();
        ShadowLooper.idleMainLooper();
        CastUi.lastFinder.add(new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null));
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        android.app.AlertDialog picker = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        picker.getListView().performItemClick(null, 0, 0);
        assertEquals(YouTubeCast.APP, tv.next("LAUNCH").getString("appId"));
        ShadowLooper.idleMainLooper();
        android.app.Dialog tip = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertNotSame(picker, tip);
        assertTrue(tip.isShowing());
        String m = String.valueOf(shadowOf((android.app.AlertDialog) tip).getMessage());
        assertTrue(m, m.contains("“Test TV”") && m.contains("YouTube") && m.contains("Let others control your cast media"));
        assertFalse("page stays open", b.isFinishing());
        assertEquals("setPlaylist", nextCommand().get("req0__sc"));
        tip.dismiss();
        Chromecast.stop();
        bc.pause().stop().destroy();
    }

    @Test public void watchOnPhone_opensTheSameVideoOnYouTubesMobileSite() throws Exception {
        tv = new ChromecastTest.FakeTv();
        tv.start();
        final Chromecast.Session s = Chromecast.castYouTube(app, new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null),
                "dQw4w9WgXcQ", "", false, null);
        assertEquals("setPlaylist", nextCommand().get("req0__sc"));
        ShadowLooper.idleMainLooper(6, TimeUnit.SECONDS);
        ChromecastTest.waitFor(() -> "PLAYING".equals(s.state.playerState));
        assertTrue(WatchActivity.canWatch());
        assertEquals("tap the title: the video's YouTube page", "https://m.youtube.com/watch?v=dQw4w9WgXcQ", s.sourcePage());
        ActivityController<WatchActivity> c = Robolectric.buildActivity(WatchActivity.class).setup();
        WatchActivity a = c.get();
        assertNotNull(a.web);
        assertNull(a.video);
        String url = shadowOf(a.web).getLastLoadedUrl();
        assertTrue(url, url.startsWith("https://m.youtube.com/watch?v=dQw4w9WgXcQ"));
        assertFalse(a.web.getSettings().getAllowFileAccess());
        assertTrue(a.muted);
        c.pause().stop().destroy();
    }

    @Test public void pickerUi_onAVideoPage_showsPlayAndQueue() {
        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        View open = rc.get().getWindow().getDecorView().findViewWithTag("yt:open");
        assertNotNull(open);
        open.performClick();
        Intent i = shadowOf(rc.get()).getNextStartedActivity();
        assertTrue(i.getBooleanExtra(TvBrowserActivity.EXTRA_YOUTUBE, false));
        assertEquals(TvBrowserActivity.YOUTUBE_HOME, i.getStringExtra(TvBrowserActivity.EXTRA_URL));

        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, i).setup();
        TvBrowserActivity b = bc.get();
        WebView web = (WebView) SmokeTest.findType(b.getWindow().getDecorView(), WebView.class);
        View bar = b.getWindow().getDecorView().findViewWithTag("yt:bar");
        web.getWebViewClient().doUpdateVisitedHistory(web, "https://m.youtube.com/", false);
        assertEquals("no video yet", View.GONE, bar.getVisibility());
        web.getWebViewClient().doUpdateVisitedHistory(web, "https://m.youtube.com/watch?v=dQw4w9WgXcQ", false);
        assertEquals(View.VISIBLE, bar.getVisibility());
        assertNotNull(b.getWindow().getDecorView().findViewWithTag("yt:queue"));
        b.getWindow().getDecorView().findViewWithTag("yt:play").performClick();
        ShadowLooper.idleMainLooper();
        android.app.AlertDialog dl = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertTrue("asks which TV", dl.isShowing());
        dl.dismiss();
        assertFalse("page stays open for the next pick", b.isFinishing());
        bc.pause().stop().destroy();
        rc.pause().stop().destroy();

        ActivityController<MainActivity> mc = Robolectric.buildActivity(MainActivity.class).setup();
        ShadowLooper.idleMainLooper();
        assertNotNull(mc.get().getWindow().getDecorView().findViewWithTag("tool:browser"));
        mc.pause().stop().destroy();
    }
}
