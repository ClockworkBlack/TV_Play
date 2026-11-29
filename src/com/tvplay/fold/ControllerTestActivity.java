package com.tvplay.fold;

import android.app.Activity;
import android.hardware.input.InputManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/** Press buttons and move sticks to see exactly what Android receives from the controller. */
public class ControllerTestActivity extends Activity {
    private final Handler h = new Handler(Looper.getMainLooper());
    private PadView pad;
    private TextView devices, last, where;
    private int lastDevice = -1;
    private long bDownAt;
    private int events;

    private final InputManager.InputDeviceListener listener = new InputManager.InputDeviceListener() {
        @Override public void onInputDeviceAdded(int id) { showDevices(); }
        @Override public void onInputDeviceRemoved(int id) { showDevices(); pad.reset(); }
        @Override public void onInputDeviceChanged(int id) { showDevices(); }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Ui.scale = Displays.isOnTv(this) ? 1.2f : 1f;
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        scroll.setClipToPadding(false);
        LinearLayout box = Ui.vbox(this);
        int pd = Ui.dp(this, 18);
        box.setPadding(pd, pd, pd, pd);
        scroll.addView(box);
        Ui.applyInsets(scroll, 0);

        box.addView(Ui.text(this, "Controller test", 24, Ui.TEXT, true));
        where = Ui.text(this, "", 14, Ui.SUB, false);
        box.addView(where);
        devices = Ui.text(this, "", 15, Ui.TEXT, false);
        devices.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 6));
        box.addView(devices);

        pad = new PadView(this);
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pp.topMargin = Ui.dp(this, 8);
        box.addView(pad, pp);

        last = Ui.text(this, "Press any button or move a stick…", 16, Ui.BLUE_HI, true);
        last.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 4));
        box.addView(last);
        box.addView(Ui.text(this, "Everything should light up. If nothing happens here, the controller isn't reaching Android: re-pair it, or unplug and replug the cable. Hold ○ for 2 seconds to leave.",
                13, Ui.SUB, false));

        LinearLayout row = Ui.hbox(this);
        TextView rumble = Ui.button(this, "Rumble", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { rumble(); }
        });
        TextView done = Ui.button(this, "Done", Ui.PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        row.addView(rumble, Ui.weight(this, 1f, 0));
        LinearLayout.LayoutParams dp = Ui.weight(this, 1f, 0);
        dp.leftMargin = Ui.dp(this, 10);
        row.addView(done, dp);
        box.addView(row, Ui.matchWrap(this, 16));

        setContentView(scroll);
        showDevices();
        InputManager im = getSystemService(InputManager.class);
        if (im != null) im.registerInputDeviceListener(listener, h);
    }

    @Override
    protected void onDestroy() {
        InputManager im = getSystemService(InputManager.class);
        if (im != null) im.unregisterInputDeviceListener(listener);
        h.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void showDevices() {
        Display d = Displays.displayOf(this);
        where.setText(d != null && d.getDisplayId() != Display.DEFAULT_DISPLAY
                ? "This screen is on the TV (" + Displays.name(d) + ")" : "This screen is on the phone");
        List<Controllers.Pad> pads = Controllers.list(this);
        if (pads.isEmpty()) {
            devices.setText(Controllers.wiredDualSensePresent(this)
                    ? "A DualSense is plugged in by USB, but Android isn't using it as a controller right now. Unplug it, wait 2 seconds, plug it in again."
                    : "No controller found. Pair it by Bluetooth (hold PS + Create) or plug it into the hub.");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (Controllers.Pad p : pads) {
            if (sb.length() > 0) sb.append('\n');
            sb.append("• ").append(p.label()).append(" — ").append(p.connection());
            if (p.battery >= 0) sb.append(" — battery ").append(Math.round(p.battery * 100)).append('%').append(p.charging ? " (charging)" : "");
        }
        devices.setText(sb);
    }

    private void rumble() {
        int id = lastDevice;
        if (id < 0) {
            List<Controllers.Pad> pads = Controllers.list(this);
            if (!pads.isEmpty()) id = pads.get(0).deviceId;
        }
        if (id < 0 || !Controllers.rumble(id)) {
            Ui.toast(this, "This controller connection doesn't let apps use rumble (games can still use it).");
        }
    }

    private String deviceName(int id) {
        InputDevice d = InputDevice.getDevice(id);
        return d == null ? "?" : Controllers.clean(d.getName());
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (!Controllers.fromGamepad(e)) return super.dispatchKeyEvent(e);
        lastDevice = e.getDeviceId();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP) {
            pad.key(e.getKeyCode(), down);
            if (down && e.getRepeatCount() == 0) {
                events++;
                last.setText(Controllers.buttonName(e.getKeyCode()) + "  ·  " + deviceName(e.getDeviceId()));
            }
        }
        if (e.getKeyCode() == KeyEvent.KEYCODE_BUTTON_B) {
            if (down && e.getRepeatCount() == 0) bDownAt = SystemClock.uptimeMillis();
            if (!down && bDownAt > 0 && SystemClock.uptimeMillis() - bDownAt > 1800) finish();
            if (down && bDownAt > 0 && SystemClock.uptimeMillis() - bDownAt > 1800) finish();
        }
        return true;
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if (!Controllers.fromJoystick(e)) return super.dispatchGenericMotionEvent(e);
        lastDevice = e.getDeviceId();
        pad.motion(e);
        if (Controllers.significantMotion(e)) {
            last.setText(String.format(java.util.Locale.US, "Left %.2f, %.2f  ·  Right %.2f, %.2f  ·  L2 %.2f  R2 %.2f",
                    e.getAxisValue(MotionEvent.AXIS_X), e.getAxisValue(MotionEvent.AXIS_Y),
                    e.getAxisValue(MotionEvent.AXIS_Z), e.getAxisValue(MotionEvent.AXIS_RZ),
                    Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE)),
                    Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS))));
        }
        return true;
    }
}
