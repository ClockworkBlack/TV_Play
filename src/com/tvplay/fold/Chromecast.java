package com.tvplay.fold;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.SocketFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Chromecast (Google Cast) sender, written against the open Cast v2 protocol so it needs no Google
 * libraries: finds Chromecast TVs on the Wi-Fi (TVs with Chromecast built in, Google TV, Chromecast sticks),
 * starts the TV's built-in media player and hands it a video address. The TV then streams the video
 * itself, so the phone is completely free (even locked) and the picture doesn't go through the phone.
 */
final class Chromecast {
    private Chromecast() {}

    static final String MEDIA_APP = "CC1AD845"; // Google's Default Media Receiver, on every Cast device
    static final String NS_CONN = "urn:x-cast:com.google.cast.tp.connection";
    static final String NS_HEART = "urn:x-cast:com.google.cast.tp.heartbeat";
    static final String NS_RECV = "urn:x-cast:com.google.cast.receiver";
    static final String NS_MEDIA = "urn:x-cast:com.google.cast.media";

    /** Largest Cast message accepted from a TV (real ones are a few KB). Applies to every read. */
    static final int MAX_FRAME = 1 << 20;
    /** Most TVs the chooser lists. */
    static final int MAX_DEVICES = 64;
    /** "Stop Chromecast" gives up on a TV that hasn't finished answering by then. */
    static final int STOP_DEADLINE_MS = 6000;

    // ------------------------------------------------------------------ devices

    static final class Device {
        final String name, host, model;
        final int port;
        /** Smart TVs without Chromecast: where the TV describes its DLNA player, and its app starter (DIAL); "" if none. */
        final String location, dial;
        Device(String name, String host, int port, String model) {
            this.name = name; this.host = host; this.port = port; this.model = model;
            this.location = ""; this.dial = "";
        }
        /** A smart TV without Chromecast. */
        Device(String name, String host, String model, String location, String dial) {
            this.name = name; this.host = host; this.port = 0; this.model = model;
            this.location = location == null ? "" : location; this.dial = dial == null ? "" : dial;
        }
        /** True for a Chromecast TV, false for a smart TV reached with DLNA / DIAL (DlnaSession). */
        boolean cast() { return port > 0; }
        /** What two finds of the TV at one address say together: Chromecast wins, as it does the most. */
        Device merge(Device d) {
            if (d.cast()) return d;
            if (cast()) return this;
            Device named = location.isEmpty() && !d.location.isEmpty() ? d : this;
            return new Device(named.name, host, named.model, location.isEmpty() ? d.location : location, dial.isEmpty() ? d.dial : dial);
        }
        String label() { return model == null || model.isEmpty() || model.equalsIgnoreCase(name) ? name : name + " (" + model + ")"; }
    }

    interface FoundListener { void changed(List<Device> devices); }

    /** Looks for Chromecast TVs on the Wi-Fi (mDNS "_googlecast._tcp"). Call stop() when done. */
    static final class Finder {
        private final Context c;
        private final NsdManager nsd;
        private final FoundListener l;
        private final Handler h = new Handler(Looper.getMainLooper());
        private final List<Device> found = new ArrayList<>();
        private final List<NsdServiceInfo> toResolve = new ArrayList<>();
        private boolean resolving, stopped;
        private WifiManager.MulticastLock lock;
        private NsdManager.DiscoveryListener dl;
        private Upnp.Search smart;

        Finder(Context c, FoundListener l) {
            this.c = c.getApplicationContext();
            this.nsd = c.getSystemService(NsdManager.class);
            this.l = l;
        }

        List<Device> devices() { synchronized (found) { return new ArrayList<>(found); } }

        void start() {
            startCast();
            // Smart TVs without Chromecast, once the multicast lock is held.
            smart = new Upnp.Search(new Upnp.Found() { @Override public void found(Device d) { add(d); } });
            smart.start();
        }

        private void startCast() {
            try {
                WifiManager wm = c.getSystemService(WifiManager.class);
                if (wm != null) { lock = wm.createMulticastLock("tvplay-cast"); lock.setReferenceCounted(false); lock.acquire(); }
            } catch (RuntimeException ignored) {
            }
            if (nsd == null) return;
            dl = new NsdManager.DiscoveryListener() {
                @Override public void onStartDiscoveryFailed(String t, int e) {}
                @Override public void onStopDiscoveryFailed(String t, int e) {}
                @Override public void onDiscoveryStarted(String t) {}
                @Override public void onDiscoveryStopped(String t) {}
                @Override public void onServiceFound(NsdServiceInfo s) {
                    synchronized (toResolve) { toResolve.add(s); }
                    h.post(new Runnable() { @Override public void run() { resolveNext(); } });
                }
                @Override public void onServiceLost(NsdServiceInfo s) {}
            };
            try {
                nsd.discoverServices("_googlecast._tcp", NsdManager.PROTOCOL_DNS_SD, dl);
            } catch (RuntimeException e) {
                dl = null;
            }
        }

        @SuppressWarnings("deprecation") // resolveService is fine for one-at-a-time lookups on every Android version
        private void resolveNext() {
            if (resolving || stopped) return;
            NsdServiceInfo s;
            synchronized (toResolve) {
                if (toResolve.isEmpty()) return;
                s = toResolve.remove(0);
            }
            resolving = true;
            try {
                nsd.resolveService(s, new NsdManager.ResolveListener() {
                    @Override public void onResolveFailed(NsdServiceInfo si, int e) { done(); }
                    @Override public void onServiceResolved(NsdServiceInfo si) {
                        if (si.getHost() != null) add(fromService(si));
                        done();
                    }
                });
            } catch (RuntimeException e) {
                resolving = false;
            }
        }

        private void done() {
            h.post(new Runnable() { @Override public void run() { resolving = false; resolveNext(); } });
        }

        @SuppressWarnings("deprecation")
        private static Device fromService(NsdServiceInfo si) {
            String fn = txt(si, "fn"), md = txt(si, "md");
            String host = si.getHost().getHostAddress();
            return new Device(fn == null || fn.isEmpty() ? si.getServiceName() : fn, host, si.getPort() > 0 ? si.getPort() : 8009, md);
        }

        private static String txt(NsdServiceInfo si, String key) {
            try {
                byte[] b = si.getAttributes().get(key);
                return b == null ? null : new String(b, StandardCharsets.UTF_8);
            } catch (RuntimeException e) {
                return null;
            }
        }

        void add(final Device d) {
            synchronized (found) {
                for (int i = 0; i < found.size(); i++) {
                    if (found.get(i).host.equals(d.host)) { found.set(i, found.get(i).merge(d)); notifyChanged(); return; }
                }
                // Announcements come from anyone on the Wi-Fi: a flood of fake TVs can't grow the list without end.
                if (found.size() >= MAX_DEVICES) return;
                found.add(d);
            }
            notifyChanged();
        }

