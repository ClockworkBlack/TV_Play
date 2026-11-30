package com.tvplay.fold;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.widget.TextView;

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

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import javax.net.SocketFactory;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@LooperMode(LooperMode.Mode.PAUSED)
public class ChromecastTest {
    Application app;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        Prefs.sp(app).edit().clear().putBoolean("d.notifask", true).putBoolean(GoogleHome.HINT_PREF, true).commit();
        Chromecast.testSockets = SocketFactory.getDefault();
    }

    @After public void tearDown() {
        Chromecast.stop();
        Chromecast.testSockets = null;
    }

    @Test public void message_roundTrip() throws Exception {
        Chromecast.Message m = new Chromecast.Message("sender-0", "receiver-0", Chromecast.NS_RECV, "{\"type\":\"LAUNCH\",\"x\":\"" + new String(new char[300]).replace('\0', 'é') + "\"}");
        Chromecast.Message d = Chromecast.Message.decode(m.encode());
        assertEquals("sender-0", d.source);
        assertEquals("receiver-0", d.dest);
        assertEquals(Chromecast.NS_RECV, d.namespace);
        assertEquals(m.payload, d.payload);
        JSONObject load = new JSONObject(Chromecast.loadJson("https://cdn.x/live/index.m3u8", CastMedia.HLS, "Big Game", 7));
        assertEquals("LOAD", load.getString("type"));
        assertEquals("https://cdn.x/live/index.m3u8", load.getJSONObject("media").getString("contentId"));
        assertEquals(CastMedia.HLS, load.getJSONObject("media").getString("contentType"));
        assertTrue(load.getBoolean("autoplay"));
    }

    @Test public void media_detection() {
        assertEquals(CastMedia.HLS, CastMedia.classify(Uri.parse("https://cdn.example.net/hls/game/master.m3u8?token=abc")).type);
        assertEquals(CastMedia.DASH, CastMedia.classify(Uri.parse("https://v.example.com/a/manifest.mpd")).type);
        assertEquals(CastMedia.MP4, CastMedia.classify(Uri.parse("https://v.example.com/clip.mp4")).type);
        assertEquals(CastMedia.HLS, CastMedia.classify(Uri.parse("https://v.example.com/play?type=m3u8&id=3")).type);
        assertNull(CastMedia.classify(Uri.parse("https://v.example.com/seg/001.ts")));
        assertNull(CastMedia.classify(Uri.parse("https://v.example.com/app.js")));
        assertNull(CastMedia.classify(Uri.parse("blob:https://x/123")));
        List<CastMedia.Found> l = new ArrayList<>();
        l.add(CastMedia.classify(Uri.parse("https://cdn.x/live/master.m3u8")));
        assertTrue("quality level of the same stream", CastMedia.isPart(CastMedia.classify(Uri.parse("https://cdn.x/live/720p/index.m3u8")), l));
        assertFalse(CastMedia.isPart(CastMedia.classify(Uri.parse("https://other.y/s/master.m3u8")), l));
        l.add(0, CastMedia.classify(Uri.parse("https://ads.z/pre.mp4")));
        assertEquals("stream beats a video file", "https://cdn.x/live/master.m3u8", CastMedia.best(l).url);
        l.add(CastMedia.classify(Uri.parse("https://other.y/s/master.m3u8")));
        assertEquals("the newest stream: the server you switched to", "https://other.y/s/master.m3u8", CastMedia.best(l).url);
    }

    /** A fake Chromecast TV speaking the Cast protocol over a local socket. */
    static final class FakeTv extends Thread {
        final ServerSocket ss;
        final LinkedBlockingQueue<JSONObject> got = new LinkedBlockingQueue<>();
        volatile String loadedUrl;
        volatile OutputStream out;
        volatile String ytPlaying; // what the fake YouTube app is playing (set by the fake YouTube service)
        /** Plays "another phone on the Wi-Fi": sends the TV's status as if someone else changed it. */
        synchronized void push(String from, String ns, String json) throws Exception { send(new Chromecast.Message(from, "*", ns, json)); }
        synchronized void send(Chromecast.Message m) throws Exception {
            // Like a real TV: a reply that can't be delivered (the phone just hung up) doesn't stop it reading what
            // the phone sent before hanging up (e.g. STOP).
            try { Chromecast.write(out, m); } catch (java.io.IOException ignored) {}
        }
        FakeTv() throws Exception { ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress()); setDaemon(true); }
        @Override public void run() {
            try (Socket s = ss.accept()) {
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                this.out = out;
                while (true) {
                    Chromecast.Message m = Chromecast.read(in);
                    JSONObject j = new JSONObject(m.payload);
                    String t = j.optString("type");
                    if ("PING".equals(t)) continue;
                    if ("LOAD".equals(t)) loadedUrl = j.getJSONObject("media").getString("contentId"); // before the test can see it
                    got.add(j.put("_ns", m.namespace).put("_dest", m.dest));
                    if ("LAUNCH".equals(t) && YouTubeCast.APP.equals(j.optString("appId"))) {
                        send(new Chromecast.Message("receiver-0", "sender-0", Chromecast.NS_RECV,
                                "{\"type\":\"RECEIVER_STATUS\",\"requestId\":1,\"status\":{\"volume\":{\"level\":0.4,\"controlType\":\"attenuation\"},"
                                        + "\"applications\":[{\"appId\":\"233637DE\",\"sessionId\":\"ys\",\"transportId\":\"yt-1\"}]}}"));
                    } else if ("getMdxSessionStatus".equals(t)) {
                        send(new Chromecast.Message("yt-1", "sender-0", YouTubeCast.NS_MDX,
                                "{\"type\":\"mdxSessionStatus\",\"data\":{\"screenId\":\"scr1\"}}"));
                    } else if ("GET_STATUS".equals(t) && "yt-1".equals(m.dest)) {
                        String v = ytPlaying;
                        if (v != null) send(new Chromecast.Message("yt-1", "sender-0", Chromecast.NS_MEDIA,
                                "{\"type\":\"MEDIA_STATUS\",\"status\":[{\"mediaSessionId\":7,\"playerState\":\"PLAYING\",\"currentTime\":5,"
                                        + "\"media\":{\"contentId\":\"" + v + "\",\"duration\":200,\"metadata\":{\"title\":\"A YouTube video\"}}}]}"));
                    } else if ("LAUNCH".equals(t)) {
                        send(new Chromecast.Message("receiver-0", "sender-0", Chromecast.NS_RECV,
                                "{\"type\":\"RECEIVER_STATUS\",\"requestId\":1,\"status\":{\"volume\":{\"level\":0.4,\"controlType\":\"attenuation\"},"
                                        + "\"applications\":[{\"appId\":\"CC1AD845\",\"sessionId\":\"s1\",\"transportId\":\"web-5\"}]}}"));
                        send(new Chromecast.Message("receiver-0", "sender-0", Chromecast.NS_HEART, "{\"type\":\"PING\"}"));
                    } else if ("GET_STATUS".equals(t) && "receiver-0".equals(m.dest)) {
                        send(new Chromecast.Message("receiver-0", "sender-0", Chromecast.NS_RECV,
                                "{\"type\":\"RECEIVER_STATUS\",\"requestId\":1,\"status\":{\"applications\":[{\"appId\":\"CC1AD845\",\"sessionId\":\"s9\",\"transportId\":\"web-9\"}]}}"));
                    } else if ("LOAD".equals(t)) {
                        loadedUrl = j.getJSONObject("media").getString("contentId");
                        send(new Chromecast.Message("web-5", "sender-0", Chromecast.NS_MEDIA,
                                "{\"type\":\"MEDIA_STATUS\",\"status\":[{\"mediaSessionId\":3,\"playerState\":\"PLAYING\",\"currentTime\":10,\"media\":{\"duration\":100}}]}"));
                    } else if ("PAUSE".equals(t)) {
                        send(new Chromecast.Message("web-5", "sender-0", Chromecast.NS_MEDIA,
                                "{\"type\":\"MEDIA_STATUS\",\"status\":[{\"mediaSessionId\":3,\"playerState\":\"PAUSED\",\"currentTime\":12}]}"));
                    }
                }
            } catch (Exception ignored) {
            }
        }
        JSONObject next(String type) throws Exception {
            long until = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < until) {
                JSONObject j = got.poll(50, TimeUnit.MILLISECONDS);
                if (j != null && type.equals(j.optString("type"))) return j;
            }
            throw new AssertionError("TV never got " + type);
        }
    }

    static void waitFor(java.util.concurrent.Callable<Boolean> c) throws Exception {
        long until = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < until) {
            ShadowLooper.idleMainLooper();
            if (c.call()) return;
            Thread.sleep(20);
        }
        throw new AssertionError("timed out");
    }

    @Test public void castsToTv_andControlsWork() throws Exception {
        final FakeTv tv = new FakeTv();
        tv.start();
        Chromecast.Device d = new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), "Model X");
        final Chromecast.Session s = Chromecast.cast(app, d, "https://cdn.x/live/master.m3u8", CastMedia.HLS, "Big Game");
        assertTrue(Chromecast.active());
        assertEquals("connect then launch the TV's player", "CONNECT", tv.next("CONNECT").getString("type"));
        assertEquals("CC1AD845", tv.next("LAUNCH").getString("appId"));
        assertEquals("web-5", tv.next("CONNECT").getString("_dest"));
        tv.next("LOAD");
        assertEquals("https://cdn.x/live/master.m3u8", tv.loadedUrl);
        waitFor(new java.util.concurrent.Callable<Boolean>() { @Override public Boolean call() { return "PLAYING".equals(s.state.playerState); } });
        assertEquals("Playing on Test TV", s.state.text());
        assertEquals(100, s.state.duration, 0.01);

        s.togglePause();
        assertEquals(3, tv.next("PAUSE").getInt("mediaSessionId"));
        waitFor(new java.util.concurrent.Callable<Boolean>() { @Override public Boolean call() { return "PAUSED".equals(s.state.playerState); } });
        assertTrue(s.volumeBy(0.1));
        assertEquals(0.5, tv.next("SET_VOLUME").getJSONObject("volume").getDouble("level"), 0.001);
        s.seekBy(30);
        assertEquals(42, tv.next("SEEK").getDouble("currentTime"), 0.5);

        // Background notification shows the cast with its own buttons.
        ShadowLooper.idleMainLooper();
        Chromecast.stop();
        assertEquals("s1", tv.next("STOP").getString("sessionId"));
        assertFalse(Chromecast.active());
        assertNull(Chromecast.session());
    }

    @Test public void switchingVideos_oldPlayerIdAndReplacedRequests_areNotFailures() throws Exception {
        TvRelay.setEnabled(app, false); // without the phone relay (RelayTest covers it)
        final FakeTv tv = new FakeTv();
        tv.start();
        Chromecast.Device d = new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), "Model X");
        final Chromecast.Session s = Chromecast.cast(app, d, "https://cdn.x/a/index.m3u8", CastMedia.HLS, "CH 1");
        tv.next("LOAD");
        waitFor(new java.util.concurrent.Callable<Boolean>() { @Override public Boolean call() { return "PLAYING".equals(s.state.playerState); } });

        // Channel change on the same TV.
        s.switchTo("https://cdn.y/b/index.m3u8", CastMedia.HLS);
        final int loadId = tv.next("LOAD").getInt("requestId");
        // The TV answers a status request that still carried the previous video's player id...
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"INVALID_REQUEST\",\"requestId\":" + (loadId - 1) + ",\"reason\":\"INVALID_MEDIA_SESSION_ID\"}");
        // ...and cancels an older load that the newer one replaced; the previous video's last status arrives too.
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"LOAD_CANCELLED\",\"requestId\":" + (loadId - 1) + "}");
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"MEDIA_STATUS\",\"status\":[{\"mediaSessionId\":3,\"playerState\":\"IDLE\",\"idleReason\":\"ERROR\","
                + "\"media\":{\"contentId\":\"https://cdn.x/a/index.m3u8\"}}]}");
        // The phone asks for the new player's status, without the old id.
        JSONObject st = tv.next("GET_STATUS");
        assertFalse(st.toString(), st.has("mediaSessionId"));
        Thread.sleep(200);
        ShadowLooper.idleMainLooper();
        assertNull("not a failure: " + s.state.error, s.state.error);
        assertFalse(s.isClosed());
        assertEquals("https://cdn.y/b/index.m3u8", s.url);

        // A real refusal of the new video still counts (once; the format was unknown, so one retry without a hint).
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"LOAD_FAILED\",\"requestId\":" + loadId + "}");
        JSONObject retry = tv.next("LOAD");
        assertFalse("retry lets the TV work out the format", retry.getJSONObject("media").has("hlsSegmentFormat"));
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"LOAD_FAILED\",\"requestId\":" + retry.getInt("requestId") + "}");
        waitFor(new java.util.concurrent.Callable<Boolean>() { @Override public Boolean call() { return s.state.error != null; } });
        assertTrue(s.state.error, s.state.error.contains("couldn't play"));
    }

    @Test public void answerKinds() {
        assertEquals(Chromecast.ANSWER_STALE_SESSION, Chromecast.answerKind("INVALID_REQUEST", "INVALID_MEDIA_SESSION_ID", 9, 8));
        assertEquals(Chromecast.ANSWER_REPLACED, Chromecast.answerKind("LOAD_CANCELLED", "-", 8, 8));
        assertEquals(Chromecast.ANSWER_REPLACED, Chromecast.answerKind("LOAD_FAILED", "-", 5, 8));
        assertEquals(Chromecast.ANSWER_OTHER, Chromecast.answerKind("INVALID_REQUEST", "INVALID_COMMAND", 9, 8));
        assertEquals(Chromecast.ANSWER_FAILED, Chromecast.answerKind("LOAD_FAILED", "-", 8, 8));
        assertEquals(Chromecast.ANSWER_FAILED, Chromecast.answerKind("LOAD_FAILED", "-", -1, 8));
        assertEquals(Chromecast.ANSWER_FAILED, Chromecast.answerKind("INVALID_REQUEST", "INVALID_PARAMS", 8, 8));
    }

    @Test public void alwaysAsksWhichTv_evenWithOne_andSwitchTv() throws Exception {
        final FakeTv tv = new FakeTv();
        tv.start();
        ActivityController<BrowserActivity> c = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity a = c.get();
        CastMedia.Found f = new CastMedia.Found("https://cdn.x/live/master.m3u8", CastMedia.HLS);

        // Even with one TV found, nothing is sent until you tap it.
        final boolean[] started = {false};
        CastUi.pick(a, f, "Game", new Runnable() { @Override public void run() { started[0] = true; } });
        CastUi.lastFinder.add(new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), "Model X"));
        ShadowLooper.idleMainLooper(10, TimeUnit.SECONDS);
        assertFalse(started[0]);
        assertFalse(Chromecast.active());
        android.app.AlertDialog one = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertTrue(one.isShowing());
        assertEquals(1, one.getListView().getAdapter().getCount());
        one.getListView().performItemClick(null, 0, 0);
        assertTrue(started[0]);
        assertEquals("Test TV", Chromecast.session().device.name);
        tv.next("LAUNCH");

        // Two TVs: both listed, the one you used last on top.
        Chromecast.stop();
        started[0] = false;
        CastUi.pick(a, f, "Game", new Runnable() { @Override public void run() { started[0] = true; } });
        CastUi.lastFinder.add(new Chromecast.Device("Bedroom TV", "10.0.0.9", 8009, null));
        CastUi.lastFinder.add(new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), "Model X"));
        ShadowLooper.idleMainLooper(10, TimeUnit.SECONDS);
        assertFalse(started[0]);
        android.app.AlertDialog dl = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        android.widget.ListAdapter ad = dl.getListView().getAdapter();
        assertEquals(2, ad.getCount());
        assertTrue(ad.getItem(0).toString().contains("Test TV") && ad.getItem(0).toString().contains("last used"));
        assertTrue(ad.getItem(1).toString().contains("Bedroom TV"));
        dl.getListView().performItemClick(null, 0, 0);
        assertTrue(started[0]);
        assertEquals("Test TV", Chromecast.session().device.name);

        // While casting: Switch TV shows the list again.
        c.pause().resume();
        ShadowLooper.idleMainLooper();
        assertEquals(View.VISIBLE, ((View) a.getWindow().getDecorView().findViewWithTag("cc:box")).getVisibility());
        a.getWindow().getDecorView().findViewWithTag("cc:switch").performClick();
        android.app.AlertDialog sd = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertNotSame(dl, sd);
        assertTrue(sd.isShowing());
        sd.dismiss();
        Chromecast.stop();
        c.pause().stop().destroy();
    }

    @Test public void googleHome_namesTheTv_opensGoogleHome_andHintsOnce() throws Exception {
        String steps = GoogleHome.steps("Example TV");
        assertTrue(steps.contains("“Example TV”"));
        assertTrue(steps.contains("Recognition & sharing"));
        assertTrue(steps.contains("Let others control your cast media"));
        assertTrue(steps.contains("YouTube"));
        assertTrue(GoogleHome.steps(null).contains("your TV"));

        ActivityController<BrowserActivity> c = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity a = c.get();
        assertNotNull(a.getWindow().getDecorView().findViewWithTag("cc:home"));

        // Not installed: the button offers the Play Store.
        Chromecast.remember(a, new Chromecast.Device("Example TV", "127.0.0.1", 8009, null));
        GoogleHome.show(a);
        android.app.AlertDialog d = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertEquals("Get Google Home", d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).getText().toString());
        d.dismiss();

        // Installed: it opens Google Home itself.
        installApp(GoogleHome.PACKAGE, "Google Home");
        shadowOf(a).clearNextStartedActivities();
        a.getWindow().getDecorView().findViewWithTag("cc:home").performClick();
        d = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertTrue(d.isShowing());
        assertEquals("Open Google Home", d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).getText().toString());
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick();
        ShadowLooper.idleMainLooper();
        Intent opened = shadowOf(a).getNextStartedActivity();
        assertNotNull(opened);
        assertEquals(GoogleHome.PACKAGE, opened.getComponent().getPackageName());

        // First cast (video or YouTube) shows the steps once, never again.
        Prefs.sp(app).edit().remove(GoogleHome.HINT_PREF).commit();
        GoogleHome.hintOnce(a);
        android.app.AlertDialog h = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertNotSame(d, h);
        assertTrue(h.isShowing());
        h.dismiss();
        GoogleHome.hintOnce(a);
        assertSame(h, org.robolectric.shadows.ShadowDialog.getLatestDialog());

        // Forgetting the Chromecast data brings the one-time tip back.
        PrivacyTools.forgetChromecast(app);
        assertFalse(Prefs.sp(app).getBoolean(GoogleHome.HINT_PREF, false));
        c.pause().stop().destroy();
    }

    static String message(android.app.Dialog d) {
        return String.valueOf(shadowOf((android.app.AlertDialog) d).getMessage());
    }

    @Test public void googleHome_tipWaitsForAScreenThatStaysOpen_andIsInToolsAndPrivacy() throws Exception {
        Prefs.sp(app).edit().remove(GoogleHome.HINT_PREF).commit();
        final FakeTv tv = new FakeTv();
        tv.start();

        // Cast a page video from the TV Browser: the page stays open on the phone (to switch servers), so the tip shows there.
        Intent i = new Intent(app, TvBrowserActivity.class)
                .putExtra(TvBrowserActivity.EXTRA_URL, "https://streams.example/live")
                .putExtra(TvBrowserActivity.EXTRA_CAST, true).putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true);
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, i).setup();
        TvBrowserActivity b = bc.get();
        b.noteMedia(Uri.parse("https://cdn.x/live/master.m3u8"));
        ShadowLooper.idleMainLooper();
        b.getWindow().getDecorView().findViewWithTag("cc:bar").performClick();
        ShadowLooper.idleMainLooper();
        CastUi.lastFinder.add(new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null));
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        android.app.AlertDialog picker = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        picker.getListView().performItemClick(null, 0, 0);
        tv.next("LOAD");
        ShadowLooper.idleMainLooper();
        assertFalse("page stays open after casting", b.isFinishing());
        android.app.Dialog tip = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertNotSame(picker, tip);
        assertTrue(tip.isShowing());
        assertTrue(message(tip), message(tip).contains("“Test TV”") && message(tip).contains("Let others control your cast media"));
        assertTrue(Prefs.sp(app).getBoolean(GoogleHome.HINT_PREF, false));
        tip.dismiss();
        bc.pause().stop().destroy();

        // The main screen doesn't show it again.
        ActivityController<MainActivity> mc = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = mc.get();
        ShadowLooper.idleMainLooper();
        mc.pause().resume();
        ShadowLooper.idleMainLooper();
        assertSame("only once", tip, org.robolectric.shadows.ShadowDialog.getLatestDialog());

        // Tools → Find the TV in Google Home.
        View tool = a.getWindow().getDecorView().findViewWithTag("tool:castmenu");
        assertNotNull(tool);
        tool.performClick();
        ShadowLooper.idleMainLooper();
        android.app.AlertDialog cm = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertEquals(MainActivity.CAST_HOME, cm.getListView().getAdapter().getItem(2));
        cm.getListView().performItemClick(null, 2, 2);
        ShadowLooper.idleMainLooper();
        android.app.Dialog fromTools = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertNotSame(tip, fromTools);
        assertTrue(message(fromTools).contains("“Test TV”"));
        fromTools.dismiss();

        // Privacy & data → Google Home.
        PrivacyTools.show(a);
        android.app.AlertDialog priv = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        priv.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick();
        ShadowLooper.idleMainLooper();
        android.app.Dialog fromPrivacy = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertNotSame(priv, fromPrivacy);
        assertTrue(message(fromPrivacy).contains("Recognition & sharing"));
        fromPrivacy.dismiss();
        Chromecast.stop();
        mc.pause().stop().destroy();
    }

    void installApp(String pkg, String label) {
        org.robolectric.shadows.ShadowPackageManager spm = shadowOf(app.getPackageManager());
        android.content.pm.PackageInfo pi = new android.content.pm.PackageInfo();
        pi.packageName = pkg;
        pi.applicationInfo = new android.content.pm.ApplicationInfo();
        pi.applicationInfo.packageName = pkg;
        pi.applicationInfo.enabled = true;
        pi.applicationInfo.nonLocalizedLabel = label;
        spm.installPackage(pi);
        android.content.ComponentName main = new android.content.ComponentName(pkg, pkg + ".Main");
        spm.addActivityIfNotPresent(main);
        android.content.IntentFilter f = new android.content.IntentFilter(Intent.ACTION_MAIN);
        f.addCategory(Intent.CATEGORY_LAUNCHER);
        spm.addIntentFilterForActivity(main, f);
    }

    /** One button on the main screen ends every cast on the TV (YouTube too), even after TV Play was closed. */
    @Test public void mainScreen_stopAllCasting_endsYouTubeToo_notTheIdleScreen() throws Exception {
        final ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        final LinkedBlockingQueue<JSONObject> stops = new LinkedBlockingQueue<>();
        Thread fake = new Thread(new Runnable() {
            @Override public void run() {
                try (Socket s = ss.accept()) {
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    while (true) {
                        Chromecast.Message m = Chromecast.read(in);
                        JSONObject j = new JSONObject(m.payload);
                        if ("GET_STATUS".equals(j.optString("type"))) {
                            Chromecast.write(out, new Chromecast.Message("receiver-0", "sender-0", Chromecast.NS_RECV,
                                    "{\"type\":\"RECEIVER_STATUS\",\"requestId\":1,\"status\":{\"applications\":["
                                            + "{\"appId\":\"E8C28D3C\",\"sessionId\":\"idle-1\",\"isIdleScreen\":true},"
                                            + "{\"appId\":\"" + YouTubeCast.APP + "\",\"sessionId\":\"yt-1\",\"displayName\":\"YouTube\"}]}}"));
                        } else if ("STOP".equals(j.optString("type"))) {
                            stops.add(j);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        });
        fake.setDaemon(true);
        fake.start();
        // TV Play was closed while YouTube kept playing on the TV: no live cast in the app, only the TV it used.
        Chromecast.remember(app, new Chromecast.Device("Living Room TV", "127.0.0.1", ss.getLocalPort(), null));
        assertNull(Chromecast.session());

        ActivityController<MainActivity> mc = Robolectric.buildActivity(MainActivity.class).setup();
        ShadowLooper.idleMainLooper();
        TextView stop = (TextView) mc.get().getWindow().getDecorView().findViewWithTag("cast:stopall");
        assertNotNull("one button on the main screen", stop);
        assertEquals(View.VISIBLE, stop.getVisibility());
        assertEquals("⏹  Stop all casting on Living Room TV", stop.getText().toString());
        stop.performClick();
        JSONObject first = stops.poll(5, TimeUnit.SECONDS);
        assertNotNull("YouTube was stopped", first);
        assertEquals("yt-1", first.getString("sessionId"));
        assertNull("the TV's idle screen is left alone", stops.poll(700, TimeUnit.MILLISECONDS));
        waitFor(new java.util.concurrent.Callable<Boolean>() {
            @Override public Boolean call() { return "Chromecast stopped on Living Room TV.".equals(String.valueOf(org.robolectric.shadows.ShadowToast.getTextOfLatestToast())); }
        });
        mc.pause().stop().destroy();
        ss.close();

        // Never cast to a TV: no button.
        PrivacyTools.forgetChromecast(app);
        ActivityController<MainActivity> mc2 = Robolectric.buildActivity(MainActivity.class).setup();
        ShadowLooper.idleMainLooper();
        assertEquals(View.GONE, mc2.get().getWindow().getDecorView().findViewWithTag("cast:stopall").getVisibility());
        mc2.pause().stop().destroy();
        assertFalse(Chromecast.castToStop(new JSONObject("{\"appId\":\"E8C28D3C\",\"sessionId\":\"x\",\"isIdleScreen\":true}")));
        assertTrue(Chromecast.castToStop(new JSONObject("{\"appId\":\"CC1AD845\",\"sessionId\":\"x\"}")));
    }

    @Test public void stopChromecast_worksEvenAfterTvPlayWasClosed() throws Exception {
        final FakeTv tv = new FakeTv();
        tv.start();
        // Nothing cast yet: says so.
        final int[] res = {-1};
        Chromecast.stopAnywhere(app, new Chromecast.StopResult() { @Override public void done(int r, String n) { res[0] = r; } });
        waitFor(new java.util.concurrent.Callable<Boolean>() { @Override public Boolean call() { return res[0] >= 0; } });
        assertEquals(Chromecast.NOTHING_PLAYING, res[0]);

        // TV Play was closed while the TV kept playing: the home-screen shortcut still stops it.
        Chromecast.remember(app, new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null));
        assertNull(Chromecast.session());
        ActivityController<StopCastActivity> sc = Robolectric.buildActivity(StopCastActivity.class).setup();
        assertTrue(sc.get().isFinishing());
        assertEquals("s9", tv.next("STOP").getString("sessionId"));
        waitFor(new java.util.concurrent.Callable<Boolean>() {
            @Override public Boolean call() { return "Chromecast stopped on Test TV.".equals(String.valueOf(org.robolectric.shadows.ShadowToast.getTextOfLatestToast())); }
        });
        sc.destroy();
    }

    @Test public void mainScreen_showsChromecastWithStop() throws Exception {
        final FakeTv tv = new FakeTv();
        tv.start();
        Chromecast.Device d = new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null);
        Chromecast.remember(app, d);
        final Chromecast.Session s = Chromecast.cast(app, d, "https://cdn.x/a.m3u8", CastMedia.HLS, "Game");
        tv.next("LOAD");
        waitFor(new java.util.concurrent.Callable<Boolean>() { @Override public Boolean call() { return "PLAYING".equals(s.state.playerState); } });
        ActivityController<MainActivity> mc = Robolectric.buildActivity(MainActivity.class).setup();
        ShadowLooper.idleMainLooper();
        View root = mc.get().getWindow().getDecorView();
        View row = root.findViewWithTag("st:cc");
        assertNotNull("Chromecast row on the main screen", row);
        assertNotNull(root.findViewWithTag("tool:castmenu"));
        row.performClick();
        assertEquals("s1", tv.next("STOP").getString("sessionId"));
        assertFalse(Chromecast.active());
        ShadowLooper.idleMainLooper();
        assertNull("row goes away", mc.get().getWindow().getDecorView().findViewWithTag("st:cc"));
        mc.pause().stop().destroy();
    }

    @Test public void anyApp_searchAdd_andChromecastChoiceWithoutTvScreen() {
        installApp("com.netflix.mediaclient", "Netflix");
        installApp("com.example.notes", "My Notes");
        ActivityController<MainActivity> mc = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = mc.get();
        View plus = a.getWindow().getDecorView().findViewWithTag("app:+");
        assertTrue(((TextView) plus).getText().toString().contains("Add app"));
        plus.performClick();
        ShadowLooper.idleMainLooper();
        android.app.Dialog dl = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        android.widget.EditText search = (android.widget.EditText) dl.findViewById(android.R.id.content).findViewWithTag("app:search");
        android.widget.ListView list = (android.widget.ListView) dl.findViewById(android.R.id.content).findViewWithTag("app:list");
        assertTrue("every app listed, not just games", list.getAdapter().getCount() >= 2);
        search.setText("notes");
        assertEquals(1, list.getAdapter().getCount());
        assertEquals("My Notes", list.getAdapter().getItem(0));
        list.performItemClick(null, 0, 0);
        assertTrue(Prefs.extraApps(app).contains("com.example.notes"));
        assertFalse(dl.isShowing());

        // No TV screen (a Chromecast-only TV): tapping an app explains Cast / mirroring instead of just opening it.
        Prefs.addExtraApp(app, "com.netflix.mediaclient");
        mc.pause().resume();
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        a.getWindow().getDecorView().findViewWithTag("app:com.netflix.mediaclient").performClick();
        ShadowLooper.idleMainLooper();
        android.app.AlertDialog cd = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertNotSame(dl, cd);
        assertTrue(cd.isShowing());
        assertTrue(shadowOf(cd).getMessage().toString().contains("Chromecast button"));
        assertNull("nothing opened yet", shadowOf(a).getNextStartedActivity());
        cd.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick();
        ShadowLooper.idleMainLooper();
        Intent opened = shadowOf(a).getNextStartedActivity();
        assertEquals("com.netflix.mediaclient", opened.getComponent().getPackageName());
        mc.pause().stop().destroy();
    }

    @Test public void security_onlyTalksToLocalNetworkTvs() throws Exception {
        for (String ok : new String[]{"192.168.1.20", "10.0.0.5", "172.16.3.4", "127.0.0.1", "fe80::1", "fd00::5", "100.64.1.1"}) {
            assertTrue(ok, Chromecast.isLocal(ok));
        }
        for (String bad : new String[]{"8.8.8.8", "203.0.113.5", "evil.example", "", null, "2001:4860::8888", "172.32.0.1"}) {
            assertFalse(String.valueOf(bad), Chromecast.isLocal(bad));
        }
        // A fake "TV" announced with an internet address is refused before anything is sent.
        final Chromecast.Session s = Chromecast.cast(app, new Chromecast.Device("Fake TV", "8.8.8.8", 8009, null),
                "https://cdn.x/secret-token.m3u8", CastMedia.HLS, "");
        waitFor(new java.util.concurrent.Callable<Boolean>() { @Override public Boolean call() { return s.state.error != null; } });
        assertTrue(s.state.error.contains("Couldn't reach"));
    }

    @Test public void security_phoneBrowserNeverShowsOverLockScreen_andCantReadFiles() {
        Intent i = new Intent(app, TvBrowserActivity.class)
                .putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true)
                .putExtra(TvBrowserActivity.EXTRA_CAST, true)
                .putExtra(TvBrowserActivity.EXTRA_URL, "https://example.com");
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, i).setup();
        TvBrowserActivity b = bc.get();
        assertFalse("on the phone: not over the lock screen", shadowOf(b).getShowWhenLocked());
        android.webkit.WebView web = (android.webkit.WebView) SmokeTest.findType(b.getWindow().getDecorView(), android.webkit.WebView.class);
        assertFalse(web.getSettings().getAllowFileAccess());
        assertFalse(web.getSettings().getAllowContentAccess());
        bc.pause().stop().destroy();
    }

    @Test public void credits_showListAuthorsAndFullLicenses() {
        ActivityController<MainActivity> mc = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = mc.get();
        ShadowLooper.idleMainLooper();
        a.getWindow().getDecorView().findViewWithTag("tool:credits").performClick();
        ShadowLooper.idleMainLooper();
        android.app.AlertDialog d = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        String credits = ((TextView) ((android.widget.ScrollView) d.findViewById(android.R.id.content).findViewWithTag("credits:text")).getChildAt(0)).getText().toString();
        assertTrue(credits.contains("StevenBlack/hosts") && credits.contains("MIT"));
        assertTrue(credits.contains("HaGeZi") && credits.contains("GNU General Public License v3.0"));
        assertTrue("every unified source credited", credits.contains("AdAway") && credits.contains("someonewhocares") && credits.contains("MVPS"));
        d.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick();
        ShadowLooper.idleMainLooper();
        android.app.AlertDialog g = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        String gpl = ((TextView) ((android.widget.ScrollView) g.findViewById(android.R.id.content).findViewWithTag("credits:text")).getChildAt(0)).getText().toString();
        assertTrue(gpl.contains("GNU GENERAL PUBLIC LICENSE") && gpl.contains("Version 3"));
        assertTrue(gpl.length() > 30000);
        g.dismiss();
        assertTrue(Credits.read(a, Credits.MIT_STEVENBLACK).contains("Steven Black"));
        // The version on the main screen comes from the manifest, never a hard-coded number.
        try {
            java.lang.reflect.Field ff = MainActivity.class.getDeclaredField("footer");
            ff.setAccessible(true);
            String foot = ((TextView) ff.get(a)).getText().toString();
            String v = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
            assertNotNull(v);
            assertTrue(foot, foot.contains("TV Play " + v + " "));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        mc.pause().stop().destroy();

        ActivityController<BrowserActivity> bc = Robolectric.buildActivity(BrowserActivity.class).setup();
        assertNotNull("credits link in the browser remote", bc.get().getWindow().getDecorView().findViewWithTag("credits:link"));
        bc.pause().stop().destroy();
    }

    @Test public void guard_undoesWhatOtherPhonesDo_andHidesThePageName() throws Exception {
        final FakeTv tv = new FakeTv();
        tv.start();
        final Chromecast.Session s = Chromecast.cast(app, new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null),
                "https://cdn.x/live/master.m3u8", CastMedia.HLS, "My Secret Page");
        JSONObject load = tv.next("LOAD");
        assertEquals("other phones only see a neutral name", "TV Play", load.getJSONObject("media").getJSONObject("metadata").getString("title"));
        waitFor(new java.util.concurrent.Callable<Boolean>() { @Override public Boolean call() { return "PLAYING".equals(s.state.playerState); } });
        assertEquals("our own screen still shows the page", "My Secret Page", s.state.title);
        ShadowLooper.idleMainLooper(11, TimeUnit.SECONDS); // past the start-up window
        tv.got.clear();

        // Another phone pauses it -> resumed.
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"MEDIA_STATUS\",\"status\":[{\"mediaSessionId\":3,\"playerState\":\"PAUSED\",\"currentTime\":30}]}");
        assertEquals(3, tv.next("PLAY").getInt("mediaSessionId"));
        assertTrue(s.state.guardNote.contains("pause"));

        // Another phone turns the volume up -> set back to what it was when the cast started (0.4).
        tv.push("receiver-0", Chromecast.NS_RECV, "{\"type\":\"RECEIVER_STATUS\",\"status\":{\"volume\":{\"level\":0.9,\"muted\":false},"
                + "\"applications\":[{\"appId\":\"CC1AD845\",\"sessionId\":\"s1\",\"transportId\":\"web-5\"}]}}");
        assertEquals(0.4, tv.next("SET_VOLUME").getJSONObject("volume").getDouble("level"), 0.001);

        // Another phone casts its own video into the player -> ours goes back on, where it was.
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"MEDIA_STATUS\",\"status\":[{\"mediaSessionId\":4,\"playerState\":\"PLAYING\",\"currentTime\":1,"
                + "\"media\":{\"contentId\":\"https://other.example/video.mp4\"}}]}");
        JSONObject back = tv.next("LOAD");
        assertEquals("https://cdn.x/live/master.m3u8", back.getJSONObject("media").getString("contentId"));
        ShadowLooper.idleMainLooper(11, TimeUnit.SECONDS);

        // Another phone opens a different app on the TV -> our player is started again.
        tv.got.clear();
        tv.push("receiver-0", Chromecast.NS_RECV, "{\"type\":\"RECEIVER_STATUS\",\"status\":{\"applications\":[{\"appId\":\"233637DE\",\"sessionId\":\"yt\",\"transportId\":\"yt-1\"}]}}");
        assertEquals(Chromecast.MEDIA_APP, tv.next("LAUNCH").getString("appId"));
        assertEquals("https://cdn.x/live/master.m3u8", tv.next("LOAD").getJSONObject("media").getString("contentId"));
        waitFor(new java.util.concurrent.Callable<Boolean>() { @Override public Boolean call() { return "PLAYING".equals(s.state.playerState); } });
        ShadowLooper.idleMainLooper(11, TimeUnit.SECONDS);

        // Your own pause from TV Play is respected.
        tv.got.clear();
        s.togglePause();
        tv.next("PAUSE");
        Thread.sleep(400);
        for (JSONObject j : tv.got) assertFalse("didn't undo our own pause", "PLAY".equals(j.optString("type")));

        // Protection off: other devices are left alone.
        Chromecast.setGuard(app, false);
        ShadowLooper.idleMainLooper(11, TimeUnit.SECONDS);
        tv.got.clear();
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"MEDIA_STATUS\",\"status\":[{\"mediaSessionId\":3,\"playerState\":\"PLAYING\",\"currentTime\":40}]}");
        Thread.sleep(400);
        for (JSONObject j : tv.got) assertFalse("PAUSE".equals(j.optString("type")) || "LOAD".equals(j.optString("type")));
        Chromecast.setGuard(app, true);
        Chromecast.stop();
    }

    @Test public void guard_givesUpInsteadOfFightingForever() throws Exception {
        final FakeTv tv = new FakeTv();
        tv.start();
        final Chromecast.Session s = Chromecast.cast(app, new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null),
                "https://cdn.x/a.m3u8", CastMedia.HLS, "");
        waitFor(new java.util.concurrent.Callable<Boolean>() { @Override public Boolean call() { return "PLAYING".equals(s.state.playerState); } });
        ShadowLooper.idleMainLooper(11, TimeUnit.SECONDS);
        for (int i = 0; i < 9; i++) {
            tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"MEDIA_STATUS\",\"status\":[{\"mediaSessionId\":3,\"playerState\":\"PAUSED\",\"currentTime\":30}]}");
            Thread.sleep(80);
        }
        Thread.sleep(300);
        int plays = 0;
        for (JSONObject j : tv.got) if ("PLAY".equals(j.optString("type"))) plays++;
        assertEquals("at most 6 undos a minute", 6, plays);
        assertTrue(s.state.guardNote.contains("keeps taking over"));
        Chromecast.stop();
    }

    @Test public void unreachableTv_saysSo() throws Exception {
        ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        int port = ss.getLocalPort();
        ss.close();
        final Chromecast.Session s = Chromecast.cast(app, new Chromecast.Device("Bedroom TV", "127.0.0.1", port, null), "https://x/a.mp4", CastMedia.MP4, "");
        waitFor(new java.util.concurrent.Callable<Boolean>() { @Override public Boolean call() { return s.state.error != null; } });
        assertTrue(s.state.error, s.state.error.contains("Couldn't reach Bedroom TV"));
        waitFor(new java.util.concurrent.Callable<Boolean>() { @Override public Boolean call() { return !Chromecast.active(); } });
    }

    /** Switching servers or videos while casting: the page stays open, one tap sends the new one to the same TV. */
    @Test public void pageCast_switchServerOrVideo_oneTapToTheSameTv() throws Exception {
        Prefs.sp(app).edit().putBoolean(GoogleHome.HINT_PREF, true).commit();
        final FakeTv tv = new FakeTv();
        tv.start();
        Intent i = new Intent(app, TvBrowserActivity.class)
                .putExtra(TvBrowserActivity.EXTRA_URL, "https://streams.example/live")
                .putExtra(TvBrowserActivity.EXTRA_CAST, true).putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true);
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, i).setup();
        TvBrowserActivity b = bc.get();
        View root = b.getWindow().getDecorView();
        TextView bar = (TextView) root.findViewWithTag("cc:bar");
        TextView videos = (TextView) root.findViewWithTag("cc:videos");
        b.noteMedia(Uri.parse("https://cdn.server1.example/hls/master.m3u8"));
        ShadowLooper.idleMainLooper();
        assertEquals("one video: no list button", View.GONE, videos.getVisibility());
        bar.performClick();
        ShadowLooper.idleMainLooper();
        CastUi.lastFinder.add(new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null));
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        android.app.AlertDialog picker = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        picker.getListView().performItemClick(null, 0, 0);
        assertEquals("https://cdn.server1.example/hls/master.m3u8", tv.next("LOAD").getJSONObject("media").getString("contentId"));
        final Chromecast.Session s = Chromecast.session();
        waitFor(new java.util.concurrent.Callable<Boolean>() { @Override public Boolean call() { return "PLAYING".equals(s.state.playerState); } });
        assertFalse("page stays open for the next pick", b.isFinishing());
        ShadowLooper.idleMainLooper();
        assertTrue(bar.getText().toString(), bar.getText().toString().contains("On Test TV"));

        // You pick server 2 on the page: its stream is the newest, and one tap switches the same TV, no TV chooser.
        b.noteMedia(Uri.parse("https://cdn.server2.example/live/index.m3u8"));
        ShadowLooper.idleMainLooper();
        assertTrue(bar.getText().toString(), bar.getText().toString().contains("Switch Test TV to this video"));
        assertEquals(View.VISIBLE, videos.getVisibility());
        assertEquals("☰  2 videos", videos.getText().toString());
        android.app.Dialog before = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        bar.performClick();
        ShadowLooper.idleMainLooper();
        assertSame("no TV chooser this time", before, org.robolectric.shadows.ShadowDialog.getLatestDialog());
        assertEquals("https://cdn.server2.example/live/index.m3u8", tv.next("LOAD").getJSONObject("media").getString("contentId"));
        assertSame("same connection, the TV's player stays open", s, Chromecast.session());
        assertEquals("https://cdn.server2.example/live/index.m3u8", s.url);

        // The list: newest first, the one on the TV marked, and another TV if you want.
        videos.performClick();
        ShadowLooper.idleMainLooper();
        android.app.AlertDialog list = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        String first = String.valueOf(list.getListView().getAdapter().getItem(0));
        assertTrue(first, first.contains("cdn.server2.example") && first.contains("newest") && first.contains("on the TV"));
        assertTrue(String.valueOf(list.getListView().getAdapter().getItem(1)).contains("cdn.server1.example"));
        assertEquals(CastUi.DIFFERENT_TV, list.getListView().getAdapter().getItem(2));
        list.getListView().performItemClick(null, 1, 1); // back to server 1
        assertEquals("https://cdn.server1.example/hls/master.m3u8", tv.next("LOAD").getJSONObject("media").getString("contentId"));

        // Back at the start of the page's history closes it; the TV keeps playing.
        b.back();
        assertTrue(b.isFinishing());
        assertTrue(Chromecast.active());
        bc.pause().stop().destroy();
    }

    @Test public void browser_chromecastButton_opensPageThenSendBarAppears() throws Exception {
        ActivityController<BrowserActivity> c = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity a = c.get();
        View go = a.getWindow().getDecorView().findViewWithTag("cc:go");
        assertNotNull(go);
        assertTrue(((TextView) go).getText().toString().contains("Chromecast"));
        android.widget.EditText e = (android.widget.EditText) SmokeTest.findType(a.getWindow().getDecorView(), android.widget.EditText.class);
        e.setText("streams.example/live/game");
        go.performClick();
        Intent i = shadowOf(a).getNextStartedActivity();
        assertEquals(TvBrowserActivity.class.getName(), i.getComponent().getClassName());
        assertTrue(i.getBooleanExtra(TvBrowserActivity.EXTRA_CAST, false));
        assertTrue(i.getBooleanExtra(TvBrowserActivity.EXTRA_ON_PHONE, false));
        assertEquals("https://streams.example/live/game", i.getStringExtra(TvBrowserActivity.EXTRA_URL));

        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, i).setup();
        TvBrowserActivity b = bc.get();
        assertFalse(b.isFinishing());
        TextView bar = (TextView) b.getWindow().getDecorView().findViewWithTag("cc:bar");
        assertEquals(View.VISIBLE, bar.getVisibility());
        assertTrue(bar.getText().toString().contains("press play"));
        b.noteMedia(Uri.parse("https://cdn.x/live/master.m3u8?t=1"));
        b.noteMedia(Uri.parse("https://cdn.x/live/720p.m3u8?t=1"));
        ShadowLooper.idleMainLooper();
        assertTrue(bar.getText().toString().contains("send this video to the TV"));
        assertEquals(1, b.foundMedia().size());
        assertEquals("https://cdn.x/live/master.m3u8?t=1", b.bestMedia().url);

        // Tapping it opens the TV chooser.
        bar.performClick();
        ShadowLooper.idleMainLooper();
        android.app.Dialog dl = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertNotNull(dl);
        assertTrue(dl.isShowing());
        dl.dismiss();

        // Cast controls appear in the remote while casting.
        final FakeTv tv = new FakeTv();
        tv.start();
        Chromecast.cast(a, new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null), b.bestMedia().url, CastMedia.HLS, "Game");
        c.pause().resume();
        ShadowLooper.idleMainLooper();
        View box = a.getWindow().getDecorView().findViewWithTag("cc:box");
        assertNotNull("Switch server (or video) in the remote", a.getWindow().getDecorView().findViewWithTag("cc:server"));
        assertNotNull(a.getWindow().getDecorView().findViewWithTag("cc:switch"));
        assertEquals(View.VISIBLE, box.getVisibility());
        a.getWindow().getDecorView().findViewWithTag("cc:stop").performClick();
        assertFalse(Chromecast.active());
        ShadowLooper.idleMainLooper();
        bc.pause().stop().destroy();
        c.pause().stop().destroy();
    }
}
