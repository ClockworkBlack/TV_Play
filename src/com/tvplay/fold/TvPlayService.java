package com.tvplay.fold;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/**
 * Keeps TV Play running in the background (with a small notification) while a game or web page
 * is on the TV, so you can use other apps on the phone. Notification buttons: Fix controller,
 * Browser remote, Stop.
 */
public class TvPlayService extends Service {
    static final String ACTION_STOP = "com.tvplay.fold.STOP";
    static final String ACTION_CC_PAUSE = "com.tvplay.fold.CC_PAUSE";
    static final String ACTION_CC_STOP = "com.tvplay.fold.CC_STOP";
    static final String ACTION_TEST_STOP = "com.tvplay.fold.TEST_STOP";
    private static final String CHANNEL = "tvplay";
    private static final int ID = 7;
    private static volatile boolean running;
    private final Handler h = new Handler(Looper.getMainLooper());
    private DisplayManager dm;

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) { post(); }
        @Override public void onDisplayChanged(int id) {}
        @Override public void onDisplayRemoved(int id) {
            Context c = TvPlayService.this;
            if (Displays.findTv(c) == null && !Chromecast.active()) {
                Prefs.endSession(c);
                stopSelf();
            } else {
                post();
            }
        }
    };

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            post();
            if (!Prefs.session(TvPlayService.this).active && TvBrowserActivity.current() == null && !Chromecast.active()
                    && !ServerJobs.hasNews() && !Prefs.background(TvPlayService.this)) {
                stopSelf();
                return;
            }
            h.postDelayed(this, 5000);
        }
    };

    /** Start (or keep) the background service, if the user hasn't switched it off. */
    static void start(Context c) {
        // A cast always gets its controls, and a background server test needs TV Play kept running.
        if (!Prefs.background(c) && !Chromecast.active() && !ServerJobs.hasNews()) return;
        try {
            Intent i = new Intent(c, TvPlayService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Throwable ignored) {
            // e.g. not allowed from the background right now; the next foreground action retries.
        }
    }

    static void update(Context c) {
        if (running) start(c);
    }

    static void stop(Context c) {
        try { c.stopService(new Intent(c, TvPlayService.class)); } catch (Throwable ignored) {}
    }

    static boolean isRunning() { return running; }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "TV Play running", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shows while TV Play keeps a game or web page on the TV");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        dm = getSystemService(DisplayManager.class);
        if (dm != null) dm.registerDisplayListener(displayListener, h);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_CC_PAUSE.equals(intent.getAction())) {
            Chromecast.Session s = Chromecast.session();
            if (s != null) s.togglePause();
        } else if (intent != null && ACTION_CC_STOP.equals(intent.getAction())) {
            final Context app = getApplicationContext();
            Chromecast.stopAnywhere(app, new Chromecast.StopResult() {
                @Override public void done(int r, String tv) { Ui.toast(app, Chromecast.stopText(r, tv)); }
            });
        }
        if (intent != null && ACTION_TEST_STOP.equals(intent.getAction())) ServerJobs.get(this).stop();
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            ServerJobs.get(this).stop();
            running = false; // so ending the session below doesn't restart us
            Chromecast.stop();
            Prefs.endSession(this);
            TvBrowserActivity b = TvBrowserActivity.current();
            if (b != null) b.finish();
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }
        Notification n = build();
        lastShown = signature();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(ID, n);
            }
        } catch (Throwable t) {
            stopSelf();
            return START_NOT_STICKY;
        }
        h.removeCallbacks(tick);
        h.postDelayed(tick, 5000);
        return START_STICKY;
    }

    @SuppressWarnings("deprecation")
    private void stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 33) stopForeground(STOP_FOREGROUND_REMOVE); else stopForeground(true);
    }

    private String lastShown;

    /** Re-posts the notification only when its text changes (re-posting every few seconds causes hitches). */
    private void post() {
        if (!running) return;
        String sig = signature();
        if (sig.equals(lastShown)) return;
        lastShown = sig;
        NotificationManager nm = getSystemService(NotificationManager.class);
        try { if (nm != null) nm.notify(ID, build()); } catch (Throwable ignored) {}
    }

    private String signature() {
        Prefs.Session s = Prefs.session(this);
        TvBrowserActivity b = TvBrowserActivity.current();
        Chromecast.Session cs = Chromecast.session();
        return s.active + "|" + s.title + "|" + (b == null ? "" : b.titleForRemote()) + "|" + (Displays.findTv(this) != null)
                + "|" + (cs == null ? "" : cs.state.text() + cs.state.playerState + cs.viaPhone()) + "|" + ServerJobs.get(this).status();
    }

    private PendingIntent activity(int code, Class<?> cls) {
        Intent i = new Intent(this, cls).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(this, code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification build() {
        Prefs.Session s = Prefs.session(this);
        TvBrowserActivity b = TvBrowserActivity.current();
        String text;
        Chromecast.Session cs = Chromecast.session();
        if (cs != null) text = "📡 Chromecast: " + cs.state.text() + (cs.state.title.isEmpty() ? "" : " · " + cs.state.title)
                + (cs.viaPhone() ? " · through your phone" : "");
        else if (s.active && b != null) text = "On the TV: " + s.title + " · Browser open behind it";
        else if (s.active) text = "On the TV: " + s.title + " · phone is free";
        else if (b != null) text = "TV Browser: " + b.titleForRemote();
        else if (Displays.findTv(this) != null) text = "TV connected. Ready when you are.";
        else text = "Waiting for the TV";
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : legacyBuilder();
        // On a locked phone set to hide sensitive content, show this instead of page / video names.
        Notification.Builder pub = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : legacyBuilder();
        pub.setSmallIcon(R.drawable.ic_tile).setContentTitle("TV Play is running").setContentText("Something is playing on the TV");
        nb.setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(pub.build());
        // A background server test: its progress, then its result (tap to see the list).
        final ServerJobs jobs = ServerJobs.get(this);
        String job = jobs.status();
        if (job != null) {
            nb.setStyle(new Notification.BigTextStyle().bigText(text + "\n" + job));
            nb.setSubText(jobs.running ? "testing servers" : "test done");
        }
        nb.setSmallIcon(R.drawable.ic_tile)
                .setContentTitle("TV Play is running")
                .setContentText(job != null && cs == null ? job : text)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(activity(1, MainActivity.class));
        if (s.active) {
            nb.addAction(new Notification.Action.Builder(null, "Back to TV", activity(2, RefocusActivity.class)).build());
        }
        PendingIntent results = null;
        if (job != null) {
            Intent ri = new Intent(this, BrowserActivity.class).putExtra(BrowserActivity.EXTRA_TEST_RESULTS, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            results = PendingIntent.getActivity(this, 8, ri, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            if (jobs.running) nb.addAction(new Notification.Action.Builder(null, "Stop test", service(9, ACTION_TEST_STOP)).build());
            else nb.addAction(new Notification.Action.Builder(null, "⚡ Test results", results).build());
        }
        if (cs != null && cs.state.error == null) {
            nb.addAction(new Notification.Action.Builder(null, "⏹ Stop all casting", service(6, ACTION_CC_STOP)).build());
            nb.addAction(new Notification.Action.Builder(null, "PAUSED".equals(cs.state.playerState) ? "Play" : "Pause",
                    service(5, ACTION_CC_PAUSE)).build());
            if (WatchActivity.canWatch()) {
                nb.addAction(new Notification.Action.Builder(null, "📱 Watch", activity(7, WatchActivity.class)).build());
            }
            if (Build.VERSION.SDK_INT >= 31) nb.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
            nb.setContentIntent(results != null && !jobs.running ? results : activity(3, BrowserActivity.class));
            return nb.build();
        }
        nb.addAction(new Notification.Action.Builder(null, "Browser remote", activity(3, BrowserActivity.class)).build());
        Intent stop = new Intent(this, TvPlayService.class).setAction(ACTION_STOP);
        nb.addAction(new Notification.Action.Builder(null, "Stop",
                PendingIntent.getService(this, 4, stop, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build());
        if (Build.VERSION.SDK_INT >= 31) nb.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        if (results != null && !jobs.running) nb.setContentIntent(results);
        return nb.build();
    }

    private PendingIntent service(int code, String action) {
        Intent i = new Intent(this, TvPlayService.class).setAction(action);
        return PendingIntent.getService(this, code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @SuppressWarnings("deprecation")
    private Notification.Builder legacyBuilder() { return new Notification.Builder(this); }

    @Override
    public void onDestroy() {
        running = false;
        h.removeCallbacksAndMessages(null);
        if (dm != null) dm.unregisterDisplayListener(displayListener);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