        private void notifyChanged() {
            final List<Device> copy = devices();
            h.post(new Runnable() { @Override public void run() { if (!stopped && l != null) l.changed(copy); } });
        }

        void stop() {
            stopped = true;
            if (smart != null) smart.stop();
            if (dl != null && nsd != null) {
                try { nsd.stopServiceDiscovery(dl); } catch (RuntimeException ignored) {}
            }
            dl = null;
            if (lock != null) { try { lock.release(); } catch (RuntimeException ignored) {} lock = null; }
        }
    }

    // ------------------------------------------------------------------ what's playing

    /** What the TV is doing, for the remote and the notification. */
    static final class State {
        // Written by the connection thread, read by the screen: volatile so both always see the latest.
        volatile String device = "", title = "", playerState = "", error;
        volatile boolean connecting, ended, fixedVolume;
        /** Last thing the guard undid, e.g. "Undid a pause from another device". */
        volatile String guardNote;
        volatile double currentTime, duration, volume = -1;
        volatile long timeAt;
        String text() {
            if (error != null) return error;
            if (connecting) return "Connecting to " + device + "…";
            if (ended) return "Stopped";
            switch (playerState) {
                case "PLAYING": return "Playing on " + device;
                case "PAUSED": return "Paused on " + device;
                case "BUFFERING": return "Loading on " + device + "…";
                case "IDLE": return "Starting on " + device + "…";
                default: return "Starting on " + device + "…";
            }
        }
        double position() {
            if (!"PLAYING".equals(playerState)) return currentTime;
            return currentTime + (android.os.SystemClock.elapsedRealtime() - timeAt) / 1000.0;
        }
    }

    interface Listener { void changed(State s); }

    @android.annotation.SuppressLint("StaticFieldLeak") // holds the application context only
    private static volatile Session session;
    private static final List<Listener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    static void addListener(Listener l) { listeners.add(l); }
    static void removeListener(Listener l) { listeners.remove(l); }

    /** The current cast, or null. Stays after the video ends until stop(). */
    static Session session() { return session; }

    /** "Chromecast: Playing on …" for a Chromecast TV, "TV: …" for another smart TV. */
    static String heading(Session s) { return (s.device.cast() ? "📡 Chromecast: " : "📡 TV: ") + s.state.text(); }

    static boolean active() {
        Session s = session;
        return s != null && !s.closed;
    }

    /** Used by tests to talk to a fake TV without TLS. */
    static volatile SocketFactory testSockets;

    static Session cast(Context c, Device d, String url, String type, String title) {
        TvLog.i("cast", "to " + d.name + ": " + TvLog.url(url) + " (" + type + ")");
        Session old = session;
        // Moving to another TV: stop the video on the old one.
        if (old != null) old.close(!old.device.host.equals(d.host));
        Session s = d.cast() ? new Session(c.getApplicationContext(), d, url, type, title)
                : new DlnaSession(c.getApplicationContext(), d, url, type, title);
        session = s;
        s.start();
        TvPlayService.start(c);
        return s;
    }

    interface YouTubeDone { void done(boolean ok, String message); }

    /**
     * Plays (or with [queue], adds to the queue) a YouTube video on [d] through the TV's YouTube app.
     * Adding to the queue reuses the YouTube cast already running on that TV.
     */
    static Session castYouTube(Context c, Device d, final String videoId, String title, boolean queue, final YouTubeDone cb) {
        Session old = session;
        if (queue && old != null && !old.closed && old.youtube() && old.device.host.equals(d.host) && old.screenId != null) {
            old.youTubeCommand(videoId, 0, true, cb);
            return old;
        }
        if (old != null) old.close(true);
        Session s = d.cast() ? new Session(c.getApplicationContext(), d, YouTubeCast.APP, videoId, title, cb)
                : new DlnaSession(c.getApplicationContext(), d, videoId, title, cb);
        session = s;
        s.start();
        TvPlayService.start(c);
        return s;
    }

    static void stop() {
        Session s = session;
        if (s != null) s.close(true);
    }

    static final int STOPPED = 0, NOTHING_PLAYING = 1, UNREACHABLE = 2;

    interface StopResult { void done(int result, String tvName); }

