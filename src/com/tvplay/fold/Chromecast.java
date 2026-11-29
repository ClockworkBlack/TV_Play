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

    // ------------------------------------------------------------------ devices

    static final class Device {
        final String name, host, model;
        final int port;
        Device(String name, String host, int port, String model) {
            this.name = name; this.host = host; this.port = port; this.model = model;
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

        Finder(Context c, FoundListener l) {
            this.c = c.getApplicationContext();
            this.nsd = c.getSystemService(NsdManager.class);
            this.l = l;
        }

        List<Device> devices() { synchronized (found) { return new ArrayList<>(found); } }

        void start() {
            if (nsd == null) return;
            try {
                WifiManager wm = c.getSystemService(WifiManager.class);
                if (wm != null) { lock = wm.createMulticastLock("tvplay-cast"); lock.setReferenceCounted(false); lock.acquire(); }
            } catch (RuntimeException ignored) {
            }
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
                    if (found.get(i).host.equals(d.host)) { found.set(i, d); notifyChanged(); return; }
                }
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

    static boolean active() {
        Session s = session;
        return s != null && !s.closed;
    }

    /** Used by tests to talk to a fake TV without TLS. */
    static volatile SocketFactory testSockets;

    static Session cast(Context c, Device d, String url, String type, String title) {
        Session old = session;
        // Moving to another TV: stop the video on the old one.
        if (old != null) old.close(!old.device.host.equals(d.host));
        Session s = new Session(c.getApplicationContext(), d, url, type, title);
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
                final int r = stopRemote(d);
                if (cb != null) main.post(new Runnable() { @Override public void run() { cb.done(r, d.name); } });
                main.post(new Runnable() { @Override public void run() { TvPlayService.update(c); } });
            }
        }, "tvplay-cast-stop");
        t.setDaemon(true);
        t.start();
    }

    private static int stopRemote(Device d) {
        Socket s = null;
        try {
            s = Session.open(d);
            s.setSoTimeout(4000);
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
                        write(o, new Message("sender-0", "receiver-0", NS_RECV,
                                "{\"type\":\"STOP\",\"sessionId\":\"" + a.optString("sessionId") + "\",\"requestId\":2}"));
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
            if (s != null) try { s.close(); } catch (IOException ignored) {}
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
        Prefs.sp(c).edit().putString("cc.last", d.name).putString("cc.host", d.host).putInt("cc.port", d.port).apply();
    }

    /** The TV you cast to last, or null. */
    static Device lastDevice(Context c) {
        String host = Prefs.sp(c).getString("cc.host", null);
        if (host == null) return null;
        return new Device(Prefs.sp(c).getString("cc.last", "your TV"), host, Prefs.sp(c).getInt("cc.port", 8009), null);
    }

    /** Friendly message for the stop result. */
    static String stopText(int r, String tv) {
        switch (r) {
            case STOPPED: return "Chromecast stopped on " + tv + ".";
            case NOTHING_PLAYING: return tv.isEmpty() ? "Nothing is casting." : "Nothing from TV Play is playing on " + tv + ".";
            default: return "Couldn't reach " + tv + " to stop it. Is the phone on the same Wi-Fi? You can also press Back or Home on the TV remote.";
        }
    }

    // ------------------------------------------------------------------ the connection

    static final class Session {
        final Context c;
        final Device device;
        final String url, type, title;
        final State state = new State();
        private final ExecutorService out = Executors.newSingleThreadExecutor();
        private final Handler main = new Handler(Looper.getMainLooper());
        private Socket socket;
        private volatile OutputStream os;
        private volatile boolean closed;
        private volatile String transportId, appSessionId;
        private volatile int mediaSessionId = -1;
        private int requestId = 1;
        private volatile boolean loadSent;

        Session(Context c, Device d, String url, String type, String title) {
            this.c = c; this.device = d; this.url = url; this.type = type; this.title = title == null ? "" : title;
            state.device = d.name;
            state.title = this.title;
            state.connecting = true;
        }

        boolean isClosed() { return closed; }

        void start() {
            Thread t = new Thread(new Runnable() { @Override public void run() { runLoop(); } }, "tvplay-cast");
            t.setDaemon(true);
            t.start();
            final Runnable ping = new Runnable() {
                @Override public void run() {
                    if (closed) return;
                    send("receiver-0", NS_HEART, "{\"type\":\"PING\"}");
                    if (transportId != null && mediaSessionId >= 0) mediaCommand("GET_STATUS", null);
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
                send("receiver-0", NS_RECV, "{\"type\":\"LAUNCH\",\"appId\":\"" + MEDIA_APP + "\",\"requestId\":" + nextId() + "}");
                DataInputStream in = new DataInputStream(socket.getInputStream());
                while (!closed) {
                    int len = in.readInt();
                    if (len <= 0 || len > 1 << 20) throw new IOException("bad frame");
                    byte[] b = new byte[len];
                    in.readFully(b);
                    Message m = Message.decode(b);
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
            if (NS_CONN.equals(m.namespace) && "CLOSE".equals(t)) {
                if (m.source.equals(transportId)) { state.ended = true; state.playerState = "IDLE"; changed(); closeQuietly(); }
                return;
            }
            if ("RECEIVER_STATUS".equals(t)) onReceiver(j.optJSONObject("status"));
            else if ("MEDIA_STATUS".equals(t)) onMedia(j.optJSONArray("status"));
            else if ("LOAD_FAILED".equals(t) || "LOAD_CANCELLED".equals(t) || "INVALID_REQUEST".equals(t)) {
                fail("The TV couldn't play this video. The site may protect its stream; use the HDMI cable for this one.");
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
                if (a != null && MEDIA_APP.equals(a.optString("appId"))) app = a;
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
            }
            if (transportId != null && !loadSent) {
                loadSent = true;
                ownCommand(10000);
                // Neutral name: other phones on the Wi-Fi that look at the TV only see "TV Play", not the page you're watching.
                send(transportId, NS_MEDIA, loadJson(url, type, NEUTRAL_TITLE, nextId(), resumeAt));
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
            mediaSessionId = s.optInt("mediaSessionId", mediaSessionId);
            String ps = s.optString("playerState", state.playerState);
            state.connecting = false;
            state.playerState = ps;
            state.currentTime = s.optDouble("currentTime", state.currentTime);
            state.timeAt = android.os.SystemClock.elapsedRealtime();
            JSONObject media = s.optJSONObject("media");
            if (media != null) state.duration = media.optDouble("duration", state.duration);
            if (guard() && !own()) {
                String playing = media == null ? null : media.optString("contentId", null);
                if (playing != null && !playing.equals(url) && guardAllows("Another device put something else on. Switched back.")) {
                    resumeAt = predicted;
                    loadSent = true;
                    ownCommand(10000);
                    send(transportId, NS_MEDIA, loadJson(url, type, NEUTRAL_TITLE, nextId(), resumeAt));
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
            if ("IDLE".equals(ps)) {
                String why = s.optString("idleReason");
                if ("ERROR".equals(why)) fail("The TV couldn't play this video. The site may protect its stream; use the HDMI cable for this one.");
                else if ("FINISHED".equals(why)) state.ended = true;
                else if (("CANCELLED".equals(why) || "INTERRUPTED".equals(why)) && guard() && !own()
                        && guardAllows("Another device stopped your cast. Started it again.")) {
                    resumeAt = predicted;
                    loadSent = true;
                    ownCommand(10000);
                    send(transportId, NS_MEDIA, loadJson(url, type, NEUTRAL_TITLE, nextId(), resumeAt));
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
        private volatile String wanted = "PLAYING";  // what *you* last asked for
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
            transportId = null;
            mediaSessionId = -1;
            state.playerState = ""; // "Starting on TV…" until it plays again
            loadSent = false;
            ownCommand(10000);
            send("receiver-0", NS_RECV, "{\"type\":\"LAUNCH\",\"appId\":\"" + MEDIA_APP + "\",\"requestId\":" + nextId() + "}");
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
                send("receiver-0", NS_RECV, "{\"type\":\"STOP\",\"sessionId\":\"" + appSessionId + "\",\"requestId\":" + nextId() + "}");
            }
            state.ended = true;
            closed = true;
            out.execute(new Runnable() { @Override public void run() { try { if (socket != null) socket.close(); } catch (IOException ignored) {} } });
            out.shutdown();
            main.removeCallbacksAndMessages(null);
            if (session == this) session = null;
            changed();
        }

        private void closeQuietly() {
            main.post(new Runnable() { @Override public void run() { close(false); } });
        }

        private void fail(final String why) {
            state.error = why;
            state.connecting = false;
            changed();
            main.post(new Runnable() { @Override public void run() { close(false); } });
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

        private void changed() {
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

    static String loadJson(String url, String type, String title, int requestId, double startAt) {
        try {
            JSONObject md = new JSONObject().put("metadataType", 0).put("title", title == null || title.isEmpty() ? "TV Play" : title);
            JSONObject media = new JSONObject().put("contentId", url).put("contentUrl", url)
                    .put("streamType", "BUFFERED").put("contentType", type).put("metadata", md);
            if (type != null && type.contains("mpegurl")) media.put("hlsSegmentFormat", "ts");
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

    /** Reads one framed message (for tests / fake TVs). */
    static Message read(InputStream in) throws IOException {
        DataInputStream d = new DataInputStream(in);
        int len = d.readInt();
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
