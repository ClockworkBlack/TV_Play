package com.tvplay.fold;

import android.app.Activity;
import android.content.Context;
import android.content.DialogInterface;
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
 * Server tests that run in the background: you can use other apps or move around TV Play's menus while they run.
 * One channel, or several in a row ("Test channels…"). TV Play's notification keeps the app running and shows the
 * progress and the results (tap it to see them).
 *
 * The test's hidden page lives here, not in a screen. While the TV Browser menu is open it borrows that screen's
 * hidden space (so its "press play" taps work); otherwise it keeps working off-screen. It never makes sound.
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

    /** One channel's test. */
    static final class ChannelResult {
        final String url, name;
        Map<String, StreamProbe.Result> results;
        List<String> ranked;
        ChannelResult(String url, String name) { this.url = url; this.name = name; }
        String best() { return results == null ? null : Servers.best(results, ranked); }
    }

    private final Context app;
    private final Handler h = new Handler(Looper.getMainLooper());
    final FrameLayout box;
    final StreamFinder finder;
    final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    boolean running;
    /** The channel being tested (or tested last), its name ("CH 1"…). */
    String url, name;
    String step = "";
    /** The channel being tested (or tested last): its results. */
    Map<String, StreamProbe.Result> results;
    List<String> ranked;
    /** Channels waiting their turn, and the batch's results so far (in order). */
    final List<ChannelResult> queue = new ArrayList<>();
    final List<ChannelResult> batch = new ArrayList<>();
    int batchSize;
    /** A finished result you haven't looked at yet. */
    boolean unseen;

    private ServerJobs(Context app) {
        this.app = app;
        box = new FrameLayout(app);
        finder = new StreamFinder(app, box);
    }

    /** Starts testing one page's servers in the background ([playOn] is kept for older callers; nothing is played). */
    void start(Context c, String url, String name, Chromecast.Device playOn) {
        List<String[]> one = new ArrayList<>();
        one.add(new String[]{url, name});
        startMany(c, one);
    }

    /**
     * Tests several channels' servers, one after another, in the background. While a test runs, new channels join
     * the queue (each once).
     */
    void startMany(Context c, List<String[]> channels) {
        int added = 0;
        if (!running) { queue.clear(); batch.clear(); batchSize = 0; }
        for (String[] ch : channels) {
            boolean dup = running && ch[0].equals(url);
            for (ChannelResult q : queue) if (q.url.equals(ch[0])) dup = true;
            if (dup) continue;
            queue.add(new ChannelResult(ch[0], ch[1]));
            added++;
        }
        batchSize += added;
        if (added == 0) { Ui.toast(c, "Already testing that"); return; }
        if (running) {
            Ui.toast(c, "Added to the test queue (" + queue.size() + " waiting)");
            changed();
            return;
        }
        running = true;
        unseen = false;
        TvLog.i("jobs", "background test of " + batchSize + " channel" + (batchSize == 1 ? "" : "s"));
        TvPlayService.start(c); // keeps TV Play running while you're in other apps
        next();
    }

    private void next() {
        if (queue.isEmpty()) {
            running = false;
            unseen = true;
            step = "";
            TvLog.i("jobs", "all done: " + batch.size() + " channel" + (batch.size() == 1 ? "" : "s") + " tested");
            changed();
            return;
        }
        final ChannelResult cr = queue.remove(0);
        url = cr.url;
        name = cr.name;
        results = null;
        ranked = null;
        step = "opening the page";
        TvLog.i("jobs", "testing " + name + " (" + TvLog.url(url) + ")");
        changed();
        finder.testServers(url, new Servers.Progress() {
            @Override public void step(String label, int i, int count) {
                step = "trying " + label + " (" + (i + 1) + " of " + count + ")";
                changed();
            }
            @Override public void phase(String text) {
                step = text;
                changed();
            }
            @Override public void done(Map<String, StreamProbe.Result> res, List<String> rk) {
                results = new LinkedHashMap<>(res);
                ranked = new ArrayList<>(rk);
                cr.results = results;
                cr.ranked = ranked;
                batch.add(cr);
                TvLog.i("jobs", name + " done: " + (rk.isEmpty() ? "no servers" : Servers.title(res, rk)));
                next();
            }
        });
    }

    void stop() {
        if (!running) return;
        running = false;
        queue.clear();
        finder.stop();
        step = "";
        unseen = !batch.isEmpty();
        TvLog.i("jobs", "test stopped");
        changed();
    }

    /** "(2 of 5)" while a batch of several runs. */
    private String position() {
        return batchSize > 1 ? " (" + (batch.size() + 1) + " of " + batchSize + ")" : "";
    }

    /** One line for the notification and the menus, or null when there's nothing to say. */
    String status() {
        if (running) return "⚡ Testing " + name + "'s servers" + position() + ": " + step + "…";
        if (!unseen || batch.isEmpty()) return null;
        if (batch.size() == 1) {
            ChannelResult cr = batch.get(0);
            return cr.ranked == null || cr.ranked.isEmpty() ? "⚡ " + cr.name + ": no servers found to test"
                    : "⚡ " + cr.name + ": " + Servers.title(cr.results, cr.ranked) + " · tap to see";
        }
        int good = 0;
        for (ChannelResult cr : batch) if (cr.best() != null) good++;
        return "⚡ " + batch.size() + " channels tested: " + good + " with a server for the TV · tap to see";
    }

    boolean testing(String u) {
        if (!running || u == null) return false;
        if (BrowserActivity.samePage(u, url)) return true;
        for (ChannelResult q : queue) if (BrowserActivity.samePage(u, q.url)) return true;
        return false;
    }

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
        keepSized();
    }

    /**
     * Out of any screen the hidden page would shrink to nothing: no viewport, so lazy frames (many sites' players)
     * never load and the server buttons seem to do nothing. Give it a TV-sized one of its own.
     */
    void keepSized() {
        if (box.getParent() != null) return;
        box.measure(android.view.View.MeasureSpec.makeMeasureSpec(1280, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(720, android.view.View.MeasureSpec.EXACTLY));
        box.layout(0, 0, 1280, 720);
    }

    // ------------------------------------------------------------------ results

    /** The results: one channel's list, or (several channels) an overview with "Use best for all". */
    void showResults(final Activity a) {
        if (running) {
            android.app.AlertDialog.Builder b = Ui.dialog(a).setTitle("Testing " + name + "'s servers" + position())
                    .setMessage(step + "…\n\n" + (queue.isEmpty() ? "" : queue.size() + " more channel" + (queue.size() == 1 ? "" : "s") + " after this. ")
                            + "It keeps going while you use other apps. The notification shows when it's done.")
                    .setPositiveButton("Keep going", null)
                    .setNegativeButton("Stop test", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { stop(); }
                    });
            if (!batch.isEmpty()) b.setNeutralButton("Results so far", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) { overview(a); }
            });
            Ui.show(b);
            return;
        }
        if (batch.isEmpty()) return;
        unseen = false;
        changed();
        if (batch.size() == 1) channel(a, batch.get(0), false);
        else overview(a);
    }

    /** Every channel tested, its best server for the TV; tap one for its list. */
    private void overview(final Activity a) {
        final List<ChannelResult> done = new ArrayList<>(batch);
        String[] items = new String[done.size()];
        int good = 0;
        for (int i = 0; i < done.size(); i++) {
            ChannelResult cr = done.get(i);
            String best = cr.best();
            if (best != null) good++;
            String saved = Prefs.channelServer(a, cr.url);
            items[i] = cr.name + (best == null ? "  ·  no server plays on the TV" : "  ·  best: " + best)
                    + (best != null && best.equals(saved) ? " ✓ in use" : "")
                    + (best == null ? "" : "\n" + cr.results.get(best).quality() + " · " + cr.results.get(best).steadiness());
        }
        final int goodCount = good;
        android.app.AlertDialog.Builder b = Ui.dialog(a).setTitle(done.size() + " channels tested")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { channel(a, done.get(w), true); }
                })
                .setNeutralButton("Log", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { TvLog.show(a); }
                })
                .setNegativeButton("Close", null);
        if (goodCount > 0) b.setPositiveButton("Use best for all", new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface d, int w) {
                int n = 0;
                for (ChannelResult cr : done) {
                    String best = cr.best();
                    if (best == null) continue;
                    Prefs.setChannelServer(a, cr.url, best);
                    n++;
                }
                TvLog.i("jobs", "best server saved for " + n + " channels");
                Ui.toast(a, n + " channel" + (n == 1 ? "" : "s") + " set to their best server. Nothing else changed.");
                changed();
            }
        });
        Ui.show(b);
    }

    /** One channel's servers, best first. "Use" saves the server for the channel; nothing starts playing. */
    private void channel(final Activity a, final ChannelResult cr, final boolean back) {
        DialogInterface.OnClickListener toOverview = back ? new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface d, int w) { overview(a); }
        } : null;
        if (cr.ranked == null || cr.ranked.isEmpty()) {
            Ui.show(Ui.dialog(a).setTitle(cr.name + ": no servers to test")
                    .setMessage("The page didn't show two or more server buttons TV Play can see.")
                    .setNeutralButton("Log", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { TvLog.show(a); }
                    })
                    .setNegativeButton(back ? "Back" : "Close", toOverview));
            return;
        }
        final Map<String, StreamProbe.Result> res = cr.results;
        final List<String> rk = cr.ranked;
        final String best = Servers.best(res, rk);
        android.app.AlertDialog.Builder b = Ui.dialog(a).setTitle(cr.name + " · " + Servers.title(res, rk))
                .setItems(Servers.lines(res, rk), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { if (res.get(rk.get(w)).ok) use(a, cr, rk.get(w)); }
                })
                .setNeutralButton("Log", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { TvLog.show(a); }
                })
                .setNegativeButton(back ? "Back" : "Close", toOverview);
        if (best != null) b.setPositiveButton("Use " + best, new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface d, int w) { use(a, cr, best); }
        });
        Ui.show(b);
    }

    /** Saves [server] as the channel's (or page's) server. Nothing is played or switched; it applies next time. */
    void use(Activity a, ChannelResult cr, String server) {
        Prefs.setChannelServer(a, cr.url, server);
        TvLog.i("jobs", cr.name + " set to " + server);
        Ui.toast(a, cr.name + " will start on " + server + ". Nothing else changed.");
        changed();
    }

    static boolean isChannel(Context c, String page) {
        for (String[] p : Prefs.pages(c)) if (BrowserActivity.samePage(p[1], page)) return true;
        return false;
    }
}
