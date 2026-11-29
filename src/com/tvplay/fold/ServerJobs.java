package com.tvplay.fold;

import android.app.Activity;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Server tests that run in the background: you can use other apps or move around TV Play's menus while one runs.
 * TV Play's notification keeps the app running and shows the progress and the result (tap it to see the list).
 *
 * The test's hidden page lives here, not in a screen. While the TV Browser menu is open it borrows that screen's
 * hidden space (so its "press play" taps work); otherwise it keeps working off-screen.
 */
final class ServerJobs {
    // Holds the application context only (never a screen), and its page is taken out of a screen when that screen pauses.
    @android.annotation.SuppressLint("StaticFieldLeak")
    private static ServerJobs one;

    static synchronized ServerJobs get(Context c) {
        Context app = c.getApplicationContext() == null ? c : c.getApplicationContext();
        if (one != null && one.app != app) { one.stop(); one = null; } // a new app instance (tests)
        if (one == null) one = new ServerJobs(app);
        return one;
    }

    /** For tests: a fresh one. */
    static synchronized void reset() {
        if (one != null) one.stop();
        one = null;
    }

    static boolean running() { return one != null && one.running; }

    /** A test is running, or finished with a result you haven't seen: the notification stays for it. */
    static boolean hasNews() { return one != null && (one.running || one.unseen); }

    private final Context app;
    private final Handler h = new Handler(Looper.getMainLooper());
    final FrameLayout box;
    final StreamFinder finder;
    final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    boolean running;
    /** The page tested, its name ("CH 1"…), the TV to play on (or null). */
    String url, name;
    Chromecast.Device playOn;
    String step = "";
    Map<String, StreamProbe.Result> results;
    List<String> ranked;
    /** A finished result you haven't looked at yet. */
    boolean unseen;

    private ServerJobs(Context app) {
        this.app = app;
        box = new FrameLayout(app);
        finder = new StreamFinder(app, box);
    }

    /** Starts testing [url]'s servers in the background (replacing a test that's running). */
    void start(Context c, String url, String name, Chromecast.Device playOn) {
        if (running && url.equals(this.url)) { Ui.toast(c, "Already testing " + name + "'s servers"); return; }
        this.url = url;
        this.name = name;
        this.playOn = playOn;
        running = true;
        unseen = false;
        results = null;
        ranked = null;
        step = "Opening the page…";
        TvLog.i("jobs", "background test of " + name + " (" + TvLog.url(url) + ")");
        TvPlayService.start(c); // keeps TV Play running while you're in other apps
        changed();
        finder.testServers(url, new Servers.Progress() {
            @Override public void step(String label, int i, int count) {
                step = "Testing " + label + " (" + (i + 1) + " of " + count + ")";
                changed();
            }
            @Override public void done(Map<String, StreamProbe.Result> res, List<String> rk) {
                running = false;
                results = new LinkedHashMap<>(res);
                ranked = new ArrayList<>(rk);
                unseen = true;
                step = "";
                TvLog.i("jobs", name + " test done: " + (rk.isEmpty() ? "no servers" : Servers.title(res, rk)));
                changed();
            }
        });
    }

    void stop() {
        if (!running) return;
        running = false;
        finder.stop();
        step = "";
        TvLog.i("jobs", "test stopped");
        changed();
    }

    /** One line for the notification and the menus, or null when there's nothing to say. */
    String status() {
        if (running) return "⚡ Testing " + name + "'s servers: " + step + "…";
        if (unseen && results != null) {
            return ranked.isEmpty() ? "⚡ " + name + ": no servers found to test" : "⚡ " + name + ": " + Servers.title(results, ranked) + " · tap to see";
        }
        return null;
    }

    boolean testing(String u) { return running && u != null && BrowserActivity.samePage(u, url); }

    private void changed() {
        TvPlayService.update(app);
        for (Runnable r : listeners) h.post(r);
    }

    // ------------------------------------------------------------------ the hidden page's home

    /** While [host]'s screen is showing, the test page sits in it (behind everything), so its taps work. */
    void attach(ViewGroup host) {
        if (box.getParent() == host) return;
        detach();
        host.addView(box, 0, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    void detach() {
        if (box.getParent() instanceof ViewGroup) ((ViewGroup) box.getParent()).removeView(box);
    }

    // ------------------------------------------------------------------ results

    /** The results list: pick one to make it the channel's server; best → channel's, or play it now. */
    void showResults(final Activity a) {
        if (running) {
            Ui.show(Ui.dialog(a).setTitle("Testing " + name + "'s servers")
                    .setMessage(step + "…\n\nIt keeps going while you use other apps. The notification shows when it's done.")
                    .setPositiveButton("Keep going", null)
                    .setNegativeButton("Stop test", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { stop(); }
                    }));
            return;
        }
        if (results == null) return;
        unseen = false;
        changed();
        final String page = url;
        if (ranked.isEmpty()) {
            Ui.show(Ui.dialog(a).setTitle("No servers to test")
                    .setMessage("The page didn't show two or more server buttons TV Play can see.")
                    .setNeutralButton("Log", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { TvLog.show(a); }
                    })
                    .setNegativeButton("Close", null));
            return;
        }
        final Map<String, StreamProbe.Result> res = results;
        final List<String> rk = ranked;
        final String best = Servers.best(res, rk);
        final boolean channel = isChannel(a, page);
        android.app.AlertDialog.Builder b = Ui.dialog(a).setTitle(name + " · " + Servers.title(res, rk))
                .setItems(Servers.lines(res, rk), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { if (res.get(rk.get(w)).ok) use(a, page, rk.get(w), channel); }
                })
                .setNeutralButton("Log", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { TvLog.show(a); }
                })
                .setNegativeButton("Close", null);
        if (best != null) b.setPositiveButton("Use " + best, new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface d, int w) { use(a, page, best, channel); }
        });
        Ui.show(b);
    }

    static boolean isChannel(Context c, String page) {
        for (String[] p : Prefs.pages(c)) if (BrowserActivity.samePage(p[1], page)) return true;
        return false;
    }

    /**
     * Uses [server]: a channel starts on it from now on; the page that's open switches to it (the TV follows), or
     * if something is casting (or channels cast to a TV), the TV switches to it now.
     */
    void use(Activity a, String page, String server, boolean channel) {
        if (channel) Prefs.setChannelServer(a, page, server);
        TvBrowserActivity b = TvBrowserActivity.current();
        if (b != null && !b.isFinishing() && b.pageUrl() != null && BrowserActivity.samePage(b.pageUrl(), page) && b.servers.contains(server)) {
            b.chooseServer(server, true);
            return;
        }
        Chromecast.Session s = Chromecast.session();
        Chromecast.Device tv = s != null && !s.isClosed() ? s.device : playOn != null ? playOn
                : "cc".equals(Prefs.channelTarget(a)) ? Prefs.channelTv(a) : null;
        if (tv == null) {
            Ui.toast(a, channel ? name + " starts on " + server : "Open the page and pick " + server);
            return;
        }
        if (a instanceof BrowserActivity) { ((BrowserActivity) a).directPlay(page, tv, server); return; }
        a.startActivity(new Intent(a, BrowserActivity.class)
                .putExtra(BrowserActivity.EXTRA_PLAY_URL, page)
                .putExtra(BrowserActivity.EXTRA_PLAY_SERVER, server)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }
}
