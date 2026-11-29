package com.tvplay.fold;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.widget.ArrayAdapter;

import java.util.ArrayList;
import java.util.List;

/** The Chromecast TV chooser: finds TVs on the Wi-Fi, remembers the one you used last. */
final class CastUi {
    private CastUi() {}

    private static final String LAST = "cc.last";
    static volatile Chromecast.Finder lastFinder; // for tests

    /**
     * Finds Chromecast TVs and always lets you choose which one (last used on top), so it never
     * goes to a neighbour's or another room's TV by mistake. [started] runs once it's sent.
     */
    static void pick(final Activity a, final CastMedia.Found media, final String title, final Runnable started) {
        final List<Chromecast.Device> shown = new ArrayList<>();
        final ArrayAdapter<String> adapter = new ArrayAdapter<>(a, android.R.layout.simple_list_item_1, new ArrayList<String>());
        adapter.add("Looking for Chromecast TVs on your Wi-Fi…");
        final String last = Prefs.sp(a).getString(LAST, "");
        final Handler h = new Handler(Looper.getMainLooper());
        final Chromecast.Finder[] finder = new Chromecast.Finder[1];
        final AlertDialog[] dlg = new AlertDialog[1];
        finder[0] = new Chromecast.Finder(a, new Chromecast.FoundListener() {
            @Override public void changed(List<Chromecast.Device> devices) {
                shown.clear();
                // Last-used TV first.
                for (Chromecast.Device d : devices) if (d.name.equals(last)) shown.add(d);
                for (Chromecast.Device d : devices) if (!d.name.equals(last)) shown.add(d);
                adapter.clear();
                for (Chromecast.Device d : shown) adapter.add("📺  " + d.label() + (d.name.equals(last) ? "  · last used" : ""));
                adapter.notifyDataSetChanged();
                if (dlg[0] != null) dlg[0].setTitle("Chromecast: choose which TV");
            }
        });
        lastFinder = finder[0];
        dlg[0] = Ui.show(Ui.dialog(a).setTitle("Chromecast: finding TVs…")
                .setAdapter(adapter, null)
                .setNegativeButton("Cancel", null)
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override public void onDismiss(DialogInterface d) { finder[0].stop(); h.removeCallbacksAndMessages(null); }
                }));
        if (dlg[0] == null) return;
        // Tapping a TV in the list (set here so "Looking…" taps do nothing and the dialog stays open).
        dlg[0].getListView().setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override public void onItemClick(android.widget.AdapterView<?> p, android.view.View v, int pos, long id) {
                if (pos >= shown.size()) return;
                Chromecast.Device d = shown.get(pos);
                dlg[0].dismiss();
                start(a, d, media, title);
                if (started != null) started.run();
            }
        });
        finder[0].start();
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (!shown.isEmpty() || !dlg[0].isShowing()) return;
                adapter.clear();
                adapter.add("No Chromecast TV found yet. Make sure the TV is on and on the same Wi-Fi as the phone (not a guest network). Still looking…");
                adapter.notifyDataSetChanged();
            }
        }, 8000);
    }

    static void start(Activity a, Chromecast.Device d, CastMedia.Found media, String title) {
        Chromecast.remember(a, d);
        Prefs.endSession(a); // a video on the TV isn't a game session
        Chromecast.cast(a, d, media.url, media.type, title);
        Ui.toast(a, "Sending to " + d.name + "…");
    }

    static String clock(double s) {
        if (s < 0 || Double.isNaN(s) || Double.isInfinite(s)) return "";
        long t = Math.round(s);
        long hh = t / 3600, mm = (t % 3600) / 60, ss = t % 60;
        return hh > 0 ? String.format(java.util.Locale.US, "%d:%02d:%02d", hh, mm, ss) : String.format(java.util.Locale.US, "%d:%02d", mm, ss);
    }
}
