package com.tvplay.fold;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.graphics.Color;
import android.hardware.display.DisplayManager;
import android.media.AudioDeviceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * The phone's screen while a game runs on the TV.
 *
 * - Stays awake but black (pixels off on the Fold's OLED), which avoids One UI 8.0's DeX bug where
 *   controller sticks and D-pad die once the phone screen turns off.
 * - If the controller's input lands here (because the phone got touched or a pop-up stole focus),
 *   it is bounced straight back to the TV game.
 */
public class NowPlayingActivity extends Activity {
    static final String EXTRA_LAUNCH = "com.tvplay.fold.LAUNCH";
    static final String EXTRA_TITLE = "com.tvplay.fold.TITLE";
    static final String EXTRA_REFOCUS = "com.tvplay.fold.REFOCUS";

    private final Handler h = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private LinearLayout infoBox, panel;
    private TextView titleView, flashView, panelSub;
    private View firstPanelButton;
    private GestureDetector gestures;
    private long lastBounce;
    private boolean panelShown;
    private DisplayManager dm;
    private OnBackInvokedCallback backCallback;
    private String title = "your game";
    private Runnable pendingStart;

    private final Runnable hideInfo = new Runnable() {
        @Override public void run() { if (infoBox != null) infoBox.animate().alpha(0f).setDuration(900).start(); }
    };
    private final Runnable autoHidePanel = new Runnable() {
        @Override public void run() { hidePanel(); }
    };
    private final Runnable hideFlash = new Runnable() {
        @Override public void run() { if (flashView != null) flashView.animate().alpha(0f).setDuration(600).start(); }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) {}
        @Override public void onDisplayChanged(int id) {}
        @Override public void onDisplayRemoved(int id) {
            Prefs.Session s = Prefs.session(NowPlayingActivity.this);
            if (s.active && Displays.findTv(NowPlayingActivity.this) == null) {
                Prefs.endSession(NowPlayingActivity.this);
                flash("TV disconnected");
                h.postDelayed(new Runnable() { @Override public void run() { finish(); } }, 2500);
            }
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Ui.scale = 1f;
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams lp = w.getAttributes();
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        w.setAttributes(lp);
        buildUi();
        setContentView(root);
        immersive();
        setDim(true);

        gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if (panelShown) hidePanel(); else showPanel();
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent e) {
                bounce(true);
                return true;
            }
        });
        root.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent ev) { return gestures.onTouchEvent(ev); }
        });

        dm = getSystemService(DisplayManager.class);
        if (dm != null) dm.registerDisplayListener(displayListener, h);

        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = new OnBackInvokedCallback() {
                @Override public void onBackInvoked() { if (panelShown) hidePanel(); else showPanel(); }
            };
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
        // Only a fresh start launches the game. A re-created screen (or one reopened from Recents)
        // must not boot the game again, or it would restart whatever is running on the TV.
        Intent start = getIntent();
        boolean fromHistory = start != null && (start.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;
        handleIntent(start, saved == null && !fromHistory);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent, true);
    }

    @SuppressWarnings("deprecation")
    private Intent launchFrom(Intent i) {
        if (i == null) return null;
        try {
            if (Build.VERSION.SDK_INT >= 33) return i.getParcelableExtra(EXTRA_LAUNCH, Intent.class);
            return i.getParcelableExtra(EXTRA_LAUNCH);
        } catch (Throwable t) {
            return null;
        }
    }

    private void handleIntent(Intent i, boolean allowLaunch) {
        String t = i == null ? null : i.getStringExtra(EXTRA_TITLE);
        if (t == null) t = Prefs.session(this).title;
        if (t != null) title = t;
        titleView.setText(title);
        if (panelSub != null) panelSub.setText("Now on the TV: " + title);
        final Intent launch = allowLaunch ? launchFrom(i) : null;
        if (launch != null) {
            i.removeExtra(EXTRA_LAUNCH);
            setIntent(i);
            // Only the newest request counts (a second tap while the first is pending used to launch twice).
            if (pendingStart != null) h.removeCallbacks(pendingStart);
            pendingStart = new Runnable() { @Override public void run() { pendingStart = null; startGame(launch); } };
            // Let this black screen settle first so the game, started last, ends up with the controller.
            h.postDelayed(pendingStart, 400);
        } else if (allowLaunch && i != null && i.getBooleanExtra(EXTRA_REFOCUS, false)) {
            i.removeExtra(EXTRA_REFOCUS);
            // Resume: once this screen has settled, hand the controller back to the running game.
            if (pendingStart != null) h.removeCallbacks(pendingStart);
            pendingStart = new Runnable() { @Override public void run() { pendingStart = null; GameLauncher.refocus(NowPlayingActivity.this); } };
            h.postDelayed(pendingStart, 400);
        }
        showInfo();
    }

    private void startGame(Intent launch) {
        Prefs.Session s = Prefs.session(this);
        Display tv = Displays.sessionTv(this, s);
        if (tv == null) {
            Prefs.endSession(this);
            flash("TV not found. Is the hub's HDMI still plugged in?");
            return;
        }
        if (s.active && s.displayId != tv.getDisplayId()) Prefs.startSession(this, s.pkg, s.title, tv.getDisplayId(), s.key);
        int r = GameLauncher.startOnTv(this, launch, tv, Prefs.fullscreenOnTv(this));
        if (r == GameLauncher.ON_PHONE) {
            // The phone refused to put it on the TV, so it opened here; a black screen would only be in the way.
            Prefs.endSession(this);
            Ui.toast(this, Displays.mirroring(this)
                    ? "The TV only mirrors the phone, so it opened here. For a separate TV screen use Wireless DeX in Quick settings, not Smart View."
                    : "Android wouldn't open it on the TV, so it opened on the phone. Check that DeX is on (not Screen mirroring).");
            finish();
        } else if (r == GameLauncher.FAILED) {
            Prefs.endSession(this);
            flash("Couldn't start " + title + ".");
            h.postDelayed(new Runnable() { @Override public void run() { finish(); } }, 3000);
        } else {
            flash("Playing on the TV. Keep this screen open.");
            // If the app was already open (often on the phone), Android sometimes leaves the controller
            // here. Still holding focus 1.5 s later means that happened: hand it to the game.
            h.postDelayed(new Runnable() {
                @Override public void run() { if (hasWindowFocus() && !panelShown) GameLauncher.refocus(NowPlayingActivity.this); }
            }, 1500);
        }
    }

    // ------------------------------------------------------------------ UI

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        infoBox = Ui.vbox(this);
        infoBox.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView head = Ui.text(this, "Playing on TV", 24, 0xFF8B949E, true);
        head.setGravity(Gravity.CENTER);
        titleView = Ui.text(this, title, 18, 0xFF8B949E, false);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 18));
        TextView hint = Ui.text(this, "Controller stopped working? Double-tap here.\nTap once for sound and other options.\nKeep this black screen open while you play.",
                15, 0xFF6E7681, false);
        hint.setGravity(Gravity.CENTER);
        infoBox.addView(head);
        infoBox.addView(titleView);
        infoBox.addView(hint);
        FrameLayout.LayoutParams ip = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        int m = Ui.dp(this, 24);
        ip.setMargins(m, m, m, m);
        root.addView(infoBox, ip);

        flashView = Ui.text(this, "", 16, 0xFFC9D1D9, true);
        flashView.setGravity(Gravity.CENTER);
        flashView.setAlpha(0f);
        flashView.setBackground(Ui.round(this, 0xFF161B22, 16, 0, 0));
        flashView.setPadding(Ui.dp(this, 18), Ui.dp(this, 10), Ui.dp(this, 18), Ui.dp(this, 10));
        FrameLayout.LayoutParams fp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        fp.bottomMargin = Ui.dp(this, 48);
        root.addView(flashView, fp);

        panel = Ui.card(this);
        panel.setVisibility(View.GONE);
        TextView pt = Ui.text(this, "TV Play", 20, Ui.TEXT, true);
        pt.setPadding(0, 0, 0, Ui.dp(this, 4));
        panel.addView(pt);
        panelSub = Ui.text(this, title, 14, Ui.SUB, false);
        Ui.ellipsize(panelSub, 1);
        panel.addView(panelSub);
        firstPanelButton = addPanelButton("🎮  Controller not working? Fix it", Ui.PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { hidePanel(); bounce(true); }
        });
        addPanelButton("🔊  No sound on the TV? Fix it", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { fixSound(); }
        });
        addPanelButton("☰  TV Play menu", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { openMenu(); }
        });
        addPanelButton("■  End TV session", Ui.DANGER, new View.OnClickListener() {
            @Override public void onClick(View v) {
                Prefs.endSession(NowPlayingActivity.this);
                finish();
            }
        });
        TextView note = Ui.text(this, "This screen keeps the phone awake with its pixels off, so the controller keeps working in DeX and battery use stays low.",
                13, Ui.DIM, false);
        note.setPadding(0, Ui.dp(this, 12), 0, 0);
        panel.addView(note);
        FrameLayout.LayoutParams pp = new FrameLayout.LayoutParams(Math.min(Ui.dp(this, 460),
                getResources().getDisplayMetrics().widthPixels - Ui.dp(this, 32)),
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        root.addView(panel, pp);
    }

    private View addPanelButton(String label, int style, View.OnClickListener l) {
        TextView b = Ui.button(this, label, style, l);
        panel.addView(b, Ui.matchWrap(this, 10));
        return b;
    }

    private void showInfo() {
        h.removeCallbacks(hideInfo);
        infoBox.animate().cancel();
        infoBox.setAlpha(1f);
        h.postDelayed(hideInfo, 10000);
    }

    private void flash(String msg) {
        h.removeCallbacks(hideFlash);
        flashView.animate().cancel();
        flashView.setText(msg);
        flashView.setAlpha(1f);
        h.postDelayed(hideFlash, 3000);
    }

    private void showPanel() {
        panelShown = true;
        setDim(false);
        infoBox.setAlpha(0f);
        panel.setVisibility(View.VISIBLE);
        if (firstPanelButton != null) firstPanelButton.requestFocus();
        h.removeCallbacks(autoHidePanel);
        h.postDelayed(autoHidePanel, 15000);
    }

    private void hidePanel() {
        if (!panelShown) return;
        panelShown = false;
        panel.setVisibility(View.GONE);
        h.removeCallbacks(autoHidePanel);
        setDim(true);
        immersive();
        showInfo();
    }

    private void setDim(boolean dark) {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = dark ? WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
                : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
    }

    private void immersive() {
        try {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ actions

    /** Put the controller back on the TV game. */
    private void bounce(boolean manual) {
        long now = SystemClock.uptimeMillis();
        if (now - lastBounce < 900) return;
        lastBounce = now;
        if (GameLauncher.refocus(this)) {
            flash("🎮  Controller sent back to the TV");
        } else if (manual) {
            flash(Displays.findTv(this) == null ? "TV not found" : "No TV Play game is running");
        }
    }

    private void fixSound() {
        hidePanel();
        AudioDeviceInfo pad = AudioCheck.first(this, AudioCheck.KIND_CONTROLLER);
        Boolean off = AudioCheck.usbRoutingDisabled(this);
        if (pad != null && !Boolean.TRUE.equals(off)) {
            Help.controllerAudio(this);
            return;
        }
        if (!AudioCheck.openOutputSwitcher(this)) {
            Ui.info(this, "Sound", "Open Quick Settings, tap the media output / speaker button and choose the TV or HDMI.");
        } else {
            Ui.toast(this, "Choose the TV / HDMI as the output");
        }
    }

    private void openMenu() {
        KeyguardManager km = getSystemService(KeyguardManager.class);
        if (km != null && km.isKeyguardLocked()) km.requestDismissKeyguard(this, null);
        Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        android.app.ActivityOptions o = android.app.ActivityOptions.makeBasic();
        o.setLaunchDisplayId(Display.DEFAULT_DISPLAY);
        try {
            startActivity(i, o.toBundle());
        } catch (RuntimeException e) {
            startActivity(i);
        }
        finish();
    }

    // ------------------------------------------------------------------ input

    @Override
    @android.annotation.SuppressLint("GestureBackNavigation")
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (Controllers.fromGamepad(e)) {
            int k = e.getKeyCode();
            if (panelShown) {
                h.removeCallbacks(autoHidePanel);
                h.postDelayed(autoHidePanel, 15000);
                if (k == KeyEvent.KEYCODE_BUTTON_A) {
                    if (e.getAction() == KeyEvent.ACTION_UP) {
                        View f = getCurrentFocus();
                        if (f != null) f.performClick();
                    }
                    return true;
                }
                if (k == KeyEvent.KEYCODE_BUTTON_B) {
                    if (e.getAction() == KeyEvent.ACTION_UP) hidePanel();
                    return true;
                }
                return super.dispatchKeyEvent(e);
            }
            // The controller is talking to the phone instead of the game: send it back.
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) bounce(false);
            return true;
        }
        if (Build.VERSION.SDK_INT < 33 && e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP) {
                if (panelShown) hidePanel(); else showPanel();
            }
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if (Controllers.fromJoystick(e)) {
            if (panelShown) return super.dispatchGenericMotionEvent(e);
            if (Controllers.significantMotion(e)) bounce(false);
            return true;
        }
        return super.dispatchGenericMotionEvent(e);
    }

    @Override
    @SuppressWarnings("deprecation")
    @android.annotation.SuppressLint("GestureBackNavigation")
    public void onBackPressed() {
        if (panelShown) hidePanel(); else showPanel();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !panelShown) immersive();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!panelShown) {
            immersive();
            setDim(true);
        }
    }

    @Override
    protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        if (dm != null) dm.unregisterDisplayListener(displayListener);
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            try { getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback); } catch (Throwable ignored) {}
        }
        super.onDestroy();
    }
}
