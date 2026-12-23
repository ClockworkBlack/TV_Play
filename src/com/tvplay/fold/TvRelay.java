package com.tvplay.fold;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.PowerManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Through the phone": for streams the TV can't get itself (the server wants the website's headers, refuses the TV,
 * disguises its video pieces, or uses a certificate the TV doesn't trust), the phone fetches the stream the way the
 * website does and hands it to the TV over your Wi-Fi.
 *
 * Safety: a tiny HTTP server on the phone's Wi-Fi address only (random port), answering only the one TV being cast to
 * (by its address) and only under a random 128-bit path; it serves only the addresses of the stream it was given
 * (and the playlists and pieces that stream lists), fetched over https. It stops when the cast ends (or when nothing
 * asked for 3 minutes). Nothing is stored.
 */
final class TvRelay {
    private TvRelay() {}

    static final String PREF_ON = "relay.on";
    static final int MAX_ENTRIES = 4000, THREADS = 6, MAX_PLAYLIST = 2 * 1024 * 1024, HEAD = 2560;
    static final int CONNECT_MS = 8000, READ_MS = 15000;
    static final long IDLE_STOP_MS = 3 * 60 * 1000;
    static final int PLAYLIST = 0, PIECE = 1, RAW = 2, JOIN = 3;

    static boolean enabled(Context c) { return Prefs.sp(c).getBoolean(PREF_ON, true); }

    static void setEnabled(Context c, boolean on) {
        Prefs.sp(c).edit().putBoolean(PREF_ON, on).apply();
        if (!on) stop();
    }

    // ------------------------------------------------------------------ the running relay

    @android.annotation.SuppressLint("StaticFieldLeak") // holds the application context only
    private static Server current;

    /**
     * The address the TV at [tvHost] can fetch [url] from through the phone, sending [headers] (the website's own)
     * to the stream's server. Starts the relay if needed. Not on the main thread (it binds a socket).
     */
    static synchronized String relay(Context c, String tvHost, String url, Map<String, String> headers) throws IOException {
        if (!StreamProbe.secure(url)) throw new IOException("not a secure (https) address");
        InetAddress tv = InetAddress.getByName(tvHost);
        serverFor(c, tv);
        String kindHint = url.toLowerCase(Locale.ROOT);
        int kind = kindHint.contains(".mp4") || kindHint.contains(".webm") ? RAW : PLAYLIST;
        String out = current.address(url, kind, headers, false);
        TvLog.i("relay", "📡 " + TvLog.url(url) + " goes to the TV through the phone (" + current.base.replaceAll("/[0-9a-f]{32}/$", "/…/") + ")");
        return out;
    }

    private static void serverFor(Context c, InetAddress tv) throws IOException {
        if (current != null && (!current.tv.equals(tv) || current.closed)) { current.close(); current = null; }
        if (current == null) {
            current = new Server(c.getApplicationContext(), tv);
            current.start();
        }
    }

    /** For DLNA TVs: the address of a plain video file at [url], as [mime]. The TV can skip in it. */
    static synchronized String file(Context c, String tvHost, String url, Map<String, String> headers, String mime) throws IOException {
        if (!StreamProbe.secure(url)) throw new IOException("not a secure (https) address");
        serverFor(c, InetAddress.getByName(tvHost));
        return current.add(new Item(url, RAW, headers, false, mime, null)) + (mime.contains("webm") ? ".webm" : ".mp4");
    }

    /** For DLNA TVs: the address of the HLS stream [plan] joined into one continuous video, from second [at]. */
    static synchronized String join(Context c, String tvHost, String url, HlsJoin.Plan plan, String mime, double at) throws IOException {
        serverFor(c, InetAddress.getByName(tvHost));
        return current.add(new Item(url, JOIN, plan.headers, false, mime, plan)) + "-" + (long) Math.ceil(at)
                + ("fmp4".equals(plan.format) ? ".mp4" : "aac".equals(plan.format) ? ".aac" : ".ts");
    }

    /** DLNA's description of what the phone serves: a joined stream can't be skipped in, a file can. */
    static String features(boolean joined) {
        return (joined ? "DLNA.ORG_OP=00;DLNA.ORG_CI=1" : "DLNA.ORG_OP=01;DLNA.ORG_CI=0") + ";DLNA.ORG_FLAGS=01700000000000000000000000000000";
    }

