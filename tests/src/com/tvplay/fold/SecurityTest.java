package com.tvplay.fold;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.app.KeyguardManager;
import android.app.Notification;
import android.content.Intent;
import android.text.InputType;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.widget.EditText;
import android.widget.TextView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowLooper;
import org.xmlpull.v1.XmlPullParser;

/** Checks for the fixes from the OWASP MASVS review (see SECURITY.md). */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@LooperMode(LooperMode.Mode.PAUSED)
public class SecurityTest {
    Application app;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        Prefs.sp(app).edit().clear().putBoolean("d.notifask", true).commit();
        AdBlock.clearLearned(app);
        FakeArmsx2Provider.hostile = false;
    }

    /** MASVS-PLATFORM-3 / STORAGE-2: passwords typed for a TV page are hidden, not learned, not screenshotted. */
    @Test public void typingBox_hidesPasswords_andKeyboardDoesntLearn() {
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class,
                new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, "https://example.com")).setup();
        ActivityController<BrowserActivity> c = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity a = c.get();
        ShadowLooper.idleMainLooper();
        EditText box = (EditText) a.getWindow().getDecorView().findViewWithTag("type:box");
        assertNotNull(box);
        assertTrue("no keyboard learning", (box.getImeOptions() & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0);
        EditText address = (EditText) SmokeTest.findType(a.getWindow().getDecorView(), EditText.class);
        assertTrue("address bar: no keyboard learning", (address.getImeOptions() & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0);
        assertFalse(a.typingMasked());

        // A password field is focused on the TV page.
        a.applyMask(true);
        assertTrue((box.getInputType() & InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_PASSWORD);
        assertTrue("still no learning", (box.getImeOptions() & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0);
        assertTrue("no screenshots / recents preview", (a.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0);
        assertEquals(View.VISIBLE, a.getWindow().getDecorView().findViewWithTag("type:masknote").getVisibility());

        a.applyMask(false);
        assertFalse((box.getInputType() & InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_PASSWORD);
        assertEquals(0, a.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE);

        // "Hide typing" by hand.
        a.getWindow().getDecorView().findViewWithTag("type:hide").performClick();
        assertTrue(a.typingMasked());
        a.getWindow().getDecorView().findViewWithTag("type:hide").performClick();
        assertFalse(a.typingMasked());
        c.pause().stop().destroy();
        bc.pause().stop().destroy();
    }

    /** MASVS-PRIVACY-3/-4: the app says what it keeps and lets you clear it. */
    @Test public void privacy_screenExplains_andClearsData() {
        Prefs.savePage(app, "Saved", "https://example.com");
        Prefs.setLastUrl(app, "https://example.com/last");
        assertTrue(AdBlock.learn(app, "popunder.adnet-example.com", "example.com"));
        Chromecast.remember(app, new Chromecast.Device("Test TV", "192.168.1.9", 8009, null));
        CookieManager.getInstance().setCookie("https://example.com", "session=abc");
        assertNotNull(CookieManager.getInstance().getCookie("https://example.com"));

        ActivityController<MainActivity> mc = Robolectric.buildActivity(MainActivity.class).setup();
        ShadowLooper.idleMainLooper();
        mc.get().getWindow().getDecorView().findViewWithTag("tool:privacy").performClick();
        ShadowLooper.idleMainLooper();
        android.app.AlertDialog d = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        String msg = shadowOf(d).getMessage().toString();
        assertTrue(msg.contains("no accounts, analytics, ads or trackers"));
        assertTrue(msg.contains("never reads your screen's text or what you type"));
        d.dismiss();
        mc.pause().stop().destroy();

        PrivacyTools.clearBrowsingData(app);
        assertNull("signed out of sites", CookieManager.getInstance().getCookie("https://example.com"));
        assertEquals("lists kept unless asked", 1, Prefs.pages(app).size());

        PrivacyTools.forgetBrowserLists(app);
        assertEquals(0, Prefs.pages(app).size());
        assertEquals("", Prefs.lastUrl(app));
        assertEquals(0, AdBlock.learnedCount());

        PrivacyTools.forgetChromecast(app);
        assertNull(Chromecast.lastDevice(app));
    }

    /** MASVS-NETWORK-1: encrypted traffic only; certificates users or profiles install aren't trusted. */
    @Test public void networkPolicy_httpsOnly_systemCertificatesOnly() throws Exception {
        int id = app.getResources().getIdentifier("network_security_config", "xml", app.getPackageName());
        assertTrue(id != 0);
        XmlPullParser x = app.getResources().getXml(id);
        boolean cleartextOff = false, systemOnly = true, sawSystem = false;
        for (int e = x.getEventType(); e != XmlPullParser.END_DOCUMENT; e = x.next()) {
            if (e != XmlPullParser.START_TAG) continue;
            if ("base-config".equals(x.getName())) {
                cleartextOff = "false".equals(x.getAttributeValue(null, "cleartextTrafficPermitted"));
            }
            if ("certificates".equals(x.getName())) {
                String src = x.getAttributeValue(null, "src");
                if ("system".equals(src)) sawSystem = true; else systemOnly = false;
            }
            assertFalse("no debug overrides or per-domain exceptions",
                    "debug-overrides".equals(x.getName()) || "domain-config".equals(x.getName()));
        }
        assertTrue(cleartextOff);
        assertTrue(sawSystem && systemOnly);
    }

    /** MASVS-STORAGE-2: page / video names aren't shown on a lock screen that hides sensitive content. */
    @Test public void notification_hasLockScreenSafeVersion() throws Exception {
        Prefs.setBackground(app, true);
        TvPlayService s = Robolectric.setupService(TvPlayService.class);
        java.lang.reflect.Method build = TvPlayService.class.getDeclaredMethod("build");
        build.setAccessible(true);
        Notification n = (Notification) build.invoke(s);
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility);
        assertNotNull(n.publicVersion);
        assertEquals("Something is playing on the TV", n.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT).toString());
        s.onDestroy();
    }

    /** MASVS-CODE-4: data read from another app (the emulator's game list) is checked and bounded. */
    @Test public void emulatorLibrary_rejectsOddLocations_andIsBounded() {
        FakeArmsx2Provider.granted = true;
        FakeArmsx2Provider.hostile = true;
        Robolectric.buildContentProvider(FakeArmsx2Provider.class).create(SmokeTest.ARM + ".romlibrary");
        Armsx2Library.Result r = Armsx2Library.query(app, SmokeTest.ARM);
        assertEquals(Armsx2Library.MAX_GAMES, r.games.size());
        for (Prefs.Game g : r.games) {
            assertTrue(g.uri, g.uri.startsWith("content:") || g.uri.startsWith("file:"));
            assertTrue(g.uri.length() <= 4096);
            assertTrue(g.title.length() <= 200);
            assertFalse("never granted file access to the emulator for its own entries", g.owned);
        }
        FakeArmsx2Provider.hostile = false;
    }

    /** Ad-blocking lists only update when you tap "Update block list": nothing goes online in the background. */
    @Test public void blocklists_neverUpdateOnTheirOwn() throws Exception {
        assertEquals("never updated yet", 0L, AdBlock.lastUpdate(app));
        AdBlock.init(app);
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class,
                new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, "https://example.com")).setup();
        Prefs.setBackground(app, true);
        TvPlayService s = Robolectric.setupService(TvPlayService.class);
        for (int i = 0; i < 40 && !AdBlock.ready(); i++) { Thread.sleep(50); ShadowLooper.idleMainLooper(); }
        ShadowLooper.idleMainLooper(30, java.util.concurrent.TimeUnit.MINUTES); // let the service's timers run for a while
        assertFalse("no download started on its own", AdBlock.isUpdating());
        assertEquals(0L, AdBlock.lastUpdate(app));

        // The browser remote says how it works.
        ActivityController<BrowserActivity> c = Robolectric.buildActivity(BrowserActivity.class).setup();
        ShadowLooper.idleMainLooper(2, java.util.concurrent.TimeUnit.SECONDS);
        c.get().getWindow().getDecorView().findViewWithTag("ad:menu").performClick();
        ShadowLooper.idleMainLooper();
        android.app.AlertDialog adm = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertEquals("Ad blocker menu has Update block list", BrowserActivity.AD_UPDATE, adm.getListView().getAdapter().getItem(1));
        adm.dismiss();
        assertFalse(AdBlock.isUpdating());
        c.pause().stop().destroy();
        s.onDestroy();
        bc.pause().stop().destroy();
    }

    // ================================================================== 2.9: independent review (see SECURITY.md)

    static final byte[] HUGE_FRAME = {0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}; // "the next message is 2 GB"

    /** A device on the network that answers "Stop Chromecast" with [reply] (written once, then silence). */
    static java.net.ServerSocket hostileTv(final byte[] reply, final long holdMs) throws Exception {
        final java.net.ServerSocket ss = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try (java.net.Socket s = ss.accept()) {
                    s.getOutputStream().write(reply);
                    s.getOutputStream().flush();
                    Thread.sleep(holdMs);
                } catch (Exception ignored) {
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return ss;
    }

    int stopAnywhereResult(long timeoutMs) throws Exception {
        final int[] res = {-1};
        Chromecast.stopAnywhere(app, new Chromecast.StopResult() { @Override public void done(int r, String n) { res[0] = r; } });
        long until = System.currentTimeMillis() + timeoutMs;
        while (res[0] < 0 && System.currentTimeMillis() < until) { ShadowLooper.idleMainLooper(); Thread.sleep(20); }
        return res[0];
    }

    /** MASVS-CODE-4: every Cast connection refuses oversized frames, including "Stop Chromecast" (it used to allocate them). */
    @Test public void chromecast_oversizedFramesRefused_everywhere() throws Exception {
        for (byte[] len : new byte[][]{HUGE_FRAME, {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}, {0, 0, 0, 0}}) {
            try {
                Chromecast.read(new java.io.ByteArrayInputStream(len));
                fail("frame length accepted: " + java.util.Arrays.toString(len));
            } catch (java.io.IOException expected) {
            }
        }
        Chromecast.testSockets = javax.net.SocketFactory.getDefault();
        java.net.ServerSocket ss = hostileTv(HUGE_FRAME, 3000);
        try {
            Chromecast.remember(app, new Chromecast.Device("Evil TV", "127.0.0.1", ss.getLocalPort(), null));
            assertEquals("a clean \"couldn't reach\", not a crash", Chromecast.UNREACHABLE, stopAnywhereResult(5000));
        } finally {
            Chromecast.testSockets = null;
            ss.close();
        }
    }

    /** MASVS-CODE-4: a "TV" that trickles its answer can't keep "Stop Chromecast" waiting forever. */
    @Test public void chromecast_stopGivesUpOnASlowTv() throws Exception {
        Chromecast.testSockets = javax.net.SocketFactory.getDefault();
        // Promises a 100-byte message, then sends nothing more for a minute (each read waits under the 4 s timeout
        // when bytes trickle in; here the whole connection must still end by the deadline).
        final java.net.ServerSocket ss = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try (java.net.Socket s = ss.accept()) {
                    java.io.OutputStream o = s.getOutputStream();
                    o.write(new byte[]{0, 0, 0, 100});
                    for (int i = 0; i < 30; i++) { o.write(0x0A); o.flush(); Thread.sleep(2000); }
                } catch (Exception ignored) {
                }
            }
        });
        t.setDaemon(true);
        t.start();
        try {
            Chromecast.remember(app, new Chromecast.Device("Slow TV", "127.0.0.1", ss.getLocalPort(), null));
            long started = System.currentTimeMillis();
            assertEquals(Chromecast.UNREACHABLE, stopAnywhereResult(Chromecast.STOP_DEADLINE_MS + 4000));
            assertTrue(System.currentTimeMillis() - started < Chromecast.STOP_DEADLINE_MS + 3000);
        } finally {
            Chromecast.testSockets = null;
            ss.close();
        }
    }

    /** MASVS-CODE-4: what a TV says (its session id) is quoted when it's sent back, never pasted into the message. */
    @Test public void chromecast_tvSuppliedSessionIdIsQuoted() throws Exception {
        String evil = "s9\",\"type\":\"LAUNCH";
        org.json.JSONObject j = new org.json.JSONObject(Chromecast.stopJson(evil, 2));
        assertEquals("STOP", j.getString("type"));
        assertEquals(evil, j.getString("sessionId"));

        // End to end: a TV whose status carries that session id gets a well-formed STOP for exactly that id.
        String status = "{\"type\":\"RECEIVER_STATUS\",\"requestId\":1,\"status\":{\"applications\":[{\"appId\":\"CC1AD845\",\"sessionId\":"
                + org.json.JSONObject.quote(evil) + ",\"transportId\":\"web-9\"}]}}";
        java.io.ByteArrayOutputStream frame = new java.io.ByteArrayOutputStream();
        Chromecast.write(frame, new Chromecast.Message("receiver-0", "sender-0", Chromecast.NS_RECV, status));
        final java.net.ServerSocket ss = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
        final byte[] reply = frame.toByteArray();
        final java.util.concurrent.LinkedBlockingQueue<String> got = new java.util.concurrent.LinkedBlockingQueue<>();
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try (java.net.Socket s = ss.accept()) {
                    s.getOutputStream().write(reply);
                    s.getOutputStream().flush();
                    for (int i = 0; i < 4; i++) got.add(Chromecast.read(s.getInputStream()).payload);
                } catch (Exception ignored) {
                }
            }
        });
        t.setDaemon(true);
        t.start();
        Chromecast.testSockets = javax.net.SocketFactory.getDefault();
        try {
            Chromecast.remember(app, new Chromecast.Device("Odd TV", "127.0.0.1", ss.getLocalPort(), null));
            assertEquals(Chromecast.STOPPED, stopAnywhereResult(5000));
            org.json.JSONObject stop = null;
            for (int i = 0; i < 4 && stop == null; i++) {
                String p = got.poll(3, java.util.concurrent.TimeUnit.SECONDS);
                if (p != null && p.contains("STOP")) stop = new org.json.JSONObject(p);
            }
            assertNotNull("TV got a STOP", stop);
            assertEquals("STOP", stop.getString("type"));
            assertEquals(evil, stop.getString("sessionId"));
        } finally {
            Chromecast.testSockets = null;
            ss.close();
        }
    }

    /** MASVS-PRIVACY-2: YouTube's TV service gets a remote id that is never saved, so it can't recognise the phone over time. */
    @Test public void youtube_remoteIdIsNeverSaved_andOldOneIsRemoved() {
        Prefs.sp(app).edit().putString(YouTubeCast.OLD_ID_PREF, "id-saved-by-2.8").commit();
        String id = YouTubeCast.remoteId(app);
        assertNotEquals("the old permanent id isn't reused", "id-saved-by-2.8", id);
        assertFalse("the old permanent id is deleted", Prefs.sp(app).contains(YouTubeCast.OLD_ID_PREF));
        assertEquals("same id while TV Play runs (one remote, not a new one per command)", id, YouTubeCast.remoteId(app));
        for (Object v : Prefs.sp(app).getAll().values()) assertNotEquals("not saved anywhere", id, String.valueOf(v));

        Prefs.sp(app).edit().putString(YouTubeCast.OLD_ID_PREF, "left-over").commit();
        PrivacyTools.forgetChromecast(app);
        assertFalse("Clear data removes a left-over one too", Prefs.sp(app).contains(YouTubeCast.OLD_ID_PREF));
    }

    /** Copy link: copies the page you're on; links that carry a key are hidden from the clipboard preview. */
    @Test public void browser_copyLink_ofThePageYoureOn() {
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class,
                new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, "https://streams.example/watch/7")).setup();
        ActivityController<BrowserActivity> c = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity a = c.get();
        ShadowLooper.idleMainLooper();
        assertEquals("https://streams.example/watch/7", a.currentLink());
        a.getWindow().getDecorView().findViewWithTag("link:copy").performClick();
        android.content.ClipboardManager cm = app.getSystemService(android.content.ClipboardManager.class);
        assertEquals("https://streams.example/watch/7", cm.getPrimaryClip().getItemAt(0).getText().toString());
        assertFalse(cm.getPrimaryClip().getDescription().getExtras() != null
                && cm.getPrimaryClip().getDescription().getExtras().getBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE));
        assertTrue(BrowserActivity.looksPrivate("https://cdn.x/live.m3u8?token=abc"));
        assertTrue(BrowserActivity.looksPrivate("https://me:pw@site.example/"));
        assertFalse(BrowserActivity.looksPrivate("https://www.youtube.com/watch?v=abc"));
        bc.pause().stop().destroy();
        ShadowLooper.idleMainLooper();
        // No page open: the address box.
        EditText address = (EditText) SmokeTest.findType(a.getWindow().getDecorView(), EditText.class);
        address.setText("news.example/today");
        assertEquals("https://news.example/today", a.currentLink());
        a.copyLink();
        assertEquals("https://news.example/today", cm.getPrimaryClip().getItemAt(0).getText().toString());
        c.pause().stop().destroy();
    }

    /** A flood of fake TV announcements on the Wi-Fi can't grow the chooser without end. */
    @Test public void chromecast_deviceListIsBounded() {
        Chromecast.Finder f = new Chromecast.Finder(app, null);
        for (int i = 0; i < 300; i++) f.add(new Chromecast.Device("TV " + i, "10.0." + (i / 200) + "." + (i % 200), 8009, null));
        assertEquals(Chromecast.MAX_DEVICES, f.devices().size());
        f.add(new Chromecast.Device("Renamed", "10.0.0.3", 8009, null)); // a known TV can still update itself
        assertEquals(Chromecast.MAX_DEVICES, f.devices().size());
        assertEquals("Renamed", f.devices().get(3).name);
        f.stop();
    }

    /** MASVS-PLATFORM-1: only the launcher screen is reachable from other apps; services need system-only permissions. */
    @Test public void onlyTheLauncherScreenIsExported() throws Exception {
        android.content.pm.PackageManager pm = app.getPackageManager();
        android.content.pm.PackageInfo pi = pm.getPackageInfo(app.getPackageName(),
                android.content.pm.PackageManager.GET_ACTIVITIES | android.content.pm.PackageManager.GET_SERVICES
                        | android.content.pm.PackageManager.GET_PROVIDERS | android.content.pm.PackageManager.GET_RECEIVERS);
        int exported = 0;
        for (android.content.pm.ActivityInfo ai : pi.activities) {
            if (ai.exported) exported++;
            assertEquals(ai.name, MainActivity.class.getName().equals(ai.name), ai.exported);
        }
        assertEquals(1, exported);
        for (android.content.pm.ServiceInfo si : pi.services) {
            if (!si.exported) continue;
            assertTrue(si.name + " needs a system-only permission",
                    android.Manifest.permission.BIND_ACCESSIBILITY_SERVICE.equals(si.permission)
                            || android.Manifest.permission.BIND_QUICK_SETTINGS_TILE.equals(si.permission));
        }
        assertTrue("no content providers", pi.providers == null || pi.providers.length == 0);
        assertTrue("no broadcast receivers", pi.receivers == null || pi.receivers.length == 0);
    }

    static KeyEvent pad(int action, int code) {
        return new KeyEvent(0, 0, action, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_GAMEPAD);
    }

    static void press(Activity a, int code) {
        a.dispatchKeyEvent(pad(KeyEvent.ACTION_DOWN, code));
        a.dispatchKeyEvent(pad(KeyEvent.ACTION_UP, code));
    }

    /** MASVS-PLATFORM-3: while the phone is locked, the page keeps playing on the TV but nobody can use it. */
    @Test public void tvBrowser_isViewOnlyWhilePhoneIsLocked() {
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class,
                new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, "https://example.com")).setup();
        TvBrowserActivity b = bc.get();
        WebView web = (WebView) SmokeTest.findType(b.getWindow().getDecorView(), WebView.class);
        org.robolectric.shadows.ShadowWebView sw = shadowOf(web);
        sw.pushEntryToHistory("https://example.com/a");
        sw.pushEntryToHistory("https://example.com/b");
        org.robolectric.shadows.ShadowKeyguardManager km = shadowOf(app.getSystemService(KeyguardManager.class));
        km.setIsDeviceLocked(true);

        int backs = sw.getGoBackInvocations();
        press(b, KeyEvent.KEYCODE_BUTTON_B); // ○ = back
        assertEquals("no navigating while locked", backs, sw.getGoBackInvocations());
        assertTrue("a keyboard plugged into DeX can't type into the page",
                b.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)));
        long t = android.os.SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 40, 40, 0);
        assertTrue("mouse / touch on the TV swallowed", b.dispatchTouchEvent(down));
        down.recycle();
        TextView note = (TextView) PictureTest.findText(b.getWindow().getDecorView(), "🔒  Unlock the phone to use this page. △ still plays and pauses.");
        assertNotNull("the TV says why", note);

        press(b, KeyEvent.KEYCODE_BUTTON_Y); // △ = play/pause still works
        assertTrue(sw.getLastEvaluatedJavascript(), sw.getLastEvaluatedJavascript().contains("v.paused"));
        assertTrue(TvBrowserActivity.allowedWhileLocked(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)));
        assertTrue(TvBrowserActivity.allowedWhileLocked(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)));
        assertFalse(TvBrowserActivity.allowedWhileLocked(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)));
        assertFalse(TvBrowserActivity.allowedWhileLocked(pad(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A)));

        km.setIsDeviceLocked(false);
        press(b, KeyEvent.KEYCODE_BUTTON_B);
        assertEquals("unlocked: works again", backs + 1, sw.getGoBackInvocations());
        bc.pause().stop().destroy();
    }

    /** A crashed (or memory-killed) page renderer closes that page, instead of Android ending all of TV Play. */
    @Test public void tvBrowser_rendererCrash_closesOnlyThePage() {
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class,
                new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, "https://example.com")).setup();
        TvBrowserActivity b = bc.get();
        WebView web = (WebView) SmokeTest.findType(b.getWindow().getDecorView(), WebView.class);
        android.webkit.RenderProcessGoneDetail crash = new android.webkit.RenderProcessGoneDetail() {
            @Override public boolean didCrash() { return true; }
            @Override public int rendererPriorityAtExit() { return WebView.RENDERER_PRIORITY_BOUND; }
        };
        assertTrue("handled, so Android doesn't end the app", shadowOf(web).getWebViewClient().onRenderProcessGone(web, crash));
        assertTrue(b.isFinishing());
        assertNull(TvBrowserActivity.current());
        assertNull("the dead view is gone", SmokeTest.findType(b.getWindow().getDecorView(), WebView.class));
        b.typeText("still safe"); // remote calls after the crash do nothing
        b.playPause();
        bc.pause().stop().destroy();
    }

    /** MASVS-STORAGE-2: a password typed while hidden is never shown in clear afterwards, nor kept when you leave. */
    @Test public void typing_hiddenTextNeverRevealed() {
        shadowOf(app).grantPermissions(android.Manifest.permission.HIDE_OVERLAY_WINDOWS);
        ActivityController<BrowserActivity> c = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity a = c.get();
        ShadowLooper.idleMainLooper();
        EditText box = (EditText) a.getWindow().getDecorView().findViewWithTag("type:box");
        a.applyMask(true);
        assertTrue("other apps can't draw over the screen (fake keyboards)", hidesOverlays(a));
        box.setText("hunter2");
        a.applyMask(false); // the TV page moved on to an ordinary field
        assertEquals("not shown in clear", "", box.getText().toString());
        assertFalse(hidesOverlays(a));
        assertEquals(0, a.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE);

        a.applyMask(true);
        box.setText("hunter3");
        c.pause().stop();
        assertEquals("not kept once you leave the screen", "", box.getText().toString());
        c.destroy();
    }

    static boolean hidesOverlays(Activity a) {
        try {
            int pf = WindowManager.LayoutParams.class.getField("privateFlags").getInt(a.getWindow().getAttributes());
            int flag = WindowManager.LayoutParams.class.getField("SYSTEM_FLAG_HIDE_NON_SYSTEM_OVERLAY_WINDOWS").getInt(null);
            return (pf & flag) != 0;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    // Robolectric's stand-in CookieManager and WebSettings ignore some settings and always answer "off", so a test
    // reading them back would pass whatever the app did. These remember what the app actually asked for.

    /** Remembers each page's third-party-cookie setting. */
    static final class RecordingCookies extends android.webkit.RoboCookieManager {
        final java.util.Map<WebView, Boolean> thirdParty = new java.util.WeakHashMap<>();
        @Override public void setAcceptThirdPartyCookies(WebView w, boolean accept) { thirdParty.put(w, accept); }
        @Override public boolean acceptThirdPartyCookies(WebView w) { return Boolean.TRUE.equals(thirdParty.get(w)); }

        /** Becomes what CookieManager.getInstance() returns (Robolectric resets it after each test). */
        static RecordingCookies install() {
            RecordingCookies r = new RecordingCookies();
            try {
                java.lang.reflect.Field f = org.robolectric.shadows.ShadowCookieManager.class.getDeclaredField("cookieManager");
                f.setAccessible(true);
                f.set(null, r);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
            return r;
        }
    }

    /** Remembers Safe Browsing and geolocation exactly as set (null = never set). */
    public static class RecordingSettings extends org.robolectric.fakes.RoboWebSettings {
        Boolean safeBrowsing, geolocation;
        @Override public void setSafeBrowsingEnabled(boolean on) { safeBrowsing = on; }
        @Override public boolean getSafeBrowsingEnabled() { return Boolean.TRUE.equals(safeBrowsing); }
        @Override public void setGeolocationEnabled(boolean on) { geolocation = on; super.setGeolocationEnabled(on); }
    }

    /** Use with @Config(shadows = ...): every WebView's settings are a RecordingSettings. */
    @Implements(WebView.class)
    public static class RecordingWebViewShadow extends org.robolectric.shadows.ShadowWebView {
        final RecordingSettings settings = new RecordingSettings();
        @Implementation @Override protected android.webkit.WebSettings getSettings() { return settings; }
    }

    /** MASVS-PRIVACY-1: third-party cookies are off unless you turn them on in the browser remote. */
    @Test public void tvBrowser_thirdPartyCookiesOffByDefault() {
        RecordingCookies cookies = RecordingCookies.install();
        assertFalse(Prefs.thirdPartyCookies(app));
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class,
                new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, "https://example.com")).setup();
        WebView web = (WebView) SmokeTest.findType(bc.get().getWindow().getDecorView(), WebView.class);
        assertEquals("turned off for the page, not left to a default", Boolean.FALSE, cookies.thirdParty.get(web));

        ActivityController<BrowserActivity> c = Robolectric.buildActivity(BrowserActivity.class).setup();
        ShadowLooper.idleMainLooper();
        BrowserActivity a = c.get();
        a.getWindow().getDecorView().findViewWithTag("page:menu").performClick();
        ShadowLooper.idleMainLooper();
        android.app.AlertDialog opts = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertFalse("Page options shows cookies off", opts.getListView().isItemChecked(1));
        a.applyPageOption(1, true);
        assertTrue(Prefs.thirdPartyCookies(app));
        assertEquals("applied to the open page", Boolean.TRUE, cookies.thirdParty.get(web));
        a.applyPageOption(1, false);
        assertEquals(Boolean.FALSE, cookies.thirdParty.get(web));
        opts.dismiss();
        ShadowLooper.idleMainLooper();
        c.pause().stop().destroy();
        bc.pause().stop().destroy();
    }

    static final class FakePermissionRequest extends android.webkit.PermissionRequest {
        final String origin;
        final String[] asked;
        String[] granted;
        boolean denied;
        FakePermissionRequest(String origin, String... asked) { this.origin = origin; this.asked = asked; }
        @Override public android.net.Uri getOrigin() { return android.net.Uri.parse(origin); }
        @Override public String[] getResources() { return asked; }
        @Override public void grant(String[] r) { granted = r; }
        @Override public void deny() { denied = true; }
    }

    /** MASVS-PLATFORM-2 / PRIVACY-1: page permissions. Protected video yes (not for ad frames); camera, mic, location never. */
    @Test public void tvBrowser_pagePermissions() {
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class,
                new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, "https://example.com")).setup();
        WebView web = (WebView) SmokeTest.findType(bc.get().getWindow().getDecorView(), WebView.class);
        WebChromeClient cc = shadowOf(web).getWebChromeClient();
        String drm = android.webkit.PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID;

        FakePermissionRequest video = new FakePermissionRequest("https://video.example.com", drm);
        cc.onPermissionRequest(video);
        assertArrayEquals(new String[]{drm}, video.granted);
        FakePermissionRequest ad = new FakePermissionRequest("https://securepubads.doubleclick.net", drm);
        cc.onPermissionRequest(ad);
        assertTrue("ad frames don't get a device identifier", ad.denied && ad.granted == null);
        assertTrue(TvBrowserActivity.isAdFrame(android.net.Uri.parse("https://x.doubleclick.net"), "example.com"));
        assertFalse("a site you opened yourself is never 'an ad frame'",
                TvBrowserActivity.isAdFrame(android.net.Uri.parse("https://x.doubleclick.net"), "doubleclick.net"));
        assertFalse(TvBrowserActivity.isAdFrame(null, "example.com"));
        FakePermissionRequest cam = new FakePermissionRequest("https://video.example.com",
                android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE, android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE);
        cc.onPermissionRequest(cam);
        assertTrue(cam.denied && cam.granted == null);

        final boolean[] location = {true};
        cc.onGeolocationPermissionsShowPrompt("https://video.example.com", new android.webkit.GeolocationPermissions.Callback() {
            @Override public void invoke(String origin, boolean allow, boolean retain) { location[0] = allow || retain; }
        });
        assertFalse(location[0]);
        bc.pause().stop().destroy();
    }

    /** MASVS-PRIVACY-2: a blocked pop-up's address is learned without ever sending a request to that site. */
    @Test public void popupCatcher_neverContactsTheAdSite() {
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class,
                new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, "https://streams.example/live")).setup();
        TvBrowserActivity b = bc.get();
        WebView w = (WebView) SmokeTest.findType(b.getWindow().getDecorView(), WebView.class);
        shadowOf(w).getWebViewClient().onPageStarted(w, "https://streams.example/live", null);
        android.os.Message m = android.os.Message.obtain(new android.os.Handler(android.os.Looper.getMainLooper()));
        WebView.WebViewTransport t = w.new WebViewTransport();
        m.obj = t;
        assertTrue(shadowOf(w).getWebChromeClient().onCreateWindow(w, false, false, m));
        ShadowLooper.idleMainLooper();
        WebView sniff = t.getWebView();
        assertFalse("no phone files", sniff.getSettings().getAllowFileAccess());
        assertFalse("no other apps' data", sniff.getSettings().getAllowContentAccess());
        android.webkit.WebViewClient sc = shadowOf(sniff).getWebViewClient();

        assertNull("a hop on the page's own site is followed",
                sc.shouldInterceptRequest(sniff, SmokeTest.req("https://www.streams.example/go?id=7", true, false, false)));
        android.webkit.WebResourceResponse r = sc.shouldInterceptRequest(sniff, SmokeTest.req("https://land.popunder-ad.example/offer?u=1", true, false, false));
        assertNotNull("the ad site is never contacted", r);
        ShadowLooper.idleMainLooper();
        assertTrue("but it is learned", AdBlock.isAdHost("cdn.popunder-ad.example"));
        assertNotNull("pictures/scripts never fetched", sc.shouldInterceptRequest(sniff, SmokeTest.req("https://streams.example/a.png", false, false, false)));
        assertTrue("app links refused", sc.shouldOverrideUrlLoading(sniff, SmokeTest.req("intent://x#Intent;end", true, false, false)));

        assertTrue(TvBrowserActivity.popupHopOnPageSite("streams.example", android.net.Uri.parse("https://cdn.streams.example/x")));
        assertFalse(TvBrowserActivity.popupHopOnPageSite("streams.example", android.net.Uri.parse("https://streams.example.evil.test/x")));
        assertFalse(TvBrowserActivity.popupHopOnPageSite("", android.net.Uri.parse("https://streams.example/x")));
        assertFalse(TvBrowserActivity.popupHopOnPageSite("streams.example", android.net.Uri.parse("file:///sdcard/x")));
        bc.pause().stop().destroy();
    }

    /** MASVS-PRIVACY-2 / CODE-4: "Update block list" doesn't name your phone, and an oversized list is refused, not cut short. */
    @Test public void blocklistDownload_genericUserAgent_andSizeLimit() throws Exception {
        java.net.HttpURLConnection con = AdBlock.connection("https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts");
        try {
            String ua = con.getRequestProperty("User-Agent");
            assertEquals("TVPlay", ua);
            assertFalse(ua.contains(android.os.Build.MODEL));
            assertFalse(ua.contains("Android"));
        } finally {
            con.disconnect(); // never connected
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        assertTrue(AdBlock.copyAtMost(new java.io.ByteArrayInputStream(new byte[1000]), out, 1000));
        assertEquals(1000, out.size());
        assertFalse(AdBlock.copyAtMost(new java.io.ByteArrayInputStream(new byte[1001]), new java.io.ByteArrayOutputStream(), 1000));
    }

    /** MASVS-PRIVACY-3/-4: the privacy screen names every place data goes; clearing history clears the last page too. */
    @Test public void privacy_disclosesSearchAppListAndGuard_andHistoryIncludesLastPage() {
        String s = PrivacyTools.SUMMARY;
        assertTrue("searches go to Google", s.contains("Google Search"));
        assertEquals("…which is where non-addresses go", 0, TvBrowserActivity.normalize("street racer").indexOf("https://www.google.com/search?q="));
        assertTrue("installed-app visibility", s.contains("which apps on this phone have an icon"));
        assertTrue("what Controller Guard really receives", s.contains("Android passes key presses through it"));
        assertTrue(s.contains("third-party cookies are off"));
        assertTrue(s.contains("never reads your screen's text or what you type"));

        Prefs.setLastUrl(app, "https://example.com/last?ref=1");
        Prefs.savePage(app, "Saved", "https://example.com");
        PrivacyTools.clearBrowsingData(app);
        assertEquals("history includes the last page", "", Prefs.lastUrl(app));
        assertEquals("saved pages are only cleared when asked", 1, Prefs.pages(app).size());
    }

    /** WebView settings stated explicitly, not left to defaults. */
    @Test @Config(shadows = RecordingWebViewShadow.class)
    public void tvBrowser_safeBrowsingAndNoLocation_setExplicitly() {
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class,
                new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, "https://example.com")).setup();
        WebView web = (WebView) SmokeTest.findType(bc.get().getWindow().getDecorView(), WebView.class);
        RecordingSettings s = (RecordingSettings) web.getSettings();
        assertEquals("Safe Browsing turned on", Boolean.TRUE, s.safeBrowsing);
        assertEquals("location turned off", Boolean.FALSE, s.geolocation);
        assertEquals(android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW, s.getMixedContentMode());
        assertFalse(s.getAllowFileAccess());
        assertFalse(s.getAllowContentAccess());
        bc.pause().stop().destroy();
    }
}
