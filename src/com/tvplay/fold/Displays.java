package com.tvplay.fold;

import android.content.Context;
import android.graphics.Point;
import android.hardware.display.DeviceProductInfo;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.view.Display;

import java.util.Locale;

/** Finds the TV among the phone's displays. With DeX (cable or Wireless DeX) the TV is its own display. */
final class Displays {
    private Displays() {}

    static Display findTv(Context c) {
        DisplayManager dm = c.getSystemService(DisplayManager.class);
        if (dm == null) return null;
        Display best = null;
        long bestScore = -1;
        for (Display d : dm.getDisplays()) {
            if (!looksLikeTv(d) || !takesApps(c, d)) continue;
            Display.Mode m = d.getMode();
            long area = (long) m.getPhysicalWidth() * m.getPhysicalHeight();
            long score = area + (((d.getFlags() & Display.FLAG_PRESENTATION) != 0) ? 100_000_000_000L : 0);
            if (score > bestScore) {
                bestScore = score;
                best = d;
            }
        }
        return best;
    }

    static Display byId(Context c, int id) {
        if (id < 0) return null;
        DisplayManager dm = c.getSystemService(DisplayManager.class);
        Display d = dm == null ? null : dm.getDisplay(id);
        return d != null && looksLikeTv(d) && takesApps(c, d) ? d : null;
    }

    /** Screens that turned out to only copy the phone (an app sent there landed on the phone instead). */
    private static final java.util.Set<Integer> mirrorOnly = java.util.Collections.synchronizedSet(new java.util.HashSet<Integer>());

    static void markMirrorOnly(int id) { if (id > 0) mirrorOnly.add(id); }

    static void clearMirrorOnly() { mirrorOnly.clear(); }

