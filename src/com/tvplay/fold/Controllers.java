package com.tvplay.fold;

import android.content.Context;
import android.hardware.BatteryState;
import android.hardware.input.InputManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.CombinedVibration;
import android.os.VibrationEffect;
import android.os.VibratorManager;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Finds game controllers and works out whether each one is wired (USB) or Bluetooth. */
final class Controllers {
    private Controllers() {}

    static final int SONY = 0x054C;

    static final class Pad {
        int deviceId;
        String name;
        int vendor, product;
        boolean usb;
        boolean playstation;
        boolean dualsense;
        float battery = -1f;   // 0..1, or -1 if unknown
        boolean charging;

        String label() {
            String base = dualsense ? "PS5 DualSense" : (playstation ? "PlayStation controller" : clean(name));
            return base;
        }

        String connection() { return usb ? "Wired (USB)" : "Bluetooth"; }
    }

    static String clean(String n) {
        if (n == null) return "Controller";
        return n.replace("Sony Interactive Entertainment ", "").trim();
    }

    static boolean isDualSense(int vendor, int product) {
        return vendor == SONY && (product == 0x0CE6 || product == 0x0DF2);
    }

    static boolean isPlayStation(int vendor, int product) {
        return vendor == SONY && (product == 0x0CE6 || product == 0x0DF2 || product == 0x05C4
                || product == 0x09CC || product == 0x0BA0 || product == 0x0268);
    }

    /** Vendor/product ids of every USB device on the bus (no permission needed to list them). */
    static Set<Long> usbIds(Context c) {
        Set<Long> ids = new HashSet<>();
        try {
            UsbManager um = c.getSystemService(UsbManager.class);
            if (um != null) {
                for (UsbDevice d : um.getDeviceList().values()) {
                    ids.add(((long) d.getVendorId() << 16) | d.getProductId());
                }
            }
        } catch (Throwable ignored) {
        }
        return ids;
    }

    static boolean wiredDualSensePresent(Context c) {
        for (Long id : usbIds(c)) {
            int v = (int) (id >> 16), p = (int) (id & 0xFFFF);
            if (isDualSense(v, p)) return true;
        }
        return false;
    }

    static List<Pad> list(Context c) {
        List<Pad> out = new ArrayList<>();
        InputManager im = c.getSystemService(InputManager.class);
        if (im == null) return out;
        Set<Long> usb = usbIds(c);
        Set<String> seen = new HashSet<>();
        for (int id : im.getInputDeviceIds()) {
            InputDevice d = im.getInputDevice(id);
            if (d == null || d.isVirtual() || !isGamepad(d)) continue;
            if (!d.isExternal()) continue; // skips fingerprint sensors etc. that claim to be gamepads
            String desc = d.getDescriptor();
            if (desc != null && !seen.add(desc)) continue;
            Pad p = new Pad();
            p.deviceId = id;
            p.name = d.getName();
            p.vendor = d.getVendorId();
            p.product = d.getProductId();
            p.playstation = isPlayStation(p.vendor, p.product);
            p.dualsense = isDualSense(p.vendor, p.product)
                    || (p.name != null && p.name.toLowerCase(Locale.ROOT).contains("dualsense"));
            p.usb = usb.contains(((long) p.vendor << 16) | p.product)
                    || (p.name != null && p.name.startsWith("Sony Interactive Entertainment"));
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    BatteryState b = d.getBatteryState();
                    if (b != null && b.isPresent()) {
                        float cap = b.getCapacity();
                        if (!Float.isNaN(cap) && cap >= 0f) p.battery = cap;
                        p.charging = b.getStatus() == BatteryState.STATUS_CHARGING;
                    }
                } catch (Throwable ignored) {
                }
            }
            out.add(p);
        }
        return out;
    }

    static boolean isGamepad(InputDevice d) {
        if (d == null) return false;
        int s = d.getSources();
        return (s & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (s & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    /** True for buttons/D-pad presses that came from a game controller (not the phone or a keyboard). */
    static boolean fromGamepad(KeyEvent e) {
        int s = e.getSource();
        if ((s & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD) return true;
        if ((s & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) return true;
        if (KeyEvent.isGamepadButton(e.getKeyCode())) return true;
        InputDevice d = e.getDevice();
        return d != null && d.isExternal() && isGamepad(d)
                && (s & InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD;
    }

    static boolean fromJoystick(MotionEvent e) {
        return (e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                || (e.getSource() & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
    }

    /** Is a stick, trigger or D-pad clearly being pushed? (ignores resting drift) */
    static boolean significantMotion(MotionEvent e) {
        int[] axes = {MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ,
                MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y, MotionEvent.AXIS_LTRIGGER,
                MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_BRAKE, MotionEvent.AXIS_GAS};
        for (int a : axes) if (Math.abs(e.getAxisValue(a)) > 0.55f) return true;
        return false;
    }

    /** Short buzz so you can tell which controller is which. Returns false if it has no motors we can reach. */
    static boolean rumble(int deviceId) {
        if (Build.VERSION.SDK_INT < 31) return false;
        try {
            InputDevice d = InputDevice.getDevice(deviceId);
            if (d == null) return false;
            VibratorManager vm = d.getVibratorManager();
            if (vm == null || vm.getVibratorIds().length == 0) return false;
            vm.vibrate(CombinedVibration.createParallel(VibrationEffect.createOneShot(350, 255)));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static String buttonName(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_A: return "✕ Cross";
            case KeyEvent.KEYCODE_BUTTON_B: return "○ Circle";
            case KeyEvent.KEYCODE_BUTTON_X: return "□ Square";
            case KeyEvent.KEYCODE_BUTTON_Y: return "△ Triangle";
            case KeyEvent.KEYCODE_BUTTON_L1: return "L1";
            case KeyEvent.KEYCODE_BUTTON_R1: return "R1";
            case KeyEvent.KEYCODE_BUTTON_L2: return "L2";
            case KeyEvent.KEYCODE_BUTTON_R2: return "R2";
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return "L3 (left stick click)";
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return "R3 (right stick click)";
            case KeyEvent.KEYCODE_BUTTON_SELECT: return "Create";
            case KeyEvent.KEYCODE_BUTTON_START: return "Options";
            case KeyEvent.KEYCODE_BUTTON_MODE: return "PS button";
            case KeyEvent.KEYCODE_DPAD_UP: return "D-pad up";
            case KeyEvent.KEYCODE_DPAD_DOWN: return "D-pad down";
            case KeyEvent.KEYCODE_DPAD_LEFT: return "D-pad left";
            case KeyEvent.KEYCODE_DPAD_RIGHT: return "D-pad right";
            default: return KeyEvent.keyCodeToString(keyCode).replace("KEYCODE_", "");
        }
    }
}
