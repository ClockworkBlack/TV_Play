package com.tvplay.fold;

import android.app.Activity;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;

/**
 * Helps you find the TV TV Play casts to in Google's Google Home app, where the TV's own
 * "Let others control your cast media" setting lives. TV Play can't change that setting itself
 * (only Google Home can), so this names the exact TV, opens Google Home and shows the steps.
 *
 * Every cast TV Play starts, a video from a page or YouTube, is an ordinary Google Cast session on
 * the TV, so Google Home sees it like any other cast.
 */
final class GoogleHome {
    static final String PACKAGE = "com.google.android.apps.chromecast.app";
    static final String HINT_PREF = "gh.hinted";

    private GoogleHome() {}

    /** The steps, naming [tv] (the TV's name as Google Home shows it). */
    static String steps(String tv) {
        String name = tv == null || tv.trim().isEmpty() ? "your TV" : "“" + tv.trim() + "”";
        return "Google Home shows every Chromecast TV on your Wi-Fi, and any cast TV Play starts (videos and YouTube) "
                + "appears on " + name + " in Google Home like any other cast.\n\n"
                + "To stop other phones from seeing or controlling your casts:\n"
                + "1. Keep this phone on the same Wi-Fi as the TV, and turn the TV on.\n"
                + "2. Open Google Home and tap Devices (or Home → All devices).\n"
                + "3. Touch and hold the tile named " + name + ".\n"
                + "4. Tap Settings (gear) → Recognition & sharing.\n"
                + "5. Turn off “Let others control your cast media”.\n\n"
                + "TV not listed? In Google Home tap + Add → Device → New device (or the TV's “Set up” or "
                + "“Link TV” banner) and follow the steps; the TV shows a code to match. If the TV still doesn't "
                + "appear, update the TV's software from its own settings menu, then restart the TV.\n\n"
                + "Names can be different: the name above is the one the TV announces on your Wi-Fi, which is the one Google Home uses.";
    }

    /** Name of the TV to show: the one casting now, else the last one used, else null. */
    static String currentTv(Activity a) {
        Chromecast.Session s = Chromecast.session();
        if (s != null && !s.isClosed()) return s.device.name;
        Chromecast.Device d = Chromecast.lastDevice(a);
        return d == null ? null : d.name;
    }

    /** Shows the steps with a button that opens (or installs) Google Home. */
    static void show(final Activity a) {
        if (a.isFinishing()) return;
        Ui.show(Ui.dialog(a).setTitle("Find your TV in Google Home")
                .setMessage(steps(currentTv(a)))
                .setPositiveButton(installed(a) ? "Open Google Home" : "Get Google Home", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { open(a); }
                })
                .setNegativeButton("Close", null));
    }

    /** Shown once, the first time you cast, so the setting is easy to find. */
    static void hintOnce(Activity a) {
        if (Prefs.sp(a).getBoolean(HINT_PREF, false)) return;
        // Only on a phone screen that stays open: a page that closes after casting, or a page on the TV, waits
        // for the next screen (main screen or browser remote shows it while the cast plays).
        if (a.isFinishing() || a.isDestroyed() || !onPhone(a)) return;
        Prefs.sp(a).edit().putBoolean(HINT_PREF, true).apply();
        show(a);
    }

    /** Shows the tip once while something TV Play started is casting. */
    static void hintIfCasting(Activity a) {
        Chromecast.Session s = Chromecast.session();
        if (s != null && !s.isClosed() && s.device.cast()) hintOnce(a);
    }

    private static boolean onPhone(Activity a) {
        android.view.Display d = a.getWindowManager().getDefaultDisplay();
        return d == null || d.getDisplayId() == android.view.Display.DEFAULT_DISPLAY;
    }

    static boolean installed(Activity a) {
        return a.getPackageManager().getLaunchIntentForPackage(PACKAGE) != null;
    }

    /** Opens Google Home, or its Play Store page when it isn't installed. True if Google Home itself opened. */
    static boolean open(Activity a) {
        Intent home = a.getPackageManager().getLaunchIntentForPackage(PACKAGE);
        if (home != null && AudioCheck.start(a, home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) return true;
        Intent store = new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + PACKAGE));
        if (!AudioCheck.start(a, store.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) {
            AudioCheck.start(a, new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=" + PACKAGE)));
        }
        return false;
    }
}
