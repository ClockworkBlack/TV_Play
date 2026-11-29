package com.tvplay.fold;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;

/** Plain-language help dialogs shared by every screen. */
final class Help {
    private Help() {}

    static void extend(final Activity a) {
        Ui.show(Ui.dialog(a).setTitle("Give the TV its own screen (DeX)")
                .setMessage("Screen mirroring copies the Fold's screen. The Fold's screens aren't 16:9 (the inside one is almost square), so the TV shows black bars. DeX gives the TV its own full 16:9 screen.\n\n"
                        + "With the hub plugged in:\n"
                        + "• Swipe down twice and tap DeX in Quick settings, or\n"
                        + "• Settings → Connected devices → Samsung DeX → Connected display, and choose DeX instead of Screen mirroring.\n"
                        + "After a One UI update the phone may start in Screen mirroring again; switch it back the same way.\n"
                        + "(Names can differ slightly between One UI versions.)\n\n"
                        + "Then come back to TV Play and start your game.")
                .setPositiveButton("Open Settings", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { AudioCheck.start(a, new Intent(Settings.ACTION_SETTINGS)); }
                }).setNegativeButton("OK", null));
    }

    static void hub(Activity a) {
        Ui.info(a, "Connecting a USB-C HDMI hub",
                "1. Charger → the hub's USB-C power (PD) port. Any 30 W or bigger USB-C charger is plenty for the Fold.\n"
                        + "2. HDMI cable → the hub's HDMI port and the TV. Pick that HDMI input on the TV.\n"
                        + "3. Wired controller (optional) → a USB-A port or the hub's other (data) USB-C port.\n"
                        + "4. Last, plug the hub's built-in cable into the phone.\n\n"
                        + "Plugging the charger in after everything else makes many hubs reset for a moment, which drops the TV picture and a wired controller.");
    }

    static void pad(final Activity a) {
        Ui.show(Ui.dialog(a).setTitle("Connect the PS5 controller")
                .setMessage("Bluetooth (fewest problems):\n1. Hold PS + Create (the small button left of the touchpad) until the light bar flashes quickly.\n2. Open Bluetooth on the phone and tap “DualSense Wireless Controller”.\n\n"
                        + "Wired:\nPlug a USB-C cable from the controller into the hub (USB-A or the data USB-C port). If ARMSX2 shows a permission pop-up on the phone, tap Allow.\n\n"
                        + "Plugging the cable in switches a paired controller from Bluetooth to wired.")
                .setPositiveButton("Open Bluetooth", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { AudioCheck.start(a, new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); }
                }).setNegativeButton("OK", null));
    }

    /** The one-time fix for a wired PS5 controller grabbing the game sound. */
    static void controllerAudio(final Activity a) {
        Boolean off = AudioCheck.usbRoutingDisabled(a);
        final boolean dev = AudioCheck.devOptionsOn(a);
        String state = off == null ? "" : ("Right now “Disable USB audio routing” is " + (off ? "ON" : "OFF") + ".\n\n");
        AlertDialog.Builder b = Ui.dialog(a).setTitle("Keep game sound on the TV")
                .setMessage(state
                        + "One-time fix:\n"
                        + (dev ? "" : "1. Settings → About phone → Software information → tap Build number 7 times (this unlocks Developer options).\n")
                        + (dev ? "1. " : "2. ") + "Settings → Developer options → Media section → turn ON “Disable USB audio routing”.\n"
                        + (dev ? "2. " : "3. ") + "Unplug the controller and plug it back in.\n\n"
                        + "It stops USB gadgets (like the controller) from taking over the sound. If you also use USB-C headphones, turn it back off when you need them.\n\n"
                        + "No-setup alternative: connect the controller by Bluetooth instead.")
                .setPositiveButton(dev ? "Open Developer options" : "Open About phone", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (!AudioCheck.openDeveloperOptions(a)
                                && !AudioCheck.start(a, new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))) {
                            AudioCheck.start(a, new Intent(Settings.ACTION_SETTINGS));
                        }
                    }
                })
                .setNeutralButton("Choose output", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { AudioCheck.openOutputSwitcher(a); }
                })
                .setNegativeButton("Close", null);
        Ui.show(b);
    }

    static void guard(final Activity a) {
        Ui.show(Ui.dialog(a).setTitle("Turn on Controller Guard")
                .setMessage("1. Tap “Open Accessibility” below.\n"
                        + "2. Find TV Play Controller Guard (on Samsung it's under Installed apps) and switch it on.\n\n"
                        + "If the switch is greyed out or says “Restricted setting” (normal for apps installed from a file):\n"
                        + "• Tap “Open App info”, then ⋮ (top right) → Allow restricted settings, then go back and switch it on.\n\n"
                        + "What it does: only while a TV Play game is running, if a controller button press would land on the phone instead of the game, it sends the controller back to the TV game and shows a short note on the TV.\n\n"
                        + "What it sees: during a game, Android passes key presses through it. It ignores everything except game-controller buttons and only checks which app is in front. It never reads or keeps what you type or what's on the screen.")
                .setPositiveButton("Open Accessibility", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { AudioCheck.start(a, new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
                })
                .setNeutralButton("Open App info", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        AudioCheck.start(a, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.getPackageName())));
                    }
                })
                .setNegativeButton("Close", null));
    }
}
