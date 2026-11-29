package com.tvplay.fold;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Point;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.view.Display;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** Starts games and apps on the TV, and puts the controller back on them when it wanders off. */
final class GameLauncher {
    private GameLauncher() {}

    static final String[] ARMSX2 = {"come.nanodata.armsx2", "com.armsx2", "com.armsx2.nightly"};
    static final String[] AETHER = {"xyz.aethersx2.android"};
    static final String[] PPSSPP = {"org.ppsspp.ppssppgold", "org.ppsspp.ppsspp"};

    static final int K_GENERIC = 0, K_ARMSX2 = 1, K_AETHER = 2, K_PPSSPP = 3;

    /** Apps worth offering on the TV when they are installed. */
    static final String[][] KNOWN = {
            {"come.nanodata.armsx2", "ARMSX2"}, {"com.armsx2", "ARMSX2 (GitHub)"}, {"com.armsx2.nightly", "ARMSX2 Nightly"},
            {"xyz.aethersx2.android", "NetherSX2"},
            {"org.ppsspp.ppssppgold", "PPSSPP Gold"}, {"org.ppsspp.ppsspp", "PPSSPP"},
            {"com.retroarch.aarch64", "RetroArch"}, {"com.retroarch", "RetroArch"},
            {"org.dolphinemu.dolphinemu", "Dolphin"}, {"com.github.stenzek.duckstation", "DuckStation"},
            {"com.swordfish.lemuroid", "Lemuroid"}, {"com.limelight", "Moonlight"},
            {"com.valvesoftware.steamlink", "Steam Link"}, {"com.playstation.remoteplay", "PS Remote Play"},
            {"com.gamepass", "Xbox Game Pass"}, {"com.nvidia.geforcenow", "GeForce NOW"},
    };

    static int kind(String pkg) {
        for (String p : ARMSX2) if (p.equals(pkg)) return K_ARMSX2;
        for (String p : AETHER) if (p.equals(pkg)) return K_AETHER;
        for (String p : PPSSPP) if (p.equals(pkg)) return K_PPSSPP;
        return K_GENERIC;
    }