    /** True if [url] is one of the relay's addresses. */
    static boolean isRelay(String url) {
        Server s = current;
        return url != null && s != null && url.startsWith(s.base);
    }

    private static final Pattern RELAY_ADDRESS = Pattern.compile("^http://[0-9a-fA-F.:\\[\\]]+:[0-9]+/[0-9a-f]{32}/.*");

    /** True if [url] has the shape of a relay address (this relay's or an earlier one's, now stopped). */
    static boolean looksLikeRelay(String url) { return url != null && RELAY_ADDRESS.matcher(url).matches(); }

    /** The stream address behind a relay address, or null if [url] isn't one. */
    static String original(String url) {
        Server s = current;
        if (url == null || s == null || !url.startsWith(s.base)) return null;
        Item e = s.entry(url.substring(s.base.length()));
        return e == null ? null : e.url;
    }

    /** The stream address to show / compare: the original for a relay address, else [url] itself. */
    static String source(String url) {
        String o = original(url);
        return o != null ? o : url;
    }

    static synchronized boolean active() { return current != null && !current.closed; }

    /** "server said 403" if the stream's server refused the phone's playlist request in the last 30 s, else null. */
    static String upstreamRefused() {
        Server s = current;
        if (s == null || s.refusedCode == 0 || android.os.SystemClock.elapsedRealtime() - s.refusedAt > 30000) return null;
        return "server said " + s.refusedCode;
    }

    /**
     * What the TV asked the phone for and got, and what the first video piece held, in a few lines: for the log when
     * the TV refuses a stream it gets through the phone. Null if no relay ran.
     */
    static String whatTheTvGot() {
        Server s = current;
        if (s == null) return null;
        StringBuilder b = new StringBuilder();
        synchronized (s.asked) { for (String a : s.asked) b.append(b.length() == 0 ? "" : "; ").append(a); }
        return (b.length() == 0 ? "the TV asked for nothing" : "the TV asked for: " + b)
                + (s.firstPiece == null ? "" : " · its first video piece: " + s.firstPiece);
    }

    /** "12 MB to the TV, 30 pieces" or null. */
    static String status() {
        Server s = current;
        if (s == null || s.closed) return null;
        return String.format(Locale.US, "📡 through your phone: %.0f MB to the TV, %d pieces", s.bytes.get() / 1e6, s.pieces.get());
    }

    static synchronized void stop() {
        if (current != null) { current.close(); current = null; }
    }

