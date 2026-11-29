package com.tvplay.fold;

import android.app.Activity;
import android.app.StatusBarManager;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.media.AudioDeviceInfo;
import android.os.Build;
import android.os.Bundle;
import android.view.Display;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/** One-time setup checklist with live status for each fix. */
public class SetupActivity extends Activity {
    private LinearLayout list;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Ui.scale = Displays.isOnTv(this) ? 1.2f : 1f;
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        scroll.setClipToPadding(false);
        LinearLayout box = Ui.vbox(this);
        int pd = Ui.dp(this, 18);
        box.setPadding(pd, pd, pd, Ui.dp(this, 30));
        scroll.addView(box);
        Ui.applyInsets(scroll, 0);
        box.addView(Ui.text(this, "Setup & fixes", 24, Ui.TEXT, true));
        TextView sub = Ui.text(this, "Do these once. Green means it's already fine.", 14, Ui.SUB, false);
        sub.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 6));
        box.addView(sub);
        list = Ui.vbox(this);
        box.addView(list);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        render();
    }

    private void render() {
        Ui.scale = Displays.isOnTv(this) ? 1.2f : 1f;
        list.removeAllViews();
        Display tv = Displays.findTv(this);
        AudioDeviceInfo hdmi = AudioCheck.first(this, AudioCheck.KIND_TV);
        AudioDeviceInfo padAudio = AudioCheck.first(this, AudioCheck.KIND_CONTROLLER);
        Boolean usbOff = AudioCheck.usbRoutingDisabled(this);
        List<Controllers.Pad> pads = Controllers.list(this);
        boolean wired = Controllers.wiredDualSensePresent(this);
        boolean guard = Device.guardEnabled(this);

        step(tv != null ? Ui.GREEN : (hdmi != null ? Ui.YELLOW : Ui.DIM),
                "1. Fill the whole TV: use DeX, not Screen mirroring",
                tv != null ? "Done. The TV is its own screen (" + Displays.describe(tv) + ")."
                        : hdmi != null ? "The TV is in Screen mirroring, which can't fill a 16:9 TV from the Fold's screen shape. Switch to DeX so the TV gets its own screen."
                        : "Connect the TV first (USB-C hub HDMI → TV).",
                "How to switch", new View.OnClickListener() { @Override public void onClick(View v) { Help.extend(SetupActivity.this); } },
                "Hub setup", new View.OnClickListener() { @Override public void onClick(View v) { Help.hub(SetupActivity.this); } });

        String soundState;
        int soundColor;
        if (Boolean.TRUE.equals(usbOff)) {
            soundColor = Ui.GREEN;
            soundState = "Done. “Disable USB audio routing” is on, so a wired controller can't take the sound.";
        } else if (padAudio != null) {
            soundColor = Ui.RED;
            soundState = "Your wired controller is registered as a sound output right now. Turn on “Disable USB audio routing” (Developer options → Media), or use Bluetooth.";
        } else {
            soundColor = Ui.YELLOW;
            soundState = "Only matters with a wired controller: over USB it's also a speaker and can take the TV's sound. Turn on “Disable USB audio routing” (Developer options → Media) to prevent it.";
        }
        step(soundColor, "2. Keep game sound on the TV", soundState,
                "Show me", new View.OnClickListener() { @Override public void onClick(View v) { Help.controllerAudio(SetupActivity.this); } },
                "Choose output", new View.OnClickListener() { @Override public void onClick(View v) { AudioCheck.openOutputSwitcher(SetupActivity.this); } });

        String padState;
        if (!pads.isEmpty()) {
            Controllers.Pad p = pads.get(0);
            padState = "Connected: " + p.label() + " (" + p.connection() + "). Bluetooth has the fewest problems; wired has no battery to worry about. Both work with TV Play.";
        } else {
            padState = wired ? "Plugged in by USB but not active. Unplug and replug it." : "Not connected yet.";
        }
        step(!pads.isEmpty() ? Ui.GREEN : Ui.YELLOW, "3. Connect the PS5 controller", padState,
                "How", new View.OnClickListener() { @Override public void onClick(View v) { Help.pad(SetupActivity.this); } },
                "Test it", new View.OnClickListener() { @Override public void onClick(View v) { startActivity(new Intent(SetupActivity.this, ControllerTestActivity.class)); } });

        step(Ui.BLUE, "4. Wired controller + ARMSX2: answer the pop-up",
                "With a wired PS5 controller, ARMSX2 asks permission to use it (for rumble). The pop-up can appear on the PHONE screen while you look at the TV, and the controller won't reach the game until it's answered. Tap Allow. You'll be asked again each time you replug it.",
                null, null, null, null);

        boolean bug = Device.hasDexScreenOffBug();
        step(bug ? Ui.YELLOW : Ui.GREEN, "5. Phone screen while playing (" + Device.oneUiLabel() + ")",
                bug ? "One UI 8.0 has a DeX bug: controller sticks and D-pad stop when the phone screen turns off. TV Play's black screen keeps it awake with the pixels off. Updating to One UI 8.5+ fixes it."
                        : "Samsung fixed the old DeX screen-off controller bug in One UI 8.5. TV Play still shows a black screen on the phone while you play, which catches stray touches and uses almost no battery.",
                null, null, null, null);

        step(guard ? Ui.GREEN : Ui.DIM, "6. Controller Guard (optional, recommended)",
                guard ? "On. If a pop-up or a touch on the phone steals the controller, it goes straight back to the TV game."
                        : "Off. Turn it on so pop-ups and notifications on the phone can't steal the controller from the game. It only acts while a TV Play game is running.",
                guard ? "Settings" : "Turn on", new View.OnClickListener() { @Override public void onClick(View v) { Help.guard(SetupActivity.this); } },
                null, null);

        if (Build.VERSION.SDK_INT >= 33) {
            step(Ui.DIM, "7. One-tap “Fix controller” in Quick Settings",
                    "Adds a button to the pull-down panel that sends the controller back to the TV game.",
                    "Add button", new View.OnClickListener() { @Override public void onClick(View v) { addTile(); } },
                    null, null);
        }

        step(Ui.DIM, "8. Smoothest picture",
                "• Turn on Game Mode on the TV (less input lag).\n• In ARMSX2, the Vulkan renderer is the usual pick on Snapdragon phones. If a game stutters, lower ARMSX2's internal resolution before anything else.\n• Keep the phone charging through the hub's power port during long sessions.",
                null, null, null, null);
    }

    private void step(int color, String title, String body, String a1, View.OnClickListener l1, String a2, View.OnClickListener l2) {
        LinearLayout c = Ui.card(this);
        c.setBackground(Ui.round(this, Ui.CARD, 18, color == Ui.DIM ? Ui.STROKE : color, color == Ui.DIM ? 1 : 1.5f));
        LinearLayout top = Ui.hbox(this);
        top.addView(Ui.dot(this, color));
        top.addView(Ui.text(this, title, 16, Ui.TEXT, true), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        c.addView(top);
        TextView b = Ui.text(this, body, 14, Ui.SUB, false);
        b.setPadding(0, Ui.dp(this, 6), 0, a1 == null ? 0 : Ui.dp(this, 10));
        c.addView(b);
        if (a1 != null) {
            LinearLayout row = Ui.hbox(this);
            TextView b1 = Ui.button(this, a1, Ui.NORMAL, l1);
            b1.setMinHeight(Ui.dp(this, 44));
            row.addView(b1, Ui.weight(this, 1f, 0));
            if (a2 != null) {
                TextView b2 = Ui.button(this, a2, Ui.NORMAL, l2);
                b2.setMinHeight(Ui.dp(this, 44));
                LinearLayout.LayoutParams p = Ui.weight(this, 1f, 0);
                p.leftMargin = Ui.dp(this, 10);
                row.addView(b2, p);
            }
            c.addView(row);
        }
        list.addView(c, Ui.matchWrap(this, 12));
    }

    private void addTile() {
        if (Build.VERSION.SDK_INT < 33) return;
        try {
            StatusBarManager sbm = getSystemService(StatusBarManager.class);
            sbm.requestAddTileService(new ComponentName(this, FixControllerTileService.class),
                    getString(R.string.tile_label), Icon.createWithResource(this, R.drawable.ic_tile),
                    getMainExecutor(), new java.util.function.Consumer<Integer>() {
                        @Override public void accept(Integer result) {
                            if (result != null && (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED
                                    || result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED)) {
                                Ui.toast(SetupActivity.this, "“Fix controller” is in Quick Settings");
                            }
                        }
                    });
        } catch (Throwable t) {
            Ui.info(this, "Quick Settings", "Swipe down twice, tap the pencil/edit button and drag “Fix controller” into your buttons.");
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (Controllers.fromGamepad(e)) {
            int k = e.getKeyCode();
            if (k == KeyEvent.KEYCODE_BUTTON_A) {
                if (e.getAction() == KeyEvent.ACTION_UP) {
                    View f = getCurrentFocus();
                    if (f != null) f.performClick();
                }
                return true;
            }
            if (k == KeyEvent.KEYCODE_BUTTON_B) {
                if (e.getAction() == KeyEvent.ACTION_UP) finish();
                return true;
            }
        }
        return super.dispatchKeyEvent(e);
    }
}
