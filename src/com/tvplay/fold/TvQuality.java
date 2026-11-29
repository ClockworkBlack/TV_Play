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
 * - Smooth first: the sharpest resolution the TV offers at 60 Hz (or more). A hub or HDMI port that only carries 4K
 *   at 30 Hz gets 1080p 60 Hz instead, because 30 Hz halves the smoothness of games, scrolling and most video.
 * - Videos in the TV Browser: the TV switches to a rate that matches the video (24, 25, 50 Hz…) when it offers one
 *   at that resolution, so films don't judder; back to normal when the video stops.
 * - Wireless (Wireless DeX): 1080p at 60 Hz at most, because Wi-Fi can't carry more without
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
        Display.Mode smooth = sharpest(modes, wireless, true);
        return smooth != null ? smooth : sharpest(modes, wireless, false);
    }

    /** The sharpest mode ([smoothOnly]: among those at 59 Hz or more), the best refresh rate at that size. */
    private static Display.Mode sharpest(Display.Mode[] modes, boolean wireless, boolean smoothOnly) {
        long maxArea = 0;
        for (Display.Mode m : modes) {
            if (!usable(m, wireless, smoothOnly)) continue;
            maxArea = Math.max(maxArea, area(m));
        }
        if (maxArea == 0) return null;
        Display.Mode best = null;
        for (Display.Mode m : modes) {
            if (!usable(m, wireless, smoothOnly) || area(m) != maxArea) continue;
            if (best == null || score(m) > score(best)) best = m;
        }
        return best;
    }

    private static boolean usable(Display.Mode m, boolean wireless, boolean smoothOnly) {
        if (wireless && m.getPhysicalHeight() > 1080) return false;
        return !smoothOnly || m.getRefreshRate() >= 59f;
    }

    /** Prefer exactly ~60 Hz; otherwise the highest rate up to 60; otherwise the lowest above it. */
    private static float score(Display.Mode m) {
        float r = m.getRefreshRate();
        if (r >= 59f && r <= 60.5f) return 1000f;
        if (r < 59f) return 500f + r;
        return 400f - r;
    }

    /** Frame rates videos really use. A measured rate is snapped to the nearest one (within 3%), or ignored. */
    static final double[] VIDEO_RATES = {23.976, 24, 25, 29.97, 30, 47.952, 48, 50, 59.94, 60};

    static double snapFps(double fps) {
        double best = -1, err = 1;
        for (double r : VIDEO_RATES) {
            double e = Math.abs(fps - r) / r;
            if (e < err) { err = e; best = r; }
        }
        return err <= 0.03 ? best : -1;
    }

    /** Does a [refresh] Hz screen show [fps] video without judder (every frame for the same time)? */
    static boolean cadenceOk(double refresh, double fps) {
        if (refresh <= 0 || fps <= 0) return false;
        double n = Math.round(refresh / fps);
        return n >= 1 && Math.abs(refresh - n * fps) / refresh < 0.006;
    }

    /**
     * The mode for [fps] video: same resolution as bestMode, a refresh rate that's a whole multiple of the video's
     * (the highest such, so the pointer and scrolling stay smooth too). bestMode itself if it already fits, or if the
     * TV offers nothing better; never over Wi-Fi (a mode change there drops the picture for seconds).
     */
    static Display.Mode videoMode(Display d, double fps) {
        Display.Mode base = bestMode(d);
        if (base == null || fps <= 0 || isWireless(d) || cadenceOk(base.getRefreshRate(), fps)) return base;
        Display.Mode pick = null;
        for (Display.Mode m : d.getSupportedModes()) {
            if (area(m) != area(base) || m.getRefreshRate() > 121f || !cadenceOk(m.getRefreshRate(), fps)) continue;
            if (pick == null || m.getRefreshRate() > pick.getRefreshRate()) pick = m;
        }
        return pick != null ? pick : base;
    }

    /** Refresh rates the TV offers at the best resolution, e.g. "24, 50, 60 Hz". */
    static String ratesText(Display d) {
        Display.Mode base = bestMode(d);
        if (base == null) return "";
        java.util.TreeSet<Integer> r = new java.util.TreeSet<>();
        for (Display.Mode m : d.getSupportedModes()) if (area(m) == area(base)) r.add(Math.round(m.getRefreshRate()));
        StringBuilder sb = new StringBuilder();
        for (int x : r) { if (sb.length() > 0) sb.append(", "); sb.append(x); }
        return sb.append(" Hz").toString();
    }

    /** When the TV's sharpest picture isn't smooth (e.g. 4K only at 30 Hz), what's going on; else null. */
    static String limitText(Display d) {
        Display.Mode best = bestMode(d);
        if (best == null) return null;
        Display.Mode sharp = sharpest(d.getSupportedModes(), isWireless(d), false);
        if (sharp == null || area(sharp) <= area(best)) return null;
        return modeText(sharp).replaceAll(" \\d+ Hz$", "") + " is only offered at " + Math.round(sharp.getRefreshRate())
                + " Hz on this connection, so TV Play uses " + modeText(best) + " to keep motion smooth. For "
                + modeText(sharp).replaceAll(" \\d+ Hz$", "") + " at 60 Hz you need a USB-C hub with HDMI 2.0 (\"4K 60Hz\") and the TV's "
                + "enhanced HDMI format on for that input (Samsung: Input Signal Plus; LG: HDMI Ultra HD Deep Colour; "
                + "Sony: HDMI signal format Enhanced).";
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

    /** One readable summary of the TV, what TV Play picks for it, and why, plus the best settings for it. */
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
        sb.append("\n\nBest settings for this TV:\n").append(advice(c, d));
        if (!Prefs.bestPicture(c)) sb.append("\n\nAuto picture is OFF (Tools → Settings), so TV Play isn't changing the TV's mode.");
        else if (!Device.guardEnabled(c)) sb.append("\n\nTV Play's own screens (browser, menu) use the best mode now. To also apply it and TV Game Mode while ARMSX2 or other apps run, turn on Controller Guard in Setup & fixes.");
        return sb.toString();
    }

    /** What to do for the best picture on this TV: what TV Play does by itself, and what only the TV's menu can. */
    static String advice(Context c, Display d) {
        StringBuilder sb = new StringBuilder();
        String limit = limitText(d);
        if (limit != null) sb.append("• ").append(limit).append('\n');
        if (bestMode(d) == null) {
            sb.append("• This screen doesn't say which modes it offers, so TV Play leaves its picture as it is.\n");
        } else if (isWireless(d)) {
            sb.append("• Wi-Fi: TV Play stays at ").append(modeText(bestMode(d)))
                    .append(". For games use the cable (less lag); keep the phone near the router.\n");
        } else {
            boolean film = videoMode(d, 24) != null && cadenceOk(videoMode(d, 24).getRefreshRate(), 24);
            boolean pal = videoMode(d, 25) != null && cadenceOk(videoMode(d, 25).getRefreshRate(), 25);
            sb.append("• Videos in the TV Browser: ");
            if (!Prefs.matchFrameRate(c)) sb.append("frame-rate matching is off (Tools → Settings).");
            else if (film || pal) sb.append("TV Play switches the TV to the video's frame rate (")
                    .append(film ? "films at 24 Hz" : "").append(film && pal ? ", " : "").append(pal ? "25/50 fps TV at 50 Hz" : "")
                    .append(") so motion doesn't judder. This TV offers ").append(ratesText(d)).append('.');
            else sb.append("this TV only offers ").append(ratesText(d)).append(" here, so films play at ")
                    .append(Math.round(bestMode(d).getRefreshRate())).append(" Hz (a slight judder on 24 fps films is normal).");
            sb.append('\n');
        }
        sb.append("• Games: ").append(gameModeSupported(d) ? "TV Game Mode turns on by itself." : "set the TV's picture mode to Game (this TV doesn't let apps turn it on).").append('\n');
        sb.append("• Films and shows: picture mode Movie or Filmmaker; turn off motion smoothing (Auto Motion Plus, TruMotion, Motionflow) if faces look too smooth.");
        if (!"no HDR".equals(hdrText(d)) && !hdrText(d).startsWith("HDR unknown")) sb.append("\n• HDR (").append(hdrText(d)).append("): plays in HDR when the site offers it.");
        return sb.toString();
    }

    static boolean isRealMode(Display.Mode m) { return m != null && m.getRefreshRate() > 0; }

    static boolean sdk30() { return Build.VERSION.SDK_INT >= 30; }
}