    /**
     * Called when a cast ends: unless the next cast (started right after, e.g. on another connection) uses the relay,
     * it stops a few seconds later.
     */
    static void castEnded() {
        if (!active()) return;
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                Chromecast.Session s = Chromecast.session();
                if (s == null || s.isClosed() || !isRelay(s.url)) stop();
            }
        }, 5000);
    }

    // ------------------------------------------------------------------ helpers (tested)

    /** Only the TV being cast to may fetch from the relay. */
    static boolean allowed(InetAddress client, InetAddress tv) {
        return client != null && tv != null && (client.equals(tv) || client.isLoopbackAddress() && tv.isLoopbackAddress());
    }

    /** The phone's own address on the network that reaches [tv] (no packet is sent). */
    static InetAddress localFor(InetAddress tv) throws IOException {
        try (DatagramSocket d = new DatagramSocket()) {
            d.connect(tv, 8009);
            InetAddress a = d.getLocalAddress();
            if (a == null || a.isAnyLocalAddress()) throw new IOException("no Wi-Fi address towards the TV");
            return a;
        }
    }

    private static final Pattern URI_ATTR = Pattern.compile("URI=\"([^\"]*)\"");

    interface Namer { String address(String absoluteUrl, int kind, boolean encrypted); }

    /**
     * [text], a playlist fetched from [base], with every address in it replaced by [n]'s: variant playlists and
     * renditions as playlists, keys and init sections as they are, pieces as pieces (marked encrypted after a key).
     */
    static String rewrite(String text, String base, Namer n) {
        StringBuilder out = new StringBuilder(text.length() + 512);
        boolean master = text.contains("#EXT-X-STREAM-INF") || text.contains("#EXT-X-MEDIA:");
        boolean nextPlaylist = false, encrypted = false;
        for (String raw : text.split("\r?\n", -1)) {
            String line = raw.trim();
            if (line.startsWith("#")) {
                int kind = PIECE;
                if (line.startsWith("#EXT-X-STREAM-INF")) nextPlaylist = true;
                if (line.startsWith("#EXT-X-KEY")) {
                    encrypted = !line.contains("METHOD=NONE");
                    kind = RAW;
                } else if (line.startsWith("#EXT-X-SESSION-KEY") || line.startsWith("#EXT-X-MAP")) {
                    kind = RAW;
                } else if (line.startsWith("#EXT-X-MEDIA:") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF")) {
                    kind = PLAYLIST;
                }
                Matcher m = URI_ATTR.matcher(line);
                if (m.find()) {
                    String abs = StreamProbe.resolve(base, m.group(1));
                    line = line.substring(0, m.start(1)) + n.address(abs, kind, encrypted) + line.substring(m.end(1));
                }
                out.append(line);
            } else if (!line.isEmpty()) {
                String abs = StreamProbe.resolve(base, line);
                out.append(n.address(abs, master || nextPlaylist ? PLAYLIST : PIECE, encrypted));
                nextPlaylist = false;
            }
            out.append('\n');
        }
        return out.toString();
    }

    /** How many bytes of disguise come before the real video in a piece's first bytes [b] (0 if none). */
    static int disguise(byte[] b, boolean encrypted) {
        if (encrypted) return 0;
        return Math.max(StreamProbe.payloadStart(b, true), 0);
    }

    /** At most this much of a piece is held back while looking for the video inside a disguise. */
    static final int MAX_DISGUISE = 3 * 1024 * 1024;
    /** A TS piece bigger than this isn't read whole (none is: 10 s of 20 Mbps is 25 MB). */
    static final int MAX_PIECE = 48 * 1024 * 1024;

    // ------------------------------------------------------------------ the server

    static final class Item {
        final String url;
        final int kind;
        final Map<String, String> headers;
        final boolean encrypted;
        /** For DLNA TVs: the format's name the TV was given, and how to join the stream (JOIN only). */
        final String mime;
        final HlsJoin.Plan plan;
        Item(String url, int kind, Map<String, String> headers, boolean encrypted) { this(url, kind, headers, encrypted, null, null); }
        Item(String url, int kind, Map<String, String> headers, boolean encrypted, String mime, HlsJoin.Plan plan) {
            this.url = url; this.kind = kind; this.headers = headers; this.encrypted = encrypted; this.mime = mime; this.plan = plan;
        }
    }

    static final class Server {
        final Context c;
        final InetAddress tv;
        final ServerSocket ss;
        final String token, base;
        volatile boolean closed;
        volatile long lastRequestAt = System.currentTimeMillis();
        final AtomicLong bytes = new AtomicLong();
        final AtomicInteger pieces = new AtomicInteger(), ids = new AtomicInteger(), complaints = new AtomicInteger();
        private volatile boolean loggedPlaylist, loggedPiece, loggedStrip, loggedFix, loggedPixels;
        /** The TV's first requests and what it got ("playlist 200 3 KB", "piece #4 200 1833 KB"), for the log. */
        final java.util.ArrayList<String> asked = new java.util.ArrayList<>();
        /** What the first video piece held (TsCheck), for the log. */
        volatile String firstPiece;

        void noteAsked(String what) {
            synchronized (asked) { if (asked.size() < 16) asked.add(what); else if (asked.size() == 16) asked.add("…"); }
        }
        private final ThreadPoolExecutor pool = new ThreadPoolExecutor(THREADS, THREADS, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(48));
        private final Map<String, String> byUrl = new HashMap<>();
        private final LinkedHashMap<String, Item> byId = new LinkedHashMap<String, Item>(256, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, Item> e) {
                if (size() <= MAX_ENTRIES) return false;
                byUrl.remove(e.getValue().url + "#" + e.getValue().kind);
                return true;
            }
        };
        private PowerManager.WakeLock wake;
        private WifiManager.WifiLock wifi;

        Server(Context c, InetAddress tv) throws IOException {
            this.c = c;
            this.tv = tv;
            InetAddress local = localFor(tv);
            ss = new ServerSocket();
            ss.bind(new InetSocketAddress(local, 0), 16);
            ss.setSoTimeout(30000);
            byte[] r = new byte[16];
            new SecureRandom().nextBytes(r);
            StringBuilder t = new StringBuilder();
            for (byte b : r) t.append(String.format(Locale.US, "%02x", b & 0xFF));
            token = t.toString();
            String host = local.getHostAddress();
            if (host.contains(":")) host = "[" + host.replaceAll("%.*$", "") + "]";
            base = "http://" + host + ":" + ss.getLocalPort() + "/" + token + "/";
        }

        void start() {
            pool.allowCoreThreadTimeOut(true);
            try {
                PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
                if (pm != null) { wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tvplay:relay"); wake.acquire(4 * 60 * 60 * 1000L); }
                WifiManager wm = (WifiManager) c.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    @SuppressWarnings("deprecation") int mode = WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifi = wm.createWifiLock(mode, "tvplay:relay");
                    wifi.acquire();
                }
            } catch (RuntimeException ignored) {}
            Thread th = new Thread(new Runnable() { @Override public void run() { acceptLoop(); } }, "tvplay-relay");
            th.setDaemon(true);
            th.start();
        }

        synchronized String address(String url, int kind, Map<String, String> headers, boolean encrypted) {
            String key = url + "#" + kind;
            String id = byUrl.get(key);
            if (id == null) {
                id = Integer.toString(ids.incrementAndGet(), 36);
                byUrl.put(key, id);
                byId.put(id, new Item(url, kind, headers, encrypted));
            }
            return base + id + "." + ext(url, kind);
        }

        /** A new address for [e] alone, without its ending. */
        synchronized String add(Item e) {
            String id = Integer.toString(ids.incrementAndGet(), 36);
            byId.put(id, e);
            return base + id;
        }

        /** The first address handed to the TV (the stream itself). */
        synchronized Item rootItem() { return byId.get("1"); }

        synchronized Item entry(String rest) {
            return byId.get(rest.split("[.-]", 2)[0]);
        }

        static String ext(String url, int kind) {
            if (kind == PLAYLIST) return "m3u8";
            String p = android.net.Uri.parse(url).getPath();
            p = p == null ? "" : p.toLowerCase(Locale.ROOT);
            for (String e : new String[]{"m4s", "mp4", "m4a", "m4v", "aac", "cmfv", "cmfa", "vtt", "webm", "key"}) if (p.endsWith("." + e)) return e;
            return kind == RAW ? "bin" : "ts";
        }

        private void acceptLoop() {
            while (!closed) {
                try {
                    final Socket s = ss.accept();
                    if (!allowed(s.getInetAddress(), tv)) {
                        if (complaints.incrementAndGet() <= 5) TvLog.w("relay", "refused a connection from another device on the Wi-Fi");
                        try { s.close(); } catch (IOException ignored) {}
                        continue;
                    }
                    try {
                        pool.execute(new Runnable() { @Override public void run() { serve(s); } });
                    } catch (RejectedExecutionException e) {
                        try { s.close(); } catch (IOException ignored) {}
                    }
                } catch (SocketTimeoutException e) {
                    if (System.currentTimeMillis() - lastRequestAt > IDLE_STOP_MS && Chromecast.session() == null) {
                        TvLog.i("relay", "nothing asked for 3 minutes; stopped");
                        synchronized (TvRelay.class) { if (current == this) current = null; }
                        close();
                    }
                } catch (IOException e) {
                    if (!closed) TvLog.w("relay", "stopped: " + e.getMessage());
                    close();
                }
            }
        }

        void close() {
            if (closed) return;
            closed = true;
            try { ss.close(); } catch (IOException ignored) {}
            pool.shutdownNow();
            try { if (wake != null && wake.isHeld()) wake.release(); } catch (RuntimeException ignored) {}
            try { if (wifi != null && wifi.isHeld()) wifi.release(); } catch (RuntimeException ignored) {}
            if (bytes.get() > 0) TvLog.i("relay", String.format(Locale.US, "done: %.0f MB, %d pieces to the TV", bytes.get() / 1e6, pieces.get()));
        }

        // ---- one request

        private void serve(Socket s) {
            try {
                s.setSoTimeout(READ_MS);
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                String[] req = readRequest(in);
                if (req == null) return;
                String method = req[0], path = req[1], range = req[2];
                lastRequestAt = System.currentTimeMillis();
                if ("OPTIONS".equals(method)) { head(out, 204, "No Content", null, -1, null); return; }
                if (!"GET".equals(method) && !"HEAD".equals(method)) { head(out, 405, "Method Not Allowed", null, 0, null); return; }
                String prefix = "/" + token + "/";
                Item e = path.startsWith(prefix) ? entry(path.substring(prefix.length())) : null;
                if (e == null) { head(out, 404, "Not Found", null, 0, null); return; }
                boolean body = "GET".equals(method);
                String id = path.substring(prefix.length());
                int dot = id.indexOf('.');
                if (dot > 0) id = id.substring(0, dot);
                String what = (e.kind == PLAYLIST ? "playlist" : e.kind == JOIN ? "joined stream" : e.kind == RAW ? "file" : "piece") + " #" + id + ("HEAD".equals(method) ? " (HEAD)" : "")
                        + (range != null ? " (" + range + ")" : "");
                try {
                    String got = e.kind == PLAYLIST ? playlist(e, out, body) : e.kind == JOIN ? joined(e, out, body, id, req[3], range) : piece(e, out, body, e.kind == RAW ? range : null);
                    noteAsked(what + " → " + got);
                } catch (IOException | RuntimeException x) {
                    noteAsked(what + " → broke off (" + x.getClass().getSimpleName() + ")");
                    throw x;
                }
            } catch (IOException | RuntimeException ignored) {
            } finally {
                try { s.close(); } catch (IOException ignored) {}
            }
        }

        /** The pieces of an HLS stream as one video without an end the phone knows, for TVs that only take a plain file. */
        private String joined(Item e, OutputStream out, boolean body, String id, String version, String range) throws IOException {
            String extra = "contentFeatures.dlna.org: " + features(true) + "\r\ntransferMode.dlna.org: Streaming\r\nAccept-Ranges: none\r\n";
            if (range != null && !range.replace(" ", "").startsWith("bytes=0-")) {
                head(out, 416, "Range Not Satisfiable", null, 0, null, extra);
                return "416 (a stream can't be skipped in)";
            }
            boolean chunked = body && !"HTTP/1.0".equals(version);
            head(out, 200, "OK", e.mime, -1, "no-cache", extra + (chunked ? "Transfer-Encoding: chunked\r\n" : ""));
            if (!body) return "200 (headers only)";
            double at = 0;
            int dash = id.indexOf('-');
            try { if (dash > 0) at = Double.parseDouble(id.substring(dash + 1)); } catch (NumberFormatException ignored) {}
            HlsJoin.Reader r = new HlsJoin.Reader(e.plan, at);
            long sent = 0;
            try {
                byte[] b;
                while (!closed && (b = r.next()) != null) {
                    if (chunked) out.write((Integer.toHexString(b.length) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    out.write(b);
                    if (chunked) out.write(new byte[]{'\r', '\n'});
                    out.flush();
                    lastRequestAt = System.currentTimeMillis();
                    sent += b.length;
                    bytes.addAndGet(b.length);
                    if (pieces.incrementAndGet() == 1) TvLog.i("relay", "the TV got its first video piece through the phone (" + b.length / 1024 + " KB)");
                    if (pieces.get() % 10 == 1) TvPlayService.update(c);
                }
                if (chunked) out.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                return "200, " + sent / 1024 + " KB";
            } catch (IOException x) {
                if (sent == 0) throw x;
                return "200, " + sent / 1024 + " KB, then the TV hung up";
            } finally {
                r.close();
            }
        }

        private HttpURLConnection open(Item e, String range) throws IOException {
            if (!StreamProbe.secure(e.url)) throw new IOException("not https");
            HttpURLConnection h = (HttpURLConnection) new URL(e.url).openConnection();
            h.setConnectTimeout(CONNECT_MS);
            h.setReadTimeout(READ_MS);
            h.setInstanceFollowRedirects(true);
            if (e.headers != null) for (Map.Entry<String, String> x : e.headers.entrySet()) h.setRequestProperty(x.getKey(), x.getValue());
            if (range != null) h.setRequestProperty("Range", range);
            return h;
        }

        private void complain(String what) {
            if (complaints.incrementAndGet() <= 20) TvLog.w("relay", what);
        }

        /** The stream's server refused the phone ([code]), just now. */
        void refusedUpstream(int code) { refusedCode = code; refusedAt = android.os.SystemClock.elapsedRealtime(); }

        volatile int refusedCode;
        volatile long refusedAt;

        private String playlist(final Item e, OutputStream out, boolean body) throws IOException {
            HttpURLConnection h = open(e, null);
            try {
                int code = h.getResponseCode();
                if (code / 100 != 2) {
                    refusedUpstream(code);
                    complain("the stream's server said " + code + " to the phone for " + TvLog.url(e.url));
                    head(out, 502, "Bad Gateway", null, 0, null);
                    return "502 (its server said " + code + ")";
                }
                byte[] b = readAll(h.getInputStream(), MAX_PLAYLIST);
                String text = StreamProbe.text(b);
                // A player's own JSON playlist: turned into a plain HLS one the TV reads.
                String json = JsonPlaylist.toM3u8(text, h.getURL().toString());
                if (json != null) text = json;
                if (!text.startsWith("#EXTM3U")) {
                    complain("not a playlist: " + TvLog.url(e.url));
                    head(out, 502, "Bad Gateway", null, 0, null);
                    return "502 (not a playlist)";
                }
                String finalUrl = h.getURL().toString();
                String rewritten = rewrite(text, finalUrl, new Namer() {
                    @Override public String address(String abs, int kind, boolean encrypted) {
                        return StreamProbe.secure(abs) ? Server.this.address(abs, kind, e.headers, encrypted) : abs;
                    }
                });
                byte[] o = rewritten.getBytes(StandardCharsets.UTF_8);
                if (!loggedPlaylist) { loggedPlaylist = true; TvLog.i("relay", "the TV is fetching the playlist through the phone"); }
                head(out, 200, "OK", "application/vnd.apple.mpegurl", o.length, "no-cache");
                if (body) out.write(o);
                out.flush();
                int listed = 0;
                for (String l : rewritten.split("\n")) if (!l.isEmpty() && !l.startsWith("#")) listed++;
                return "200, " + listed + " listed";
            } finally {
                h.disconnect();
            }
        }

        private String piece(Item e, OutputStream out, boolean body, String range) throws IOException {
            HttpURLConnection h = open(e, range);
            try {
                int code = h.getResponseCode();
                if (code / 100 != 2) {
                    if (code == 401 || code == 403) refusedUpstream(code);
                    complain("the stream's server said " + code + " to the phone for a piece");
                    head(out, code == 404 ? 404 : 502, code == 404 ? "Not Found" : "Bad Gateway", null, 0, null);
                    return (code == 404 ? "404" : "502") + " (its server said " + code + ")";
                }
                InputStream in = h.getInputStream();
                long len = h.getContentLengthLong();
                String type = h.getContentType() == null ? "" : h.getContentType();
                if (e.kind == RAW) {
                    String cr = h.getHeaderField("Content-Range");
                    StringBuilder extra = new StringBuilder();
                    if (cr != null) extra.append("Content-Range: ").append(cr).append("\r\n");
                    extra.append("Accept-Ranges: bytes\r\n");
                    if (e.mime != null) {
                        type = e.mime;
                        extra.append("contentFeatures.dlna.org: ").append(features(false)).append("\r\ntransferMode.dlna.org: Streaming\r\n");
                    }
                    head(out, code, code == 206 ? "Partial Content" : "OK", type.isEmpty() ? "application/octet-stream" : type, len, null, extra.toString());
                    long n = body ? pipe(in, out, null, 0) : 0;
                    return code + ", " + n / 1024 + " KB";
                }
                // Read until it's clear where the video starts: at once for plain video; past the image in front
                // for a disguised piece (a real PNG can be hundreds of KB).
                ByteArrayOutputStream held = new ByteArrayOutputStream(HEAD);
                byte[] buf = new byte[32768];
                int n, skip = 0;
                boolean complete = false;
                byte[] headBytes;
                while (true) {
                    int want = held.size() < HEAD ? HEAD - held.size() : buf.length;
                    n = in.read(buf, 0, want);
                    if (n <= 0) complete = true; else held.write(buf, 0, n);
                    if (!complete && held.size() < HEAD) continue;
                    headBytes = held.toByteArray();
                    if (e.encrypted) break;
                    skip = StreamProbe.payloadStart(headBytes, complete || headBytes.length >= MAX_DISGUISE);
                    if (skip != StreamProbe.NEED_MORE) break;
                }
                skip = Math.max(skip, 0);
                int got = headBytes.length;
                // A picture whose pixels are the video: the whole image is needed to decode it.
                byte[] decoded = null;
                if (!e.encrypted && body && "PNG".equals(StreamProbe.imageKind(headBytes))) {
                    ByteArrayOutputStream all = new ByteArrayOutputStream(len > 0 && len < MAX_PIECE ? (int) len : 4 * 1024 * 1024);
                    all.write(headBytes, 0, got);
                    if (!complete) {
                        int k;
                        while ((k = in.read(buf)) > 0) {
                            all.write(buf, 0, k);
                            if (all.size() > MAX_PIECE) throw new IOException("piece larger than " + MAX_PIECE / 1024 / 1024 + " MB");
                        }
                        complete = true;
                    }
                    headBytes = all.toByteArray();
                    got = headBytes.length;
                    StringBuilder how = new StringBuilder();
                    decoded = PngVideo.decode(headBytes, how);
                    if (decoded != null && !loggedPixels) {
                        loggedPixels = true;
                        TvLog.i("relay", "the video pieces are pictures whose pixels are the video (" + how + "); the phone decodes each and hands the TV the plain video");
                    }
                }
                if (decoded != null) {
                    // (nothing to say about a disguise in front: the whole picture was the disguise)
                } else if (skip > 0 && !loggedStrip) {
                    loggedStrip = true;
                    TvLog.i("relay", "the video pieces come disguised (" + StreamProbe.describePiece(headBytes, type) + "); the phone hands the TV the plain video");
                } else if (skip == 0 && !loggedStrip && !e.encrypted && StreamProbe.sniffFormat(headBytes) == null) {
                    loggedStrip = true;
                    TvLog.w("relay", "couldn't find the video inside a piece (" + StreamProbe.describePiece(headBytes, type) + "); passing it on as it is");
                }
                String f = decoded != null ? StreamProbe.sniffFormat(decoded) : StreamProbe.sniffFormat(java.util.Arrays.copyOfRange(headBytes, skip, got));
                String outType = "ts".equals(f) ? "video/mp2t" : "fmp4".equals(f) ? "video/mp4" : "aac".equals(f) ? "audio/aac"
                        : type.startsWith("video/") || type.startsWith("audio/") ? type : "application/octet-stream";
                if (!body) {
                    head(out, 200, "OK", outType, len > 0 ? len - skip : -1, null);
                    return "200 (headers only)";
                }
                long sent;
                String note = "";
                if ("ts".equals(f) && !e.encrypted) {
                    // A TS piece is read whole before the TV gets it (a few MB, a fraction of a second on the phone's
                    // Wi-Fi): checked packet by packet, cleaned of anything that isn't TS, and sent with its exact size.
                    byte[] whole;
                    if (decoded != null) {
                        whole = decoded;
                        note = ", from the picture's pixels";
                    } else {
                        ByteArrayOutputStream all = new ByteArrayOutputStream(len > 0 && len < MAX_PIECE ? (int) len : 4 * 1024 * 1024);
                        all.write(headBytes, skip, got - skip);
                        if (!complete) {
                            int k;
                            while ((k = in.read(buf)) > 0) {
                                all.write(buf, 0, k);
                                if (all.size() > MAX_PIECE) throw new IOException("piece larger than " + MAX_PIECE / 1024 / 1024 + " MB");
                            }
                        }
                        whole = all.toByteArray();
                    }
                    TsCheck.Report r = TsCheck.inspect(whole, 0, whole.length);
                    if (firstPiece == null) {
                        firstPiece = r.summary();
                        TvLog.i("relay", "first video piece: " + firstPiece + (r.playable() ? "" : " · ⚠ something here may stop the TV's player"));
                        if (!r.playable()) TvLog.i("relay", "its layout: " + r.layout());
                    }
                    if (!r.playable() && decoded == null && Samples.wanted(c)) {
                        // The piece exactly as the server sent it (the disguise in front included), for working out
                        // how to undo what the phone can't yet.
                        byte[] raw = new byte[skip + whole.length];
                        System.arraycopy(headBytes, 0, raw, 0, skip);
                        System.arraycopy(whole, 0, raw, skip, whole.length);
                        Item root = rootItem();
                        Samples.save(c, raw, e.url, root == null ? null : root.url, e.headers, r.summary() + " · " + r.layout());
                    }
                    StringBuilder how = new StringBuilder();
                    byte[] fixed = TsCheck.repair(whole, 0, whole.length, r, how);
                    if (fixed != null) {
                        whole = fixed;
                        note += ", repaired";
                        if (!loggedFix) { loggedFix = true; TvLog.i("relay", "a piece had bytes that aren't video; the phone " + how); }
                    }
                    head(out, 200, "OK", outType, whole.length, null);
                    out.write(whole);
                    sent = whole.length;
                } else {
                    head(out, 200, "OK", outType, len > 0 ? len - skip : -1, null);
                    out.write(headBytes, skip, got - skip);
                    sent = complete ? got - skip : pipe(in, out, null, got - skip);
                }
                out.flush();
                bytes.addAndGet(sent);
                pieces.incrementAndGet();
                if (!loggedPiece) { loggedPiece = true; TvLog.i("relay", "the TV got its first video piece through the phone (" + (sent / 1024) + " KB)"); }
                if (pieces.get() % 10 == 1) TvPlayService.update(c);
                return "200, " + sent / 1024 + " KB" + (skip > 0 && decoded == null ? " (unwrapped)" : "") + note;
            } finally {
                h.disconnect();
            }
        }

        private static long pipe(InputStream in, OutputStream out, byte[] unused, long already) throws IOException {
            byte[] buf = new byte[65536];
            long total = already;
            int n;
            while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); total += n; }
            out.flush();
            return total;
        }

        private static void head(OutputStream out, int code, String reason, String type, long length, String cache) throws IOException {
            head(out, code, reason, type, length, cache, "");
        }

        private static void head(OutputStream out, int code, String reason, String type, long length, String cache, String extra) throws IOException {
            StringBuilder b = new StringBuilder();
            b.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
            if (type != null) b.append("Content-Type: ").append(type).append("\r\n");
            if (length >= 0) b.append("Content-Length: ").append(length).append("\r\n");
            if (cache != null) b.append("Cache-Control: ").append(cache).append("\r\n");
            b.append("Access-Control-Allow-Origin: *\r\n");
            b.append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n");
            b.append("Access-Control-Allow-Headers: *\r\n");
            b.append("Access-Control-Allow-Private-Network: true\r\n");
            b.append("Access-Control-Expose-Headers: Content-Length, Content-Range\r\n");
            b.append(extra == null ? "" : extra);
            b.append("Connection: close\r\n\r\n");
            out.write(b.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        }

        /** {method, path, range, version} of an HTTP request, or null. Reads at most 16 KB of headers. */
        static String[] readRequest(InputStream in) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int prev3 = 0, c;
            while ((c = in.read()) >= 0) {
                b.write(c);
                prev3 = (prev3 << 8 | c) & 0xFFFFFFFF;
                if (prev3 == 0x0D0A0D0A) break;
                if (b.size() > 16384) return null;
            }
            String[] lines = new String(b.toByteArray(), StandardCharsets.ISO_8859_1).split("\r\n");
            if (lines.length == 0) return null;
            String[] first = lines[0].split(" ");
            if (first.length < 2) return null;
            String range = null;
            for (int i = 1; i < lines.length; i++) {
                String l = lines[i];
                if (l.regionMatches(true, 0, "Range:", 0, 6)) range = l.substring(6).trim();
            }
            String path = first[1];
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            return new String[]{first[0].toUpperCase(Locale.ROOT), path, range, first.length > 2 ? first[2].trim() : "HTTP/1.0"};
        }

        private static byte[] readAll(InputStream in, int max) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) {
                b.write(buf, 0, Math.min(n, max - b.size()));
                if (b.size() >= max) break;
            }
            return b.toByteArray();
        }
    }
}
