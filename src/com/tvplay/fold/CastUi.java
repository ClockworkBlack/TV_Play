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
        pickTv(a, new TvPicked() {
            @Override public void picked(Chromecast.Device d) {
                start(a, d, media, title);
                if (started != null) started.run();
                GoogleHome.hintOnce(a); // after [started], which may close the page
            }
        });
    }

    interface TvPicked { void picked(Chromecast.Device d); }

    /** The TV chooser on its own: always shows the list; [cb] gets the TV you tap. */
    static void pickTv(final Activity a, final TvPicked cb) {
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
                Chromecast.remember(a, d);
                cb.picked(d);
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

    /**
     * Sends a page video. While a page video is already casting, it goes to that same TV straight away (you picked it
     * a moment ago), so switching servers or videos is one tap; otherwise you pick the TV. [started] runs once it's sent.
     */
    static void sendVideo(final Activity a, final CastMedia.Found f, final String title, final Runnable started) {
        Chromecast.Session s = TvBrowserActivity.pageCast();
        if (s == null) { pick(a, f, title, started); return; }
        if (f.url.equals(s.sourceUrl())) { Ui.toast(a, "That video is already playing on " + s.device.name + "."); return; }
        s.switchTo(f.url, f.type);
        Ui.toast(a, "Switching " + s.device.name + " to this video…");
        if (started != null) started.run();
    }

    /**
     * The videos a page loaded, newest first, the one on the TV marked. Tap one to play it (on the TV that's casting,
     * or a TV you pick). While casting there's also "Send to a different TV".
     */
    static void chooseVideo(final Activity a, List<CastMedia.Found> found, final String title, final Runnable started) {
        final List<CastMedia.Found> l = new ArrayList<>(found);
        java.util.Collections.reverse(l);
        final Chromecast.Session s = TvBrowserActivity.pageCast();
        List<String> names = new ArrayList<>();
        for (int i = 0; i < l.size(); i++) {
            CastMedia.Found f = l.get(i);
            String n = (i + 1) + ". " + f.label() + (i == 0 && l.size() > 1 ? " · newest" : "");
            if (s != null && f.url.equals(s.sourceUrl())) n = "▶  " + n + " · on the TV";
            names.add(n);
        }
        if (s != null) names.add(DIFFERENT_TV);
        Ui.show(Ui.dialog(a).setTitle(s != null ? "Play which video on " + s.device.name + "?" : "Which video?")
                .setItems(names.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (w < l.size()) sendVideo(a, l.get(w), title, started);
                        else pick(a, new CastMedia.Found(s.sourceUrl(), s.type), title, started); // same video, another TV
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    static final String DIFFERENT_TV = "📺  Send to a different TV…";

    /** Plays a YouTube video on a TV you pick (always asks which TV). [after] gets the result. */
    static void playYouTube(final Activity a, final String videoId, final String title, final Chromecast.YouTubeDone after) {
        pickTv(a, new TvPicked() {
            @Override public void picked(Chromecast.Device d) {
                Prefs.endSession(a);
                Ui.toast(a, "Opening YouTube on " + d.name + "…");
                Chromecast.castYouTube(a, d, videoId, title, false, after);
                GoogleHome.hintOnce(a);
            }
        });
    }

    /**
     * Adds a YouTube video to the queue of the YouTube cast that's already playing; with none playing,
     * it plays it instead (asking which TV).
     */
    static void queueYouTube(final Activity a, final String videoId, final String title, final Chromecast.YouTubeDone after) {
        Chromecast.Session s = Chromecast.session();
        if (s != null && !s.isClosed() && s.youtube() && s.screenId != null) {
            Chromecast.castYouTube(a, s.device, videoId, title, true, after);
        } else {
            playYouTube(a, videoId, title, after);
        }
    }

    static String clock(double s) {
        if (s < 0 || Double.isNaN(s) || Double.isInfinite(s)) return "";
        long t = Math.round(s);
        long hh = t / 3600, mm = (t % 3600) / 60, ss = t % 60;
        return hh > 0 ? String.format(java.util.Locale.US, "%d:%02d:%02d", hh, mm, ss) : String.format(java.util.Locale.US, "%d:%02d", mm, ss);
    }
}