    /** Can apps actually be opened on this screen? A mirrored (Smart View) screen can't take its own apps. */
    static boolean takesApps(Context c, Display d) {
        // The HDMI cable screen is known to work; only wireless/virtual screens can be mirror-only.
        if (type(d) == TYPE_EXTERNAL) return true;
        if (mirrorOnly.contains(d.getDisplayId())) return false;
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                android.app.ActivityManager am = c.getSystemService(android.app.ActivityManager.class);
                android.content.Intent probe = new android.content.Intent(c, MainActivity.class);
                if (am != null && !am.isActivityStartAllowedOnDisplay(c, d.getDisplayId(), probe)) return false;
            } catch (RuntimeException ignored) {
                // can't tell: assume yes and let the launch itself find out
            }
        }
        return true;
    }

    /** The session's TV, or whatever TV is connected now (the id can change after a replug). */
    static Display sessionTv(Context c, Prefs.Session s) {
        Display d = s == null ? null : byId(c, s.displayId);
        return d != null ? d : findTv(c);
    }

    // Display.getType() values (hidden API, read defensively).
    private static final int TYPE_INTERNAL = 1, TYPE_EXTERNAL = 2, TYPE_WIFI = 3;

    static int type(Display d) {
        try {
            Object t = Display.class.getMethod("getType").invoke(d);
            return t instanceof Integer ? (Integer) t : -1;
        } catch (Throwable e) {
            return -1;
        }
    }

    static boolean looksLikeTv(Display d) {
        if (d == null || !d.isValid()) return false;
        if (d.getDisplayId() == Display.DEFAULT_DISPLAY) return false;
        int f = d.getFlags();
        if ((f & Display.FLAG_PRIVATE) != 0) return false;
        int type = type(d);
        String n = d.getName() == null ? "" : d.getName().toLowerCase(Locale.ROOT);
        if (type == TYPE_INTERNAL) return false;            // e.g. a Fold's other built-in screen
        if (type == TYPE_EXTERNAL || type == TYPE_WIFI) return true; // HDMI hub, Wireless DeX / Miracast
        // Screen recording, "cast one app" and mirroring capture screens are virtual: never a TV,
        // unless the system marks them as a real second screen (Samsung's DeX screen).
        if (type == TYPE_VIRTUAL) {
            return (n.contains("dex") || n.contains("desktop")) && !looksLikeCapture(n);
        }
        if (looksLikeCapture(n)) return false;
        if ((f & Display.FLAG_PRESENTATION) != 0) return true;
        return n.contains("hdmi") || n.contains("dex") || n.contains("external") || n.contains("monitor");
    }

    private static final int TYPE_VIRTUAL = 5;

    private static boolean looksLikeCapture(String n) {
        return n.contains("record") || n.contains("projection") || n.contains("capture") || n.contains("mirror")
                || n.contains("smart view") || n.contains("cast") || n.contains("virtual");
    }

    /**
     * Is the phone being mirrored to a TV (Smart View / "cast app or whole screen") without a separate
     * TV screen? Then the TV only copies the phone, and nothing can play there in the background.
     */
    static boolean mirroring(Context c) {
        if (findTv(c) != null) return false;
        DisplayManager dm = c.getSystemService(DisplayManager.class);
        if (dm != null) {
            for (Display d : dm.getDisplays()) {
                if (d.getDisplayId() == Display.DEFAULT_DISPLAY || !d.isValid()) continue;
                int t = type(d);
                String n = d.getName() == null ? "" : d.getName().toLowerCase(Locale.ROOT);
                if (t == TYPE_EXTERNAL) continue; // HDMI mirror mode is handled separately (black bars, not casting)
                if (mirrorOnly.contains(d.getDisplayId()) || t == TYPE_WIFI) return true;
                if (t != TYPE_INTERNAL && looksLikeCapture(n) && (n.contains("smart view") || n.contains("mirror") || n.contains("cast"))) return true;
            }
        }
        // "Cast an app or whole screen" (Android 14+) shows no display to apps, but it is a selected video route.
        try {
            android.media.MediaRouter mr = c.getSystemService(android.media.MediaRouter.class);
            if (mr != null) {
                android.media.MediaRouter.RouteInfo r = mr.getSelectedRoute(android.media.MediaRouter.ROUTE_TYPE_LIVE_VIDEO);
                if (r != null && r != mr.getDefaultRoute()
                        && (r.getSupportedTypes() & android.media.MediaRouter.ROUTE_TYPE_LIVE_VIDEO) != 0) return true;
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    static String name(Display d) {
        String n = null;
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                DeviceProductInfo info = d.getDeviceProductInfo();
                if (info != null && info.getName() != null && !info.getName().trim().isEmpty()) n = info.getName().trim();
            } catch (Throwable ignored) {
            }
        }
        if (n == null) n = d.getName();
        if (n == null || n.trim().isEmpty()) n = "TV";
        return n;
    }

    static String describe(Display d) {
        Display.Mode m = d.getMode();
        int w = m.getPhysicalWidth(), h = m.getPhysicalHeight();
        String res = w + "×" + h;
        if (h >= 2100) res = "4K (" + res + ")";
        else if (h >= 1440 && h < 2100) res = "1440p (" + res + ")";
        else if (h >= 1080) res = "1080p (" + res + ")";
        return res + " · " + Math.round(m.getRefreshRate()) + " Hz";
    }

    /** Size of the TV in its own pixels, used for full-screen launch bounds. */
    @SuppressWarnings("deprecation")
    static Point size(Context c, Display d) {
        try {
            Point p = new Point();
            d.getRealSize(p);
            if (p.x > 0 && p.y > 0) return p;
        } catch (Throwable ignored) {
        }
        try {
            Context dc = c.createDisplayContext(d);
            android.view.WindowManager wm = dc.getSystemService(android.view.WindowManager.class);
            android.graphics.Rect b = wm.getMaximumWindowMetrics().getBounds();
            if (b.width() > 0 && b.height() > 0) return new Point(b.width(), b.height());
        } catch (Throwable ignored) {
        }
        Display.Mode m = d.getMode();
        return new Point(m.getPhysicalWidth(), m.getPhysicalHeight());
    }

    /** The display an activity's window is on, without ever throwing. */
    static Display displayOf(android.app.Activity a) {
        try {
            Display d = a.getDisplay();
            if (d != null) return d;
        } catch (Throwable ignored) {
        }
        try {
            Display d = a.getWindow().getDecorView().getDisplay();
            if (d != null) return d;
        } catch (Throwable ignored) {
        }
        try {
            @SuppressWarnings("deprecation") Display d = a.getWindowManager().getDefaultDisplay(); // the activity's own screen
            return d;
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** True when this activity's window is on the TV rather than the phone. */
    static boolean isOnTv(android.app.Activity a) {
        Display d = displayOf(a);
        return d != null && d.getDisplayId() != Display.DEFAULT_DISPLAY;
    }
}
