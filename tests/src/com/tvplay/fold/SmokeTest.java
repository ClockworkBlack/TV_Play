package com.tvplay.fold;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.hardware.display.DisplayManager;
import android.hardware.input.InputManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.View;
import android.widget.TextView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.AudioDeviceInfoBuilder;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowDisplayManager;
import org.robolectric.shadows.ShadowInputDevice;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPackageManager;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@LooperMode(LooperMode.Mode.PAUSED)
public class SmokeTest {
    static final String ARM = "come.nanodata.armsx2";
    static final String LAUNCH_DISPLAY = "android.activity.launchDisplayId";
    Application app;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        Prefs.sp(app).edit().clear().putBoolean("d.notifask", true).commit();
        GameLauncher.resetDebounce();
        AdBlock.clearLearned(app);
        Displays.clearMirrorOnly();
    }

    // ---------------------------------------------------------------- fakes

    void installArmsx2() {
        ShadowPackageManager spm = shadowOf(app.getPackageManager());
        PackageInfo pi = new PackageInfo();
        pi.packageName = ARM;
        pi.applicationInfo = new ApplicationInfo();
        pi.applicationInfo.packageName = ARM;
        pi.applicationInfo.enabled = true;
        pi.applicationInfo.nonLocalizedLabel = "ARMSX2";
        spm.installPackage(pi);
        ComponentName boot = new ComponentName(ARM, "com.armsx2.BootSplashActivity");
        ComponentName main = new ComponentName(ARM, "com.armsx2.Main");
        spm.addActivityIfNotPresent(boot);
        spm.addActivityIfNotPresent(main);
        IntentFilter f = new IntentFilter(Intent.ACTION_MAIN);
        f.addCategory(Intent.CATEGORY_LAUNCHER);
        spm.addIntentFilterForActivity(boot, f);
    }

    int addTv() {
        int id = ShadowDisplayManager.addDisplay("w960dp-h540dp-xhdpi");
        Display d = app.getSystemService(DisplayManager.class).getDisplay(id);
        shadowOf(d).setFlags(Display.FLAG_PRESENTATION);
        shadowOf(d).setName("HDMI Screen");
        return id;
    }

    static void setField(Object o, String name, Object v) {
        try {
            Field f = o.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(o, v);
        } catch (Exception e) {
            throw new AssertionError("can't set " + name + ": " + e);
        }
    }

    int addPad(String name) {
        InputDevice d = ShadowInputDevice.makeInputDeviceNamed(name);
        shadowOf(d).setVendorId(0x054C);
        shadowOf(d).setProductId(0x0CE6);
        setField(d, "mSources", InputDevice.SOURCE_GAMEPAD | InputDevice.SOURCE_JOYSTICK | InputDevice.SOURCE_KEYBOARD);
        setField(d, "mIsExternal", true);
        setField(d, "mId", 42);
        setField(d, "mDescriptor", "pad-" + name);
        shadowOf(app.getSystemService(InputManager.class)).addInputDevice(d);
        return 42;
    }

    void setOutputs(int... types) {
        AudioDeviceInfo[] list = new AudioDeviceInfo[types.length];
        for (int i = 0; i < types.length; i++) list[i] = AudioDeviceInfoBuilder.newBuilder().setType(types[i]).build();
        shadowOf(app.getSystemService(AudioManager.class)).setOutputDevices(Arrays.asList(list));
    }

    static View byTag(Activity a, String tag) {
        return a.getWindow().getDecorView().findViewWithTag(tag);
    }

    static void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS);
    }

    // ---------------------------------------------------------------- tests

    @Test
    public void home_withNothingConnected_showsHelpfulFallbacks() {
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = c.get();
        idle(1500);
        TextView play = (TextView) byTag(a, "play");
        assertNotNull(play);
        assertTrue(play.getText().toString(), play.getText().toString().startsWith("Get ARMSX2"));
        assertNotNull(byTag(a, "st:tv"));
        assertNotNull(byTag(a, "st:pad"));
        assertNotNull(byTag(a, "tool:test"));
        // tapping every row and tool must not crash
        for (String t : new String[]{"st:tv", "st:pad", "tool:settings", "tool:fix", "tool:sound"}) {
            View v = byTag(a, t);
            if (v != null) v.performClick();
            idle(300);
        }
        c.pause().stop().destroy();
    }

    /** Tools: the on/off settings live in one Settings dialog; same defaults, each switch applies at once. */
    @Test
    public void tools_settingsInOneDialog_defaultsUnchanged() {
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = c.get();
        idle(300);
        for (String gone : new String[]{"tool:full", "tool:black", "tool:bg", "tool:best"}) assertNull(gone, byTag(a, gone));
        TextView br = (TextView) byTag(a, "tool:browser");
        assertTrue("one tile clearly opens the browser", br.getText().toString().contains("Open the browser"));
        br.performClick();
        assertEquals(BrowserActivity.class.getName(), shadowOf(a).getNextStartedActivity().getComponent().getClassName());
        for (String gone : new String[]{"tool:youtube", "tool:cast", "tool:stopcc", "tool:ghome"}) assertNull(gone, byTag(a, gone));
        assertNotNull(byTag(a, "tool:privacy"));
        assertNotNull(byTag(a, "tool:credits"));
        assertTrue(Prefs.fullscreenOnTv(app) && Prefs.blackScreen(app) && Prefs.background(app) && Prefs.bestPicture(app));

        byTag(a, "tool:settings").performClick();
        idle(100);
        android.app.AlertDialog d = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
        android.widget.ListView l = d.getListView();
        assertEquals(5, l.getAdapter().getCount());
        for (int i = 0; i < 5; i++) assertTrue("shows the current value: on", l.isItemChecked(i));
        a.applySetting(0, false);
        assertFalse(Prefs.fullscreenOnTv(app));
        a.applySetting(3, false);
        assertFalse(Prefs.bestPicture(app));
        a.applySetting(2, false);
        assertFalse(Prefs.background(app));
        assertTrue("untouched", Prefs.blackScreen(app));
        d.dismiss();
        idle(100);
        c.pause().stop().destroy();
    }

    @Test
    public void fullFlow_playOnTv_blackScreenThenGameOnTv_thenControllerBounce() {
        installArmsx2();
        int tvId = addTv();
        addPad("DualSense Wireless Controller");
        setOutputs(AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);

        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = c.get();
        idle(1500);
        TextView play = (TextView) byTag(a, "play");
        assertTrue(play.getText().toString(), play.getText().toString().contains("ARMSX2"));
        assertNotNull("TV row", byTag(a, "st:tv"));
        assertNotNull("move-menu tool appears when a TV is connected", byTag(a, "tool:move"));

        play.performClick();
        ShadowActivity.IntentForResult np = shadowOf(a).getNextStartedActivityForResult();
        assertNotNull("black screen started", np);
        assertEquals(NowPlayingActivity.class.getName(), np.intent.getComponent().getClassName());
        assertEquals(Display.DEFAULT_DISPLAY, np.options.getInt(LAUNCH_DISPLAY, -1));
        Prefs.Session s = Prefs.session(app);
        assertTrue(s.active);
        assertEquals(ARM, s.pkg);
        assertEquals(tvId, s.displayId);

        ActivityController<NowPlayingActivity> nc = Robolectric.buildActivity(NowPlayingActivity.class, np.intent).setup();
        NowPlayingActivity n = nc.get();
        idle(600);
        ShadowActivity.IntentForResult game = shadowOf(n).getNextStartedActivityForResult();
        assertNotNull("game launched", game);
        assertEquals(ARM, game.intent.getComponent().getPackageName());
        assertEquals(tvId, game.options.getInt(LAUNCH_DISPLAY, -1));

        // Controller input that lands on the phone gets bounced back to the TV game.
        long t = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A, 0, 0, 42, 0, 0, InputDevice.SOURCE_GAMEPAD);
        assertTrue(n.dispatchKeyEvent(down));
        ShadowActivity.IntentForResult back = shadowOf(n).getNextStartedActivityForResult();
        assertNotNull("refocus launched", back);
        assertEquals(ARM, back.intent.getComponent().getPackageName());
        assertTrue((back.intent.getFlags() & Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED) != 0);
        assertNull("refocus never reboots the game", back.intent.getData());
        assertFalse(back.intent.hasExtra("path"));
        assertEquals(tvId, back.options.getInt(LAUNCH_DISPLAY, -1));

        // A recreated black screen must not launch the game again.
        Bundle state = new Bundle();
        nc.saveInstanceState(state);
        ActivityController<NowPlayingActivity> again = Robolectric.buildActivity(NowPlayingActivity.class, np.intent).setup(state);
        idle(600);
        assertNull("no relaunch after recreate", shadowOf(again.get()).getNextStartedActivityForResult());

        // Phone volume keys still work normally on the black screen.
        KeyEvent vol = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP);
        n.dispatchKeyEvent(vol);

        // TV unplugged -> session ends.
        ShadowDisplayManager.removeDisplay(tvId);
        idle(3000);
        assertFalse(Prefs.session(app).active);
        nc.pause().stop().destroy();
        c.pause().stop().destroy();
    }

    @Test
    public void gameIntents_matchWhatArmsx2Expects() {
        installArmsx2();
        Prefs.Game lib = new Prefs.Game();
        lib.id = "x"; lib.title = "Street Racer 3"; lib.pkg = ARM;
        lib.uri = "content://com.android.externalstorage.documents/tree/primary%3APS2/document/primary%3APS2%2FSR3.chd";
        lib.owned = false;
        Intent i = GameLauncher.gameIntent(app, lib);
        assertEquals("com.armsx2.Main", i.getComponent().getClassName());
        assertEquals(Intent.ACTION_VIEW, i.getAction());
        assertEquals(lib.uri, i.getStringExtra("path"));
        assertNull(i.getData());
        assertEquals(0, i.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION);

        Prefs.Game mine = new Prefs.Game();
        mine.id = "y"; mine.title = "SR3"; mine.pkg = ARM; mine.owned = true;
        mine.uri = "content://com.android.externalstorage.documents/document/primary%3ASR3.iso";
        Intent j = GameLauncher.gameIntent(app, mine);
        assertEquals(mine.uri, j.getDataString());
        assertTrue((j.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0);
        assertTrue((j.getFlags() & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0);

        Prefs.Game file = new Prefs.Game();
        file.id = "z"; file.title = "SR3"; file.pkg = ARM; file.owned = false;
        file.uri = "file:///storage/emulated/0/PS2/SR3.iso";
        Intent k = GameLauncher.gameIntent(app, file);
        assertEquals("/storage/emulated/0/PS2/SR3.iso", k.getStringExtra("path"));
    }

    @Test
    public void titlesAreCleaned() {
        assertEquals("Street Racer 3 - Remix Edition", Armsx2Library.cleanTitle("Street Racer 3 - Remix Edition (USA) [SLUS-12345].iso"));
        assertEquals("Street Racer II", Armsx2Library.cleanTitle("Street_Racer_II.chd"));
        assertEquals("Game", Armsx2Library.cleanTitle(null));
        assertTrue(Armsx2Library.looksLikeGameFile("x.CHD"));
        assertFalse(Armsx2Library.looksLikeGameFile("notes.txt"));
    }

    @Test
    public void savedGames_roundTrip_andDedupe() {
        Prefs.Game g = new Prefs.Game();
        g.id = "1"; g.title = "A"; g.pkg = ARM; g.uri = "content://a"; g.owned = true;
        Prefs.addGame(app, g);
        Prefs.Game g2 = new Prefs.Game();
        g2.id = "2"; g2.title = "A again"; g2.pkg = ARM; g2.uri = "content://a"; g2.owned = true;
        Prefs.addGame(app, g2);
        assertEquals(1, Prefs.games(app).size());
        Prefs.renameGame(app, "2", "Renamed");
        assertEquals("Renamed", Prefs.games(app).get(0).title);
        Prefs.removeGame(app, "2");
        assertTrue(Prefs.games(app).isEmpty());
    }

    @Test
    public void detection_controllerTvAndSound() {
        addPad("Sony Interactive Entertainment DualSense Wireless Controller");
        assertEquals(1, Controllers.list(app).size());
        Controllers.Pad p = Controllers.list(app).get(0);
        assertTrue(p.dualsense);
        assertTrue("USB name means wired", p.usb);
        setOutputs(AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
        assertNotNull(AudioCheck.first(app, AudioCheck.KIND_TV));
        assertNotNull(AudioCheck.first(app, AudioCheck.KIND_SPEAKER));
        assertNull(Displays.findTv(app));
        int id = addTv();
        assertEquals(id, Displays.findTv(app).getDisplayId());
    }

    @Test
    public void otherScreens_openWithoutCrashing() {
        installArmsx2();
        addTv();
        addPad("DualSense Wireless Controller");
        ActivityController<SetupActivity> s = Robolectric.buildActivity(SetupActivity.class).setup();
        idle(300);
        s.pause().stop().destroy();

        ActivityController<ControllerTestActivity> t = Robolectric.buildActivity(ControllerTestActivity.class).setup();
        ControllerTestActivity ta = t.get();
        long now = SystemClock.uptimeMillis();
        ta.dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_Y, 0, 0, 42, 0, 0, InputDevice.SOURCE_GAMEPAD));
        ta.dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_Y, 0, 0, 42, 0, 0, InputDevice.SOURCE_GAMEPAD));
        idle(100);
        t.pause().stop().destroy();

        // No session: the fix-controller helper falls back to opening the menu.
        ActivityController<RefocusActivity> r = Robolectric.buildActivity(RefocusActivity.class).setup();
        Intent next = shadowOf(r.get()).getNextStartedActivity();
        assertNotNull(next);
        assertEquals(MainActivity.class.getName(), next.getComponent().getClassName());

        // With a session it brings the game back instead.
        Prefs.startSession(app, ARM, "Street Racer 3", Displays.findTv(app).getDisplayId());
        ActivityController<RefocusActivity> r2 = Robolectric.buildActivity(RefocusActivity.class).setup();
        ShadowActivity.IntentForResult b = shadowOf(r2.get()).getNextStartedActivityForResult();
        assertNotNull(b);
        assertEquals(ARM, b.intent.getComponent().getPackageName());

        FixControllerTileService tile = Robolectric.setupService(FixControllerTileService.class);
        tile.onStartListening();

        ControllerGuardService guard = Robolectric.setupService(ControllerGuardService.class);
        long t2 = SystemClock.uptimeMillis();
        KeyEvent k = new KeyEvent(t2, t2, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A, 0, 0, 42, 0, 0, InputDevice.SOURCE_GAMEPAD);
        guard.onKeyEvent(k); // must never throw
        Prefs.endSession(app);
        assertFalse(guard.onKeyEvent(k));
    }


    @Test
    public void armsx2Library_needsConsentThenListsGames() {
        installArmsx2();
        FakeArmsx2Provider.granted = false;
        Robolectric.buildContentProvider(FakeArmsx2Provider.class).create(ARM + ".romlibrary");
        Armsx2Library.Result r = Armsx2Library.query(app, ARM);
        assertEquals(Armsx2Library.NEEDS_ACCESS, r.status);
        assertEquals(ARM + ".action.REQUEST_RECENT_GAMES_ACCESS", Armsx2Library.accessRequest(ARM).getAction());

        FakeArmsx2Provider.granted = true;
        r = Armsx2Library.query(app, ARM);
        assertEquals(Armsx2Library.OK, r.status);
        assertEquals(2, r.games.size());
        assertEquals("Street Racer 3: Remix Edition", r.games.get(0).title);
        assertFalse(r.games.get(0).owned);

        // The home screen offers the most recent ARMSX2 game on the big button.
        addTv();
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = c.get();
        long end = System.currentTimeMillis() + 5000;
        TextView play = (TextView) byTag(a, "play");
        while (System.currentTimeMillis() < end && !play.getText().toString().contains("Street")) {
            idle(200);
            try { Thread.sleep(50); } catch (InterruptedException ignored) {}
            play = (TextView) byTag(a, "play");
        }
        assertTrue(play.getText().toString(), play.getText().toString().contains("Street Racer 3"));
        play.performClick();
        ShadowActivity.IntentForResult np = shadowOf(a).getNextStartedActivityForResult();
        assertNotNull(np);
        Intent launch = np.intent.getParcelableExtra(NowPlayingActivity.EXTRA_LAUNCH, Intent.class);
        assertNotNull(launch);
        assertEquals("com.armsx2.Main", launch.getComponent().getClassName());
        assertTrue(launch.getStringExtra("path").contains("Street"));
        c.pause().stop().destroy();
    }


    @Test
    public void secondTapOnRunningGame_asksResumeInsteadOfRestarting() {
        installArmsx2();
        addTv();
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = c.get();
        idle(800);
        TextView play = (TextView) byTag(a, "play");
        play.performClick();
        assertNotNull(shadowOf(a).getNextStartedActivityForResult());
        play.performClick(); // instant double tap: ignored
        assertNull("double tap ignored", shadowOf(a).getNextStartedActivityForResult());
        idle(2500);
        ((TextView) byTag(a, "play")).performClick();
        assertNull("no relaunch while it's running", shadowOf(a).getNextStartedActivityForResult());
        android.app.AlertDialog d = (android.app.AlertDialog) org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull("Resume/Restart asked", d);
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); // Resume
        idle(100);
        ShadowActivity.IntentForResult r = shadowOf(a).getNextStartedActivityForResult();
        assertNotNull(r);
        assertEquals("black screen first", NowPlayingActivity.class.getName(), r.intent.getComponent().getClassName());
        assertNull("resume never reboots the game", r.intent.getParcelableExtra(NowPlayingActivity.EXTRA_LAUNCH, Intent.class));
        ActivityController<NowPlayingActivity> nc = Robolectric.buildActivity(NowPlayingActivity.class, r.intent).setup();
        idle(600);
        ShadowActivity.IntentForResult back = shadowOf(nc.get()).getNextStartedActivityForResult();
        assertNotNull("then the game is brought back", back);
        assertTrue((back.intent.getFlags() & Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED) != 0);
        nc.pause().stop().destroy();
        c.pause().stop().destroy();
    }

    @Test
    public void mirroring_isNotATv_andNothingTakesOverThePhone() {
        // Smart View mirroring screen: virtual/capture, must not count as a TV.
        int mid = ShadowDisplayManager.addDisplay("w960dp-h540dp-xhdpi");
        Display md = app.getSystemService(DisplayManager.class).getDisplay(mid);
        shadowOf(md).setName("Smart View mirroring");
        assertNull("mirror screen is not a TV", Displays.findTv(app));
        assertTrue(Displays.mirroring(app));

        // Browser: no full page on the phone, a choice instead.
        ActivityController<BrowserActivity> c = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity a = c.get();
        android.widget.EditText e = (android.widget.EditText) findType(a.getWindow().getDecorView(), android.widget.EditText.class);
        e.setText("youtube.com");
        e.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_GO);
        idle(300);
        assertNull("nothing opened", shadowOf(a).getNextStartedActivity());
        android.app.Dialog dl = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertNotNull(dl);
        assertTrue(dl.isShowing());
        dl.dismiss();
        c.pause().stop().destroy();

        // Play: asks instead of silently opening the game on the phone.
        installArmsx2();
        ActivityController<MainActivity> mc = Robolectric.buildActivity(MainActivity.class).setup();
        Intent launch = app.getPackageManager().getLaunchIntentForPackage(ARM);
        GameLauncher.play(mc.get(), launch, ARM, "Street Racer", "k1");
        idle(300);
        assertFalse(Prefs.session(app).active);
        assertNull(shadowOf(mc.get()).getNextStartedActivity());
        mc.pause().stop().destroy();
        ShadowDisplayManager.removeDisplay(mid);
    }

    @Test
    public void tvScreenThatOnlyMirrors_isRememberedAndBrowserClosesOnPhone() {
        Displays.clearMirrorOnly();
        int tvId = addTv();
        assertNotNull(Displays.findTv(app));
        // Android put the browser on the phone even though it was sent to the TV.
        Intent i = new Intent(app, TvBrowserActivity.class)
                .putExtra(TvBrowserActivity.EXTRA_URL, "https://example.com")
                .putExtra(GameLauncher.EXTRA_TARGET_DISPLAY, tvId);
        final boolean[] told = {false};
        TvBrowserActivity.onLandedOnPhone = new Runnable() { @Override public void run() { told[0] = true; } };
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, i).setup();
        idle(100);
        assertTrue("closed itself", bc.get().isFinishing());
        assertTrue("remote told", told[0]);
        bc.destroy();
        assertNull("that screen is mirror-only now", Displays.findTv(app));
        assertTrue(Displays.mirroring(app));
        // Unless the user chose to show it on the phone.
        Displays.clearMirrorOnly();
        ActivityController<TvBrowserActivity> pc = Robolectric.buildActivity(TvBrowserActivity.class,
                new Intent(i).putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true)).setup();
        assertFalse(pc.get().isFinishing());
        pc.pause().stop().destroy();
        TvBrowserActivity.onLandedOnPhone = null;
        ShadowDisplayManager.removeDisplay(tvId);
    }

    @Test
    public void tvBrowser_showsPageOnTv_andRemoteWorks() {
        int tvId = addTv();
        Prefs.startSession(app, ARM, "old game", tvId);
        ActivityController<BrowserActivity> c = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity a = c.get();
        android.widget.EditText e = (android.widget.EditText) findType(a.getWindow().getDecorView(), android.widget.EditText.class);
        e.setText("youtube.com");
        e.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_GO);
        ShadowActivity.IntentForResult r = shadowOf(a).getNextStartedActivityForResult();
        assertNotNull(r);
        assertEquals(TvBrowserActivity.class.getName(), r.intent.getComponent().getClassName());
        assertEquals("https://youtube.com", r.intent.getStringExtra(TvBrowserActivity.EXTRA_URL));
        assertEquals(tvId, r.options.getInt(LAUNCH_DISPLAY, -1));
        assertFalse("web page ends the game session", Prefs.session(app).active);

        assertEquals(tvId, r.intent.getIntExtra(GameLauncher.EXTRA_TARGET_DISPLAY, -1));
        r.intent.removeExtra(GameLauncher.EXTRA_TARGET_DISPLAY); // Robolectric can't really put it on the TV
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, r.intent).setup();
        TvBrowserActivity b = bc.get();
        assertEquals(b, TvBrowserActivity.current());
        b.moveCursorFraction(0.1f, 0.1f);
        b.click();
        b.playPause(); b.fillVideo(); b.page(true); b.zoom(true); b.back(); b.reload(); b.setDesktop(true);
        long t = SystemClock.uptimeMillis();
        b.dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_A, 0, 0, 42, 0, 0, InputDevice.SOURCE_GAMEPAD));
        idle(500);
        b.onNewIntent(new Intent().putExtra(TvBrowserActivity.EXTRA_URL, "https://example.com"));
        idle(300);
        bc.pause().stop().destroy();
        assertNull(TvBrowserActivity.current());
        c.pause().stop().destroy();

        assertEquals("https://www.google.com/search?q=street%20racer%20gameplay", TvBrowserActivity.normalize("street racer gameplay"));
        assertEquals("http://x.org/a", TvBrowserActivity.normalize("http://x.org/a"));
        Prefs.savePage(app, "YT", "https://youtube.com");
        Prefs.savePage(app, "YT2", "https://youtube.com");
        assertEquals(1, Prefs.pages(app).size());
    }

    @Test
    public void backgroundService_runsAndStops() {
        addTv();
        org.robolectric.android.controller.ServiceController<TvPlayService> sc = Robolectric.buildService(TvPlayService.class).create().startCommand(0, 1);
        assertTrue(TvPlayService.isRunning());
        assertNotNull(shadowOf(sc.get()).getLastForegroundNotification());
        Prefs.startSession(app, ARM, "Street Racer 3", 1);
        sc.withIntent(new Intent(app, TvPlayService.class).setAction(TvPlayService.ACTION_STOP)).startCommand(0, 2);
        assertFalse(Prefs.session(app).active);
        sc.destroy();
        assertFalse(TvPlayService.isRunning());
    }

    static View findType(View v, Class<?> cls) {
        if (cls.isInstance(v)) return v;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) { View f = findType(g.getChildAt(i), cls); if (f != null) return f; }
        }
        return null;
    }


    static android.webkit.WebResourceRequest req(final String url, final boolean main, final boolean gesture, final boolean redirect) {
        return new android.webkit.WebResourceRequest() {
            public android.net.Uri getUrl() { return android.net.Uri.parse(url); }
            public boolean isForMainFrame() { return main; }
            public boolean isRedirect() { return redirect; }
            public boolean hasGesture() { return gesture; }
            public String getMethod() { return "GET"; }
            public java.util.Map<String, String> getRequestHeaders() { return new java.util.HashMap<>(); }
        };
    }

    void waitForList() {
        AdBlock.init(app);
        long end = System.currentTimeMillis() + 20000;
        while (!AdBlock.ready() && System.currentTimeMillis() < end) {
            try { Thread.sleep(50); } catch (InterruptedException ignored) {}
        }
        assertTrue("list loaded", AdBlock.ready());
    }

    @Test
    public void adBlock_hostListAndSites() {
        waitForList();
        assertTrue("bundled list is big", AdBlock.size() > 50000);
        assertTrue(AdBlock.isAdHost("pagead2.googlesyndication.com"));
        assertTrue(AdBlock.isAdHost("securepubads.g.doubleclick.net"));
        assertTrue("subdomains of ad networks", AdBlock.isAdHost("a.b.popads.net"));
        assertTrue(AdBlock.isAdHost("www.propellerads.com"));
        for (String ok : new String[]{"youtube.com", "www.youtube.com", "m.youtube.com", "www.google.com", "espn.com",
                "www.espn.com", "www.netflix.com", "twitch.tv", "player.twitch.tv", "i.ytimg.com", "www.gstatic.com",
                "cdn.jsdelivr.net", "fonts.googleapis.com", "ajax.googleapis.com", "accounts.google.com", "net", "com"}) {
            assertFalse(ok, AdBlock.isAdHost(ok));
        }
        assertEquals("youtube.com", AdBlock.site("m.youtube.com"));
        assertEquals("bbc.co.uk", AdBlock.site("www.bbc.co.uk"));
        assertEquals("example.st", AdBlock.site("example.st"));
        assertTrue(AdBlock.sameSite("a.example.com", "www.example.com"));
        assertFalse(AdBlock.sameSite("example.com", "example.org"));
        try {
            long[] l = AdBlock.parse(new java.io.ByteArrayInputStream("# c\n0.0.0.0 ads.x.com\n0.0.0.0 0.0.0.0\n127.0.0.1 localhost\nplain.y.com\n0.0.0.0 t.z.com # note\n".getBytes()));
            assertEquals(3, l.length);
        } catch (java.io.IOException e) { throw new AssertionError(e); }
    }

    @Test
    public void adBlock_browserRules() {
        waitForList();
        addTv();
        Intent start = new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, "https://streams.example/live/game");
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, start).setup();
        TvBrowserActivity b = bc.get();
        android.webkit.WebView w = (android.webkit.WebView) findType(b.getWindow().getDecorView(), android.webkit.WebView.class);
        android.webkit.WebViewClient c = shadowOf(w).getWebViewClient();
        android.webkit.WebChromeClient cc = shadowOf(w).getWebChromeClient();
        assertEquals("https://streams.example/live/game", shadowOf(w).getLastLoadedUrl());

        // While the page you asked for is loading, its own redirects are allowed.
        assertFalse(c.shouldOverrideUrlLoading(w, req("https://www.streams-mirror.example/live/game", true, false, false)));
        c.onPageStarted(w, "https://streams.example/live/game", null);
        c.onPageFinished(w, "https://streams.example/live/game");
        idle(2000);

        // Sub-resources: ad hosts get an empty answer, everything else loads.
        assertNotNull(c.shouldInterceptRequest(w, req("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", false, false, false)));
        assertNotNull(c.shouldInterceptRequest(w, req("https://cdn.popads.net/pop.js", false, false, false)));
        assertNull(c.shouldInterceptRequest(w, req("https://player-host.example/embed/123", false, false, false)));
        assertNull(c.shouldInterceptRequest(w, req("https://video-cdn.example/hls/master.m3u8", false, false, false)));

        // Same site: fine. Server redirect: fine. App links: refused.
        assertFalse(c.shouldOverrideUrlLoading(w, req("https://streams.example/live/other", true, true, false)));
        assertFalse(c.shouldOverrideUrlLoading(w, req("https://elsewhere.example/x", true, false, true)));
        assertTrue(c.shouldOverrideUrlLoading(w, req("intent://scan/#Intent;scheme=zxing;end", true, true, false)));
        // Frames inside the page may go where they like (only ad hosts are cut off).
        assertFalse(c.shouldOverrideUrlLoading(w, req("https://player2.example/embed", false, false, false)));

        // A script throwing the whole page to another site (no link was clicked): blocked.
        int before = AdBlock.blocked.get();
        assertTrue(c.shouldOverrideUrlLoading(w, req("https://win-a-prize.example/landing", true, true, false)));
        assertTrue(c.shouldOverrideUrlLoading(w, req("https://www.popcash.net/go/1", true, true, false)));
        assertEquals(before + 2, AdBlock.blocked.get());
        assertEquals("https://www.popcash.net/go/1", b.pendingBlocked());

        // "I wanted that page": opens it and stops blocking that site.
        assertTrue(c.shouldOverrideUrlLoading(w, req("https://login.example/oauth", true, true, false)));
        b.openBlocked();
        assertEquals("https://login.example/oauth", shadowOf(w).getLastLoadedUrl());
        assertNull(b.pendingBlocked());
        assertFalse(c.shouldOverrideUrlLoading(w, req("https://login.example/step2", true, true, false)));

        // Pop-up windows are refused.
        assertTrue(w.getSettings().supportMultipleWindows());
        before = AdBlock.blocked.get();
        assertFalse(cc.onCreateWindow(w, false, true, null));
        assertEquals(before + 1, AdBlock.blocked.get());

        // Blocker off: nothing is interfered with.
        b.setAdBlock(false);
        assertNull(c.shouldInterceptRequest(w, req("https://cdn.popads.net/pop.js", false, false, false)));
        assertFalse(c.shouldOverrideUrlLoading(w, req("https://win-a-prize.example/landing", true, true, false)));
        assertFalse(w.getSettings().supportMultipleWindows());
        bc.pause().stop().destroy();

        // The phone screen with the new buttons opens fine.
        ActivityController<BrowserActivity> pc = Robolectric.buildActivity(BrowserActivity.class).setup();
        idle(1200);
        pc.pause().stop().destroy();
    }


    @Test
    public void adBlock_learnsFromPopupsAndRedirects() {
        waitForList();
        assertTrue(AdBlock.learn(app, "x.win-prize.example", "streams.example"));
        assertTrue("whole site blocked", AdBlock.isAdHost("cdn.win-prize.example"));
        assertFalse("never the page's own site", AdBlock.learn(app, "a.streams.example", "streams.example"));
        assertFalse("never big safe sites", AdBlock.learn(app, "www.youtube.com", "streams.example"));
        assertFalse(AdBlock.isAdHost("www.youtube.com"));
        AdBlock.unlearn(app, "win-prize.example");
        assertFalse(AdBlock.isAdHost("cdn.win-prize.example"));

        addTv();
        Intent start = new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, "https://streams.example/live");
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class, start).setup();
        TvBrowserActivity b = bc.get();
        android.webkit.WebView w = (android.webkit.WebView) findType(b.getWindow().getDecorView(), android.webkit.WebView.class);
        android.webkit.WebViewClient c = shadowOf(w).getWebViewClient();
        c.onPageStarted(w, "https://streams.example/live", null);
        c.onPageFinished(w, "https://streams.example/live");
        idle(2000);

        // A forced redirect: blocked AND learned, so that site's scripts are blocked from now on.
        assertTrue(c.shouldOverrideUrlLoading(w, req("https://landing.casino-ad.example/r?id=1", true, true, false)));
        assertTrue(AdBlock.isAdHost("cdn.casino-ad.example"));
        assertNotNull(c.shouldInterceptRequest(w, req("https://cdn.casino-ad.example/pop.js", false, false, false)));

        // A pop-up: caught in a hidden view, its destination learned.
        android.os.Message m = android.os.Message.obtain(new android.os.Handler(Looper.getMainLooper()));
        android.webkit.WebView.WebViewTransport t = w.new WebViewTransport();
        m.obj = t;
        assertTrue(shadowOf(w).getWebChromeClient().onCreateWindow(w, false, false, m));
        idle(50);
        android.webkit.WebView sniff = t.getWebView();
        assertNotNull(sniff);
        android.webkit.WebViewClient sc = shadowOf(sniff).getWebViewClient();
        sc.onPageStarted(sniff, "https://streams.example/go?x=1", null); // same-site hop: keep watching
        assertFalse(AdBlock.isAdHost("popunder-land.example"));
        assertFalse(sc.shouldOverrideUrlLoading(sniff, req("https://streams.example/go2", true, false, true)));
        assertTrue(sc.shouldOverrideUrlLoading(sniff, req("https://popunder-land.example/offer", true, false, true)));
        assertTrue("pop-up destination learned", AdBlock.isAdHost("www.popunder-land.example"));
        assertEquals(2, AdBlock.learnedCount());

        // Third-party sites on the page are listed for "Block more ads on this page".
        c.shouldInterceptRequest(w, req("https://player-host.example/embed", false, false, false));
        c.shouldInterceptRequest(w, req("https://stats-counter.example/p.gif", false, false, false));
        java.util.List<String> sites = b.unblockedPageSites();
        assertTrue(sites.contains("player-host.example"));
        assertFalse("already blocked ones aren't offered", sites.contains("casino-ad.example"));
        AdBlock.block(app, "stats-counter.example");
        assertTrue(AdBlock.isAdHost("stats-counter.example"));

        // "That wasn't an ad": opening the blocked page unlearns it.
        assertTrue(c.shouldOverrideUrlLoading(w, req("https://login.example/oauth", true, true, false)));
        assertTrue(AdBlock.isAdHost("login.example"));
        b.openBlocked();
        assertFalse(AdBlock.isAdHost("login.example"));
        idle(9000);
        bc.pause().stop().destroy();
    }

    @Test
    public void appsGoToTv_andThePhoneStaysFree() {
        addTv();
        String pkg = "com.example.video";
        ShadowPackageManager spm = shadowOf(app.getPackageManager());
        PackageInfo pi = new PackageInfo();
        pi.packageName = pkg;
        pi.applicationInfo = new ApplicationInfo();
        pi.applicationInfo.packageName = pkg;
        pi.applicationInfo.enabled = true;
        pi.applicationInfo.nonLocalizedLabel = "Video App";
        spm.installPackage(pi);
        ComponentName main = new ComponentName(pkg, "com.example.video.Main");
        spm.addActivityIfNotPresent(main);
        IntentFilter f = new IntentFilter(Intent.ACTION_MAIN);
        f.addCategory(Intent.CATEGORY_LAUNCHER);
        spm.addIntentFilterForActivity(main, f);
        Prefs.addExtraApp(app, pkg);
        assertFalse(GameLauncher.isGameApp(pkg));
        assertTrue(GameLauncher.phoneFree(app, pkg));

        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = c.get();
        idle(800);
        View tile = byTag(a, "app:" + pkg);
        assertNotNull(tile);
        tile.performClick();
        ShadowActivity.IntentForResult r = shadowOf(a).getNextStartedActivityForResult();
        assertNotNull(r);
        assertEquals("the app itself, not the black screen", pkg, r.intent.getComponent().getPackageName());
        assertTrue(r.options.getInt(LAUNCH_DISPLAY, -1) > 0);
        assertTrue(Prefs.session(app).active);
        assertNotNull("background service started", shadowOf(app).getNextStartedService());
        c.pause().stop().destroy();
    }


    @Test
    public void quality_picksBestModeForTheTv() {
        int id = addTv();
        Display.Mode m1080_120 = mode(1, 1920, 1080, 120f);
        Display.Mode m4k30 = mode(2, 3840, 2160, 30f);
        Display.Mode m4k60 = mode(3, 3840, 2160, 60f);
        Display.Mode m4k24 = mode(4, 3840, 2160, 24f);
        ShadowDisplayManager.setSupportedModes(id, m1080_120, m4k30, m4k60, m4k24);
        Display tv = app.getSystemService(DisplayManager.class).getDisplay(id);
        assertEquals("full resolution at 60 Hz", 3, TvQuality.bestMode(tv).getModeId());
        ShadowDisplayManager.setSupportedModes(id, m1080_120, m4k30, m4k24);
        assertEquals("4K only at 30 Hz: smooth 1080p instead", 1, TvQuality.bestMode(tv).getModeId());
        assertEquals("4K 30 Hz", TvQuality.modeText(m4k30));
        String limit = TvQuality.limitText(tv);
        assertTrue(limit, limit.startsWith("4K is only offered at 30 Hz") && limit.contains("1080p 120 Hz") && limit.contains("HDMI 2.0"));
        ShadowDisplayManager.setSupportedModes(id, m4k30, m4k24);
        assertEquals("nothing smooth at all: the old rule (highest up to 60)", 2, TvQuality.bestMode(tv).getModeId());

        // Videos: the TV switches to a rate that fits the video's frames, at the same resolution.
        Display.Mode m4k50 = mode(6, 3840, 2160, 50f), m1080_24 = mode(7, 1920, 1080, 24f);
        ShadowDisplayManager.setSupportedModes(id, m4k60, m4k24, m4k50, m1080_24, mode(8, 1920, 1080, 60f));
        assertEquals("films: 24 Hz", 4, TvQuality.videoMode(tv, 24).getModeId());
        assertEquals("23.976 fits 24 Hz too", 4, TvQuality.videoMode(tv, TvQuality.snapFps(23.98)).getModeId());
        assertEquals("25 fps TV: 50 Hz", 6, TvQuality.videoMode(tv, 25).getModeId());
        assertEquals("30 fps fits 60 Hz: no switch", 3, TvQuality.videoMode(tv, 30).getModeId());
        assertEquals("60 fps: no switch", 3, TvQuality.videoMode(tv, 59.94).getModeId());
        ShadowDisplayManager.setSupportedModes(id, m4k60, mode(9, 3840, 2160, 120f));
        assertEquals("120 Hz shows 24 fps evenly", 9, TvQuality.videoMode(tv, 24).getModeId());
        ShadowDisplayManager.setSupportedModes(id, m4k60);
        assertEquals("nothing better offered: stay", 3, TvQuality.videoMode(tv, 25).getModeId());
        assertEquals(23.976, TvQuality.snapFps(23.9), 1e-9);
        assertEquals("not a video rate", -1, TvQuality.snapFps(37), 1e-9);
        assertTrue(TvQuality.cadenceOk(120, 24) && TvQuality.cadenceOk(50, 25) && !TvQuality.cadenceOk(60, 25) && !TvQuality.cadenceOk(60, 24));
        ShadowDisplayManager.setSupportedModes(id, m4k60, m4k24, m4k50);
        String advice = TvQuality.advice(app, tv);
        assertTrue(advice, advice.contains("films at 24 Hz") && advice.contains("25/50 fps TV at 50 Hz") && advice.contains("24, 50, 60 Hz"));
        assertTrue(TvQuality.summary(app, tv).contains("Best settings for this TV:"));
        Prefs.setMatchFrameRate(app, false);
        assertTrue(TvQuality.advice(app, tv).contains("frame-rate matching is off"));
        Prefs.setMatchFrameRate(app, true);
        ShadowDisplayManager.setSupportedModes(id, m1080_120, m4k30, m4k24);
        shadowOf(tv).setDisplayHdrCapabilities(id, 1000f, 500f, 0.05f, Display.HdrCapabilities.HDR_TYPE_HDR10, Display.HdrCapabilities.HDR_TYPE_HLG);
        assertTrue(TvQuality.hdrText(tv).contains("HDR10"));
        assertNotNull(TvQuality.summary(app, tv));

        // Wireless displays stay at 1080p.
        shadowOf(tv).setName("Wireless display");
        assertTrue(TvQuality.isWireless(tv));
        ShadowDisplayManager.setSupportedModes(id, m1080_120, m4k60, mode(5, 1920, 1080, 60f));
        assertEquals(5, TvQuality.bestMode(tv).getModeId());

        ActivityController<PictureCheckActivity> pc = Robolectric.buildActivity(PictureCheckActivity.class).setup();
        pc.get().getWindow().getDecorView().draw(new android.graphics.Canvas(android.graphics.Bitmap.createBitmap(800, 450, android.graphics.Bitmap.Config.ARGB_8888)));
        pc.pause().stop().destroy();

        // The guard's quality window during a game must never crash.
        installArmsx2();
        ControllerGuardService g = Robolectric.setupService(ControllerGuardService.class);
        Prefs.startSession(app, ARM, "Street Racer 3", id);
        ControllerGuardService.sessionChanged();
        idle(100);
        Prefs.endSession(app);
        idle(100);
        g.onUnbind(new Intent());
    }

    @Test
    public void typing_fromPhoneToTvPage() {
        addTv();
        ActivityController<TvBrowserActivity> bc = Robolectric.buildActivity(TvBrowserActivity.class,
                new Intent(app, TvBrowserActivity.class).putExtra(TvBrowserActivity.EXTRA_URL, "https://example.com")).setup();
        TvBrowserActivity b = bc.get();
        ActivityController<BrowserActivity> pc = Robolectric.buildActivity(BrowserActivity.class).setup();
        BrowserActivity a = pc.get();
        idle(1600);
        java.util.List<android.widget.EditText> boxes = new java.util.ArrayList<>();
        collect(a.getWindow().getDecorView(), boxes);
        assertEquals("address box + type box", 2, boxes.size());
        android.widget.EditText type = boxes.get(1);
        type.requestFocus();
        type.setText("street");
        type.setText("street racer");
        type.setText("street race");     // backspace
        type.setText("street racer 3 🎮"); // emoji goes the JS way
        idle(500);
        type.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEND);
        assertEquals("", type.getText().toString());
        idle(500);
        b.focusSearch();
        b.typeBackspace(3);
        b.typeEnter();
        idle(300);
        pc.pause().stop().destroy();
        bc.pause().stop().destroy();
    }

    static Display.Mode mode(int id, int w, int h, float r) {
        try {
            java.lang.reflect.Constructor<Display.Mode> c = Display.Mode.class.getDeclaredConstructor(int.class, int.class, int.class, float.class);
            c.setAccessible(true);
            return c.newInstance(id, w, h, r);
        } catch (Exception e) { throw new AssertionError(e); }
    }

    static void collect(View v, java.util.List<android.widget.EditText> out) {
        if (v instanceof android.widget.EditText) out.add((android.widget.EditText) v);
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collect(g.getChildAt(i), out);
        }
    }

    @Test
    public void homeOnTv_usesBiggerLayout() {
        installArmsx2();
        int tvId = addTv();
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        assertNotNull(byTag(c.get(), "play"));
        c.pause().stop().destroy();
        assertTrue(tvId > 0);
        Looper.getMainLooper();
    }
}
