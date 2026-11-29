package com.tvplay.fold;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaRouter2;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;

import java.util.Locale;

/** Where is game sound going, and how do we get it onto the TV? */
final class AudioCheck {
    private AudioCheck() {}

    static final int KIND_UNKNOWN = 0, KIND_TV = 1, KIND_CONTROLLER = 2, KIND_USB = 3,
            KIND_SPEAKER = 4, KIND_BT = 5, KIND_HEADPHONES = 6, KIND_OTHER = 7;

    static int kind(AudioDeviceInfo d) {
        if (d == null) return KIND_UNKNOWN;
        switch (d.getType()) {
            case AudioDeviceInfo.TYPE_HDMI:
            case AudioDeviceInfo.TYPE_HDMI_ARC:
            case AudioDeviceInfo.TYPE_HDMI_EARC:
            case AudioDeviceInfo.TYPE_DOCK:
            case AudioDeviceInfo.TYPE_REMOTE_SUBMIX: // Wireless DeX / Smart View: sound travels with the picture
                return KIND_TV;
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                return looksLikeController(d) ? KIND_CONTROLLER : KIND_USB;
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE:
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE:
                return KIND_SPEAKER;
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
            case AudioDeviceInfo.TYPE_BLE_HEADSET:
            case AudioDeviceInfo.TYPE_BLE_SPEAKER:
            case AudioDeviceInfo.TYPE_BLE_BROADCAST:
            case AudioDeviceInfo.TYPE_HEARING_AID:
                return KIND_BT;
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                return KIND_HEADPHONES;
            default:
                return KIND_OTHER;
        }
    }

    static boolean looksLikeController(AudioDeviceInfo d) {
        CharSequence cs = d.getProductName();
        String n = cs == null ? "" : cs.toString().toLowerCase(Locale.ROOT);
        return n.contains("dualsense") || n.contains("dualshock") || n.contains("wireless controller")
                || n.contains("controller") || n.contains("gamepad");
    }

    static String label(AudioDeviceInfo d) {
        switch (kind(d)) {
            case KIND_TV: return d.getType() == AudioDeviceInfo.TYPE_REMOTE_SUBMIX ? "the TV (wireless)" : "the TV (HDMI)";
            case KIND_CONTROLLER: return "your wired controller";
            case KIND_USB: return "a USB audio device (" + d.getProductName() + ")";
            case KIND_SPEAKER: return "the phone's speaker";
            case KIND_BT: return "Bluetooth (" + d.getProductName() + ")";
            case KIND_HEADPHONES: return "wired headphones";
            case KIND_UNKNOWN: return "unknown";
            default: return String.valueOf(d.getProductName());
        }
    }

    static AudioDeviceInfo[] outputs(Context c) {
        AudioManager am = c.getSystemService(AudioManager.class);
        return am == null ? new AudioDeviceInfo[0] : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
    }

    static AudioDeviceInfo first(Context c, int kind) {
        for (AudioDeviceInfo d : outputs(c)) if (kind(d) == kind) return d;
        return null;
    }

    /**
     * Plays a moment of silence the way a game would and asks Android where it went.
     * Takes up to ~0.7 s, so never call it on the main thread.
     */
    static AudioDeviceInfo probeRoute() {
        AudioTrack t = null;
        try {
            int sr = 48000;
            int min = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) min = 4096;
            t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(sr)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setBufferSizeInBytes(min * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            t.setVolume(0f);
            byte[] silence = new byte[min];
            t.play();
            long end = SystemClock.uptimeMillis() + 700;
            AudioDeviceInfo d = null;
            while (SystemClock.uptimeMillis() < end) {
                t.write(silence, 0, silence.length);
                d = t.getRoutedDevice();
                if (d != null) break;
            }
            return d;
        } catch (Throwable e) {
            return null;
        } finally {
            if (t != null) {
                try { t.stop(); } catch (Throwable ignored) {}
                try { t.release(); } catch (Throwable ignored) {}
            }
        }
    }

    /** A short three-note chime. With [preferred] set it goes straight to that output (e.g. the TV). */
    static void chime(final AudioDeviceInfo preferred) {
        new Thread(new Runnable() {
            @Override public void run() {
                AudioTrack t = null;
                try {
                    int sr = 48000;
                    double[] f = {659.25, 783.99, 1046.50};
                    int[] ms = {170, 170, 460};
                    int total = 0;
                    for (int m : ms) total += m * sr / 1000;
                    short[] pcm = new short[total * 2];
                    int pos = 0;
                    for (int n = 0; n < f.length; n++) {
                        int len = ms[n] * sr / 1000;
                        double decay = n < 2 ? 9.0 : 4.0;
                        for (int i = 0; i < len && pos < total; i++, pos++) {
                            double tt = (double) i / sr;
                            double env = Math.min(1.0, i / (0.006 * sr)) * Math.exp(-tt * decay);
                            double s = Math.sin(2 * Math.PI * f[n] * tt) * 0.62
                                    + Math.sin(2 * Math.PI * f[n] * 2 * tt) * 0.14;
                            short v = (short) (s * env * 0.5 * 32767);
                            pcm[pos * 2] = v;
                            pcm[pos * 2 + 1] = v;
                        }
                    }
                    t = new AudioTrack.Builder()
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_GAME)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                            .setAudioFormat(new AudioFormat.Builder().setSampleRate(sr)
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                            .setBufferSizeInBytes(pcm.length * 2)
                            .setTransferMode(AudioTrack.MODE_STATIC)
                            .build();
                    t.write(pcm, 0, pcm.length);
                    if (preferred != null) t.setPreferredDevice(preferred);
                    t.play();
                    Thread.sleep(170 + 170 + 460 + 300);
                } catch (Throwable ignored) {
                } finally {
                    if (t != null) {
                        try { t.stop(); } catch (Throwable ignored) {}
                        try { t.release(); } catch (Throwable ignored) {}
                    }
                }
            }
        }, "tvplay-chime").start();
    }

    /** Developer option "Disable USB audio routing". null = could not read it. */
    static Boolean usbRoutingDisabled(Context c) {
        try {
            return Settings.Secure.getInt(c.getContentResolver(), "usb_audio_automatic_routing_disabled", 0) == 1;
        } catch (Throwable t) {
            return null;
        }
    }

    static boolean devOptionsOn(Context c) {
        try {
            return Settings.Global.getInt(c.getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1;
        } catch (Throwable t) {
            return false;
        }
    }

    static int mediaVolumePercent(Context c) {
        AudioManager am = c.getSystemService(AudioManager.class);
        if (am == null) return -1;
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        return max <= 0 ? -1 : Math.round(100f * am.getStreamVolume(AudioManager.STREAM_MUSIC) / max);
    }

    /** Opens the system "play sound on" picker. */
    static boolean openOutputSwitcher(Activity a) {
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                if (MediaRouter2.getInstance(a).showSystemOutputSwitcher()) return true;
            } catch (Throwable ignored) {
            }
        }
        if (start(a, new Intent(Settings.Panel.ACTION_VOLUME))) return true;
        return start(a, new Intent(Settings.ACTION_SOUND_SETTINGS));
    }

    static boolean openDeveloperOptions(Activity a) {
        if (devOptionsOn(a) && start(a, new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))) return true;
        return false;
    }

    static boolean start(Activity a, Intent i) {
        try {
            a.startActivity(i);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }
}
