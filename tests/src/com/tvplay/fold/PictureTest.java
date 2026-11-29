package com.tvplay.fold;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowDisplayManager;
import org.robolectric.shadows.ShadowLooper;

import java.io.FileOutputStream;
import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w960dp-h540dp-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class PictureTest {
    /** Screenshots go here (set -Dtvplay.pics=... to change). */
    static final String PICS = mkdirs(System.getProperty("tvplay.pics", "build/pics")) + "/";

    static String mkdirs(String d) { new java.io.File(d).mkdirs(); return d; }

    static void save(View v, String name) throws Exception {
        Bitmap b = Bitmap.createBitmap(v.getWidth(), v.getHeight(), Bitmap.Config.ARGB_8888);
        v.draw(new Canvas(b));
        try (FileOutputStream o = new FileOutputStream(PICS + name + ".png")) { b.compress(Bitmap.CompressFormat.PNG, 100, o); }
    }

    @Test
    public void renderAllPatterns() throws Exception {
        Prefs.sp(RuntimeEnvironment.getApplication()).edit().clear().putInt("o.inset", 3).commit();
        ActivityController<PictureCheckActivity> c = Robolectric.buildActivity(PictureCheckActivity.class).setup().visible();
        PictureCheckActivity a = c.get();
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS);
        View v = a.getWindow().getDecorView();
        assertTrue("1080p window: " + v.getWidth() + "x" + v.getHeight(), v.getWidth() >= 1900 && v.getHeight() >= 1000);
        for (int i = 0; i < PictureCheckActivity.NAMES.length; i++) {
            a.setPattern(i);
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS);
            save(v, "p" + i);
        }
        a.setPattern(0);
        a.toggleInfo();
        save(v, "p0_noinfo");
        c.pause().stop().destroy();
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    public void phoneRemote() throws Exception {
        int id = ShadowDisplayManager.addDisplay("w960dp-h540dp-xhdpi");
        android.view.Display d = RuntimeEnvironment.getApplication().getSystemService(android.hardware.display.DisplayManager.class).getDisplay(id);
        shadowOf(d).setFlags(android.view.Display.FLAG_PRESENTATION);
        Prefs.sp(RuntimeEnvironment.getApplication()).edit().clear().putBoolean("d.notifask", true).commit();
        ActivityController<MainActivity> mc = Robolectric.buildActivity(MainActivity.class).setup().visible();
        MainActivity m = mc.get();
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        m.getWindow().getDecorView().findViewWithTag("tool:pic").performClick();
        Intent started = shadowOf(m).getNextStartedActivity();
        assertEquals(PictureCheckActivity.class.getName(), started.getComponent().getClassName());
        assertTrue("sent to the TV", started.getIntExtra(GameLauncher.EXTRA_TARGET_DISPLAY, -1) > 0);
        started.removeExtra(GameLauncher.EXTRA_TARGET_DISPLAY); // Robolectric can't really put it on the TV
        ActivityController<PictureCheckActivity> pc = Robolectric.buildActivity(PictureCheckActivity.class, started).setup();
        ShadowLooper.idleMainLooper(1000, TimeUnit.MILLISECONDS);
        AlertDialog dlg = (AlertDialog) ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(dlg.isShowing());
        View root = dlg.getWindow().getDecorView();
        click(root, "Next ▶");
        assertEquals(1, pc.get().pattern());
        click(root, "◀ Prev");
        click(root, "◀ Prev");
        assertEquals(PictureCheckActivity.NAMES.length - 1, pc.get().pattern());
        click(root, "Text");
        assertFalse(pc.get().infoShown());
        click(root, "+ More");
        click(root, "+ More");
        assertEquals(2, Prefs.tvInset(m));
        ShadowLooper.idleMainLooper(900, TimeUnit.MILLISECONDS);
        save(root, "remote");
        click(root, "✕ Close on TV");
        assertTrue(pc.get().isFinishing());
        mc.pause().stop().destroy();
    }

    static void click(View v, String label) {
        View b = find(v, label);
        assertNotNull(label, b);
        b.performClick();
    }

    static View find(View v, String label) {
        if (v instanceof TextView && label.contentEquals(((TextView) v).getText())) return v;
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) {
            View f = find(((ViewGroup) v).getChildAt(i), label);
            if (f != null) return f;
        }
        return null;
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    public void gamesAndAppsTogether() throws Exception {
        android.app.Application app = RuntimeEnvironment.getApplication();
        Prefs.sp(app).edit().clear().putBoolean("d.notifask", true).commit();
        for (String[] a : new String[][]{{"xyz.aethersx2.android", "ARMSX2"}, {"com.example.rhythm", "Rhythm Game"}}) {
            org.robolectric.shadows.ShadowPackageManager spm = shadowOf(app.getPackageManager());
            android.content.pm.PackageInfo pi = new android.content.pm.PackageInfo();
            pi.packageName = a[0];
            pi.applicationInfo = new android.content.pm.ApplicationInfo();
            pi.applicationInfo.packageName = a[0];
            pi.applicationInfo.enabled = true;
            pi.applicationInfo.nonLocalizedLabel = a[1];
            spm.installPackage(pi);
            android.content.ComponentName main = new android.content.ComponentName(a[0], a[0] + ".Main");
            spm.addActivityIfNotPresent(main);
            android.content.IntentFilter f = new android.content.IntentFilter(Intent.ACTION_MAIN);
            f.addCategory(Intent.CATEGORY_LAUNCHER);
            spm.addIntentFilterForActivity(main, f);
            Prefs.addExtraApp(app, a[0]);
        }
        ActivityController<MainActivity> mc = Robolectric.buildActivity(MainActivity.class).setup().visible();
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        View root = mc.get().getWindow().getDecorView();
        View addGame = root.findViewWithTag("addgame"), addApp = root.findViewWithTag("app:+");
        assertNotNull(addGame);
        assertNotNull(addApp);
        assertEquals("both Add buttons on one row", addGame.getParent(), addApp.getParent());
        View row = (View) addGame.getParent();
        android.view.ViewGroup content = (android.view.ViewGroup) row.getParent();
        View apps = root.findViewWithTag("app:com.example.rhythm");
        assertNotNull("apps in the same list", apps);
        assertNull("no separate apps section", findText(content, "Apps on the TV (any app)"));
        // Draw the combined section.
        Bitmap full = Bitmap.createBitmap(content.getWidth(), content.getHeight(), Bitmap.Config.ARGB_8888);
        content.draw(new Canvas(full));
        int idx = content.indexOfChild(row);
        int top = content.getChildAt(idx - 2).getTop() - 10;
        View grid = content.getChildAt(idx + 1);
        int bottom = Math.min(full.getHeight(), grid.getBottom() + 20);
        Bitmap crop = Bitmap.createBitmap(full, 0, Math.max(0, top), full.getWidth(), bottom - Math.max(0, top));
        try (FileOutputStream o = new FileOutputStream(PICS + "games_apps.png")) { crop.compress(Bitmap.CompressFormat.PNG, 100, o); }
        mc.pause().stop().destroy();
    }

    static View findText(View v, String text) {
        if (v instanceof android.widget.TextView && text.contentEquals(((android.widget.TextView) v).getText())) return v;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) { View f = findText(g.getChildAt(i), text); if (f != null) return f; }
        }
        return null;
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    public void addedAppShowsUpAndOpensOnTv() throws Exception {
        android.app.Application app = RuntimeEnvironment.getApplication();
        Prefs.sp(app).edit().clear().putBoolean("d.notifask", true).commit();
        String[][] apps = {{"xyz.aethersx2.android", "ARMSX2"}, {"com.example.rhythm", "Rhythm Game"}, {"com.example.newgame", "New Game"}};
        for (String[] a : apps) {
            org.robolectric.shadows.ShadowPackageManager spm = shadowOf(app.getPackageManager());
            android.content.pm.PackageInfo pi = new android.content.pm.PackageInfo();
            pi.packageName = a[0];
            pi.applicationInfo = new android.content.pm.ApplicationInfo();
            pi.applicationInfo.packageName = a[0];
            pi.applicationInfo.enabled = true;
            pi.applicationInfo.nonLocalizedLabel = a[1];
            spm.installPackage(pi);
            android.content.ComponentName main = new android.content.ComponentName(a[0], a[0] + ".Main");
            spm.addActivityIfNotPresent(main);
            android.content.IntentFilter f = new android.content.IntentFilter(Intent.ACTION_MAIN);
            f.addCategory(Intent.CATEGORY_LAUNCHER);
            spm.addIntentFilterForActivity(main, f);
        }
        Prefs.addExtraApp(app, "com.example.rhythm");
        int id = ShadowDisplayManager.addDisplay("w960dp-h540dp-xhdpi");
        android.view.Display d = app.getSystemService(android.hardware.display.DisplayManager.class).getDisplay(id);
        shadowOf(d).setFlags(android.view.Display.FLAG_PRESENTATION);
        shadowOf(d).setName("HDMI Screen");
        ActivityController<MainActivity> mc = Robolectric.buildActivity(MainActivity.class).setup().visible();
        MainActivity m = mc.get();
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        m.getWindow().getDecorView().findViewWithTag("app:+").performClick();
        ShadowLooper.idleMainLooper();
        android.app.Dialog dl = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        android.widget.ListView list = (android.widget.ListView) dl.findViewById(android.R.id.content).findViewWithTag("app:list");
        int pos = -1;
        for (int i = 0; i < list.getAdapter().getCount(); i++) if (String.valueOf(list.getAdapter().getItem(i)).contains("New Game")) pos = i;
        assertTrue(pos >= 0);
        list.performItemClick(null, pos, 0);
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        View tile = m.getWindow().getDecorView().findViewWithTag("app:com.example.newgame");
        assertNotNull("new app shows up in Games & apps", tile);
        assertTrue("full-size tile, not a squashed line: " + tile.getHeight(), tile.getHeight() >= tile.getMinimumHeight() && tile.getHeight() > 200);
        android.graphics.Rect r = new android.graphics.Rect();
        assertTrue("scrolled into view", tile.getGlobalVisibleRect(r) && r.height() >= tile.getHeight() / 2);
        save(m.getWindow().getDecorView(), "added_app");
        tile.performClick();
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        Intent launched = null;
        for (Intent i; (i = shadowOf(m).getNextStartedActivity()) != null; ) {
            if (i.getComponent() != null && "com.example.newgame".equals(i.getComponent().getPackageName())) launched = i;
            if (i.getPackage() != null && "com.example.newgame".equals(i.getPackage())) launched = i;
        }
        assertNotNull("opens like the other apps", launched);
        assertTrue(Prefs.session(app).active);
        mc.pause().stop().destroy();
        ShadowDisplayManager.removeDisplay(id);
    }
}