    /**
     * Ends the Chromecast video, whatever state TV Play is in: the current cast if there is one,
     * otherwise whatever TV Play left playing on the last-used TV (e.g. after the phone closed the app).
     * Only stops TV Play's video player, never another app the TV is running.
     */
    static void stopAnywhere(final Context c, final StopResult cb) {
        final Handler main = new Handler(Looper.getMainLooper());
        Session s = session;
        if (s != null && !s.closed) {
            final String name = s.device.name;
            s.close(true);
            if (cb != null) main.post(new Runnable() { @Override public void run() { cb.done(STOPPED, name); } });
            return;
        }
        final Device d = lastDevice(c);
        if (d == null) {
            if (cb != null) main.post(new Runnable() { @Override public void run() { cb.done(NOTHING_PLAYING, ""); } });
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                final int r = d.cast() ? stopRemote(d) : DlnaSession.stopRemote(d);
                if (cb != null) main.post(new Runnable() { @Override public void run() { cb.done(r, d.name); } });
                main.post(new Runnable() { @Override public void run() { TvPlayService.update(c); } });
            }
        }, "tvplay-cast-stop");
        t.setDaemon(true);
        t.start();
    }

    private static int stopRemote(Device d) {
        Socket s = null;
        Thread deadline = null;
        try {
            s = Session.open(d);
            s.setSoTimeout(4000);
            // The read timeout is per read: a "TV" that trickles bytes could keep this going forever. Close the
            // connection at the deadline whatever it's doing.
            final Socket sock = s;
            deadline = new Thread(new Runnable() {
                @Override public void run() {
                    try { Thread.sleep(STOP_DEADLINE_MS); } catch (InterruptedException e) { return; }
                    try { sock.close(); } catch (IOException ignored) {}
                }
            }, "tvplay-cast-stop-deadline");
            deadline.setDaemon(true);
            deadline.start();
            OutputStream o = s.getOutputStream();
            InputStream in = s.getInputStream();
            write(o, new Message("sender-0", "receiver-0", NS_CONN, "{\"type\":\"CONNECT\",\"origin\":{}}"));
            write(o, new Message("sender-0", "receiver-0", NS_RECV, "{\"type\":\"GET_STATUS\",\"requestId\":1}"));
            long until = android.os.SystemClock.elapsedRealtime() + 5000;
            while (android.os.SystemClock.elapsedRealtime() < until) {
                Message m = read(in);
                if (m.payload == null) continue;
                JSONObject j;
                try { j = new JSONObject(m.payload); } catch (JSONException e) { continue; }
                if (!"RECEIVER_STATUS".equals(j.optString("type"))) continue;
                JSONObject st = j.optJSONObject("status");
                JSONArray apps = st == null ? null : st.optJSONArray("applications");
                for (int i = 0; apps != null && i < apps.length(); i++) {
                    JSONObject a = apps.optJSONObject(i);
                    if (a != null && MEDIA_APP.equals(a.optString("appId"))) {
                        write(o, new Message("sender-0", "receiver-0", NS_RECV, stopJson(a.optString("sessionId"), 2)));
                        try { Thread.sleep(300); } catch (InterruptedException ignored) {}
                        return STOPPED;
                    }
                }
                return NOTHING_PLAYING;
            }
            return UNREACHABLE;
        } catch (IOException | RuntimeException e) {
            return UNREACHABLE;
        } finally {
            if (deadline != null) deadline.interrupt();
            if (s != null) try { s.close(); } catch (IOException ignored) {}
        }
    }

    /** The TV's session id is the TV's data: quoted as JSON, never pasted into the message. */
    static String stopJson(String sessionId, int requestId) {
        try {
            return new JSONObject().put("type", "STOP").put("sessionId", sessionId).put("requestId", requestId).toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Cast devices are only ever on your own network. Refusing anything else means a bogus network
     * announcement can't make TV Play send video addresses (which may hold sign-in tokens) to the internet.
     */
    static boolean isLocal(String host) {
        try {
            if (host == null || host.isEmpty()) return false;
            // Literal addresses only (what mDNS gives us): never trigger a DNS lookup here.
            if (!host.matches("[0-9a-fA-F:.%]+")) return false;
            java.net.InetAddress a = java.net.InetAddress.getByName(host);
            if (a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress()) return true;
            byte[] b = a.getAddress();
            if (b.length == 16 && (b[0] & 0xFE) == 0xFC) return true; // IPv6 unique-local fc00::/7
            if (b.length == 4 && (b[0] & 0xFF) == 100 && (b[1] & 0xC0) == 64) return true; // 100.64/10 (some mesh/carrier routers)
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    static void remember(Context c, Device d) {
        Prefs.sp(c).edit().putString("cc.last", d.name).putString("cc.host", d.host).putInt("cc.port", d.port)
                .putString("cc.loc", d.location).putString("cc.dial", d.dial).apply();
    }

    /** The TV you cast to last, or null. */
    static Device lastDevice(Context c) {
        String host = Prefs.sp(c).getString("cc.host", null);
        if (host == null) return null;
        return saved(c, Prefs.sp(c).getString("cc.last", "your TV"), host, "cc.");
    }

    /** A TV kept in the settings under [prefix]. */
    static Device saved(Context c, String name, String host, String prefix) {
        android.content.SharedPreferences p = Prefs.sp(c);
        int port = p.getInt(prefix + "port", 8009);
        return port > 0 ? new Device(name, host, port, null)
                : new Device(name, host, null, p.getString(prefix + "loc", ""), p.getString(prefix + "dial", ""));
    }

    /** Friendly message for the stop result. */
    static String stopText(int r, String tv) {
        switch (r) {
            case STOPPED: return "Casting stopped on " + tv + ".";
            case NOTHING_PLAYING: return tv.isEmpty() ? "Nothing is casting." : "Nothing from TV Play is playing on " + tv + ".";
            default: return "Couldn't reach " + tv + " to stop it. Is the phone on the same Wi-Fi? You can also press Back or Home on the TV remote.";
        }
    }

    // ------------------------------------------------------------------ the connection

    /** A cast to a Chromecast TV; DlnaSession is the same for other smart TVs. */
    static class Session {
        final Context c;
        final Device device;
        // The page video on the TV. Changes when you switch to another server or video on the same TV (switchTo).
        volatile String url, type;
        final String title;
        final String appId;                 // MEDIA_APP for videos from a page, YouTubeCast.APP for YouTube
        volatile String screenId;           // the TV YouTube app's screen id (YouTube only)
        volatile String ytVideo;    // YouTube video to start once the screen id is known
        private volatile int ytStart;
        volatile String ytCurrent;  // what the TV's YouTube app reports playing
        volatile YouTubeDone ytDone;
        volatile YouTubeCast.Lounge lounge;
        final State state = new State();
        private final ExecutorService out = Executors.newSingleThreadExecutor();
        final Handler main = new Handler(Looper.getMainLooper());
        private Socket socket;
        private volatile OutputStream os;
        volatile boolean closed;
        private volatile String transportId, appSessionId;
        private volatile int mediaSessionId = -1;
        private int requestId = 1;
        private volatile boolean loadSent;
        /** The video whose playing / failing was already recorded in TvHistory (once each). */
        private volatile String playedUrl, failedUrl;
        /** The video already reported as refused (once), and the one re-sent without a format hint. */
        private volatile String failReported, noHintUrl;
        /** The requestId of the newest LOAD sent. */
        private volatile int lastLoadId = -1;
        private volatile long retriedAt = -100000;
        /** The website player's own request headers for this video, when known (for the phone relay). */
        volatile Map<String, String> sourceHeaders;
        /** This video was already sent through the phone once (after the TV refused it directly). */
        private volatile boolean relayTried;

        /** The stream's own address (not the phone relay's, when it goes through the phone). */
        String sourceUrl() { return TvRelay.source(url); }

        /** True while the TV gets this video through the phone. */
        boolean viaPhone() { return TvRelay.isRelay(url); }
        /** The web page this video came from (page casts), so you can go back to it. Never sent to the TV. */
        volatile String pageUrl;

        /** The page this cast came from: the page you cast from, or the YouTube video's page. Null if unknown. */
        String sourcePage() {
            if (youtube()) {
                String v = youTubeVideo();
                return YouTubeCast.isId(v) ? "https://m.youtube.com/watch?v=" + v : null;
            }
            String p = pageUrl;
            return p != null && (p.startsWith("https://") || p.startsWith("http://")) ? p : null;
        }

        Session(Context c, Device d, String url, String type, String title) {
            this.c = c; this.device = d; this.url = url; this.type = type; this.title = title == null ? "" : title;
            this.appId = MEDIA_APP;
            state.device = d.name;
            state.title = this.title;
            state.connecting = true;
        }

        /** A YouTube cast: the TV's YouTube app plays [videoId]; we keep control through Cast. */
        Session(Context c, Device d, String appId, String videoId, String title, YouTubeDone cb) {
            this.c = c; this.device = d; this.url = null; this.type = null; this.title = title == null ? "" : title;
            this.appId = appId;
            this.ytVideo = videoId;
            this.ytDone = cb;
            this.loadSent = true; // YouTube plays through its own service, not a Cast LOAD
            state.device = d.name;
            state.title = this.title;
            state.connecting = true;
        }

        boolean youtube() { return YouTubeCast.APP.equals(appId); }

        /**
         * Another page video on the same TV, over this connection: no new connection, the TV's player stays open, and
         * the guard treats it as yours (it doesn't switch back).
         */
        void switchTo(String newUrl, String newType) {
            TvLog.i("cast", "switch " + device.name + " to " + TvLog.url(newUrl));
            checkSoon(newUrl, newType);
            if (closed || youtube()) return;
            url = newUrl;
            type = newType;
            relayTried = TvRelay.isRelay(newUrl);
            resumeAt = 0;
            wanted = "PLAYING";
            state.ended = false;
            state.error = null;
            state.playerState = "";
            ownCommand(10000);
            if (transportId != null) {
                loadSent = true;
                sendLoad(newUrl, newType, 0);
            } else {
                loadSent = false; // sent once the TV's player is up
            }
            changed();
        }

        /** The YouTube video the TV is playing (or was asked to), or null. */
        String youTubeVideo() { String v = ytCurrent; return v != null ? v : ytVideo; }

        /** Plays or queues a YouTube video through YouTube's service (network: runs on its own thread). */
        void youTubeCommand(final String videoId, final int startSec, final boolean queue, final YouTubeDone cb) {
            final String screen = screenId;
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    String msg;
                    boolean ok = false;
                    try {
                        YouTubeCast.Lounge l = lounge;
                        if (l == null) { l = YouTubeCast.connect(c, screen); lounge = l; }
                        ownCommand(10000);
                        try {
                            if (queue) YouTubeCast.add(l, videoId); else YouTubeCast.play(l, videoId, startSec);
                        } catch (IOException first) {
                            l = YouTubeCast.connect(c, screen); // sessions expire; try once with a fresh one
                            lounge = l;
                            if (queue) YouTubeCast.add(l, videoId); else YouTubeCast.play(l, videoId, startSec);
                        }
                        if (!queue) { wanted = "PLAYING"; ytCurrent = videoId; }
                        ok = true;
                        msg = queue ? "Added to the TV's YouTube queue." : "Playing on " + device.name + ".";
                    } catch (IOException | RuntimeException e) {
                        msg = "YouTube on the TV didn't take the video (" + e.getMessage() + "). Try again; if it keeps failing, YouTube may have changed its TV service.";
                    }
                    final boolean fOk = ok;
                    final String fMsg = msg;
                    if (!fOk && !queue) { state.error = fMsg; changed(); }
                    main.post(new Runnable() {
                        @Override public void run() {
                            if (cb != null) cb.done(fOk, fMsg);
                            if (fOk) send(transportId, NS_MEDIA, "{\"type\":\"GET_STATUS\",\"requestId\":" + nextId() + "}");
                        }
                    });
                }
            }, "tvplay-youtube");
            t.setDaemon(true);
            t.start();
        }

        boolean isClosed() { return closed; }

        void start() {
            if (!youtube()) checkSoon(url, type);
            Thread t = new Thread(new Runnable() { @Override public void run() { runLoop(); } }, "tvplay-cast");
            t.setDaemon(true);
            t.start();
            final Runnable ping = new Runnable() {
                @Override public void run() {
                    if (closed) return;
                    send("receiver-0", NS_HEART, "{\"type\":\"PING\"}");
                    if (transportId != null && mediaSessionId >= 0) mediaCommand("GET_STATUS", null);
                    else if (transportId != null && youtube()) send(transportId, NS_MEDIA, "{\"type\":\"GET_STATUS\",\"requestId\":" + nextId() + "}");
                    main.postDelayed(this, 5000);
                }
            };
            main.postDelayed(ping, 5000);
        }

        private void runLoop() {
            try {
                socket = open(device);
                os = socket.getOutputStream();
                send("receiver-0", NS_CONN, "{\"type\":\"CONNECT\",\"origin\":{}}");
                send("receiver-0", NS_RECV, "{\"type\":\"LAUNCH\",\"appId\":\"" + appId + "\",\"requestId\":" + nextId() + "}");
                InputStream in = socket.getInputStream();
                while (!closed) {
                    Message m = read(in);
                    if (m.payload != null) handle(m);
                }
            } catch (IOException | RuntimeException e) {
                if (!closed) fail(state.connecting
                        ? "Couldn't reach " + device.name + ". Is it on and on the same Wi-Fi?"
                        : "Lost the connection to " + device.name + ".");
            }
        }

        static Socket open(Device d) throws IOException {
            if (!isLocal(d.host)) throw new IOException("not a local-network address");
            SocketFactory f = testSockets;
            if (f != null) return f.createSocket(d.host, d.port);
            try {
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, new TrustManager[]{new CastTrust()}, null);
                Socket raw = new Socket();
                raw.connect(new InetSocketAddress(d.host, d.port), 6000);
                SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(raw, d.host, d.port, true);
                s.setSoTimeout(0);
                s.startHandshake();
                return s;
            } catch (java.security.GeneralSecurityException e) {
                throw new IOException(e);
            }
        }

        private synchronized int nextId() { return requestId++; }

        private void handle(Message m) {
            JSONObject j;
            try { j = new JSONObject(m.payload); } catch (JSONException e) { return; }
            String t = j.optString("type");
            if (NS_HEART.equals(m.namespace)) {
                if ("PING".equals(t)) send(m.source, NS_HEART, "{\"type\":\"PONG\"}");
                return;
            }
            if (YouTubeCast.NS_MDX.equals(m.namespace)) {
                String id = YouTubeCast.screenIdFrom(m.payload);
                if (id != null && youtube()) {
                    boolean first = screenId == null || !id.equals(screenId);
                    screenId = id;
                    if (first) lounge = null;
                    String v = ytVideo;
                    if (v != null) {
                        ytVideo = null;
                        YouTubeDone cb = ytDone;
                        ytDone = null;
                        youTubeCommand(v, ytStart, false, cb);
                    }
                }
                return;
            }
            if (NS_CONN.equals(m.namespace) && "CLOSE".equals(t)) {
                if (m.source.equals(transportId)) { state.ended = true; state.playerState = "IDLE"; changed(); closeQuietly(); }
                return;
            }
            if ("RECEIVER_STATUS".equals(t)) onReceiver(j.optJSONObject("status"));
            else if ("MEDIA_STATUS".equals(t)) onMedia(j.optJSONArray("status"));
            else if ("LOAD_FAILED".equals(t) || "LOAD_CANCELLED".equals(t) || "INVALID_REQUEST".equals(t)) {
                String reason = j.optString("reason", "-");
                int rid = j.optInt("requestId", -1);
                String hint = noHintUrl != null && noHintUrl.equals(url) ? "none" : String.valueOf(StreamProbe.segmentFormat(url));
                TvLog.w("cast", "the TV answered " + t + " code=" + j.optString("detailedErrorCode", "-") + " reason=" + reason
                        + " for " + TvLog.url(url) + " (told format " + hint + ")");
                switch (answerKind(t, reason, rid, lastLoadId)) {
                    case ANSWER_STALE_SESSION:
                        // A status request carried the previous video's player id (the TV gave the new video a new
                        // one). Not a failure: forget the old id and ask again.
                        mediaSessionId = -1;
                        if (transportId != null) send(transportId, NS_MEDIA, "{\"type\":\"GET_STATUS\",\"requestId\":" + nextId() + "}");
                        return;
                    case ANSWER_REPLACED:
                        TvLog.i("cast", "(an older request was replaced by a newer video; not a failure)");
                        return;
                    case ANSWER_OTHER:
                        TvLog.i("cast", "(about a control request, not the video; not a failure)");
                        return;
                    default:
                        break;
                }
                if (!youtube() && "LOAD_FAILED".equals(t) && retryWithoutHint()) return;
                if (!youtube() && "LOAD_FAILED".equals(t) && TvRelay.isRelay(url) && TvRelay.whatTheTvGot() != null)
                    TvLog.i("relay", TvRelay.whatTheTvGot());
                if (!youtube() && "LOAD_FAILED".equals(t) && !url.equals(failedUrl)) {
                    failedUrl = url;
                    // The stream's server refused the phone: that says nothing about what the TV can play.
                    if (TvRelay.isRelay(url) && TvRelay.upstreamRefused() != null) TvLog.i("tvhistory", "not counted: the stream's server refused the phone (" + TvRelay.upstreamRefused() + ")");
                    else TvHistory.failed(c, url, "LOAD_FAILED");
                }
                failPlay();
            } else if ("LAUNCH_ERROR".equals(t)) {
                fail("The TV wouldn't start its video player. Make sure Chromecast is on in the TV's settings.");
            }
        }

        private void onReceiver(JSONObject st) {
            if (st == null) return;
            JSONObject vol = st.optJSONObject("volume");
            if (vol != null) {
                state.volume = vol.optDouble("level", state.volume);
                state.fixedVolume = "fixed".equals(vol.optString("controlType"));
            }
            JSONArray apps = st.optJSONArray("applications");
            JSONObject app = null;
            for (int i = 0; apps != null && i < apps.length(); i++) {
                JSONObject a = apps.optJSONObject(i);
                if (a != null && appId.equals(a.optString("appId"))) app = a;
            }
            if (app == null) {
                // Our player was closed on the TV: another phone stopped it or cast something else, or the TV remote's Back.
                if (transportId != null && guardAllows("Another device stopped your cast. Started it again.")) {
                    relaunch();
                    return;
                }
                if (transportId != null) { state.ended = true; state.playerState = "IDLE"; changed(); closeQuietly(); }
                changed();
                return;
            }
            String tid = app.optString("transportId");
            appSessionId = app.optString("sessionId");
            if (!tid.isEmpty() && !tid.equals(transportId)) {
                transportId = tid;
                send(tid, NS_CONN, "{\"type\":\"CONNECT\",\"origin\":{}}");
                // YouTube: ask its app for the screen id that YouTube's service needs.
                if (youtube()) send(tid, YouTubeCast.NS_MDX, YouTubeCast.mdxStatusRequest());
            }
            if (transportId != null && !loadSent && !youtube()) {
                loadSent = true;
                ownCommand(10000);
                // Neutral name: other phones on the Wi-Fi that look at the TV only see "TV Play", not the page you're watching.
                sendLoad(url, type, resumeAt);
            }
            if (vol != null && ownVolume < 0 && transportId != null) {
                ownVolume = state.volume;                 // the volume when your cast started
                ownMuted = vol.optBoolean("muted", false);
            }
            if (vol != null && guard() && ownVolume >= 0 && !own()) {
                boolean muted = vol.optBoolean("muted", false);
                if ((muted != ownMuted || Math.abs(state.volume - ownVolume) > 0.02) && !state.fixedVolume
                        && guardAllows("Undid a volume change from another device.")) {
                    state.volume = ownVolume;
                    send("receiver-0", NS_RECV, "{\"type\":\"SET_VOLUME\",\"volume\":{\"level\":" + String.format(Locale.US, "%.2f", ownVolume)
                            + ",\"muted\":" + ownMuted + "},\"requestId\":" + nextId() + "}");
                }
            }
            changed();
        }

        private void onMedia(JSONArray arr) {
            if (arr == null || arr.length() == 0) return;
            JSONObject s = arr.optJSONObject(0);
            if (s == null) return;
            double predicted = state.position();
            boolean wasKnown = mediaSessionId >= 0 && ("PLAYING".equals(state.playerState) || "PAUSED".equals(state.playerState));
            JSONObject m0 = s.optJSONObject("media");
            String c0 = m0 == null || youtube() ? null : m0.optString("contentId", null);
            // Keep the new video's player id, not the previous video's (its status can still arrive after a switch).
            boolean stale = c0 != null && !c0.isEmpty() && url != null && !c0.equals(url);
            if (stale && own()) return; // the previous video's last words, just after we switched: ignore
            if (!stale) mediaSessionId = s.optInt("mediaSessionId", mediaSessionId);
            String ps = s.optString("playerState", state.playerState);
            state.connecting = false;
            state.playerState = ps;
            state.currentTime = s.optDouble("currentTime", state.currentTime);
            state.timeAt = android.os.SystemClock.elapsedRealtime();
            JSONObject media = s.optJSONObject("media");
            if (media != null) state.duration = media.optDouble("duration", state.duration);
            boolean newVideo = false;
            if (youtube() && media != null) {
                String vid = media.optString("contentId", null);
                newVideo = vid != null && !vid.equals(ytCurrent);
                if (vid != null) ytCurrent = vid;
                JSONObject md = media.optJSONObject("metadata");
                if (md != null && !md.optString("title").isEmpty()) state.title = md.optString("title");
                if (newVideo) wasKnown = false; // the next video in the queue starts at 0:00; that's not a skip
            }
            if (guard() && !own()) {
                String playing = media == null || youtube() ? null : media.optString("contentId", null);
                if (playing != null && !playing.equals(url) && guardAllows("Another device put something else on. Switched back.")) {
                    resumeAt = predicted;
                    loadSent = true;
                    ownCommand(10000);
                    sendLoad(url, type, resumeAt);
                    changed();
                    return;
                }
                if ("PAUSED".equals(ps) && "PLAYING".equals(wanted) && guardAllows("Undid a pause from another device.")) {
                    mediaCommand("PLAY", null);
                } else if ("PLAYING".equals(ps) && "PAUSED".equals(wanted) && guardAllows("Undid a play from another device.")) {
                    mediaCommand("PAUSE", null);
                } else if (wasKnown && state.duration > 0 && ("PLAYING".equals(ps) || "PAUSED".equals(ps))
                        && Math.abs(state.currentTime - predicted) > 25 && guardAllows("Undid a skip from another device.")) {
                    mediaCommand("SEEK", "\"currentTime\":" + String.format(Locale.US, "%.1f", predicted));
                    state.currentTime = predicted;
                }
            }
            if ("PLAYING".equals(ps) && own()) wanted = "PLAYING";
            // Right after a switch the TV may still report the previous video: that says nothing about the new one.
            String about = media == null || youtube() ? null : media.optString("contentId", null);
            boolean previous = about != null && !about.isEmpty() && url != null && !about.equals(url);
            if ("PLAYING".equals(ps) && !youtube() && !previous && url != null && !url.equals(playedUrl)) {
                playedUrl = url;
                TvLog.i("cast", device.name + " is playing " + TvLog.url(url));
                TvHistory.played(c, url);
            }
            if ("IDLE".equals(ps)) {
                String why = s.optString("idleReason");
                if ("ERROR".equals(why) && !previous) {
                    TvLog.w("cast", "the TV's player stopped with an error (idleReason=ERROR) on " + TvLog.url(url));
                    if (!youtube() && !url.equals(failedUrl)) { failedUrl = url; TvHistory.failed(c, url, "player error"); }
                }
                if ("ERROR".equals(why) && previous) {
                    TvLog.i("cast", "(the previous video stopped with an error; the new one is unaffected)");
                } else if ("ERROR".equals(why) && android.os.SystemClock.elapsedRealtime() - retriedAt < 3000) {
                    TvLog.i("cast", "(that error is the first try's; waiting for the second)");
                } else if ("ERROR".equals(why)) failPlay();
                else if ("FINISHED".equals(why)) state.ended = true;
                else if (("CANCELLED".equals(why) || "INTERRUPTED".equals(why)) && youtube()) {
                    // YouTube switches videos (queue) this way; nothing to restore here.
                } else if (("CANCELLED".equals(why) || "INTERRUPTED".equals(why)) && guard() && !own()
                        && guardAllows("Another device stopped your cast. Started it again.")) {
                    resumeAt = predicted;
                    loadSent = true;
                    ownCommand(10000);
                    sendLoad(url, type, resumeAt);
                } else if ("CANCELLED".equals(why) || "INTERRUPTED".equals(why)) state.ended = true;
            }
            changed();
        }

        // ---- controls (all safe to call from the main thread)

        void togglePause() {
            boolean pause = "PLAYING".equals(state.playerState) || "BUFFERING".equals(state.playerState);
            wanted = pause ? "PAUSED" : "PLAYING";
            ownCommand(4000);
            mediaCommand(pause ? "PAUSE" : "PLAY", null);
        }

        // ---- guard: undo what other phones on the Wi-Fi do to this cast

        static final String NEUTRAL_TITLE = "TV Play";
        volatile String wanted = "PLAYING";  // what *you* last asked for
        private volatile long ownUntil;              // our own command is settling until then
        private volatile double ownVolume = -1, resumeAt;
        private volatile boolean ownMuted;
        private final long[] restores = new long[6];

        private void ownCommand(long ms) { ownUntil = android.os.SystemClock.elapsedRealtime() + ms; }

        private boolean own() { return android.os.SystemClock.elapsedRealtime() < ownUntil; }

        private boolean guard() { return !closed && Prefs.sp(c).getBoolean(GUARD_PREF, true); }

        /** Records an undo; refuses after 6 in a minute so TV Play never fights another app forever. */
        private boolean guardAllows(String note) {
            if (!guard()) return false;
            long now = android.os.SystemClock.elapsedRealtime();
            int recent = 0;
            for (long t : restores) if (t > 0 && now - t < 60_000) recent++;
            if (recent >= restores.length) {
                state.guardNote = "Another device keeps taking over the TV. Protection paused; use Stop or cast again.";
                return false;
            }
            System.arraycopy(restores, 0, restores, 1, restores.length - 1);
            restores[0] = now;
            state.guardNote = note;
            return true;
        }

        /** Our player was closed by someone else: start it again and continue where it was. */
        private void relaunch() {
            resumeAt = state.position();
            if (youtube() && ytCurrent != null) { ytVideo = ytCurrent; ytStart = (int) resumeAt; }
            transportId = null;
            mediaSessionId = -1;
            state.playerState = ""; // "Starting on TV…" until it plays again
            loadSent = false;
            ownCommand(10000);
            send("receiver-0", NS_RECV, "{\"type\":\"LAUNCH\",\"appId\":\"" + appId + "\",\"requestId\":" + nextId() + "}");
            changed();
        }

        void seekBy(double seconds) {
            double to = Math.max(0, state.position() + seconds);
            if (state.duration > 0) to = Math.min(to, state.duration - 1);
            ownCommand(4000);
            mediaCommand("SEEK", "\"currentTime\":" + String.format(Locale.US, "%.1f", to));
        }

        /** Returns false if the TV doesn't let apps change its volume (then use the TV remote). */
        boolean volumeBy(double delta) {
            if (state.fixedVolume) return false;
            double v = state.volume < 0 ? 0.5 : state.volume;
            v = Math.max(0, Math.min(1, v + delta));
            state.volume = v;
            ownVolume = v;
            ownCommand(3000);
            send("receiver-0", NS_RECV, "{\"type\":\"SET_VOLUME\",\"volume\":{\"level\":" + String.format(Locale.US, "%.2f", v) + "},\"requestId\":" + nextId() + "}");
            changed();
            return true;
        }

        private void mediaCommand(String cmd, String extra) {
            if (transportId == null || mediaSessionId < 0) return;
            send(transportId, NS_MEDIA, "{\"type\":\"" + cmd + "\",\"mediaSessionId\":" + mediaSessionId
                    + (extra == null ? "" : "," + extra) + ",\"requestId\":" + nextId() + "}");
        }

        void close(boolean stopOnTv) {
            if (closed) return;
            if (stopOnTv && appSessionId != null && !appSessionId.isEmpty()) {
                send("receiver-0", NS_RECV, stopJson(appSessionId, nextId()));
            }
            state.ended = true;
            closed = true;
            out.execute(new Runnable() { @Override public void run() { try { if (socket != null) socket.close(); } catch (IOException ignored) {} } });
            out.shutdown();
            main.removeCallbacksAndMessages(null);
            if (session == this) session = null;
            TvRelay.castEnded();
            changed();
        }

        private void closeQuietly() {
            main.post(new Runnable() { @Override public void run() { close(false); } });
        }

        /** Once per video: the TV's player refused it (both a LOAD_FAILED and an idle ERROR can say so). */
        private void failPlay() {
            if (url != null && url.equals(failReported)) return;
            if (relayInstead()) return;
            failReported = url;
            fail(TvRelay.isRelay(url)
                    ? (TvRelay.upstreamRefused() != null
                        ? "The video's server refused your phone too (" + TvRelay.upstreamRefused() + "). Try another server, or the HDMI cable."
                        : "The TV couldn't play this video, even through your phone. Try another server, or the HDMI cable.")
                    : "The TV couldn't play this video. The site may protect its stream; use the HDMI cable for this one.");
        }

        /**
         * The TV refused the stream itself: once, send it through the phone instead (the phone fetches it the way the
         * website does). True if that was started.
         */
        private boolean relayInstead() {
            if (youtube() || url == null || relayTried || closed || transportId == null || TvRelay.isRelay(url)) return false;
            if (!TvRelay.enabled(c) || !StreamProbe.secure(url)) return false;
            relayTried = true;
            try {
                String r = TvRelay.relay(c, device.host, url, relayHeaders(c, url, pageUrl, sourceHeaders));
                TvLog.i("cast", "the TV couldn't play it directly; sending it through the phone");
                url = r;
                retriedAt = android.os.SystemClock.elapsedRealtime(); // the first try's error may still arrive
                state.error = null;
                ownCommand(10000);
                sendLoad(r, type, resumeAt);
                changed();
                return true;
            } catch (IOException | RuntimeException e) {
                TvLog.w("relay", "couldn't start the phone relay: " + e.getMessage());
                return false;
            }
        }

        /**
         * The first refusal of an HLS stream whose piece format couldn't be read: one more try without naming a
         * format, so the TV's player works it out itself. True if that try was sent.
         */
        private boolean retryWithoutHint() {
            if (url == null || type == null || !type.contains("mpegurl") || TvRelay.isRelay(url)) return false;
            if (StreamProbe.segmentFormat(url) != null || url.equals(noHintUrl) || transportId == null) return false;
            noHintUrl = url;
            retriedAt = android.os.SystemClock.elapsedRealtime();
            TvLog.i("cast", "trying once more without naming the pieces' format (they didn't look like TS or fMP4)");
            ownCommand(10000);
            sendLoad(url, type, resumeAt);
            return true;
        }

        void fail(final String why) {
            TvLog.w("cast", device.name + ": " + why);
            state.error = why;
            state.connecting = false;
            changed();
            main.post(new Runnable() { @Override public void run() { close(false); } });
        }

        static final long FORMAT_WAIT_MS = 2500;

        /** Starts the quick check of an HLS stream (format, TV access) so it's ready by the time the TV asks. */
        private void checkSoon(final String u, String t) {
            if (u == null || t == null || !t.contains("mpegurl") || StreamProbe.inspected(u)) return;
            Thread th = new Thread(new Runnable() { @Override public void run() { StreamProbe.inspect(u); } }, "tvplay-inspect");
            th.setDaemon(true);
            th.start();
        }

        /**
         * LOAD for a page video, telling the TV the pieces' real format (it assumes TS; fMP4 streams fail without
         * being told). Waits up to FORMAT_WAIT_MS for the check that started with the cast; in order with other messages.
         */
        private void sendLoad(final String u0, final String t, final double at) {
            checkSoon(u0, t);
            if (out.isShutdown()) return;
            final String dest = transportId;
            try {
                out.execute(new Runnable() {
                    @Override public void run() {
                        if (t != null && t.contains("mpegurl")) {
                            long until = System.nanoTime() + FORMAT_WAIT_MS * 1_000_000L;
                            while (!StreamProbe.inspected(u0) && System.nanoTime() < until && !closed) {
                                try { Thread.sleep(50); } catch (InterruptedException e) { break; }
                            }
                        }
                        String u = u0;
                        // The check found the TV can't get or read this stream itself: straight through the phone.
                        StreamProbe.Info in = StreamProbe.info(u);
                        if (in != null && !relayTried && !TvRelay.isRelay(u) && TvRelay.enabled(c)
                                && (in.refused != null || in.hidden && in.payloadAt > 0 || in.json)) {
                            try {
                                String r = TvRelay.relay(c, device.host, u, relayHeaders(c, u, pageUrl, sourceHeaders));
                                TvLog.i("cast", (in.refused != null ? "its server refuses the TV (" + in.refused + ")" : in.json ? "its playlist is its player's own JSON" : "its video is hidden inside images")
                                        + "; sending it through the phone");
                                relayTried = true;
                                if (u.equals(url)) url = r;
                                u = r;
                                main.post(new Runnable() { @Override public void run() { changed(); } });
                            } catch (IOException | RuntimeException e) {
                                TvLog.w("relay", "couldn't start the phone relay: " + e.getMessage());
                            }
                        }
                        boolean hint = !u.equals(noHintUrl);
                        String f = StreamProbe.segmentFormat(u);
                        if (f != null && hint) TvLog.i("cast", "telling the TV the pieces are " + f);
                        int id = nextId();
                        lastLoadId = id;
                        mediaSessionId = -1; // the new video gets a new player id; the old one is refused from now on
                        writeNow(dest, NS_MEDIA, loadJson(u, t, NEUTRAL_TITLE, id, at, hint));
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
            }
        }

        /** On the [out] thread: writes one message now. */
        private void writeNow(String dest, String ns, String payload) {
            if (os == null || dest == null) return;
            try {
                byte[] b = new Message("sender-0", dest, ns, payload).encode();
                synchronized (Session.this) {
                    os.write(new byte[]{(byte) (b.length >>> 24), (byte) (b.length >>> 16), (byte) (b.length >>> 8), (byte) b.length});
                    os.write(b);
                    os.flush();
                }
            } catch (IOException e) {
                if (!closed) fail("Lost the connection to " + device.name + ".");
            }
        }

        private void send(final String dest, final String ns, final String payload) {
            if (out.isShutdown()) return;
            try {
                out.execute(new Runnable() {
                    @Override public void run() {
                        if (os == null) return;
                        try {
                            byte[] b = new Message("sender-0", dest, ns, payload).encode();
                            synchronized (Session.this) {
                                os.write(new byte[]{(byte) (b.length >>> 24), (byte) (b.length >>> 16), (byte) (b.length >>> 8), (byte) b.length});
                                os.write(b);
                                os.flush();
                            }
                        } catch (IOException e) {
                            if (!closed) fail("Lost the connection to " + device.name + ".");
                        }
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
            }
        }

        void changed() {
            main.post(new Runnable() {
                @Override public void run() {
                    for (Listener l : listeners) l.changed(state);
                    TvPlayService.update(c);
                }
            });
        }
    }

    static final String GUARD_PREF = "cc.guard";

    /** "Protect from other devices": on unless you turn it off. */
    static boolean guardOn(Context c) { return Prefs.sp(c).getBoolean(GUARD_PREF, true); }

    static void setGuard(Context c, boolean on) { Prefs.sp(c).edit().putBoolean(GUARD_PREF, on).apply(); }

    static String loadJson(String url, String type, String title, int requestId) { return loadJson(url, type, title, requestId, 0); }

    /**
     * The headers the phone relay sends for [url]: the website player's own ([player], when known) with the
     * browser's identity and cookies, else the page's ([page]) as the phone's own player would send them.
     */
    /** The request headers the page's own player sent for each stream address found (the newest 40). */
    private static final Map<String, Map<String, String>> PLAYER_HEADERS = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<String, Map<String, String>>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Map<String, String>> e) { return size() > 40; }
            });

    /** Remembers what the page's player sent for [url] (its Referer, Origin…), for the phone relay. */
    static void noteHeaders(String url, Map<String, String> headers) {
        if (url != null && headers != null && !headers.isEmpty()) PLAYER_HEADERS.put(url, new java.util.HashMap<>(headers));
    }

    static Map<String, String> relayHeaders(Context c, String url, String page, Map<String, String> player) {
        // Whatever screen cast it, the relay asks as the page's own player did (else, as from the page).
        if (player == null || player.isEmpty()) player = PLAYER_HEADERS.get(url);
        Map<String, String> h = new java.util.LinkedHashMap<>();
        if (player != null && !player.isEmpty()) {
            for (Map.Entry<String, String> e : player.entrySet()) {
                String k = e.getKey();
                if (k.equalsIgnoreCase("Range") || k.equalsIgnoreCase("Accept-Encoding") || k.equalsIgnoreCase("Host")) continue;
                h.put(k, e.getValue());
            }
            String ua = null;
            try { ua = android.webkit.WebSettings.getDefaultUserAgent(c); } catch (RuntimeException ignored) {}
            h.putAll(StreamSniff.browserExtras(url, h, ua));
            try {
                String cookie = android.webkit.CookieManager.getInstance().getCookie(url);
                if (cookie != null && !cookie.isEmpty() && !h.containsKey("Cookie")) h.put("Cookie", cookie);
            } catch (RuntimeException ignored) {}
            return h;
        }
        return WatchActivity.headersFor(c, url, page);
    }

    static String loadJson(String url, String type, String title, int requestId, double startAt) {
        return loadJson(url, type, title, requestId, startAt, true);
    }

    static final int ANSWER_FAILED = 0, ANSWER_STALE_SESSION = 1, ANSWER_REPLACED = 2, ANSWER_OTHER = 3;

    /**
     * What a LOAD_FAILED / LOAD_CANCELLED / INVALID_REQUEST from the TV means for the video now playing: a real
     * refusal, an old player id (status asked for the previous video: not a failure), or an older request that a
     * newer video replaced (not a failure).
     */
    static int answerKind(String type, String reason, int requestId, int lastLoadId) {
        if ("INVALID_REQUEST".equals(type) && "INVALID_MEDIA_SESSION_ID".equals(reason)) return ANSWER_STALE_SESSION;
        if ("LOAD_CANCELLED".equals(type)) return ANSWER_REPLACED;
        if (requestId > 0 && lastLoadId > 0 && requestId < lastLoadId) return ANSWER_REPLACED;
        if ("INVALID_REQUEST".equals(type) && requestId > 0 && requestId != lastLoadId) return ANSWER_OTHER;
        return ANSWER_FAILED;
    }

    static String loadJson(String url, String type, String title, int requestId, double startAt, boolean formatHint) {
        try {
            JSONObject md = new JSONObject().put("metadataType", 0).put("title", title == null || title.isEmpty() ? "TV Play" : title);
            JSONObject media = new JSONObject().put("contentId", url).put("contentUrl", url)
                    .put("streamType", "BUFFERED").put("contentType", type).put("metadata", md);
            if (formatHint && type != null && type.contains("mpegurl")) {
                // The TV's player assumes TS pieces; fMP4 (CMAF) and packed-audio streams must be named or they fail.
                String f = StreamProbe.segmentFormat(url);
                if ("fmp4".equals(f)) media.put("hlsSegmentFormat", "fmp4").put("hlsVideoSegmentFormat", "fmp4");
                else if ("aac".equals(f)) media.put("hlsSegmentFormat", "aac");
                else media.put("hlsSegmentFormat", "ts");
            }
            return new JSONObject().put("type", "LOAD").put("requestId", requestId).put("media", media)
                    .put("autoplay", true).put("currentTime", Math.max(0, startAt)).toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Chromecasts use their own device certificates, which no public authority signs; this is local Wi-Fi only. */
    @android.annotation.SuppressLint({"TrustAllX509TrustManager", "CustomX509TrustManager"})
    private static final class CastTrust implements X509TrustManager {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }

    // ------------------------------------------------------------------ CastMessage (protobuf)

    /** The Cast protocol's one message type, hand-encoded (it's a tiny protobuf). */
    static final class Message {
        final String source, dest, namespace, payload;

        Message(String source, String dest, String namespace, String payload) {
            this.source = source; this.dest = dest; this.namespace = namespace; this.payload = payload;
        }

        byte[] encode() {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(0x08); varint(o, 0);           // protocol_version = CASTV2_1_0
            str(o, 2, source);
            str(o, 3, dest);
            str(o, 4, namespace);
            o.write(0x28); varint(o, 0);           // payload_type = STRING
            str(o, 6, payload);
            return o.toByteArray();
        }

        static Message decode(byte[] b) throws IOException {
            String src = "", dst = "", ns = "", pl = null;
            int i = 0;
            while (i < b.length) {
                long[] r = readVarint(b, i);
                int tag = (int) r[0];
                i = (int) r[1];
                int field = tag >>> 3, wire = tag & 7;
                if (wire == 0) {
                    i = (int) readVarint(b, i)[1];
                } else if (wire == 2) {
                    long[] l = readVarint(b, i);
                    int len = (int) l[0];
                    i = (int) l[1];
                    if (len < 0 || i + len > b.length) throw new IOException("bad length");
                    String s = new String(b, i, len, StandardCharsets.UTF_8);
                    i += len;
                    if (field == 2) src = s; else if (field == 3) dst = s; else if (field == 4) ns = s; else if (field == 6) pl = s;
                } else if (wire == 5) {
                    i += 4;
                } else if (wire == 1) {
                    i += 8;
                } else {
                    throw new IOException("bad wire type");
                }
            }
            return new Message(src, dst, ns, pl);
        }

        private static void str(ByteArrayOutputStream o, int field, String s) {
            byte[] v = s.getBytes(StandardCharsets.UTF_8);
            o.write((field << 3) | 2);
            varint(o, v.length);
            o.write(v, 0, v.length);
        }

        private static void varint(ByteArrayOutputStream o, long v) {
            while ((v & ~0x7FL) != 0) { o.write((int) ((v & 0x7F) | 0x80)); v >>>= 7; }
            o.write((int) v);
        }

        private static long[] readVarint(byte[] b, int i) throws IOException {
            long v = 0;
            int shift = 0;
            while (true) {
                if (i >= b.length || shift > 63) throw new IOException("bad varint");
                int x = b[i++] & 0xFF;
                v |= (long) (x & 0x7F) << shift;
                if ((x & 0x80) == 0) return new long[]{v, i};
                shift += 7;
            }
        }
    }

    /**
     * Reads one framed message: a 4-byte length, then the message. Every connection reads through here, so a
     * bogus length (up to 2 GB) from a device on the network is refused instead of crashing the app.
     */
    static Message read(InputStream in) throws IOException {
        DataInputStream d = new DataInputStream(in);
        int len = d.readInt();
        if (len <= 0 || len > MAX_FRAME) throw new IOException("bad frame length " + len);
        byte[] b = new byte[len];
        d.readFully(b);
        return Message.decode(b);
    }

    static void write(OutputStream o, Message m) throws IOException {
        byte[] b = m.encode();
        o.write(new byte[]{(byte) (b.length >>> 24), (byte) (b.length >>> 16), (byte) (b.length >>> 8), (byte) b.length});
        o.write(b);
        o.flush();
    }
}
