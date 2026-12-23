package com.tvplay.fold;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.drawable.Drawable;
import android.hardware.display.DisplayManager;
import android.hardware.input.InputManager;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Home screen: is everything ready, and one big button to play on the TV. Works on the phone or on the TV. */
public class MainActivity extends Activity {
    private static final int REQ_PICK = 11, REQ_LIB = 12;

    private final Handler h = new Handler(Looper.getMainLooper());
    private ExecutorService bg;

    private boolean onTv;
    private int builtWidthDp = -1;
    private LinearLayout content, sessionBox, statusBox, warnBox, gamesBox, libraryBox, appsBox, toolsBox;
    private TextView playButton, footer;

    private AudioDeviceInfo route;
    private boolean routeKnown, probing;
    private Armsx2Library.Result library;
    private boolean libraryLoading;
    private long libraryAt;

    private final Runnable refreshNow = new Runnable() { @Override public void run() { refresh(); } };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) { if (resumed) changed(true); }
        @Override public void onDisplayRemoved(int id) { if (resumed) changed(true); }
        @Override public void onDisplayChanged(int id) {
            // The Fold's own screen reports changes constantly (adaptive refresh rate). Only a real change to
            // the TV's picture matters, and only while this screen is visible.
            if (id == Display.DEFAULT_DISPLAY || !resumed) return;
            DisplayManager dm = getSystemService(DisplayManager.class);
            Display d = dm == null ? null : dm.getDisplay(id);
            String sig = d == null ? "" : d.getMode().getModeId() + "/" + d.getState() + "/" + d.getFlags();
            if (sig.equals(tvSig)) return;
            tvSig = sig;
            changed(false);
        }
    };
    private boolean resumed;
    private String tvSig = "";
    private final InputManager.InputDeviceListener inputListener = new InputManager.InputDeviceListener() {
        @Override public void onInputDeviceAdded(int id) { if (resumed) changed(false); }
        @Override public void onInputDeviceRemoved(int id) { if (resumed) changed(false); }
        @Override public void onInputDeviceChanged(int id) { if (resumed) changed(false); } // battery updates
    };
    private final AudioDeviceCallback audioCallback = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] d) { probedAt = 0; if (resumed) changed(true); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] d) { probedAt = 0; if (resumed) changed(true); }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        TvLog.init(this);
        bg = Executors.newSingleThreadExecutor();
        build();
        DisplayManager dm = getSystemService(DisplayManager.class);
        if (dm != null) dm.registerDisplayListener(displayListener, h);
        InputManager im = getSystemService(InputManager.class);
        if (im != null) im.registerInputDeviceListener(inputListener, h);
        AudioManager am = getSystemService(AudioManager.class);
        if (am != null) am.registerAudioDeviceCallback(audioCallback, h);
    }

    @Override
    protected void onPause() {
        resumed = false;
        Chromecast.removeListener(castListener);
        super.onPause();
    }

    private final Chromecast.Listener castListener = new Chromecast.Listener() {
        private String last = "";
        @Override public void changed(Chromecast.State s) {
            String now = s.text() + s.ended + s.error;
            if (now.equals(last)) return;
            last = now;
            refresh();
        }
    };

    private void stopChromecast() {
        Chromecast.stopAnywhere(this, new Chromecast.StopResult() {
            @Override public void done(int result, String tv) {
                Ui.toast(MainActivity.this, Chromecast.stopText(result, tv));
                if (resumed) refresh();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        Chromecast.addListener(castListener);
        GoogleHome.hintIfCasting(this); // once, if a cast started where the tip couldn't show
        if (onTv) TvQuality.apply(this, false);
        // Stay alive in the background (small notification) so the TV keeps working while you use other apps.
        if (Prefs.background(this) && Displays.findTv(this) != null) TvPlayService.start(this);
        askNotificationsOnce();
        changed(true);
        if (library == null || SystemClock.uptimeMillis() - libraryAt > 60_000) loadLibrary();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        changed(true);
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        if (Displays.isOnTv(this) != onTv || c.screenWidthDp != builtWidthDp) build();
    }

    @Override
    protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        DisplayManager dm = getSystemService(DisplayManager.class);
        if (dm != null) dm.unregisterDisplayListener(displayListener);
        InputManager im = getSystemService(InputManager.class);
        if (im != null) im.unregisterInputDeviceListener(inputListener);
        AudioManager am = getSystemService(AudioManager.class);
        if (am != null) am.unregisterAudioDeviceCallback(audioCallback);
        if (bg != null) bg.shutdownNow();
        super.onDestroy();
    }

    private void askNotificationsOnce() {
        if (android.os.Build.VERSION.SDK_INT < 33 || Prefs.dismissed(this, "notifask")) return;
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return;
        Prefs.dismiss(this, "notifask");
        requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 21);
    }

    private void changed(boolean reprobeSound) {
        if (reprobeSound) probeSound();
        h.removeCallbacks(refreshNow);
        h.postDelayed(refreshNow, 250);
    }

    private long probedAt;

    private void probeSound() {
        if (probing || bg == null || bg.isShutdown()) return;
        // Nothing to diagnose without a TV, and each check briefly opens an audio stream.
        if (Displays.findTv(this) == null && AudioCheck.first(this, AudioCheck.KIND_TV) == null) {
            route = null;
            routeKnown = false;
            return;
        }
        if (routeKnown && SystemClock.uptimeMillis() - probedAt < 4000) return;
        probedAt = SystemClock.uptimeMillis();
        probing = true;
        bg.execute(new Runnable() {
            @Override public void run() {
                final AudioDeviceInfo d = AudioCheck.probeRoute();
                h.post(new Runnable() {
                    @Override public void run() {
                        probing = false;
                        route = d;
                        routeKnown = true;
                        refresh();
                    }
                });
            }
        });
    }

    private void loadLibrary() {
        final String pkg = GameLauncher.firstInstalled(this, GameLauncher.ARMSX2);
        if (pkg == null || libraryLoading || bg == null || bg.isShutdown()) return;
        libraryLoading = true;
        bg.execute(new Runnable() {
            @Override public void run() {
                final Armsx2Library.Result r = Armsx2Library.query(MainActivity.this, pkg);
                h.post(new Runnable() {
                    @Override public void run() {
                        library = r;
                        libraryLoading = false;
                        libraryAt = SystemClock.uptimeMillis();
                        refresh();
                    }
                });
            }
        });
    }

    // ------------------------------------------------------------------ layout

    private int dp(float v) { return Ui.dp(this, v); }

    private void build() {
        onTv = Displays.isOnTv(this);
        Ui.scale = onTv ? 1.25f : 1f;
        builtWidthDp = getResources().getConfiguration().screenWidthDp;

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Ui.BG);
        scroll.setClipToPadding(false);
        FrameLayout frame = new FrameLayout(this);
        content = Ui.vbox(this);
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int maxW = dp(onTv ? 1180 : 760);
        frame.addView(content, new FrameLayout.LayoutParams(Math.min(maxW, screenW),
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        scroll.addView(frame, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        content.setPadding(dp(18), dp(10), dp(18), dp(30));
        Ui.applyInsets(scroll, 0);

        // Header
        LinearLayout head = Ui.hbox(this);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.mipmap.ic_launcher);
        head.addView(icon, new LinearLayout.LayoutParams(dp(48), dp(48)));
        LinearLayout ht = Ui.vbox(this);
        ht.setPadding(dp(12), 0, 0, 0);
        ht.addView(Ui.text(this, "TV Play", 26, Ui.TEXT, true));
        ht.addView(Ui.text(this, onTv ? "Use the controller: D-pad to move, ✕ to choose, △ for options"
                : "Your Fold on the TV, with your PS5 controller", 14, Ui.SUB, false));
        head.addView(ht, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        content.addView(head, Ui.matchWrap(this, 6));

        sessionBox = Ui.vbox(this);
        content.addView(sessionBox, Ui.matchWrap(this, 0));

        statusBox = Ui.vbox(this);
        content.addView(statusBox, Ui.matchWrap(this, 14));

        playButton = Ui.button(this, "▶  Play on TV", Ui.PRIMARY, null);
        playButton.setTag("play");
        content.addView(playButton, Ui.matchWrap(this, 14));

        TextView web = Ui.button(this, "🌐  Show a web page on the TV", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { startActivity(new Intent(MainActivity.this, BrowserActivity.class)); }
        });
        web.setTag("browser");
        content.addView(web, Ui.matchWrap(this, 10));

        warnBox = Ui.vbox(this);
        content.addView(warnBox, Ui.matchWrap(this, 0));

        // Games and apps together, with both Add buttons always at the top.
        content.addView(Ui.section(this, "Games & apps on the TV"));
        TextView gaHint = Ui.text(this, "Tap one to open it full screen on the TV. It keeps running there, so you can use the phone for anything else. Tap again to bring it back.", 13, Ui.SUB, false);
        gaHint.setPadding(dp(4), 0, dp(4), dp(10));
        content.addView(gaHint);
        LinearLayout addRow = Ui.hbox(this);
        TextView add = Ui.button(this, "+ Add game", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { addGame(); }
        });
        add.setTag("addgame");
        add.setMinHeight(dp(48));
        add.setTextSize(15 * Ui.scale);
        addRow.addView(add, Ui.weight(this, 1f, 0));
        TextView addApp = Ui.button(this, "+ Add app", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { pickApp(); }
        });
        addApp.setTag("app:+");
        addApp.setMinHeight(dp(48));
        addApp.setTextSize(15 * Ui.scale);
        LinearLayout.LayoutParams aap = Ui.weight(this, 1f, 0);
        aap.leftMargin = dp(10);
        addRow.addView(addApp, aap);
        content.addView(addRow, Ui.matchWrap(this, 0));
        gamesBox = Ui.vbox(this);
        content.addView(gamesBox, Ui.matchWrap(this, 12));
        appsBox = gamesBox; // one combined list

        libraryBox = Ui.vbox(this);
        content.addView(libraryBox, Ui.matchWrap(this, 0));

        content.addView(Ui.section(this, "Tools"));
        toolsBox = Ui.vbox(this);
        content.addView(toolsBox, Ui.matchWrap(this, 0));

        footer = Ui.text(this, "", 12, Ui.DIM, false);
        footer.setPadding(dp(4), dp(22), dp(4), 0);
        content.addView(footer);

        setContentView(scroll);
        refresh();
        if (onTv) playButton.requestFocus();
    }

    private int columns() {
        int w = getResources().getConfiguration().screenWidthDp;
        if (onTv || w >= 900) return 4;
        if (w >= 560) return 3;
        return 2;
    }

    // ------------------------------------------------------------------ refresh

    private void refresh() {
        h.removeCallbacks(refreshNow);
        if (content == null) return;
        Ui.scale = onTv ? 1.25f : 1f;
        View f = getCurrentFocus();
        Object focusTag = f == null ? null : f.getTag();

        Display tv = Displays.findTv(this);
        AudioDeviceInfo hdmi = AudioCheck.first(this, AudioCheck.KIND_TV);
        AudioDeviceInfo padAudio = AudioCheck.first(this, AudioCheck.KIND_CONTROLLER);
        List<Controllers.Pad> pads = Controllers.list(this);
        boolean wiredDs = Controllers.wiredDualSensePresent(this);
        Boolean usbOff = AudioCheck.usbRoutingDisabled(this);

        renderSession();
        renderStatus(tv, hdmi, pads, wiredDs);
        renderPlayButton();
        renderWarnings(tv, padAudio, usbOff, wiredDs);
        renderGames();
        renderLibrary();
        renderApps();
        renderTools(tv);
        footer.setText(Device.model() + " · " + Device.oneUiLabel() + " · Android " + android.os.Build.VERSION.RELEASE
                + " · TV Play " + Device.appVersion(this) + " · Controller Guard " + (Device.guardEnabled(this) ? "on" : "off"));

        if (focusTag != null) {
            View again = content.findViewWithTag(focusTag);
            if (again != null) again.requestFocus();
        }
    }

    private void renderSession() {
        sessionBox.removeAllViews();
        final Prefs.Session s = Prefs.session(this);
        if (!s.active) return;
        LinearLayout c = Ui.card(this);
        c.setBackground(Ui.round(this, 0xFF0F2540, 18, Ui.BLUE, 1.5f));
        c.addView(Ui.text(this, "🎮  Playing on the TV: " + s.title, 17, Ui.TEXT, true));
        TextView sub = Ui.text(this, "Controller wandered off? Tap Fix. Leave the black screen running while you play.", 13, Ui.SUB, false);
        sub.setPadding(0, dp(4), 0, dp(10));
        c.addView(sub);
        LinearLayout row = Ui.hbox(this);
        TextView fix = Ui.button(this, "Fix controller", Ui.PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { fixControllerNow(); }
        });
        fix.setTag("s:fix");
        fix.setTextSize(15 * Ui.scale);
        fix.setMinHeight(dp(48));
        TextView black = Ui.button(this, "Black screen", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { openBlackScreen(); }
        });
        black.setTag("s:black");
        TextView end = Ui.button(this, "End", Ui.DANGER, new View.OnClickListener() {
            @Override public void onClick(View v) { Prefs.endSession(MainActivity.this); refresh(); }
        });
        end.setTag("s:end");
        row.addView(fix, Ui.weight(this, 1.3f, 0));
        LinearLayout.LayoutParams bp = Ui.weight(this, 1f, 0);
        bp.leftMargin = dp(8);
        row.addView(black, bp);
        LinearLayout.LayoutParams ep = Ui.weight(this, 0.6f, 0);
        ep.leftMargin = dp(8);
        row.addView(end, ep);
        c.addView(row);
        sessionBox.addView(c, Ui.matchWrap(this, 14));
    }

    private void renderStatus(final Display tv, AudioDeviceInfo hdmi, List<Controllers.Pad> pads, boolean wiredDs) {
        statusBox.removeAllViews();
        LinearLayout card = Ui.card(this);
        card.setPadding(dp(8), dp(8), dp(8), dp(8));

        // Chromecast
        Chromecast.Session cs = Chromecast.session();
        if (cs != null) {
            card.addView(statusRow("st:cc", cs.state.error == null ? Ui.GREEN : Ui.YELLOW, Chromecast.heading(cs),
                    (cs.state.title.isEmpty() ? "Plays on the TV by itself. Tap Stop to end it." : cs.state.title)
                            + (cs.state.guardNote == null ? "" : "\n🛡 " + cs.state.guardNote), "⏹ Stop",
                    new View.OnClickListener() { @Override public void onClick(View v) { stopChromecast(); } }));
            if (WatchActivity.canWatch()) {
                card.addView(statusRow("st:watch", Ui.GREEN, "📱 Watch it on this phone too",
                        "Check in from another room. Starts muted; the TV keeps playing either way.", "Watch",
                        new View.OnClickListener() { @Override public void onClick(View v) { startActivity(WatchActivity.intent(MainActivity.this)); } }));
            }
        }

        // TV
        if (tv != null) {
            boolean wl = TvQuality.isWireless(tv);
            String best = TvQuality.modeText(TvQuality.bestMode(tv));
            card.addView(statusRow("st:tv", Ui.GREEN, wl ? "TV connected wirelessly" : "TV connected · own screen (DeX)",
                    Displays.name(tv) + " · " + Displays.describe(tv)
                            + "\nBest picture: " + best + (TvQuality.gameModeSupported(tv) ? " · TV Game Mode during games" : "")
                            + (TvQuality.limitText(tv) != null ? "\n⚠ Sharpest mode isn't smooth on this connection: tap Details" : "")
                            + (wl ? "\nWi-Fi adds a little lag; the cable is best for games." : ""), "Details",
                    new View.OnClickListener() { @Override public void onClick(View v) { tvInfo(tv); } }));
        } else if (Displays.mirroring(this)) {
            card.addView(statusRow("st:tv", Ui.YELLOW, "Casting by mirroring (Smart View)",
                    "The TV only copies the phone, so nothing can keep playing there while you use other apps. Use Wireless DeX in Quick settings for a separate TV screen.", "How",
                    new View.OnClickListener() { @Override public void onClick(View v) { Cast.open(MainActivity.this); } }));
        } else if (hdmi != null) {
            card.addView(statusRow("st:tv", Ui.YELLOW, "TV connected in Screen mirroring",
                    "Mirroring copies the Fold's screen, so a 16:9 TV gets black bars. Switch to DeX so the TV gets its own screen.", "How",
                    new View.OnClickListener() { @Override public void onClick(View v) { Help.extend(MainActivity.this); } }));
        } else {
            card.addView(statusRow("st:tv", Ui.RED, "No TV found",
                    "Cable: USB-C hub HDMI → TV, hub → phone. Or wirelessly: Wireless DeX in Quick settings.", "Connect",
                    new View.OnClickListener() { @Override public void onClick(View v) { connectChoice(); } }));
        }

        // Controller
        if (!pads.isEmpty()) {
            Controllers.Pad p = pads.get(0);
            String detail = p.label() + " · " + p.connection();
            if (p.battery >= 0) detail += " · " + Math.round(p.battery * 100) + "%" + (p.charging ? " charging" : "");
            if (pads.size() > 1) detail += "\n+" + (pads.size() - 1) + " more controller" + (pads.size() > 2 ? "s" : "");
            card.addView(statusRow("st:pad", Ui.GREEN, "Controller ready", detail, "Test",
                    new View.OnClickListener() { @Override public void onClick(View v) { startActivity(new Intent(MainActivity.this, ControllerTestActivity.class)); } }));
        } else if (wiredDs) {
            card.addView(statusRow("st:pad", Ui.YELLOW, "Controller plugged in but not active",
                    "The DualSense is on USB but Android can't use it right now. Unplug it, wait 2 seconds, plug it back in.", "Help",
                    new View.OnClickListener() { @Override public void onClick(View v) { Help.pad(MainActivity.this); } }));
        } else {
            card.addView(statusRow("st:pad", Ui.YELLOW, "No controller",
                    "Bluetooth: hold PS + Create until the light flashes, then pair. Wired: plug into the hub.", "Pair",
                    new View.OnClickListener() { @Override public void onClick(View v) { Help.pad(MainActivity.this); } }));
        }

        // Sound
        if (tv == null && hdmi == null && !Displays.mirroring(this)) {
            card.addView(statusRow("st:snd", Ui.DIM, "Sound", "Connect the TV to check where game sound goes.", null, null));
        } else if (!routeKnown) {
            card.addView(statusRow("st:snd", Ui.DIM, "Checking sound…", "Finding out where game sound goes.", null, null));
        } else {
            int k = AudioCheck.kind(route);
            View.OnClickListener fix = new View.OnClickListener() { @Override public void onClick(View v) { fixSound(); } };
            if (k == AudioCheck.KIND_TV) {
                card.addView(statusRow("st:snd", Ui.GREEN, "Game sound → TV", "Sound plays through the TV speakers.", "Test",
                        new View.OnClickListener() { @Override public void onClick(View v) { testSound(); } }));
            } else if (k == AudioCheck.KIND_CONTROLLER) {
                card.addView(statusRow("st:snd", Ui.RED, "Game sound → your controller",
                        "The wired PS5 controller is acting as the speaker.", "Fix", fix));
            } else if (k == AudioCheck.KIND_SPEAKER) {
                card.addView(statusRow("st:snd", Ui.RED, "Game sound → phone speaker",
                        "The TV is connected but sound isn't going to it.", "Fix", fix));
            } else if (k == AudioCheck.KIND_UNKNOWN) {
                card.addView(statusRow("st:snd", Ui.DIM, "Sound: couldn't check",
                        "Use Test TV sound below.", "Test", new View.OnClickListener() { @Override public void onClick(View v) { testSound(); } }));
            } else {
                card.addView(statusRow("st:snd", Ui.YELLOW, "Game sound → " + AudioCheck.label(route),
                        "Want it on the TV instead?", "Change", fix));
            }
        }
        statusBox.addView(card);
    }

    private View statusRow(String tag, int color, String title, String detail, String action, View.OnClickListener l) {
        LinearLayout row = Ui.hbox(this);
        row.setTag(tag);
        row.setPadding(dp(10), dp(12), dp(10), dp(12));
        if (l != null) {
            row.setBackground(Ui.focusable(this, Ui.CARD, 14));
            row.setFocusable(true);
            row.setClickable(true);
            row.setOnClickListener(l);
        }
        row.addView(Ui.dot(this, color));
        LinearLayout texts = Ui.vbox(this);
        texts.addView(Ui.text(this, title, 17, Ui.TEXT, true));
        if (detail != null) texts.addView(Ui.text(this, detail, 14, Ui.SUB, false));
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (action != null) {
            TextView a = Ui.text(this, action + " ›", 15, Ui.BLUE_HI, true);
            a.setPadding(dp(10), 0, dp(4), 0);
            row.addView(a);
        }
        return row;
    }

    // ------------------------------------------------------------------ play button

    private void renderPlayButton() {
        final Prefs.Game g = defaultGame();
        final String armsx2 = GameLauncher.firstInstalled(this, GameLauncher.ARMSX2);
        if (g != null) {
            playButton.setText("▶  Play " + g.title);
            playButton.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { playGame(g); } });
        } else if (armsx2 != null) {
            playButton.setText("▶  Open ARMSX2 on the TV");
            playButton.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { playApp(armsx2); } });
        } else {
            final List<String> apps = GameLauncher.tvApps(this);
            if (!apps.isEmpty()) {
                final String p = apps.get(0);
                playButton.setText("▶  Open " + GameLauncher.label(this, p) + " on the TV");
                playButton.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { playApp(p); } });
            } else {
                playButton.setText("Get ARMSX2 (free PS2 emulator)");
                playButton.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { GameLauncher.openStore(MainActivity.this, GameLauncher.ARMSX2[0]); }
                });
            }
        }
    }

    private Prefs.Game defaultGame() {
        String last = Prefs.lastPlayed(this);
        List<Prefs.Game> mine = Prefs.games(this);
        List<Prefs.Game> lib = library != null && library.status == Armsx2Library.OK ? library.games : new ArrayList<Prefs.Game>();
        if (last != null) {
            for (Prefs.Game g : mine) if (g.key().equals(last) && GameLauncher.installed(this, g.pkg)) return g;
            for (Prefs.Game g : lib) if (g.key().equals(last)) return g;
        }
        for (Prefs.Game g : mine) if (GameLauncher.installed(this, g.pkg)) return g;
        return lib.isEmpty() ? null : lib.get(0);
    }

    private void playGame(Prefs.Game g) {
        if (!GameLauncher.installed(this, g.pkg)) {
            Ui.info(this, g.title, GameLauncher.label(this, g.pkg) + " isn't installed any more.");
            return;
        }
        Prefs.setLastPlayed(this, g.key());
        GameLauncher.play(this, GameLauncher.gameIntent(this, g), g.pkg, g.title, g.key());
    }

    private void playApp(String pkg) {
        if (Displays.findTv(this) == null && !Displays.mirroring(this)) { castAppChoice(pkg); return; }
        GameLauncher.play(this, GameLauncher.appIntent(this, pkg), pkg, GameLauncher.label(this, pkg));
    }

    /** Apps known to have their own Chromecast button. */
    static final String[] CAST_APPS = {"com.google.android.youtube", "com.google.android.apps.youtube.unplugged",
            "com.google.android.apps.youtube.music", "com.netflix.mediaclient", "com.disney.disneyplus", "com.wbd.stream",
            "com.hbo.hbonow", "com.hulu.plus", "com.peacocktv.peacockandroid", "com.amazon.avod.thirdpartyclient", "com.cbs.app",
            "com.spotify.music", "tv.twitch.android.app", "com.espn.score_center", "com.plexapp.android", "com.google.android.videos",
            "com.pandora.android", "com.fubo.firetv.screen", "com.fubotv.android", "com.sling", "com.tubitv", "com.pluto.tv",
            "com.crunchyroll.crunchyroid", "com.discovery.discoveryplus.mobile", "com.apple.atve.androidtv.appletv", "com.nbaimd.gametime.nba2011"};

    static boolean hasCastButton(String pkg) {
        for (String p : CAST_APPS) if (p.equals(pkg)) return true;
        return false;
    }

    /**
     * No separate TV screen (e.g. a TV reached only over Chromecast): any app can still get to the TV, either with
     * its own Cast button (the TV streams it by itself, phone free) or by mirroring the whole phone.
     */
    private void castAppChoice(final String pkg) {
        final String label = GameLauncher.label(this, pkg);
        boolean cast = hasCastButton(pkg);
        String msg = (cast
                ? label + " has its own Chromecast button. Open it, start what you want to watch, tap the Cast icon (a screen with waves) and pick your TV. The TV plays it by itself, so your phone stays free.\n\n"
                : "No TV screen is connected by cable or Wireless DeX. Ways to get " + label + " on a Chromecast TV:\n\n"
                        + "• If the app has a Cast icon (a screen with waves), tap it and pick your TV. The phone stays free.\n"
                        + "• If not: mirror the whole phone. In the Google Home app, tap your TV and choose “Cast my screen”. The TV copies the phone, so you can't use other apps meanwhile, and it lags too much for games.\n\n")
                + "For games, the HDMI cable through the hub is still best.";
        Ui.show(Ui.dialog(this).setTitle("Show " + label + " on the TV")
                .setMessage(msg)
                .setPositiveButton(cast ? "Open " + label : "Open app", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        Intent i = GameLauncher.appIntent(MainActivity.this, pkg);
                        if (i == null || !AudioCheck.start(MainActivity.this, i)) { Ui.toast(MainActivity.this, "Couldn't open " + label + "."); return; }
                        Ui.toast(MainActivity.this, "Tap the Cast icon in " + label + " and pick your TV.");
                    }
                })
                .setNeutralButton("Mirror whole phone", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { mirrorPhone(); }
                })
                .setNegativeButton("Cancel", null));
    }

    /** Phone-screen mirroring to a Chromecast TV goes through Google Home ("Cast my screen"). */
    private void mirrorPhone() {
        if (GoogleHome.installed(this) && GoogleHome.open(this)) {
            Ui.toast(this, "In Google Home, tap your TV, then “Cast my screen”. Then open the app you want.");
            return;
        }
        Ui.show(Ui.dialog(this).setTitle("Mirror the phone to a Chromecast TV")
                .setMessage("Install Google's free Google Home app, open it, tap your TV and choose “Cast my screen”. Then open any app; the TV copies the phone.\n\n"
                        + "Tip: apps with a Cast icon (YouTube, Netflix, Spotify…) are better: the TV plays them by itself and your phone stays free.")
                .setPositiveButton("Get Google Home", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { GoogleHome.open(MainActivity.this); }
                })
                .setNegativeButton("Close", null));
    }

    // ------------------------------------------------------------------ warnings

    private void renderWarnings(Display tv, AudioDeviceInfo padAudio, Boolean usbOff, boolean wiredDs) {
        warnBox.removeAllViews();
        if (padAudio != null && !Boolean.TRUE.equals(usbOff)) {
            warnCard("w:padaudio", Ui.RED, "Your wired controller can steal the TV sound",
                    "Over USB a PS5 controller is also a sound card (it has a speaker and headphone jack), and Android can send game audio to it instead of the TV.",
                    "Fix it", new View.OnClickListener() { @Override public void onClick(View v) { Help.controllerAudio(MainActivity.this); } });
        }
        if (tv != null && Device.hasDexScreenOffBug() && !Prefs.dismissed(this, "dexbug")) {
            warnCard("w:dexbug", Ui.YELLOW, "Your One UI has the DeX controller bug",
                    "On One UI 8.0, controller sticks and D-pad stop working when the phone screen turns off. TV Play's black screen keeps it awake with the pixels off. Updating to One UI 8.5 or newer fixes it for good.",
                    "Got it", new View.OnClickListener() { @Override public void onClick(View v) { Prefs.dismiss(MainActivity.this, "dexbug"); refresh(); } });
        }
        if (wiredDs && GameLauncher.firstInstalled(this, GameLauncher.ARMSX2) != null && !Prefs.dismissed(this, "usbpopup")) {
            warnCard("w:usbpopup", Ui.BLUE, "Wired controller + ARMSX2",
                    "ARMSX2 asks permission to use a wired PS5 controller (for rumble). That pop-up can show up on the PHONE while you're watching the TV, and the controller won't reach the game until it's answered. Tap Allow when you see it. Bluetooth avoids it.",
                    "Got it", new View.OnClickListener() { @Override public void onClick(View v) { Prefs.dismiss(MainActivity.this, "usbpopup"); refresh(); } });
        }
    }

    private void warnCard(String tag, int color, String title, String body, String action, View.OnClickListener l) {
        LinearLayout c = Ui.card(this);
        c.setBackground(Ui.round(this, Ui.CARD, 18, color, 1.5f));
        LinearLayout top = Ui.hbox(this);
        top.addView(Ui.dot(this, color));
        top.addView(Ui.text(this, title, 16, Ui.TEXT, true), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        c.addView(top);
        TextView b = Ui.text(this, body, 14, Ui.SUB, false);
        b.setPadding(0, dp(6), 0, dp(10));
        c.addView(b);
        TextView btn = Ui.button(this, action, Ui.NORMAL, l);
        btn.setTag(tag);
        btn.setMinHeight(dp(44));
        c.addView(btn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        warnBox.addView(c, Ui.matchWrap(this, 12));
    }

    // ------------------------------------------------------------------ games

    /** One list: your game files first, then apps (emulators or any app you added). */
    private void renderGames() {
        gamesBox.removeAllViews();
        List<View> tiles = new ArrayList<>();
        List<Prefs.Game> games = Prefs.games(this);
        for (Prefs.Game g : games) tiles.add(gameTile(g, false));
        for (String p : GameLauncher.tvApps(this)) tiles.add(appTile(p));
        if (games.isEmpty()) {
            TextView t = Ui.text(this, "Tip: “+ Add game” picks a game file (like a .iso or .chd you made from your own disc) so it opens straight into the game. “+ Add app” puts any app here.",
                    13, Ui.DIM, false);
            t.setPadding(dp(4), 0, dp(4), dp(10));
            gamesBox.addView(t);
        }
        if (!tiles.isEmpty()) grid(gamesBox, tiles, columns());
    }

    private void renderLibrary() {
        libraryBox.removeAllViews();
        final String pkg = GameLauncher.firstInstalled(this, GameLauncher.ARMSX2);
        if (pkg == null || library == null) return;
        if (library.status == Armsx2Library.OK) {
            if (library.games.isEmpty()) return;
            List<String> saved = new ArrayList<>();
            for (Prefs.Game g : Prefs.games(this)) saved.add(g.key());
            List<View> tiles = new ArrayList<>();
            for (Prefs.Game g : library.games) {
                if (saved.contains(g.key())) continue;
                tiles.add(gameTile(g, true));
                if (tiles.size() >= 8) break;
            }
            if (tiles.isEmpty()) return;
            libraryBox.addView(Ui.section(this, "Recently played in ARMSX2"));
            grid(libraryBox, tiles, columns());
        } else if (library.status == Armsx2Library.NEEDS_ACCESS || library.status == Armsx2Library.DECLINED) {
            if (Prefs.dismissed(this, "libcard")) return;
            LinearLayout c = Ui.card(this);
            c.addView(Ui.text(this, "Show your ARMSX2 games here", 16, Ui.TEXT, true));
            TextView b = Ui.text(this, "ARMSX2 can share its recently played list with TV Play, so your games start in one tap. ARMSX2 will ask you once.",
                    14, Ui.SUB, false);
            b.setPadding(0, dp(6), 0, dp(10));
            c.addView(b);
            LinearLayout row = Ui.hbox(this);
            TextView yes = Ui.button(this, "Connect ARMSX2", Ui.PRIMARY, new View.OnClickListener() {
                @Override public void onClick(View v) { requestLibraryAccess(pkg); }
            });
            yes.setTag("lib:connect");
            yes.setTextSize(15 * Ui.scale);
            yes.setMinHeight(dp(48));
            TextView no = Ui.button(this, "Not now", Ui.NORMAL, new View.OnClickListener() {
                @Override public void onClick(View v) { Prefs.dismiss(MainActivity.this, "libcard"); refresh(); }
            });
            no.setTag("lib:no");
            row.addView(yes, Ui.weight(this, 1.4f, 0));
            LinearLayout.LayoutParams np = Ui.weight(this, 1f, 0);
            np.leftMargin = dp(8);
            row.addView(no, np);
            c.addView(row);
            libraryBox.addView(c, Ui.matchWrap(this, 12));
        }
    }

    private void requestLibraryAccess(String pkg) {
        try {
            startActivityForResult(Armsx2Library.accessRequest(pkg), REQ_LIB);
        } catch (ActivityNotFoundException e) {
            Ui.info(this, "ARMSX2", "This ARMSX2 version can't share its game list yet. Update ARMSX2, or add games with “+ Add game”.");
        } catch (RuntimeException e) {
            Ui.info(this, "ARMSX2", "ARMSX2 didn't answer. Open ARMSX2 once, then try again.");
        }
    }

    private View gameTile(final Prefs.Game g, final boolean lib) {
        LinearLayout t = Ui.vbox(this);
        t.setTag("game:" + g.key());
        t.setBackground(Ui.focusable(this, Ui.CARD, 16));
        t.setPadding(dp(14), dp(14), dp(14), dp(14));
        t.setMinimumHeight(dp(96));
        t.setFocusable(true);
        t.setClickable(true);
        t.setLongClickable(true);
        TextView title = Ui.text(this, g.title, 16, Ui.TEXT, true);
        Ui.ellipsize(title, 3);
        TextView sub = Ui.text(this, "▶ " + GameLauncher.label(this, g.pkg), 12, Ui.SUB, false);
        sub.setPadding(0, dp(6), 0, 0);
        Ui.ellipsize(sub, 1);
        t.addView(title);
        t.addView(sub);
        t.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { playGame(g); } });
        t.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { gameMenu(g, lib); return true; }
        });
        return t;
    }

    private void gameMenu(final Prefs.Game g, final boolean lib) {
        String[] items = lib ? new String[]{"Play on the TV", "Save to Your games"}
                : new String[]{"Play on the TV", "Rename", "Remove"};
        Ui.show(Ui.dialog(this).setTitle(g.title).setItems(items, new android.content.DialogInterface.OnClickListener() {
            @Override public void onClick(android.content.DialogInterface d, int which) {
                if (which == 0) playGame(g);
                else if (lib) {
                    Prefs.Game copy = new Prefs.Game();
                    copy.id = UUID.randomUUID().toString();
                    copy.title = g.title;
                    copy.pkg = g.pkg;
                    copy.uri = g.uri;
                    copy.owned = false;
                    copy.fromLibrary = true;
                    Prefs.addGame(MainActivity.this, copy);
                    refresh();
                } else if (which == 1) rename(g);
                else {
                    Prefs.removeGame(MainActivity.this, g.id);
                    refresh();
                }
            }
        }).setNegativeButton("Cancel", null));
    }

    private void rename(final Prefs.Game g) {
        final android.widget.EditText e = new android.widget.EditText(this);
        e.setText(g.title);
        e.setSingleLine(true);
        e.setSelectAllOnFocus(true);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(e);
        Ui.show(Ui.dialog(this).setTitle("Rename").setView(box)
                .setPositiveButton("Save", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        String t = e.getText().toString().trim();
                        if (!t.isEmpty()) Prefs.renameGame(MainActivity.this, g.id, t);
                        refresh();
                    }
                }).setNegativeButton("Cancel", null));
    }

    private void addGame() {
        final List<String> emus = GameLauncher.fileEmulators(this);
        if (emus.isEmpty()) {
            Ui.show(Ui.dialog(this).setTitle("Install a PS2 emulator first")
                    .setMessage("TV Play starts your games in an emulator. ARMSX2 is free on the Play Store and plays PS2 games. You also need your own PS2 BIOS and game files.")
                    .setPositiveButton("Get ARMSX2", new android.content.DialogInterface.OnClickListener() {
                        @Override public void onClick(android.content.DialogInterface d, int w) { GameLauncher.openStore(MainActivity.this, GameLauncher.ARMSX2[0]); }
                    }).setNegativeButton("Cancel", null));
            return;
        }
        if (emus.size() == 1) {
            pickFile(emus.get(0));
            return;
        }
        String[] names = new String[emus.size()];
        for (int i = 0; i < names.length; i++) names[i] = GameLauncher.label(this, emus.get(i));
        Ui.show(Ui.dialog(this).setTitle("Which emulator plays it?").setItems(names, new android.content.DialogInterface.OnClickListener() {
            @Override public void onClick(android.content.DialogInterface d, int which) { pickFile(emus.get(which)); }
        }));
    }

    private void pickFile(String pkg) {
        Prefs.sp(this).edit().putString("pick.pkg", pkg).apply();
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (ActivityNotFoundException e) {
            Ui.info(this, "Add game", "No file picker is available on this phone.");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_LIB) {
            library = null;
            loadLibrary();
            return;
        }
        if (req != REQ_PICK || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
        }
        String pkg = Prefs.sp(this).getString("pick.pkg", null);
        if (pkg == null) pkg = GameLauncher.firstInstalled(this, GameLauncher.ARMSX2);
        if (pkg == null) return;
        String name = Armsx2Library.displayName(this, uri);
        Prefs.Game g = new Prefs.Game();
        g.id = UUID.randomUUID().toString();
        g.title = Armsx2Library.cleanTitle(name);
        g.pkg = pkg;
        g.uri = uri.toString();
        g.owned = true;
        Prefs.addGame(this, g);
        Prefs.setLastPlayed(this, g.key());
        refresh();
        String extra = Armsx2Library.looksLikeGameFile(name) ? "" : "\n\nThat file doesn't look like a game disc (.iso, .chd, .cso…). If it doesn't start, pick the game file itself.";
        Ui.info(this, "Added " + g.title, "Tap it (or the big Play button) to start it full screen on the TV." + extra);
    }

    // ------------------------------------------------------------------ apps

    private void renderApps() {
        // Apps are drawn together with the games in renderGames().
    }

    private View appTile(final String pkg) {
        LinearLayout t = Ui.vbox(this);
        t.setGravity(Gravity.CENTER_HORIZONTAL);
        t.setTag("app:" + pkg);
        t.setBackground(Ui.focusable(this, Ui.CARD, 16));
        t.setPadding(dp(8), dp(12), dp(8), dp(12));
        t.setMinimumHeight(dp(96));
        t.setFocusable(true);
        t.setClickable(true);
        ImageView iv = new ImageView(this);
        try {
            Drawable d = getPackageManager().getApplicationIcon(pkg);
            iv.setImageDrawable(d);
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        t.addView(iv, new LinearLayout.LayoutParams(dp(40), dp(40)));
        final String label = GameLauncher.label(this, pkg);
        TextView l = Ui.text(this, label, 13, Ui.TEXT, false);
        l.setGravity(Gravity.CENTER);
        l.setPadding(0, dp(6), 0, 0);
        Ui.ellipsize(l, 2);
        t.addView(l);
        t.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { playApp(pkg); } });
        if (Prefs.extraApps(this).contains(pkg)) {
            t.setLongClickable(true);
            t.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    Ui.show(Ui.dialog(MainActivity.this).setTitle(label).setItems(new String[]{"Open on the TV", "Remove from TV Play"},
                            new android.content.DialogInterface.OnClickListener() {
                                @Override public void onClick(android.content.DialogInterface d, int w) {
                                    if (w == 0) playApp(pkg);
                                    else { Prefs.removeExtraApp(MainActivity.this, pkg); refresh(); }
                                }
                            }));
                    return true;
                }
            });
        }
        return t;
    }

    /** Scrolls the list so the tile with [tag] is on screen and focuses it (so the controller lands on it too). */
    private void showTile(final String tag) {
        content.post(new Runnable() {
            @Override public void run() {
                View t = content.findViewWithTag(tag);
                if (t == null) return;
                t.requestRectangleOnScreen(new android.graphics.Rect(0, 0, t.getWidth(), t.getHeight()), true);
                if (t.isFocusable()) t.requestFocus();
            }
        });
    }

    /** Every app on the phone, with a search box. Tap to add it to "Games & apps on the TV". */
    private void pickApp() {
        PackageManager pm = getPackageManager();
        Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> all = new ArrayList<>(pm.queryIntentActivities(q, 0));
        final List<String[]> pairs = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        for (ResolveInfo r : all) {
            String p = r.activityInfo.packageName;
            if (getPackageName().equals(p) || seen.contains(p)) continue;
            seen.add(p);
            pairs.add(new String[]{String.valueOf(r.loadLabel(pm)), p});
        }
        Collections.sort(pairs, new Comparator<String[]>() {
            @Override public int compare(String[] a, String[] b) { return a[0].compareToIgnoreCase(b[0]); }
        });
        final List<String> added = GameLauncher.tvApps(this);
        final List<String[]> shown = new ArrayList<>(pairs);
        final android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<String>());
        final Runnable fill = new Runnable() {
            @Override public void run() {
                adapter.clear();
                for (String[] pr : shown) adapter.add((added.contains(pr[1]) ? "✓  " : "") + pr[0]);
                adapter.notifyDataSetChanged();
            }
        };
        fill.run();
        LinearLayout box = Ui.vbox(this);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        final android.widget.EditText search = new android.widget.EditText(this);
        search.setHint("Search apps");
        search.setSingleLine(true);
        search.setTag("app:search");
        box.addView(search, Ui.matchWrap(this, 0));
        android.widget.ListView list = new android.widget.ListView(this);
        list.setTag("app:list");
        list.setAdapter(adapter);
        box.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(380)));
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable e) {
                String f = e.toString().trim().toLowerCase(java.util.Locale.ROOT);
                shown.clear();
                for (String[] pr : pairs) if (f.isEmpty() || pr[0].toLowerCase(java.util.Locale.ROOT).contains(f)) shown.add(pr);
                fill.run();
            }
        });
        final android.app.AlertDialog[] dlg = new android.app.AlertDialog[1];
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override public void onItemClick(android.widget.AdapterView<?> p, View v, int pos, long id) {
                if (pos >= shown.size()) return;
                String pkg = shown.get(pos)[1];
                if (!added.contains(pkg)) Prefs.addExtraApp(MainActivity.this, pkg);
                Ui.toast(MainActivity.this, "Added " + shown.get(pos)[0] + ". Tap it to open it on the TV.");
                if (dlg[0] != null) dlg[0].dismiss();
                refresh();
                showTile("app:" + pkg);
            }
        });
        dlg[0] = Ui.show(Ui.dialog(this).setTitle("Add any app to the TV").setView(box).setNegativeButton("Cancel", null));
    }

    // ------------------------------------------------------------------ tools

    private void renderTools(Display tv) {
        toolsBox.removeAllViews();
        List<View> t = new ArrayList<>();
        // Things you do first, then (only when they apply) casting and the TV, then settings and info.
        t.add(tool("tool:test", "🎮  Test controller", new View.OnClickListener() {
            @Override public void onClick(View v) { startActivity(new Intent(MainActivity.this, ControllerTestActivity.class)); }
        }));
        t.add(tool("tool:fix", "⚡  Fix controller now", new View.OnClickListener() {
            @Override public void onClick(View v) { fixControllerNow(); }
        }));
        t.add(tool("tool:sound", "🔊  Test TV sound", new View.OnClickListener() {
            @Override public void onClick(View v) { testSound(); }
        }));
        if (tv != null) {
            t.add(tool("tool:pic", "🖼  Picture check", new View.OnClickListener() {
                @Override public void onClick(View v) { pictureCheck(); }
            }));
        }
        // The one tile that opens the browser (the TV Browser remote, with YouTube inside it).
        t.add(tool("tool:browser", "🌐  Open the browser (web & YouTube)", new View.OnClickListener() {
            @Override public void onClick(View v) { startActivity(new Intent(MainActivity.this, BrowserActivity.class)); }
        }));
        t.add(tool("tool:castmenu", "📡  Connect & cast to a TV", new View.OnClickListener() {
            @Override public void onClick(View v) { castMenu(); }
        }));
        if (tv != null || onTv) {
            t.add(tool("tool:move", onTv ? "📱  Move this menu to the phone" : "📺  Show this menu on the TV", new View.OnClickListener() {
                @Override public void onClick(View v) { moveMenu(); }
            }));
        }
        t.add(tool("tool:setup", "🛠  Setup & fixes", new View.OnClickListener() {
            @Override public void onClick(View v) { startActivity(new Intent(MainActivity.this, SetupActivity.class)); }
        }));
        t.add(tool("tool:settings", "⚙  Settings", new View.OnClickListener() {
            @Override public void onClick(View v) { settings(); }
        }));
        t.add(tool("tool:log", "🧾  Log (what happened, errors)", new View.OnClickListener() {
            @Override public void onClick(View v) { TvLog.show(MainActivity.this); }
        }));
        t.add(tool("tool:privacy", "🔒  Privacy & data", new View.OnClickListener() {
            @Override public void onClick(View v) { PrivacyTools.show(MainActivity.this); }
        }));
        t.add(tool("tool:credits", "ⓘ  Credits & licenses", new View.OnClickListener() {
            @Override public void onClick(View v) { Credits.show(MainActivity.this); }
        }));
        grid(toolsBox, t, onTv ? 3 : 2);
    }

    static final String CAST_DEX = "📺  Wireless DeX (TV gets its own screen)", CAST_CONNECT = "🔗  Connect a smart TV or Chromecast (Wi-Fi)", CAST_STOP = "⏹  Stop what's casting",
            CAST_HOME = "🏠  Find the TV in Google Home";

    /** Everything about casting in one list; the Chromecast items only once a Chromecast TV has been used. */
    void castMenu() {
        final List<String> items = new ArrayList<>();
        items.add(CAST_CONNECT);
        items.add(CAST_DEX);
        if (Chromecast.session() != null || Chromecast.lastDevice(this) != null) {
            items.add(CAST_STOP);
            Chromecast.Device d = Chromecast.session() != null ? Chromecast.session().device : Chromecast.lastDevice(this);
            if (d.cast()) items.add(CAST_HOME);
        }
        Ui.show(Ui.dialog(this).setTitle("Connect & cast")
                .setItems(items.toArray(new String[0]), new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        String it = items.get(w);
                        if (CAST_CONNECT.equals(it)) connectTv();
                        else if (CAST_DEX.equals(it)) Cast.open(MainActivity.this);
                        else if (CAST_STOP.equals(it)) stopChromecast();
                        else GoogleHome.show(MainActivity.this);
                    }
                })
                .setNegativeButton("Close", null));
    }

    static final String[] SETTINGS = {
            "Full-screen games on TV",
            "Black phone screen during games",
            "Keep running in background",
            "Auto best picture & TV Game Mode",
            "Match the TV to the video's frame rate (smooth films)"};

    /** The on/off settings, in one place. Each switch applies as soon as you tap it; nothing changes otherwise. */
    void settings() {
        final boolean[] on = {Prefs.fullscreenOnTv(this), Prefs.blackScreen(this), Prefs.background(this), Prefs.bestPicture(this), Prefs.matchFrameRate(this)};
        Ui.show(Ui.dialog(this).setTitle("Settings")
                .setMultiChoiceItems(SETTINGS, on, new android.content.DialogInterface.OnMultiChoiceClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int which, boolean now) { applySetting(which, now); }
                })
                .setPositiveButton("Done", null)
                .setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
                    @Override public void onDismiss(android.content.DialogInterface d) { refresh(); }
                }));
    }

    void applySetting(int which, boolean now) {
        switch (which) {
            case 0:
                Prefs.setFullscreenOnTv(this, now);
                break;
            case 1:
                Prefs.setBlackScreen(this, now);
                if (!now) Ui.info(this, "Black screen off",
                        "Without it, the phone screen can time out during play. On One UI 8.0 that freezes the controller's sticks in DeX, and touches on the phone won't be caught.");
                break;
            case 2:
                Prefs.setBackground(this, now);
                if (now) TvPlayService.start(this); else TvPlayService.stop(this);
                break;
            case 3:
                Prefs.setBestPicture(this, now);
                ControllerGuardService.sessionChanged();
                break;
            case 4:
                Prefs.setMatchFrameRate(this, now);
                break;
            default:
                break;
        }
    }

    private View tool(String tag, String label, View.OnClickListener l) {
        TextView b = Ui.button(this, label, Ui.NORMAL, l);
        b.setTag(tag);
        b.setTextSize(15 * Ui.scale);
        b.setMinHeight(dp(64));
        return b;
    }

    private void grid(LinearLayout box, List<View> items, int cols) {
        LinearLayout row = null;
        for (int i = 0; i < items.size(); i++) {
            if (i % cols == 0) {
                row = Ui.hbox(this);
                row.setGravity(Gravity.TOP);
                row.setBaselineAligned(false);
                box.addView(row, Ui.matchWrap(this, i == 0 ? 0 : 10));
            }
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (i % cols != 0) p.leftMargin = dp(10);
            row.addView(items.get(i), p);
        }
        int rem = items.size() % cols;
        if (rem != 0 && row != null) {
            // Empty slots keep the last tiles the same width as the rest. They must stretch with the row
            // (MATCH_PARENT) like the tiles do; a fixed 1-pixel spacer squashed the whole row to a thin line.
            for (int k = rem; k < cols; k++) {
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                p.leftMargin = dp(10);
                View spacer = new View(this);
                spacer.setVisibility(View.INVISIBLE);
                row.addView(spacer, p);
            }
        }
    }

    // ------------------------------------------------------------------ actions

    private void fixControllerNow() {
        if (GameLauncher.refocus(this)) Ui.toast(this, "Controller sent back to the TV game");
        else if (Displays.findTv(this) == null) Ui.toast(this, Displays.mirroring(this)
                ? "The TV only mirrors the phone. Use Wireless DeX in Quick settings for a separate TV screen."
                : "No TV screen found. Is DeX on (not Screen mirroring)?");
        else Ui.toast(this, "Start a game from TV Play first, then this button can bring the controller back to it.");
    }

    private void openBlackScreen() {
        Intent np = new Intent(this, NowPlayingActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions o = ActivityOptions.makeBasic();
        o.setLaunchDisplayId(Display.DEFAULT_DISPLAY);
        try {
            startActivity(np, o.toBundle());
        } catch (RuntimeException e) {
            startActivity(np);
        }
    }

    private void moveMenu() {
        Display target = onTv ? null : Displays.findTv(this);
        ActivityOptions o = ActivityOptions.makeBasic();
        o.setLaunchDisplayId(target == null ? Display.DEFAULT_DISPLAY : target.getDisplayId());
        Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i, o.toBundle());
        } catch (RuntimeException e) {
            Ui.toast(this, "Android didn't allow moving the menu.");
        }
    }

    private void tvInfo(final Display tv) {
        Ui.show(Ui.dialog(this).setTitle(Displays.name(tv))
                .setMessage(TvQuality.summary(this, tv) + "\n\nControllers: " + padSummary())
                .setPositiveButton("Picture check on TV", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { pictureCheck(); }
                })
                .setNegativeButton("OK", null));
    }

    private String padSummary() {
        List<Controllers.Pad> pads = Controllers.list(this);
        if (pads.isEmpty()) return "none connected.";
        Controllers.Pad p = pads.get(0);
        return p.label() + " by " + (p.usb ? "cable: lowest lag, no battery worries (turn on “Disable USB audio routing” so it can't take the sound)."
                : "Bluetooth: fine for nearly everything; keep it within a few metres of the phone, and plug it in if battery drops below ~15%.");
    }

    private void pictureCheck() {
        Display tv = Displays.findTv(this);
        if (tv == null) { Ui.toast(this, "Connect the TV first"); return; }
        if (PictureCheckActivity.current() == null) {
            GameLauncher.startOnTv(this, new Intent(this, PictureCheckActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), tv, true);
        }
        pictureRemote();
    }

    /** The phone side of Picture check: change pictures, hide the text, adjust the fit frame, close. Stays open. */
    private void pictureRemote() {
        LinearLayout box = Ui.vbox(this);
        int pd = dp(16);
        box.setPadding(pd, dp(8), pd, 0);
        final TextView state = Ui.text(this, "Opening on the TV…", 16, Ui.TEXT, true);
        final TextView tip = Ui.text(this, "", 14, Ui.SUB, false);
        tip.setPadding(0, dp(6), 0, dp(10));
        box.addView(state);
        box.addView(tip);
        final AlertDialog[] dlg = new AlertDialog[1];
        final Runnable[] tick = new Runnable[1];
        View.OnClickListener prev = new View.OnClickListener() { @Override public void onClick(View v) { PictureCheckActivity p = PictureCheckActivity.current(); if (p != null) p.prev(); tick[0].run(); } };
        View.OnClickListener next = new View.OnClickListener() {
            @Override public void onClick(View v) {
                PictureCheckActivity p = PictureCheckActivity.current();
                if (p != null) p.next();
                else {
                    Display t = Displays.findTv(MainActivity.this);
                    if (t != null) GameLauncher.startOnTv(MainActivity.this, new Intent(MainActivity.this, PictureCheckActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), t, true);
                }
                tick[0].run();
            }
        };
        View.OnClickListener text = new View.OnClickListener() { @Override public void onClick(View v) { PictureCheckActivity p = PictureCheckActivity.current(); if (p != null) p.toggleInfo(); tick[0].run(); } };
        View.OnClickListener less = new View.OnClickListener() { @Override public void onClick(View v) { PictureCheckActivity p = PictureCheckActivity.current(); if (p != null) p.changeInset(-1); else Prefs.setTvInset(MainActivity.this, Prefs.tvInset(MainActivity.this) - 1); tick[0].run(); } };
        View.OnClickListener more = new View.OnClickListener() { @Override public void onClick(View v) { PictureCheckActivity p = PictureCheckActivity.current(); if (p != null) p.changeInset(1); else Prefs.setTvInset(MainActivity.this, Prefs.tvInset(MainActivity.this) + 1); tick[0].run(); } };
        View.OnClickListener close = new View.OnClickListener() { @Override public void onClick(View v) { PictureCheckActivity p = PictureCheckActivity.current(); if (p != null) p.finish(); if (dlg[0] != null) dlg[0].dismiss(); } };
        box.addView(row3(Ui.button(this, "◀ Prev", Ui.NORMAL, prev), Ui.button(this, "Text", Ui.NORMAL, text), Ui.button(this, "Next ▶", Ui.PRIMARY, next)));
        TextView fitLabel = Ui.text(this, "Shrink to fit (for TVs that cut off the edges; applies to TV Play's TV Browser and screens):", 13, Ui.SUB, false);
        fitLabel.setPadding(0, dp(14), 0, dp(4));
        box.addView(fitLabel);
        final TextView fit = Ui.text(this, "", 15, Ui.TEXT, true);
        fit.setGravity(Gravity.CENTER);
        box.addView(row3(Ui.button(this, "− Less", Ui.NORMAL, less), fit, Ui.button(this, "+ More", Ui.NORMAL, more)));
        box.addView(Ui.button(this, "✕ Close on TV", Ui.DANGER, close), Ui.matchWrap(this, 14));
        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        tick[0] = new Runnable() {
            @Override public void run() {
                PictureCheckActivity p = PictureCheckActivity.current();
                fit.setText(Prefs.tvInset(MainActivity.this) + "%");
                if (p == null) {
                    state.setText("Picture check isn't on the TV");
                    tip.setText("It was closed, or the TV disconnected. Tap Next to open it again.");
                    return;
                }
                state.setText((p.pattern() + 1) + "/" + PictureCheckActivity.NAMES.length + " · " + PictureCheckActivity.NAMES[p.pattern()]
                        + (p.infoShown() ? "" : " (text hidden)"));
                String t = PictureCheckActivity.TIPS[p.pattern()];
                if (!p.fullScreen()) {
                    t = "⚠ It opened as a window (" + p.windowText() + "), so you're not seeing the whole TV. On the TV, click the window's maximize / full-screen button at its top, or double-click its title bar.\n\n" + t;
                }
                tip.setText(t);
            }
        };
        final Runnable poll = new Runnable() {
            @Override public void run() {
                if (dlg[0] == null || !dlg[0].isShowing()) return;
                tick[0].run();
                h.postDelayed(this, 800);
            }
        };
        dlg[0] = Ui.show(Ui.dialog(this).setTitle("Picture check").setView(sv).setNegativeButton("Hide remote", null));
        h.postDelayed(poll, 600);
    }

    private LinearLayout row3(View a, View b, View c) {
        LinearLayout r = Ui.hbox(this);
        r.addView(a, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams pb = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        pb.leftMargin = dp(8);
        r.addView(b, pb);
        LinearLayout.LayoutParams pc = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        pc.leftMargin = dp(8);
        r.addView(c, pc);
        return r;
    }

    /** Finds a TV on the Wi-Fi (or by its address) and makes it the one TV Play's videos and channels go to. */
    void connectTv() {
        CastUi.pickTv(this, new CastUi.TvPicked() {
            @Override public void picked(Chromecast.Device d) {
                Prefs.setChannelTarget(MainActivity.this, "cc", d);
                refresh();
                Ui.show(Ui.dialog(MainActivity.this).setTitle(d.name + " is ready")
                        .setMessage((d.cast() || !d.location.isEmpty()
                                ? "Open a page in the TV Browser, start its video and tap the blue bar: it plays on the TV. YouTube and your channels go there too."
                                : "This TV lets apps open YouTube on it. For other videos use Wireless DeX / screen mirroring or the HDMI cable.")
                                + (d.cast() ? "" : "\n\nThe first time, the TV may ask whether to allow this phone: choose Allow with its remote."
                                + (d.location.isEmpty() ? "" : " Videos reach this TV through your phone, so keep it on the Wi-Fi."))
                                + "\n\nGames and whole apps need Wireless DeX or the HDMI cable.")
                        .setPositiveButton("Open the browser", new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface x, int w) { startActivity(new Intent(MainActivity.this, BrowserActivity.class)); }
                        })
                        .setNegativeButton("Close", null));
            }
        });
    }

    private void connectChoice() {
        Ui.show(Ui.dialog(this).setTitle("Connect a TV")
                .setItems(new String[]{"With a USB-C hub (HDMI cable): best for games", "Wirelessly (Wireless DeX)",
                                "📡 Smart TV (Samsung, LG, Sony…) or Chromecast, over Wi-Fi: videos and YouTube"},
                        new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface d, int w) {
                                if (w == 0) Help.hub(MainActivity.this);
                                else if (w == 1) Cast.open(MainActivity.this);
                                else connectTv();
                            }
                        }));
    }

    private void fixSound() {
        AudioDeviceInfo pad = AudioCheck.first(this, AudioCheck.KIND_CONTROLLER);
        if (pad != null && !Boolean.TRUE.equals(AudioCheck.usbRoutingDisabled(this))) {
            Help.controllerAudio(this);
            return;
        }
        if (AudioCheck.openOutputSwitcher(this)) {
            Ui.toast(this, "Choose the TV / HDMI. In DeX you can also click the speaker icon on the TV's taskbar.");
        } else {
            Ui.info(this, "Sound", "Open Quick Settings, tap the media output button and choose the TV / HDMI.");
        }
    }

    private void testSound() {
        final AudioDeviceInfo tvOut = AudioCheck.first(this, AudioCheck.KIND_TV);
        if (tvOut == null) {
            Ui.info(this, "Test TV sound", "The TV isn't showing up as a sound output. Check the HDMI cable and that the TV is on the right input, then try again.");
            return;
        }
        AudioCheck.chime(tvOut);
        int vol = AudioCheck.mediaVolumePercent(this);
        String msg = "A chime just played on the TV." + (vol == 0 ? "\n\nYour media volume is at 0. Turn it up and try again." : "")
                + "\n\nDid you hear it from the TV?";
        Ui.show(Ui.dialog(this).setTitle("Test TV sound").setMessage(msg)
                .setPositiveButton("Yes", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        if (routeKnown && AudioCheck.kind(route) != AudioCheck.KIND_TV) {
                            Ui.show(Ui.dialog(MainActivity.this).setTitle("The TV works")
                                    .setMessage("But game sound is currently going to " + AudioCheck.label(route) + ". Send it to the TV?")
                                    .setPositiveButton("Fix", new android.content.DialogInterface.OnClickListener() {
                                        @Override public void onClick(android.content.DialogInterface d2, int w2) { fixSound(); }
                                    }).setNegativeButton("Not now", null));
                        } else {
                            Ui.toast(MainActivity.this, "TV sound is working");
                        }
                    }
                })
                .setNegativeButton("No", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        Ui.info(MainActivity.this, "No sound from the TV",
                                "• Make sure the TV isn't muted and its volume is up.\n• Try another HDMI port or cable.\n• If the TV is connected to a soundbar, check the soundbar input.\n• Some TVs need their HDMI audio format set to PCM / Auto.");
                    }
                })
                .setNeutralButton("Play again", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { testSound(); }
                }));
    }

    // ------------------------------------------------------------------ controller navigation

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (Controllers.fromGamepad(e)) {
            int k = e.getKeyCode();
            if (k == KeyEvent.KEYCODE_BUTTON_A) {
                if (e.getAction() == KeyEvent.ACTION_UP) {
                    View f = getCurrentFocus();
                    if (f != null) f.performClick();
                    else playButton.requestFocus();
                }
                return true;
            }
            if (k == KeyEvent.KEYCODE_BUTTON_Y) {
                if (e.getAction() == KeyEvent.ACTION_UP) {
                    View f = getCurrentFocus();
                    if (f != null && f.isLongClickable()) f.performLongClick();
                }
                return true;
            }
            if (k == KeyEvent.KEYCODE_BUTTON_B) return true; // nothing to go back to on the home screen
        }
        return super.dispatchKeyEvent(e);
    }
}
