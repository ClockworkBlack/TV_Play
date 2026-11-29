package com.tvplay.fold;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.app.Notification;
import android.content.Intent;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.webkit.CookieManager;
import android.widget.EditText;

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
        assertNotNull(PictureTest.findText(c.get().getWindow().getDecorView(), "Update block list"));
        assertFalse(AdBlock.isUpdating());
        c.pause().stop().destroy();
        s.onDestroy();
        bc.pause().stop().destroy();
    }
}
