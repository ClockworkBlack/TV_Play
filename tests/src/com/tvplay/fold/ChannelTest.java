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
import android.widget.EditText;
import android.widget.TextView;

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

import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.net.SocketFactory;

/** Channels: saved links you switch between with one tap; while casting, the TV follows. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@LooperMode(LooperMode.Mode.PAUSED)
public class ChannelTest {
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
    }

    @After public void tearDown() {
        ServerJobs.reset();
        Chromecast.stop();
        Chromecast.testSockets = null;
    }

    @Test public void prefs_orderRenameMoveNextAndLimits() {
        assertTrue(Prefs.addChannel(app, "One", "https://a.example/1"));
        assertTrue(Prefs.addChannel(app, "", "https://b.example/2"));
        assertTrue(Prefs.addChannel(app, "Three", "https://c.example/3"));
        assertFalse("only web links", Prefs.addChannel(app, "x", "javascript:alert(1)"));
        assertFalse(Prefs.addChannel(app, "x", "file:///sdcard/a"));
        List<String[]> l = Prefs.pages(app);
        assertEquals(3, l.size());
        assertEquals("One", l.get(0)[0]);
        assertEquals("https://b.example/2", l.get(1)[0]); // no name: the link
        assertTrue("re-adding keeps its place", Prefs.addChannel(app, "Uno", "https://a.example/1"));
        assertEquals("Uno", Prefs.pages(app).get(0)[0]);
        assertEquals(3, Prefs.pages(app).size());
        Prefs.renameChannel(app, "https://b.example/2", "Two");
        Prefs.moveChannel(app, "https://c.example/3", -1);
        l = Prefs.pages(app);
        assertEquals("Three", l.get(1)[0]);
        assertEquals("Two", l.get(2)[0]);
        assertEquals("https://c.example/3", Prefs.nextChannel(app, "https://a.example/1", 1)[1]);
        assertEquals("wraps", "https://a.example/1", Prefs.nextChannel(app, "https://b.example/2", 1)[1]);
        assertEquals("https://b.example/2", Prefs.nextChannel(app, "https://a.example/1", -1)[1]);
        for (int i = 0; i < 60; i++) Prefs.addChannel(app, "n" + i, "https://n.example/" + i);
        assertEquals(Prefs.MAX_CHANNELS, Prefs.pages(app).size());
    }

    @Test public void remote_addChannelFromClipboard_thenOneTapOpensIt() throws Exception {
        ActivityController<BrowserActivity> rc = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity r = rc.get();
        View root = r.getWindow().getDecorView();
        assertNotNull(root.findViewWithTag("ch:add"));
        app.getSystemService(android.content.ClipboardManager.class)
                .setPrimaryClip(android.content.ClipData.newPlainText("x", "game tonight https://streams.example/watch/1 !"));
        root.findViewWithTag("ch:add").performClick();
        AlertDialog d = (AlertDialog) ShadowDialog.getLatestDialog();
        d.findViewById(android.R.id.content).findViewWithTag("ch:paste").performClick();
        EditText link = (EditText) d.findViewById(android.R.id.content).findViewWithTag("ch:link");
        assertEquals("https://streams.example/watch/1", link.getText().toString());
        ((EditText) d.findViewById(android.R.id.content).findViewWithTag("ch:name")).setText("Game");
        d.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        ShadowLooper.idleMainLooper();
        View ch1 = root.findViewWithTag("ch:1");
        assertNotNull("tile shows", ch1);

        // First tap, nothing set yet: where should it play?
        ch1.performClick();
        AlertDialog ask = (AlertDialog) ShadowDialog.getLatestDialog();
        assertEquals("Play this channel on", shadowOf(ask).getTitle().toString());
        assertEquals(3, ask.getListView().getAdapter().getCount()); // choose a Chromecast TV, TV screen, phone
        shadowOf(ask).clickOnItem(2); // just open it on the phone
        Intent i = shadowOf(r).getNextStartedActivity();
        assertFalse("nothing to cast to", i.getBooleanExtra(TvBrowserActivity.EXTRA_AUTOCAST, true));

        // Set to a Chromecast TV: one tap changes the TV's channel directly. The website never shows: a hidden
        // page finds the video and its address goes straight to the TV.
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        try { tv.start(); } catch (Exception e) { throw new RuntimeException(e); }
        Prefs.setChannelTarget(app, "cc", new Chromecast.Device("Den TV", "127.0.0.1", tv.ss.getLocalPort(), null));
        rc.pause().resume();
        assertTrue(((TextView) root.findViewWithTag("ch:target")).getText().toString().contains("Den TV"));
        android.app.Dialog before = ShadowDialog.getLatestDialog();
        root.findViewWithTag("ch:1").performClick();
        assertSame("no dialog in the way", before, ShadowDialog.getLatestDialog());
        assertNull("the website isn't opened", shadowOf(r).getNextStartedActivity());
        TextView status = (TextView) root.findViewWithTag("ch:status");
        assertEquals(View.VISIBLE, status.getVisibility());
        assertTrue(status.getText().toString(), status.getText().toString().contains("CH 1"));
        assertTrue(r.finder.busy());
        assertNotNull("hidden page loading it", r.finder.web);
        assertEquals("https://streams.example/watch/1", shadowOf(r.finder.web).getLastLoadedUrl());
        r.finder.sawMedia(new CastMedia.Found("https://cdn.example/game.m3u8", CastMedia.HLS));
        ShadowLooper.idleMainLooper(StreamFinder.PICK_DELAY_MS + 100, TimeUnit.MILLISECONDS);
        // (It checks the TV can get the video first; this test's address can't be reached, which doesn't stop it.)
        ServerTest.until(() -> Chromecast.session() != null);
        assertEquals("https://cdn.example/game.m3u8", tv.next("LOAD").getJSONObject("media").getString("contentId"));
        assertEquals("Den TV", Chromecast.session().device.name);
        assertEquals("https://streams.example/watch/1", Chromecast.session().pageUrl);
        assertFalse(r.finder.busy());
        assertNull("hidden page gone", r.finder.web);
        assertEquals(View.GONE, status.getVisibility());

        // Hold a tile: rename, move, copy, remove.
        ch1 = root.findViewWithTag("ch:1");
        ch1.performLongClick();
        AlertDialog m = (AlertDialog) ShadowDialog.getLatestDialog();
        assertTrue(m.getListView().getAdapter().getItem(1).toString().contains("Start on server"));
        assertTrue(m.getListView().getAdapter().getItem(2).toString().contains("Test this channel's servers"));
        assertTrue(m.getListView().getAdapter().getItem(8).toString().contains("Remove"));
        shadowOf(m).clickOnItem(8);
        ShadowLooper.idleMainLooper();
        assertNull(root.findViewWithTag("ch:1"));
        assertTrue(Prefs.pages(app).isEmpty());
        rc.pause().stop().destroy();
    }


    @Test public void switchingChannelWhileCasting_switchesTheTvToItsVideo() throws Exception {
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        Prefs.addChannel(app, "One", "https://one.example/live");
        Prefs.addChannel(app, "Two", "https://two.example/live");
        Intent i = new Intent(app, TvBrowserActivity.class)
                .putExtra(TvBrowserActivity.EXTRA_URL, "https://one.example/live")
                .putExtra(TvBrowserActivity.EXTRA_CAST, true).putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true);
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, i).setup();
        TvBrowserActivity b = bc.get();
        WebView web = (WebView) SmokeTest.findType(b.getWindow().getDecorView(), WebView.class);
        web.getWebViewClient().doUpdateVisitedHistory(web, "https://one.example/live", false);
        b.noteMedia(Uri.parse("https://cdn1.example/one.m3u8"));
        ShadowLooper.idleMainLooper();
        b.getWindow().getDecorView().findViewWithTag("cc:bar").performClick();
        ShadowLooper.idleMainLooper();
        CastUi.lastFinder.add(new Chromecast.Device("Test TV", "127.0.0.1", tv.ss.getLocalPort(), null));
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        ((AlertDialog) ShadowDialog.getLatestDialog()).getListView().performItemClick(null, 0, 0);
        assertEquals("https://cdn1.example/one.m3u8", tv.next("LOAD").getJSONObject("media").getString("contentId"));
        final Chromecast.Session s = Chromecast.session();
        ChromecastTest.waitFor(() -> "PLAYING".equals(s.state.playerState));

        // 📺 on the page: CH 1 is marked; pick CH 2.
        b.getWindow().getDecorView().findViewWithTag("ch:menu").performClick();
        AlertDialog menu = (AlertDialog) ShadowDialog.getLatestDialog();
        assertTrue(menu.getListView().getAdapter().getItem(0).toString().startsWith("▶"));
        assertTrue(menu.getListView().getAdapter().getItem(2).toString().contains("Add this page"));
        shadowOf(menu).clickOnItem(1);
        assertEquals("https://two.example/live", shadowOf(web).getLastLoadedUrl());
        assertTrue(b.channelSwitchArmed());

        // Its page starts (old videos forgotten) and plays a stream: the TV switches to it, same connection.
        web.getWebViewClient().onPageStarted(web, "https://two.example/live", null);
        tv.got.clear();
        b.noteMedia(Uri.parse("https://cdn2.example/two.m3u8"));
        // (It first checks the TV may fetch it; this test's address can't be reached, which doesn't stop it.)
        ServerTest.until(() -> tv.got.stream().anyMatch(j -> "LOAD".equals(j.optString("type"))));
        assertEquals("https://cdn2.example/two.m3u8", tv.next("LOAD").getJSONObject("media").getString("contentId"));
        assertSame("same cast, no new connection", s, Chromecast.session());
        assertFalse("only once", b.channelSwitchArmed());
        assertEquals("https://two.example/live", s.pageUrl);

        // Not casting: switching a channel just opens it, nothing goes to a TV.
        Chromecast.stop();
        b.switchChannel("https://one.example/live");
        assertFalse(b.channelSwitchArmed());
        bc.pause().stop().destroy();
    }
}
