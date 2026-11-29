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
            + "• TV Browser: saved pages, the last page, sites the ad blocker learned to block, and the usual browser data "
            + "(cookies and logins, site storage, cache).\n"
            + "• The last Chromecast TV you used (its name and local address). Casts are sent to the TV as “TV Play”, "
            + "not the page's name.\n\n"
            + "What it doesn't do: no accounts, analytics, ads or trackers. Nothing is sent to the developer. "
            + "Settings are left out of cloud backups (a phone-to-phone transfer you start yourself can copy them).\n\n"
            + "Network: TV Play never goes online on its own. It only connects when you use a feature: pages you open "
            + "(with the system's Google Safe Browsing checks), looking for Chromecast TVs on your Wi-Fi and sending videos to "
            + "the one you pick, telling YouTube's TV service which video to play on your TV (when you use YouTube on the TV), "
            + "and the ad-blocking lists from GitHub when you tap “Update block list”.\n\n"
            + "Controller Guard (optional accessibility service) only sees game-controller buttons during a TV session "
            + "and which app is in front. It never reads your screen's text or what you type, and keeps nothing.";

    static void show(final Activity a) {
        Ui.show(Ui.dialog(a).setTitle("Privacy & data")
                .setMessage(SUMMARY)
                .setPositiveButton("Clear data…", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { clearDialog(a); }
                })
                .setNeutralButton("Google Home", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { GoogleHome.show(a); }
                })
                .setNegativeButton("Close", null));
    }

    static void clearDialog(final Activity a) {
        final String[] items = {
                "Browsing data: cookies and logins, site storage, cache, history",
                "TV Browser lists: saved pages, last page, sites the ad blocker learned",
                "Last Chromecast TV"};
        final boolean[] on = {true, false, false};
        Ui.show(Ui.dialog(a).setTitle("Clear data")
                .setMultiChoiceItems(items, on, new DialogInterface.OnMultiChoiceClickListener() {
                    @Override public void onClick(DialogInterface d, int i, boolean checked) { on[i] = checked; }
                })
                .setPositiveButton("Clear", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (on[0]) clearBrowsingData(a);
                        if (on[1]) forgetBrowserLists(a);
                        if (on[2]) forgetChromecast(a);
                        Ui.toast(a, on[0] || on[1] || on[2] ? "Cleared" : "Nothing selected");
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    /** Cookies (so you're signed out of sites), site storage, saved HTTP logins, location grants, cache, history. */
    static void clearBrowsingData(Context c) {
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
        Prefs.sp(c).edit().remove("pages").remove("o.url").apply();
        AdBlock.clearLearned(c);
    }

    static void forgetChromecast(Context c) {
        if (Chromecast.active()) Chromecast.stop();
        Prefs.sp(c).edit().remove("cc.last").remove("cc.host").remove("cc.port").remove(GoogleHome.HINT_PREF).apply();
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
