package com.tvplay.fold;

import android.app.Activity;
import android.content.DialogInterface;
import android.content.Intent;
import android.provider.Settings;

/**
 * Wireless: Wireless DeX puts a separate DeX screen on a Miracast TV over Wi-Fi. Once it's on, the TV
 * shows up as a screen and everything in TV Play works the same as with the cable. Smart View screen
 * mirroring only copies the phone (see Displays.mirroring). TVs with only Chromecast use Chromecast.java.
 * Bluetooth can't carry video; it's for the controller and for headphones/speakers.
 */
final class Cast {
    private Cast() {}

    static final String[] DEX = {"com.sec.android.desktopmode.uiservice", "com.samsung.desktopsystemui"};

    static void open(final Activity a) {
        Ui.show(Ui.dialog(a).setTitle("Use the TV wirelessly (Wireless DeX)")
                .setMessage("Wireless DeX gives the TV its own screen, so TV Play works just like with the cable: games and pages on the TV, phone free for other apps. Works with Samsung and most smart TVs that support screen mirroring (Miracast).\n\n"
                        + "1. TV and phone on the same Wi-Fi. Turn on the TV.\n"
                        + "2. If Smart View is mirroring now, stop it first.\n"
                        + "3. Swipe down twice and tap Wireless DeX in Quick settings (not Smart View). Pick your TV and tap Start now. Allow it on the TV if it asks.\n"
                        + "4. Come back to TV Play: the status says “TV connected wirelessly”. Start a game, app or web page as usual.\n\n"
                        + "If you see “cast an app or your whole screen”, that's Smart View mirroring: the TV only copies the phone and nothing can keep playing while you use other apps. Cancel it and use Wireless DeX instead.\n"
                        + "Not in Quick settings? Use Settings → Connected devices → Samsung DeX → Connect wirelessly.\n\n"
                        + "TV with Chromecast built in but no Miracast screen mirroring (some smart TVs)? Wireless DeX can't connect to it. For videos, use the 📡 Chromecast button in “Show a web page on the TV”; for games use the cable.\n\n"
                        + "Wi-Fi adds a little delay. For games the cable is best; for videos and web pages wireless is fine. "
                        + "TV Play keeps wireless at 1080p 60 Hz so it stays smooth.\n\n"
                        + "Bluetooth can't send video. Use it for the PS5 controller (works the same wired or wireless) and to send sound to Bluetooth headphones or a speaker.")
                .setPositiveButton("DeX settings", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { launch(a); }
                })
                .setNeutralButton("Sound to Bluetooth", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (!AudioCheck.openOutputSwitcher(a)) AudioCheck.start(a, new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
                    }
                })
                .setNegativeButton("Close", null));
    }

    /** Opens Samsung DeX settings (where Wireless DeX lives), falling back to the cast list. */
    static void launch(Activity a) {
        Intent dexSettings = new Intent("com.samsung.android.desktopmode.action.SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (AudioCheck.start(a, dexSettings)) return;
        for (String p : DEX) {
            Intent i = a.getPackageManager().getLaunchIntentForPackage(p);
            if (i != null && AudioCheck.start(a, i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) return;
        }
        Ui.info(a, "Wireless DeX", "Swipe down twice from the top of the phone, tap Wireless DeX, pick your TV and tap Start now. "
                + "Or Settings → Connected devices → Samsung DeX → Connect wirelessly.");
    }
}