    static boolean installed(Context c, String pkg) {
        if (pkg == null) return false;
        try {
            ApplicationInfo ai = c.getPackageManager().getApplicationInfo(pkg, 0);
            return ai.enabled;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    static String firstInstalled(Context c, String[] pkgs) {
        for (String p : pkgs) if (installed(c, p)) return p;
        return null;
    }

    static String label(Context c, String pkg) {
        for (String[] k : KNOWN) if (k[0].equals(pkg)) return k[1];
        try {
            PackageManager pm = c.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Throwable t) {
            return pkg;
        }
    }

    /** Installed emulators that we know how to hand a game file to. */
    static List<String> fileEmulators(Context c) {
        List<String> out = new ArrayList<>();
        for (String[] group : new String[][]{ARMSX2, AETHER, PPSSPP}) {
            for (String p : group) if (installed(c, p)) out.add(p);
        }
        return out;
    }

    /** Installed known apps plus the ones the user added, without duplicates. */
    static List<String> tvApps(Context c) {
        List<String> out = new ArrayList<>();
        for (String[] k : KNOWN) if (installed(c, k[0]) && !out.contains(k[0])) out.add(k[0]);
        for (String p : Prefs.extraApps(c)) if (installed(c, p) && !out.contains(p)) out.add(p);
        return out;
    }

    // ------------------------------------------------------------------ intents

    static Intent appIntent(Context c, String pkg) {
        Intent i = c.getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) return null;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        return i;
    }

    private static boolean hasActivity(Context c, String pkg, String cls) {
        try {
            c.getPackageManager().getActivityInfo(new ComponentName(pkg, cls), 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /** ARMSX2's game-booting activity. Same class name in the Play, GitHub and nightly builds. */
    static String armsx2Main(Context c, String pkg) {
        if (hasActivity(c, pkg, "com.armsx2.Main")) return "com.armsx2.Main";
        if (hasActivity(c, pkg, "com.armsx2.MainActivity")) return "com.armsx2.MainActivity";
        Intent probe = new Intent(Intent.ACTION_VIEW, Uri.parse("content://probe/game.iso")).setPackage(pkg);
        List<ResolveInfo> r = c.getPackageManager().queryIntentActivities(probe, 0);
        for (ResolveInfo ri : r) {
            if (ri.activityInfo != null && !ri.activityInfo.name.endsWith("BootSplashActivity")) return ri.activityInfo.name;
        }
        return r.isEmpty() ? null : r.get(0).activityInfo.name;
    }

    /** The intent that boots [g] straight into the game. */
    static Intent gameIntent(Context c, Prefs.Game g) {
        Uri u = Uri.parse(g.uri);
        boolean content = "content".equals(u.getScheme());
        int grant = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;
        switch (kind(g.pkg)) {
            case K_ARMSX2: {
                String cls = armsx2Main(c, g.pkg);
                if (cls == null) return appIntent(c, g.pkg);
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setComponent(new ComponentName(g.pkg, cls));
                if (content && g.owned) {
                    // Our own pick: hand ARMSX2 the file and let it keep access.
                    i.setData(u);
                    i.addFlags(grant);
                } else {
                    // ARMSX2's own library entry (it already has access) or a plain path.
                    String arg = "file".equals(u.getScheme()) && u.getPath() != null ? u.getPath() : g.uri;
                    i.putExtra("path", arg);
                }
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                return i;
            }
            case K_AETHER: {
                String cls = "xyz.aethersx2.android.EmulationActivity";
                if (!hasActivity(c, g.pkg, cls)) return appIntent(c, g.pkg);
                Intent i = new Intent(Intent.ACTION_MAIN);
                i.setComponent(new ComponentName(g.pkg, cls));
                i.putExtra("bootPath", g.uri);
                if (content && g.owned) {
                    i.setClipData(ClipData.newRawUri("game", u));
                    i.addFlags(grant);
                }
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                return i;
            }
            case K_PPSSPP: {
                String cls = "org.ppsspp.ppsspp.PpssppActivity";
                if (!content || !hasActivity(c, g.pkg, cls)) return appIntent(c, g.pkg);
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setComponent(new ComponentName(g.pkg, cls));
                i.setDataAndType(u, "application/octet-stream");
                if (g.owned) i.addFlags(grant);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                return i;
            }
            default:
                return appIntent(c, g.pkg);
        }
    }

    // ------------------------------------------------------------------ launching

    static final int ON_TV = 0, ON_PHONE = 1, FAILED = 2;

    /** Window options that put an activity on the TV, full screen if we can. */
    static Bundle tvOptions(Context c, Display tv, boolean fullscreen) {
        ActivityOptions o = ActivityOptions.makeBasic();
        o.setLaunchDisplayId(tv.getDisplayId());
        if (fullscreen) {
            boolean asked = false;
            try {
                // WINDOWING_MODE_FULLSCREEN = 1. Hidden on some builds; then we fall back to TV-sized bounds.
                Method m = ActivityOptions.class.getMethod("setLaunchWindowingMode", int.class);
                m.invoke(o, 1);
                asked = true;
            } catch (Throwable ignored) {
            }
            if (!asked) {
                Point s = Displays.size(c, tv);
                o.setLaunchBounds(new Rect(0, 0, s.x, s.y));
            }
        }
        return o.toBundle();
    }

    /** Starts [i] on the TV. Falls back gracefully if the system refuses. */
    static int startOnTv(Context c, Intent i, Display tv, boolean fullscreen) {
        return startOnTv(c, i, tv, fullscreen, true);
    }

    /** With [phoneFallback] false, nothing opens on the phone if the TV refuses: returns FAILED instead. */
    static int startOnTv(Context c, Intent i, Display tv, boolean fullscreen, boolean phoneFallback) {
        if (i == null) return FAILED;
        boolean ours = i.getComponent() != null && c.getPackageName().equals(i.getComponent().getPackageName());
        if (tv != null && ours) i.putExtra(EXTRA_TARGET_DISPLAY, tv.getDisplayId());
        if (tv != null) {
            try {
                c.startActivity(i, tvOptions(c, tv, fullscreen));
                return ON_TV;
            } catch (ActivityNotFoundException e) {
                return FAILED;
            } catch (RuntimeException e) {
                // e.g. SecurityException from a display we may not use; try plainer options first.
            }
            if (fullscreen) {
                try {
                    c.startActivity(i, tvOptions(c, tv, false));
                    return ON_TV;
                } catch (RuntimeException ignored) {
                }
            }
            Displays.markMirrorOnly(tv.getDisplayId()); // this screen won't take apps: it only copies the phone
        }
        if (!phoneFallback) return FAILED;
        try {
            c.startActivity(i);
            return ON_PHONE;
        } catch (RuntimeException e) {
            return FAILED;
        }
    }

    static final String EXTRA_TARGET_DISPLAY = "com.tvplay.fold.TARGET_DISPLAY";

    /**
     * For TV Play's own TV screens: true if Android put this activity on the phone even though it was
     * sent to the TV (happens with screen mirroring). The caller should close it right away.
     */
    static boolean landedOnPhone(Activity a) {
        Intent i = a.getIntent();
        if (i == null || i.getIntExtra(EXTRA_TARGET_DISPLAY, -1) <= 0) return false;
        Display d = Displays.displayOf(a);
        boolean phone = d != null && d.getDisplayId() == Display.DEFAULT_DISPLAY;
        if (phone) Displays.markMirrorOnly(i.getIntExtra(EXTRA_TARGET_DISPLAY, -1));
        return phone;
    }

    /** Mirroring: there's no separate TV screen. Play here (the TV copies it) or switch to Wireless DeX. */
    static void mirrorPlayChoice(final Activity from, final Intent launch, final String title) {
        Ui.show(Ui.dialog(from).setTitle("The TV is copying your phone")
                .setMessage("You're casting with screen mirroring (Smart View asked “app or whole screen”), so there's no separate TV screen.\n\n"
                        + "• Play here: " + title + " opens on the phone and the TV copies it. Works, but you can't use other apps meanwhile and the picture has black bars.\n"
                        + "• Wireless DeX: the TV gets its own full screen and TV Play works like with the cable, phone free. Stop Smart View, swipe down twice, tap Wireless DeX, pick the TV and tap Start now.")
                .setPositiveButton("Play here", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        try { from.startActivity(launch); } catch (RuntimeException e) { Ui.toast(from, "Couldn't start " + title + "."); }
                    }
                })
                .setNeutralButton("Use Wireless DeX", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { Cast.open(from); }
                })
                .setNegativeButton("Cancel", null));
    }

    /**
     * Brings the session's game back to the front of the TV, which also moves the controller
     * back to it. Uses the app's normal launcher intent (no game file), exactly like tapping its
     * icon, so the running game is resumed rather than restarted.
     */
    static boolean refocus(Context c) {
        Prefs.Session s = Prefs.session(c);
        if (!s.active) return false;
        Display tv = Displays.sessionTv(c, s);
        if (tv == null) return false;
        Intent i = appIntent(c, s.pkg);
        if (i == null) return false;
        try {
            ActivityOptions o = ActivityOptions.makeBasic();
            o.setLaunchDisplayId(tv.getDisplayId());
            c.startActivity(i, o.toBundle());
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * The one-tap flow: black, awake phone screen + game full screen on the TV.
     * Without a separate TV screen (Mirror mode) the game simply opens on the phone.
     */
    private static long lastPlayAt;
    private static String lastPlayKey;

    static void play(Activity from, Intent launch, String pkg, String title) {
        play(from, launch, pkg, title, pkg);
    }

    /** Emulators and game streaming apps get the "game" treatment (black screen if switched on). */
    static boolean isGameApp(String pkg) {
        if (kind(pkg) != K_GENERIC) return true;
        String[] games = {"com.retroarch", "com.retroarch.aarch64", "org.dolphinemu.dolphinemu",
                "com.github.stenzek.duckstation", "com.swordfish.lemuroid", "com.limelight",
                "com.valvesoftware.steamlink", "com.playstation.remoteplay", "com.gamepass", "com.nvidia.geforcenow"};
        for (String g : games) if (g.equals(pkg)) return true;
        return false;
    }

    /** Should the phone stay free for other apps (no black screen) for this launch? */
    static boolean phoneFree(Context c, String pkg) {
        return !isGameApp(pkg) || !Prefs.blackScreen(c);
    }

    /**
     * [key] identifies the game/app. Fixes the "already open" misfires: a quick double tap is ignored,
     * and tapping the game that's already on the TV asks Resume or Restart instead of rebooting it.
     */
    static void play(final Activity from, final Intent launch, final String pkg, final String title, final String key) {
        if (launch == null) {
            Ui.toast(from, "Couldn't start " + title + ". Is it still installed?");
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        if (key.equals(lastPlayKey) && now - lastPlayAt < 2000) return;
        lastPlayAt = now;
        lastPlayKey = key;
        Prefs.Session s = Prefs.session(from);
        if (s.active && key.equals(s.key) && Displays.sessionTv(from, s) != null) {
            Ui.show(Ui.dialog(from).setTitle(title + " is already on the TV")
                    .setPositiveButton("Resume", new android.content.DialogInterface.OnClickListener() {
                        @Override public void onClick(android.content.DialogInterface d, int w) {
                            // Black screen first, then the game: whatever opens last gets the controller.
                            if (!phoneFree(from, pkg)) {
                                try { showBlackScreen(from, null, title, true); return; } catch (RuntimeException ignored) {}
                            }
                            refocus(from);
                        }
                    })
                    .setNegativeButton("Restart", new android.content.DialogInterface.OnClickListener() {
                        @Override public void onClick(android.content.DialogInterface d, int w) { reallyPlay(from, launch, pkg, title, key); }
                    })
                    .setNeutralButton("Cancel", null));
            return;
        }
        reallyPlay(from, launch, pkg, title, key);
    }

    static void resetDebounce() { lastPlayKey = null; lastPlayAt = 0; }

    static void showBlackScreen(Activity from, Intent launch, String title) { showBlackScreen(from, launch, title, false); }

    static void showBlackScreen(Activity from, Intent launch, String title, boolean refocusAfter) {
        Intent np = new Intent(from, NowPlayingActivity.class)
                .putExtra(NowPlayingActivity.EXTRA_TITLE, title)
                .putExtra(NowPlayingActivity.EXTRA_REFOCUS, refocusAfter)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (launch != null) np.putExtra(NowPlayingActivity.EXTRA_LAUNCH, launch);
        ActivityOptions o = ActivityOptions.makeBasic();
        o.setLaunchDisplayId(Display.DEFAULT_DISPLAY);
        from.startActivity(np, o.toBundle());
    }

    private static void reallyPlay(Activity from, Intent launch, String pkg, String title, String key) {
        Display tv = Displays.findTv(from);
        if (tv == null && Displays.mirroring(from)) {
            mirrorPlayChoice(from, launch, title);
            return;
        }
        if (tv == null) {
            try {
                from.startActivity(launch);
                Ui.toast(from, "No separate TV screen found, so it opened on the phone. For a full-screen TV picture, use DeX instead of Screen mirroring.");
            } catch (RuntimeException e) {
                Ui.toast(from, "Couldn't start " + title + ".");
            }
            return;
        }
        Prefs.startSession(from, pkg, title, tv.getDisplayId(), key);
        TvPlayService.start(from);
        if (!phoneFree(from, pkg)) {
            try {
                showBlackScreen(from, launch, title);
                return;
            } catch (RuntimeException ignored) {
                // fall through and start the game directly
            }
        }
        int r = startOnTv(from, launch, tv, Prefs.fullscreenOnTv(from));
        if (r != ON_TV) Prefs.endSession(from);
        if (r == FAILED) Ui.toast(from, "Couldn't start " + title + ".");
        if (r == ON_TV) {
            Ui.toast(from, title + " is on the TV. Your phone is free: press Home and use any app. TV Play keeps running.");
            // If it was already open on the phone, make sure it really moved over and holds the controller.
            final Activity a = from;
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() { if (!a.isFinishing() && a.hasWindowFocus()) refocus(a); }
            }, 1500);
        }
    }

    static void openStore(Activity a, String pkg) {
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + pkg)));
        } catch (RuntimeException e) {
            try {
                a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=" + pkg)));
            } catch (RuntimeException ignored) {
                Ui.toast(a, "Couldn't open the Play Store.");
            }
        }
    }
}
