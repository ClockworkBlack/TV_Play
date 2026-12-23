package com.tvplay.fold;

import android.app.Activity;
import android.content.Context;
import android.content.DialogInterface;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.WebStorage;
import android.webkit.WebViewDatabase;

import java.io.File;

/** "Privacy & data": what TV Play keeps, and a way to clear it (OWASP MASVS-PRIVACY-3/-4). */
final class PrivacyTools {
    private PrivacyTools() {}

    static final String SUMMARY =
            "What TV Play keeps, only on this phone:\n"
            + "• Your settings, games and apps on the TV list.\n"
            + "• TV Play's log (last ~600 lines: what channels, servers and casting did, and errors; links without their "
            + "?query part). Only you can copy or share it (Tools → Log).\n"
            + "• TV Browser: channels (saved pages), the last page, sites the ad blocker learned to block, and the usual browser data "
            + "(cookies and logins, site storage, cache).\n"
            + "• The last TV you cast to (its name and local address). Casts are sent to the TV as “TV Play”, "
            + "not the page's name.\n\n"
            + "What it doesn't do: no accounts, analytics, ads or trackers. Nothing is sent to the developer. "
            + "Settings are left out of cloud backups (a phone-to-phone transfer you start yourself can copy them).\n\n"
            + "Network: TV Play never goes online on its own. It only connects when you use a feature: pages you open "
            + "(with the system's Google Safe Browsing checks); Google Search, when what you type in the TV Browser isn't a web "
            + "address; looking for Chromecast and other smart TVs on your Wi-Fi and sending videos to the one you pick; telling YouTube's TV "
            + "service which video to play on your TV (when you use YouTube on the TV; it gets a random remote id that is new each "
            + "time TV Play starts, never one that stays with this phone); and the ad-blocking lists from GitHub when you tap "
            + "“Update block list” (without your phone's model or Android version).\n\n"
            + "TV Browser: third-party cookies are off unless you turn them on, so sites embedded in pages can't follow you "
            + "from site to site. A blocked pop-up's ad site is never contacted. While the phone is locked, a page on the TV "
            + "keeps playing but can't be used.\n\n"
            + "Apps: to offer them in “+ Add app”, TV Play can see which apps on this phone have an icon. That list stays on the phone.\n\n"
            + "Controller Guard (optional accessibility service): while a TV Play game is running, Android passes key presses "
            + "through it. It ignores everything except game-controller buttons, and only checks which app is in front. "
            + "It never reads your screen's text or what you type, and keeps nothing.";

    static void show(final Activity a) {
        Ui.show(Ui.dialog(a).setTitle("Privacy & data")
                .setMessage(SUMMARY)
                .setPositiveButton("Clear data…", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { clearDialog(a, null); }
                })
                .setNeutralButton("Google Home", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { GoogleHome.show(a); }
                })
                .setNegativeButton("Close", null));
    }

    /** [after] (may be null) runs once data was cleared, so an open screen can stop showing it. */
    static void clearDialog(final Activity a, final Runnable after) {
        final String[] items = {
                "Browsing data: cookies and logins, site storage, cache, history (including the last page)",
                "TV Browser lists: channels (saved pages), sites the ad blocker learned",
                "Last TV you cast to",
                "TV Play's log"};
        final boolean[] on = {true, false, false, false};
        Ui.show(Ui.dialog(a).setTitle("Clear data")
                .setMultiChoiceItems(items, on, new DialogInterface.OnMultiChoiceClickListener() {
                    @Override public void onClick(DialogInterface d, int i, boolean checked) { on[i] = checked; }
                })
                .setPositiveButton("Clear", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (on[0]) clearBrowsingData(a);
                        if (on[1]) forgetBrowserLists(a);
                        if (on[2]) forgetChromecast(a);
                        if (on[3]) TvLog.clear();
                        Ui.toast(a, on[0] || on[1] || on[2] || on[3] ? "Cleared" : "Nothing selected");
                        if (after != null) after.run();
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    /** Cookies (so you're signed out of sites), site storage, saved HTTP logins, location grants, cache, history. */
    static void clearBrowsingData(Context c) {
        // The last page you opened is history too (it fills the TV Browser's address box).
        Prefs.sp(c).edit().remove("o.url").apply();
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.removeAllCookies(null);
            cm.flush();
        } catch (Throwable ignored) {
        }
        try { WebStorage.getInstance().deleteAllData(); } catch (Throwable ignored) {}
        try { WebViewDatabase.getInstance(c).clearHttpAuthUsernamePassword(); } catch (Throwable ignored) {}
        try { GeolocationPermissions.getInstance().clearAll(); } catch (Throwable ignored) {}
        TvBrowserActivity b = TvBrowserActivity.current();
        if (b != null) b.clearCacheAndHistory();
        deleteContents(c.getCacheDir());
    }

    static void forgetBrowserLists(Context c) {
        Prefs.sp(c).edit().remove("pages").remove("o.url").remove("ch.srv").apply();
        AdBlock.clearLearned(c);
    }

    static void forgetChromecast(Context c) {
        TvHistory.clear(c);
        TestMemory.clear(c);
        Samples.clear(c);
        if (Chromecast.active()) Chromecast.stop();
        Prefs.sp(c).edit().remove("cc.last").remove("cc.host").remove("cc.port").remove("ch.target").remove("ch.cc.name").remove("ch.cc.host").remove("ch.cc.port").remove("cc.loc").remove("cc.dial").remove("ch.cc.loc").remove("ch.cc.dial").remove(GoogleHome.HINT_PREF)
                .remove(YouTubeCast.OLD_ID_PREF).apply();
    }

    private static void deleteContents(File dir) {
        File[] files = dir == null ? null : dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) deleteContents(f);
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }
}
