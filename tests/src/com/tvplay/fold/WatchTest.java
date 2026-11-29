package com.tvplay.fold;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.webkit.WebView;
import android.widget.TextView;
import android.widget.VideoView;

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
import org.robolectric.shadows.ShadowVideoView;

import java.util.concurrent.TimeUnit;

import javax.net.SocketFactory;

/** "Watch on phone": the cast's video on the phone too, following the TV. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@LooperMode(LooperMode.Mode.PAUSED)
public class WatchTest {
    Application app;
    ChromecastTest.FakeTv tv;

    @Before public void setUp() throws Exception {
        app = RuntimeEnvironment.getApplication();
        Prefs.sp(app).edit().clear().putBoolean("d.notifask", true).putBoolean(GoogleHome.HINT_PREF, true).commit();
        Chromecast.testSockets = SocketFactory.getDefault();
        tv = new ChromecastTest.FakeTv();
        tv.start();
    }

    @After public void tearDown() {
        Chromecast.stop();
        Chromecast.testSockets = null;
    }

    Chromecast.Session castVideo(String url, String type) throws Exception {
        final Chromecast.Session s = Chromecast.cast(app, new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null),
                url, type, "");
        ChromecastTest.waitFor(() -> "PLAYING".equals(s.state.playerState));
        return s;
    }

    static String text(WatchActivity a, String tag) {
        return ((TextView) a.getWindow().getDecorView().findViewWithTag(tag)).getText().toString();
    }

    @Test public void seekOnlyWhenTheyDrift_andNeverOnLiveStreams() {
        assertTrue(Double.isNaN(WatchActivity.seekTarget(10, 12, false)));
        assertEquals(40, WatchActivity.seekTarget(10, 40, false), 0.01);
        assertEquals(5, WatchActivity.seekTarget(30, 5, false), 0.01);
        assertTrue("live: stays at the live edge", Double.isNaN(WatchActivity.seekTarget(10, 400, true)));
        assertTrue(WatchActivity.playable("https://cdn.x/a.m3u8", CastMedia.HLS));
        assertTrue(WatchActivity.playable("https://cdn.x/a.mp4", CastMedia.MP4));
        assertFalse(WatchActivity.playable("https://cdn.x/a.mpd", CastMedia.DASH));
        assertFalse(WatchActivity.playable("http://cdn.x/a.mp4", CastMedia.MP4));
        assertFalse(WatchActivity.playable("file:///sdcard/a.mp4", CastMedia.MP4));
        assertEquals("https://m.youtube.com/watch?v=dQw4w9WgXcQ&t=95s", WatchActivity.youTubeUrl("dQw4w9WgXcQ", 95));
        assertTrue(WatchActivity.youTubeHost(Uri.parse("https://m.youtube.com/watch?v=x")));
        assertTrue(WatchActivity.youTubeHost(Uri.parse("https://accounts.google.com/x")));
        assertFalse(WatchActivity.youTubeHost(Uri.parse("https://evil.example/youtube.com")));
        assertFalse(WatchActivity.youTubeHost(Uri.parse("https://notyoutube.com/")));
        assertFalse(WatchActivity.youTubeHost(Uri.parse("http://m.youtube.com/")));
    }

    @Test public void nothingCasting_saysSo() {
        assertFalse(WatchActivity.canWatch());
        ActivityController<WatchActivity> c = Robolectric.buildActivity(WatchActivity.class).setup();
        assertTrue(text(c.get(), "watch:status").contains("Nothing is casting"));
        assertNull(c.get().video);
        c.pause().stop().destroy();
    }

    @Test public void pageVideo_playsMutedOnThePhone_followsTheTv_andClosingLeavesTheTvAlone() throws Exception {
        Chromecast.Session s = castVideo("https://cdn.x/live/master.m3u8", CastMedia.HLS);
        assertTrue(WatchActivity.canWatch());
        ActivityController<WatchActivity> c = Robolectric.buildActivity(WatchActivity.class).setup();
        WatchActivity a = c.get();
        VideoView v = a.video;
        assertNotNull(v);
        ShadowVideoView sv = shadowOf(v);
        assertEquals("same video as the TV", "https://cdn.x/live/master.m3u8", sv.getVideoURIString());
        assertTrue("starts muted", a.muted);
        assertTrue(text(a, "watch:status").contains("Test TV") && text(a, "watch:status").contains("muted"));
        sv.getOnPreparedListener().onPrepared(null);
        assertEquals("plays because the TV plays", ShadowVideoView.START, sv.getCurrentVideoState());

        // Sound on / off.
        a.getWindow().getDecorView().findViewWithTag("watch:mute").performClick();
        assertFalse(a.muted);
        assertTrue(text(a, "watch:mute").contains("Mute"));
        assertTrue(text(a, "watch:status").contains("sound on"));

        // TV paused → phone pauses on the next check.
        s.togglePause();
        tv.next("PAUSE");
        ChromecastTest.waitFor(() -> "PAUSED".equals(s.state.playerState));
        a.syncNow();
        assertEquals(ShadowVideoView.PAUSE, sv.getCurrentVideoState());

        // You switch the TV to another video → the phone follows.
        s.switchTo("https://cdn.x/other.mp4", CastMedia.MP4);
        ChromecastTest.waitFor(() -> "https://cdn.x/other.mp4".equals(tv.loadedUrl));
        ChromecastTest.waitFor(() -> { ShadowLooper.idleMainLooper(); return "https://cdn.x/other.mp4".equals(a.showing); });
        assertEquals("https://cdn.x/other.mp4", shadowOf(a.video).getVideoURIString());

        // Closing the phone view never touches the TV.
        tv.got.clear();
        a.getWindow().getDecorView().findViewWithTag("watch:close").performClick();
        assertTrue(a.isFinishing());
        c.pause().stop().destroy();
        Thread.sleep(300);
        assertTrue("TV still casting", Chromecast.active());
        for (org.json.JSONObject j : tv.got) {
            String t = j.optString("type");
            assertFalse(t, "STOP".equals(t) || "PAUSE".equals(t) || "SEEK".equals(t));
        }
    }

    @Test public void castEnds_phoneSaysSoAndStopsItsCopy() throws Exception {
        castVideo("https://cdn.x/a.m3u8", CastMedia.HLS);
        ActivityController<WatchActivity> c = Robolectric.buildActivity(WatchActivity.class).setup();
        WatchActivity a = c.get();
        assertNotNull(a.video);
        Chromecast.stop();
        ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS);
        assertNull(a.video);
        assertTrue(text(a, "watch:status").contains("Nothing is casting"));
        c.pause().stop().destroy();
    }

    @Test public void dashStream_explainsInsteadOfFailing() throws Exception {
        castVideo("https://cdn.x/a.mpd", CastMedia.DASH);
        assertFalse(WatchActivity.canWatch());
        ActivityController<WatchActivity> c = Robolectric.buildActivity(WatchActivity.class).setup();
        assertNull(c.get().video);
        assertTrue(text(c.get(), "watch:status").contains("DASH"));
        c.pause().stop().destroy();
    }

    @Test public void buttons_inTheRemoteAndMainScreenOpenIt() throws Exception {
        castVideo("https://cdn.x/a.m3u8", CastMedia.HLS);
        ActivityController<BrowserActivity> bc = Robolectric.buildActivity(BrowserActivity.class).setup();
        ShadowLooper.idleMainLooper();
        View w = bc.get().getWindow().getDecorView().findViewWithTag("cc:watch");
        assertNotNull(w);
        w.performClick();
        Intent i = shadowOf(bc.get()).getNextStartedActivity();
        assertEquals(WatchActivity.class.getName(), i.getComponent().getClassName());
        bc.pause().stop().destroy();

        ActivityController<MainActivity> mc = Robolectric.buildActivity(MainActivity.class).setup();
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        View row = mc.get().getWindow().getDecorView().findViewWithTag("st:watch");
        assertNotNull("main screen offers it while casting", row);
        row.performClick();
        assertEquals(WatchActivity.class.getName(), shadowOf(mc.get()).getNextStartedActivity().getComponent().getClassName());
        mc.pause().stop().destroy();
    }
}
