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
        assertEquals("same video as the TV", "https://cdn.x/live/master.m3u8", a.showing);
        assertEquals("built-in player first", 1, a.player);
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
        assertNotNull(a.video);
        assertEquals(1, a.player);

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

    @Test public void dashStream_offersTheSitesOwnPlayer() throws Exception {
        Chromecast.Session s = castVideo("https://cdn.x/a.mpd", CastMedia.DASH);
        assertFalse("nothing to fall back to without the page", WatchActivity.canWatch());
        s.pageUrl = "https://streams.example/game/1";
        assertTrue(WatchActivity.canWatch());
        ActivityController<WatchActivity> c = Robolectric.buildActivity(WatchActivity.class).setup();
        WatchActivity a = c.get();
        assertNull(a.video);
        assertTrue(text(a, "watch:status").contains("DASH"));
        View site = a.getWindow().getDecorView().findViewWithTag("watch:site");
        assertEquals(View.VISIBLE, site.getVisibility());
        site.performClick();
        Intent i = shadowOf(a).getNextStartedActivity();
        assertEquals(TvBrowserActivity.class.getName(), i.getComponent().getClassName());
        assertEquals("https://streams.example/game/1", i.getStringExtra(TvBrowserActivity.EXTRA_URL));
        assertTrue("sound allowed there", i.getBooleanExtra(TvBrowserActivity.EXTRA_WATCH, false));
        assertTrue(a.isFinishing());
        c.pause().stop().destroy();
    }

    @Test public void streamTheBuiltInPlayerRefuses_triesTheBrowserPlayer_thenTheSitesPlayer() throws Exception {
        Chromecast.Session s = castVideo("https://cdn.x/live/master.m3u8", CastMedia.HLS);
        s.pageUrl = "https://streams.example/game/1";

        // Asked for like the site's page does it.
        java.util.Map<String, String> hd = WatchActivity.headersFor(app, s.url, s.pageUrl);
        assertEquals("https://streams.example/game/1", hd.get("Referer"));
        assertEquals("https://streams.example", hd.get("Origin"));
        assertTrue(hd.containsKey("User-Agent"));

        ActivityController<WatchActivity> c = Robolectric.buildActivity(WatchActivity.class).setup();
        WatchActivity a = c.get();
        assertEquals(1, a.player);
        assertEquals(View.VISIBLE, a.getWindow().getDecorView().findViewWithTag("watch:site").getVisibility());

        // The built-in player fails → the browser player, running as part of the site's page.
        shadowOf(a.video).getOnErrorListener().onError(null, 1, -1004);
        assertEquals(2, a.player);
        assertNull(a.video);
        assertNotNull(a.web);
        org.robolectric.shadows.ShadowWebView.LoadDataWithBaseURL ld = shadowOf(a.web).getLastLoadDataWithBaseURL();
        assertEquals("https://streams.example/game/1", ld.baseUrl);
        assertTrue(ld.data.contains("\"https:\\/\\/cdn.x\\/live\\/master.m3u8\""));
        assertTrue("hls.js inside", ld.data.contains("Hls.isSupported"));
        assertTrue("starts muted", ld.data.contains("muted"));

        // The browser player can't either → the site's own player is offered, and it isn't retried in a loop.
        a.webPlayerReport("\"networkError|0|0\"");
        assertEquals(0, a.player);
        assertNull(a.web);
        assertTrue(text(a, "watch:status").contains("site's player"));
        a.follow();
        assertNull("no retry loop", a.web);
        assertNull(a.video);
        // Sync tries again from the start.
        a.getWindow().getDecorView().findViewWithTag("watch:sync").performClick();
        assertEquals(1, a.player);
        assertTrue("TV untouched", Chromecast.active());
        c.pause().stop().destroy();
    }

    @Test public void builtInPlayerThatNeverAnswers_timesOutToTheBrowserPlayer() throws Exception {
        castVideo("https://cdn.x/live/master.m3u8", CastMedia.HLS);
        ActivityController<WatchActivity> c = Robolectric.buildActivity(WatchActivity.class).setup();
        WatchActivity a = c.get();
        assertEquals(1, a.player);
        ShadowLooper.idleMainLooper(WatchActivity.NATIVE_TIMEOUT_MS + 500, TimeUnit.MILLISECONDS);
        assertEquals(2, a.player);
        assertNotNull(a.web);
        assertTrue("no site page known: its own address as the base",
                shadowOf(a.web).getLastLoadDataWithBaseURL().baseUrl.startsWith("https://cdn.x/"));
        c.pause().stop().destroy();
    }

    @Test public void playerPage_isSafe() {
        String html = WatchActivity.playerHtml("var x='</script><b>';", "https://cdn.x/a\"b.m3u8", true, 30);
        assertFalse("script can't be closed early", html.contains("x='</script>"));
        assertTrue(html.contains("\"https:\\/\\/cdn.x\\/a\\\"b.m3u8\""));
        assertFalse(WatchActivity.playerHtml("HLSJS", "https://cdn.x/a.mp4", false, 0).contains("HLSJS"));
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

    @Test public void castTitle_opensTheSourcePage_withoutTouchingTheTv() throws Exception {
        // Cast a page video from the TV Browser.
        Intent i = new Intent(app, TvBrowserActivity.class)
                .putExtra(TvBrowserActivity.EXTRA_URL, "https://streams.example/watch/game-1")
                .putExtra(TvBrowserActivity.EXTRA_CAST, true).putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true);
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, i).setup();
        TvBrowserActivity b = bc.get();
        WebView web = (WebView) SmokeTest.findType(b.getWindow().getDecorView(), WebView.class);
        web.getWebViewClient().doUpdateVisitedHistory(web, "https://streams.example/watch/game-1", false);
        b.noteMedia(Uri.parse("https://cdn.x/live/master.m3u8"));
        ShadowLooper.idleMainLooper();
        b.getWindow().getDecorView().findViewWithTag("cc:bar").performClick();
        ShadowLooper.idleMainLooper();
        CastUi.lastFinder.add(new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null));
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        ((android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog()).getListView().performItemClick(null, 0, 0);
        tv.next("LOAD");
        final Chromecast.Session s = Chromecast.session();
        assertEquals("https://streams.example/watch/game-1", s.pageUrl);
        assertEquals("https://streams.example/watch/game-1", s.sourcePage());
        bc.pause().stop().destroy(); // you closed the page; the TV keeps playing
        ChromecastTest.waitFor(() -> "PLAYING".equals(s.state.playerState));

        // In the remote, the cast's title says it opens the page; tapping it reopens the page on the phone.
        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity r = rc.get();
        ShadowLooper.idleMainLooper();
        TextView status = (TextView) r.getWindow().getDecorView().findViewWithTag("cc:status");
        assertTrue(status.getText().toString(), status.getText().toString().contains("Tap to open its page"));
        assertTrue(status.isClickable());
        tv.got.clear();
        status.performClick();
        Intent open = shadowOf(r).getNextStartedActivity();
        assertEquals(TvBrowserActivity.class.getName(), open.getComponent().getClassName());
        assertEquals("https://streams.example/watch/game-1", open.getStringExtra(TvBrowserActivity.EXTRA_URL));
        assertTrue(open.getBooleanExtra(TvBrowserActivity.EXTRA_SOURCE, false));
        assertTrue(open.getBooleanExtra(TvBrowserActivity.EXTRA_ON_PHONE, false));

        // The reopened page stays quiet, and the TV got nothing.
        ActivityController<TvBrowserActivity> again = Robolectric.buildActivity(TvBrowserActivity.class, open).setup();
        assertTrue(again.get().castMode());
        assertFalse(again.get().isFinishing());
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        Thread.sleep(300);
        assertSame("same cast, untouched", s, Chromecast.session());
        assertTrue(Chromecast.active());
        for (org.json.JSONObject j : tv.got) assertTrue(j.toString(), "GET_STATUS".equals(j.optString("type")));

        // Another page open in TV Play's browser: you choose, nothing is replaced silently.
        WebView w2 = (WebView) SmokeTest.findType(again.get().getWindow().getDecorView(), WebView.class);
        w2.getWebViewClient().doUpdateVisitedHistory(w2, "https://news.example/", false);
        status.performClick();
        assertNull("asks first", shadowOf(r).getNextStartedActivity());
        android.app.AlertDialog ask = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertTrue(ask.isShowing());
        ask.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick();
        ShadowLooper.idleMainLooper();
        assertEquals("https://streams.example/watch/game-1", shadowOf(r).getNextStartedActivity().getStringExtra(TvBrowserActivity.EXTRA_URL));
        assertTrue(BrowserActivity.samePage("https://a.example/x/#t", "https://a.example/x"));
        assertFalse(BrowserActivity.samePage("https://a.example/x", "https://a.example/y"));
        again.pause().stop().destroy();
        rc.pause().stop().destroy();
    }

    @Test public void showOnTv_withoutATvScreen_opensThePageOnThePhone() {
        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity r = rc.get();
        assertNull("no TV screen in this test", Displays.findTv(r));
        android.widget.EditText e = (android.widget.EditText) SmokeTest.findType(r.getWindow().getDecorView(), android.widget.EditText.class);
        e.setText("streams.example/home");
        r.getWindow().getDecorView().findViewWithTag("browser:show").performClick();
        ShadowLooper.idleMainLooper();
        android.app.AlertDialog d = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertTrue(d.isShowing());
        assertEquals("No TV screen connected", shadowOf(d).getTitle().toString());
        assertEquals("Open the page", d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).getText().toString());
        assertNull("nothing opened before you choose", shadowOf(r).getNextStartedActivity());
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick();
        ShadowLooper.idleMainLooper();
        Intent i = shadowOf(r).getNextStartedActivity();
        assertNotNull("the page opens", i);
        assertEquals(TvBrowserActivity.class.getName(), i.getComponent().getClassName());
        assertEquals("https://streams.example/home", i.getStringExtra(TvBrowserActivity.EXTRA_URL));
        assertTrue(i.getBooleanExtra(TvBrowserActivity.EXTRA_ON_PHONE, false));
        assertTrue("with the Chromecast bar", i.getBooleanExtra(TvBrowserActivity.EXTRA_CAST, false));
        rc.pause().stop().destroy();
    }

    @Test public void pageView_copyAndPasteLinks() {
        Intent i = new Intent(app, TvBrowserActivity.class)
                .putExtra(TvBrowserActivity.EXTRA_URL, "https://streams.example/home")
                .putExtra(TvBrowserActivity.EXTRA_CAST, true).putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true);
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, i).setup();
        TvBrowserActivity b = bc.get();
        WebView web = (WebView) SmokeTest.findType(b.getWindow().getDecorView(), WebView.class);
        web.getWebViewClient().doUpdateVisitedHistory(web, "https://streams.example/game/team-a-vs-team-b", false);
        android.content.ClipboardManager cm = app.getSystemService(android.content.ClipboardManager.class);

        // Hold a link on the page → Copy link.
        shadowOf(web).setHitTestResult(org.robolectric.shadows.ShadowWebView.createHitTestResult(
                WebView.HitTestResult.SRC_ANCHOR_TYPE, "https://streams.example/server/2"));
        assertTrue("menu instead of text selection", shadowOf(web).getOnLongClickListener().onLongClick(web));
        android.app.AlertDialog d = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertTrue(d.isShowing());
        assertEquals("📋  Copy link", d.getListView().getAdapter().getItem(0).toString());
        shadowOf(d).clickOnItem(0);
        assertEquals("https://streams.example/server/2", cm.getPrimaryClip().getItemAt(0).getText().toString());

        // Hold a link → Open here.
        shadowOf(web).getOnLongClickListener().onLongClick(web);
        shadowOf((android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog()).clickOnItem(1);
        assertEquals("https://streams.example/server/2", shadowOf(web).getLastLoadedUrl());

        // Holding plain text isn't taken over (Android's own text selection and Copy still work).
        shadowOf(web).setHitTestResult(org.robolectric.shadows.ShadowWebView.createHitTestResult(WebView.HitTestResult.UNKNOWN_TYPE, null));
        android.app.Dialog before = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        b.linkMenu();
        assertSame(before, org.robolectric.shadows.ShadowDialog.getLatestDialog());
        assertFalse(b.linkMenu());

        // 🔗 button: copy this page's link.
        View linkBtn = b.getWindow().getDecorView().findViewWithTag("link:menu");
        assertEquals(View.VISIBLE, linkBtn.getVisibility());
        web.getWebViewClient().doUpdateVisitedHistory(web, "https://streams.example/game/team-a-vs-team-b", false);
        linkBtn.performClick();
        android.app.AlertDialog m = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        shadowOf(m).clickOnItem(0);
        assertEquals("https://streams.example/game/team-a-vs-team-b", cm.getPrimaryClip().getItemAt(0).getText().toString());

        // 🔗 → Paste a link and go (words around it are fine).
        cm.setPrimaryClip(android.content.ClipData.newPlainText("x", "Watch here: https://other.example/live/5. Enjoy"));
        linkBtn.performClick();
        shadowOf((android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog()).clickOnItem(2);
        assertEquals("https://other.example/live/5", shadowOf(web).getLastLoadedUrl());

        // Links that look like they carry a key are marked sensitive for the clipboard preview.
        assertTrue(BrowserActivity.looksPrivate("https://x.example/v?token=abc"));
        bc.pause().stop().destroy();
    }
}
