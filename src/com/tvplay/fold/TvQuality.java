package com.tvplay.fold;

import android.app.Activity;
import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.os.Build;
import android.view.Display;
import android.view.Window;
import android.view.WindowManager;

import java.util.Locale;

/**
 * Picks the best picture for whatever TV is connected and turns on the TV's low-lag Game Mode (ALLM)
 * when a game is on screen.
 *
 * - Wired HDMI: the TV's full resolution at 60 Hz (what PS2/PSP games and most video run at; avoids
 *   judder from odd refresh rates). If 60 Hz isn't offered at full resolution, the highest refresh there.
 * - Wireless (Wireless DeX / Smart View): 1080p at 60 Hz at most, because Wi-Fi can't carry more without
 *   stutter and lag.
 * - Game Mode / ALLM: requested while a game runs, so the TV skips its slow picture processing.
 */
final class TvQuality {
    private TvQuality() {}

    static boolean isWireless(Display d) {
        if (d == null) return false;
        int t = Displays.type(d);
        if (t == 3) return true; // TYPE_WIFI
        String n = d.getName() == null ? "" : d.getName().toLowerCase(Locale.ROOT);
        return n.contains("wireless") || n.contains("miracast");
    }

    /** The display mode we'd like the TV to use, or null to leave it alone. */
    static Display.Mode bestMode(Display d) {
        if (d == null) return null;
        Display.Mode[] modes = d.getSupportedModes();
        if (modes == null || modes.length == 0) return null;
        boolean wireless = isWireless(d);
        long maxArea = 0;
        for (Display.Mode m : modes) {
            long a = area(m);
            if (wireless && m.getPhysicalHeight() > 1080) continue;
            if (a > maxArea) maxArea = a;
        }
        if (maxArea == 0) return null;
        Display.Mode best = null;
        for (Display.Mode m : modes) {
            if (area(m) != maxArea) continue;
            if (best == null || score(m) > score(best)) best = m;
        }
        return best;
    }

    /** Prefer exactly ~60 Hz; otherwise the highest rate up to 60; otherwise the lowest above it. */
    private static float score(Display.Mode m) {
        float r = m.getRefreshRate();
        if (r >= 59f && r <= 60.5f) return 1000f;
        if (r < 59f) return 500f + r;
        return 400f - r;
    }

    private static long area(Display.Mode m) { return (long) m.getPhysicalWidth() * m.getPhysicalHeight(); }

    static String modeText(Display.Mode m) {
        if (m == null) return "—";
        int h = m.getPhysicalHeight();
        String res = h >= 2100 ? "4K" : h >= 1440 ? "1440p" : h >= 1080 ? "1080p" : h >= 720 ? "720p" : (m.getPhysicalWidth() + "×" + h);
        return res + " " + Math.round(m.getRefreshRate()) + " Hz";
    }

    static boolean gameModeSupported(Display d) {
        try { return d != null && d.isMinimalPostProcessingSupported(); } catch (Throwable t) { return false; }
    }

    /** Ask the TV for our best mode (and Game Mode when [game]) for this window. */
    static void apply(Window w, Display d, boolean game) {
        if (w == null || d == null || !Prefs.bestPicture(w.getContext())) return;
        try {
            WindowManager.LayoutParams lp = w.getAttributes();
            Display.Mode m = bestMode(d);
            if (m != null) lp.preferredDisplayModeId = m.getModeId();
            w.setAttributes(lp);
            w.setPreferMinimalPostProcessing(game && gameModeSupported(d));
        } catch (Throwable ignored) {
        }
    }

    static void apply(Activity a, boolean game) {
        Display d = Displays.displayOf(a);
        if (d != null && d.getDisplayId() != Display.DEFAULT_DISPLAY) apply(a.getWindow(), d, game);
    }

    static String hdrText(Display d) {
        try {
            Display.HdrCapabilities hc = d.getHdrCapabilities();
            int[] types = hc == null ? null : hc.getSupportedHdrTypes();
            if (types == null || types.length == 0) return "no HDR";
            StringBuilder sb = new StringBuilder();
            for (int t : types) {
                String n = t == Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION ? "Dolby Vision"
                        : t == Display.HdrCapabilities.HDR_TYPE_HDR10 ? "HDR10"
                        : t == Display.HdrCapabilities.HDR_TYPE_HLG ? "HLG"
                        : t == Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS ? "HDR10+" : null;
                if (n != null) { if (sb.length() > 0) sb.append(", "); sb.append(n); }
            }
            return sb.length() == 0 ? "no HDR" : sb.toString();
        } catch (Throwable t) {
            return "HDR unknown";
        }
    }

    /** "Stereo" / "5.1 surround" / "7.1 surround (Dolby Atmos)" for the TV's HDMI audio. */
    static String soundText(AudioDeviceInfo a) {
        if (a == null) return "no TV sound output";
        int max = 2;
        for (int c : a.getChannelCounts()) max = Math.max(max, c);
        StringBuilder extra = new StringBuilder();
        for (int e : a.getEncodings()) {
            String n = e == AudioFormat.ENCODING_E_AC3_JOC ? "Dolby Atmos"
                    : e == AudioFormat.ENCODING_E_AC3 ? "Dolby Digital Plus"
                    : e == AudioFormat.ENCODING_AC3 ? "Dolby Digital"
                    : e == AudioFormat.ENCODING_DTS || e == AudioFormat.ENCODING_DTS_HD ? "DTS" : null;
            if (n != null && extra.indexOf(n) < 0) { if (extra.length() > 0) extra.append(", "); extra.append(n); }
        }
        String ch = max >= 8 ? "7.1 surround" : max >= 6 ? "5.1 surround" : "stereo";
        return ch + (extra.length() > 0 ? " (" + extra + ")" : "");
    }

    /** One readable summary of the TV, what TV Play picks for it, and why. */
    static String summary(Context c, Display d) {
        if (d == null) return "No TV connected.";
        Display.Mode now = d.getMode(), best = bestMode(d);
        boolean wireless = isWireless(d);
        StringBuilder sb = new StringBuilder();
        sb.append(wireless ? "Connected wirelessly (Wireless DeX)\n" : "Connected by HDMI (USB-C hub)\n");
        sb.append("Right now: ").append(modeText(now)).append('\n');
        sb.append("Best for games & video: ").append(modeText(best));
        if (wireless) sb.append(" (capped for Wi-Fi so it stays smooth)");
        sb.append('\n');
        sb.append("Picture: ").append(hdrText(d)).append('\n');
        sb.append("TV Game Mode (auto low lag): ").append(gameModeSupported(d) ? "supported, turned on during games" : "not offered by this TV/connection; turn on Game Mode in the TV's menu").append('\n');
        sb.append("Sound: ").append(wireless ? "goes with the picture over Wi-Fi" : soundText(AudioCheck.first(c, AudioCheck.KIND_TV)));
        if (!Prefs.bestPicture(c)) sb.append("\n\nAuto picture is OFF (Tools), so TV Play isn't changing the TV's mode.");
        else if (!Device.guardEnabled(c)) sb.append("\n\nTV Play's own screens (browser, menu) use the best mode now. To also apply it and TV Game Mode while ARMSX2 or other apps run, turn on Controller Guard in Setup & fixes.");
        return sb.toString();
    }

    static boolean isRealMode(Display.Mode m) { return m != null && m.getRefreshRate() > 0; }

    static boolean sdk30() { return Build.VERSION.SDK_INT >= 30; }
}
