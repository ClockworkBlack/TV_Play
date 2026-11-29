package com.tvplay.fold;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseArray;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.TextView;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Optional "Controller Guard".
 *
 * During a TV Play session, if a controller button press is about to land on the phone instead of
 * the TV game (stray touch, pop-up, notification shade...), it brings the game back to the front of
 * the TV, which moves the controller back to it, and shows a short note on the TV. Outside a
 * session it does nothing at all: key filtering is switched off.
 */
public class ControllerGuardService extends AccessibilityService {
    private static volatile java.lang.ref.WeakReference<ControllerGuardService> instance = new java.lang.ref.WeakReference<>(null);

    private final Handler h = new Handler(Looper.getMainLooper());
    private final Set<Integer> swallowUps = new HashSet<>();
    private long lastRefocus, lastPopupNote;
    private View banner;
    private WindowManager bannerWm;
    private DisplayManager dm;

    private final Runnable removeBannerRunnable = new Runnable() {
        @Override public void run() { removeBanner(); }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) {}
        @Override public void onDisplayChanged(int id) {}
        @Override public void onDisplayRemoved(int id) {
            Context c = ControllerGuardService.this;
            if (Prefs.session(c).active && Displays.findTv(c) == null) Prefs.endSession(c);
            removeBanner();
            if (id == qualityDisplay) removeQualityWindow();
        }
    };

    /** Called whenever a session starts or ends so key filtering is only on while it matters. */
    static void sessionChanged() {
        final ControllerGuardService s = instance.get();
        if (s != null) s.h.post(new Runnable() { @Override public void run() { s.applyFilter(); } });
    }

    static boolean running() { return instance.get() != null; }

    @Override
    protected void onServiceConnected() {
        instance = new java.lang.ref.WeakReference<>(this);
        dm = getSystemService(DisplayManager.class);
        if (dm != null) dm.registerDisplayListener(displayListener, h);
        applyFilter();
    }

    private void applyFilter() {
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) return;
            boolean on = Prefs.session(this).active;
            int f = info.flags;
            int nf = on ? (f | AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS)
                    : (f & ~AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS);
            if (nf != f) {
                info.flags = nf;
                setServiceInfo(info);
            }
            if (!on) swallowUps.clear();
        } catch (Throwable ignored) {
        }
        updateQualityWindow();
    }

    private View qualityView;
    private WindowManager qualityWm;
    private int qualityDisplay = -1;

    /**
     * While a game runs on the TV, an invisible 1-pixel window there asks for the TV's best mode and its
     * low-lag Game Mode (ALLM). Android applies those requests for the whole TV screen, including the game.
     */
    private void updateQualityWindow() {
        Prefs.Session s = Prefs.session(this);
        Display tv = s.active ? Displays.sessionTv(this, s) : null;
        boolean want = tv != null && Prefs.bestPicture(this) && GameLauncher.isGameApp(s.pkg);
        if (!want || (qualityView != null && qualityDisplay != tv.getDisplayId())) removeQualityWindow();
        if (!want || qualityView != null) return;
        try {
            Context wc = createDisplayContext(tv).createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null);
            WindowManager wm = wc.getSystemService(WindowManager.class);
            View v = new View(wc);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(1, 1,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            Display.Mode m = TvQuality.bestMode(tv);
            if (m != null) lp.preferredDisplayModeId = m.getModeId();
            lp.preferMinimalPostProcessing = TvQuality.gameModeSupported(tv);
            wm.addView(v, lp);
            qualityView = v;
            qualityWm = wm;
            qualityDisplay = tv.getDisplayId();
        } catch (Throwable ignored) {
            qualityView = null;
        }
    }

    private void removeQualityWindow() {
        if (qualityView != null && qualityWm != null) {
            try { qualityWm.removeView(qualityView); } catch (Throwable ignored) {}
        }
        qualityView = null;
        qualityWm = null;
        qualityDisplay = -1;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = new java.lang.ref.WeakReference<>(null);
        if (dm != null) dm.unregisterDisplayListener(displayListener);
        removeBanner();
        removeQualityWindow();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        instance = new java.lang.ref.WeakReference<>(null);
        removeBanner();
        removeQualityWindow();
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {}

    @Override
    protected boolean onKeyEvent(KeyEvent e) {
        try {
            if (!Controllers.fromGamepad(e)) return false;
            int code = e.getKeyCode();
            if (e.getAction() == KeyEvent.ACTION_UP) return swallowUps.remove(code);
            if (e.getAction() != KeyEvent.ACTION_DOWN) return false;
            Prefs.Session s = Prefs.session(this);
            if (!s.active || !focusIsAwayFromTv(s)) return false;
            long now = SystemClock.uptimeMillis();
            if (now - lastRefocus > 900) {
                lastRefocus = now;
                if (GameLauncher.refocus(this)) showBanner(s, "🎮  Controller is back on the game");
            }
            swallowUps.add(code);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** True only when we're sure the controller is currently talking to something on the phone. */
    private boolean focusIsAwayFromTv(Prefs.Session s) {
        Display tv = Displays.sessionTv(this, s);
        if (tv == null) return false;
        SparseArray<List<AccessibilityWindowInfo>> all = getWindowsOnAllDisplays();
        if (all == null) return false;
        for (int i = 0; i < all.size(); i++) {
            int display = all.keyAt(i);
            List<AccessibilityWindowInfo> list = all.valueAt(i);
            if (list == null) continue;
            for (AccessibilityWindowInfo w : list) {
                if (!w.isActive()) continue;
                if (display == tv.getDisplayId()) return false;
                if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return false;
                String pkg = packageOf(w);
                // Our own black screen bounces the controller itself; the game itself is fine wherever it is.
                if (pkg != null && (pkg.equals(getPackageName()) || pkg.equals(s.pkg))) return false;
                return true;
            }
        }
        return false;
    }

    private static String packageOf(AccessibilityWindowInfo w) {
        try {
            AccessibilityNodeInfo r = w.getRoot();
            if (r == null) return null;
            CharSequence p = r.getPackageName();
            return p == null ? null : p.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent ev) {
        try {
            if (ev == null || ev.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
            Prefs.Session s = Prefs.session(this);
            if (!s.active) return;
            if (Build.VERSION.SDK_INT >= 33 && ev.getDisplayId() != Display.DEFAULT_DISPLAY) return;
            String p = ev.getPackageName() == null ? "" : ev.getPackageName().toString();
            String c = ev.getClassName() == null ? "" : ev.getClassName().toString();
            if (p.equals(getPackageName()) || p.equals(s.pkg)) return;
            boolean popup = c.contains("Permission") || c.contains("Usb") || c.contains("USB")
                    || p.contains("permissioncontroller");
            if (!popup) return;
            long now = SystemClock.uptimeMillis();
            if (now - lastPopupNote < 8000) return;
            lastPopupNote = now;
            showBanner(s, "📱  Check your phone: a pop-up is waiting on the phone screen");
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ TV banner

    private void showBanner(Prefs.Session s, String msg) {
        removeBanner();
        Display tv = Displays.sessionTv(this, s);
        if (tv == null) return;
        try {
            Context dc = createDisplayContext(tv);
            Context wc = dc.createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null);
            WindowManager wm = wc.getSystemService(WindowManager.class);
            float d = wc.getResources().getDisplayMetrics().density;
            TextView t = new TextView(wc);
            t.setText(msg);
            t.setTextColor(0xFFFFFFFF);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xE6161B22);
            bg.setCornerRadius(18 * d);
            bg.setStroke(Math.round(2 * d), 0xFF2F6FEB);
            t.setBackground(bg);
            int px = Math.round(22 * d), py = Math.round(12 * d);
            t.setPadding(px, py, px, py);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.y = Math.round(36 * d);
            wm.addView(t, lp);
            banner = t;
            bannerWm = wm;
            h.postDelayed(removeBannerRunnable, 5000);
        } catch (Throwable ignored) {
            banner = null;
            bannerWm = null;
        }
    }

    private void removeBanner() {
        h.removeCallbacks(removeBannerRunnable);
        if (banner != null && bannerWm != null) {
            try { bannerWm.removeView(banner); } catch (Throwable ignored) {}
        }
        banner = null;
        bannerWm = null;
    }
}
