package com.tvplay.fold;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.view.accessibility.AccessibilityManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.List;
import java.util.Locale;

/** Facts about this phone that change what advice we give. */
final class Device {
    private Device() {}

    static boolean isSamsung() {
        return "samsung".equalsIgnoreCase(Build.MANUFACTURER);
    }

    private static int oneUi = Integer.MIN_VALUE;

    /** One UI version as Samsung encodes it, e.g. 80500 = One UI 8.5. -1 if unknown. */
    static int oneUiVersion() {
        if (oneUi != Integer.MIN_VALUE) return oneUi;
        int v = -1;
        String s = sysprop("ro.build.version.oneui");
        if (s != null) {
            try { v = Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) {}
        }
        oneUi = v;
        return v;
    }

    static String oneUiLabel() {
        int v = oneUiVersion();
        if (v <= 0) return isSamsung() ? "One UI (unknown version)" : Build.MANUFACTURER + " Android " + Build.VERSION.RELEASE;
        int major = v / 10000, minor = (v / 100) % 100;
        return "One UI " + major + (minor > 0 ? "." + minor : "");
    }

    /**
     * One UI 8.0's new DeX stops reading controller sticks and D-pad once the phone screen
     * turns off. Samsung fixed it in One UI 8.5. Unknown versions on Android 16 count as maybe.
     */
    static boolean hasDexScreenOffBug() {
        int v = oneUiVersion();
        if (v > 0) return v >= 80000 && v < 80500;
        return isSamsung() && Build.VERSION.SDK_INT == 36;
    }

    private static String sysprop(String key) {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            Object r = c.getMethod("get", String.class).invoke(null, key);
            if (r instanceof String && !((String) r).isEmpty()) return (String) r;
        } catch (Throwable ignored) {
        }
        Process p = null;
        try {
            p = new ProcessBuilder("getprop", key).redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line = br.readLine();
            return line == null || line.trim().isEmpty() ? null : line.trim();
        } catch (Throwable t) {
            return null;
        } finally {
            if (p != null) p.destroy();
        }
    }

    static boolean guardEnabled(Context c) {
        try {
            AccessibilityManager am = c.getSystemService(AccessibilityManager.class);
            if (am == null) return false;
            List<AccessibilityServiceInfo> list = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
            ComponentName me = new ComponentName(c, ControllerGuardService.class);
            for (AccessibilityServiceInfo i : list) {
                if (i.getResolveInfo() != null && i.getResolveInfo().serviceInfo != null) {
                    ComponentName cn = new ComponentName(i.getResolveInfo().serviceInfo.packageName,
                            i.getResolveInfo().serviceInfo.name);
                    if (cn.equals(me)) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** This app's version name (from the manifest), e.g. "2.5". */
    static String appVersion(android.content.Context c) {
        try {
            String v = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            return v == null ? "?" : v;
        } catch (Exception e) {
            return "?";
        }
    }

    static String model() {
        String m = Build.MODEL == null ? "" : Build.MODEL;
        String u = m.toUpperCase(Locale.ROOT);
        // Friendlier names for Samsung's foldables (model numbers look like SM-F9xx / SM-F7xx).
        if (u.startsWith("SM-F9")) return "Galaxy Z Fold (" + m + ")";
        if (u.startsWith("SM-F7")) return "Galaxy Z Flip (" + m + ")";
        return m;
    }
}
