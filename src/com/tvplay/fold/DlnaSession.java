package com.tvplay.fold;

import android.content.Context;
import android.os.SystemClock;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * A video on a smart TV without Chromecast (a 2015 Samsung, say), with the same controls as a Chromecast session.
 * Page videos: the TV's DLNA player gets the video from the phone, because such TVs can't open the https addresses
 * websites use, and most can't play their streams of small pieces (HLS), so the phone joins those (HlsJoin).
 * YouTube: DIAL starts the TV's own YouTube app, then YouTube's TV service controls it, as for Chromecast.
 */
final class DlnaSession extends Chromecast.Session {
    static final long POLL_MS = 1500, START_MS = 25_000, LOADING_MS = 60_000, YOUTUBE_WAIT_MS = 30_000;
    /** How long to wait between tries while the TV may be asking its owner to allow the phone. */
    static volatile long retryMs = 3000;

    private final ScheduledExecutorService x;
    private volatile Upnp.Tv tv;
    private volatile String src;            // the stream's own address
    private volatile int gen;               // counts loads: what an older one still does is ignored
    private volatile HlsJoin.Plan plan;
    private double offset;                  // where in the video the TV's 0:00 is (after a skip in a joined stream)
    private List<String> mimes = new ArrayList<>();
    private int mimeAt, stoppedPolls, missedPolls;
    private boolean played;
    private long askedAt;
    private String runUrl;                  // the YouTube app's running instance (DIAL)

    DlnaSession(Context c, Chromecast.Device d, String url, String type, String title) {
        super(c, d, url, type, title);
        src = TvRelay.source(url);
        x = executor();
    }

    DlnaSession(Context c, Chromecast.Device d, String videoId, String title, Chromecast.YouTubeDone cb) {
        super(c, d, YouTubeCast.APP, videoId, title, cb);
        x = executor();
    }

    private static ScheduledExecutorService executor() {
        ScheduledThreadPoolExecutor e = new ScheduledThreadPoolExecutor(1, new java.util.concurrent.ThreadFactory() {
            @Override public Thread newThread(Runnable r) { Thread t = new Thread(r, "tvplay-dlna"); t.setDaemon(true); return t; }
        });
        return e;
    }

    private interface Job { void run() throws IOException, InterruptedException; }

    private void later(final Job j, long ms) {
        try {
            x.schedule(new Runnable() {
                @Override public void run() {
                    try {
                        j.run();
                    } catch (InterruptedException ignored) {
                    } catch (IOException | RuntimeException e) {
                        if (!closed) fail("Couldn't reach " + device.name + " (" + e.getMessage() + "). Is it on and on the same Wi-Fi?");
                    }
                }
            }, ms, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
        }
    }

    /** A control button: a refusal is noted, never the end of the cast. */
    private void control(final Job j) {
        later(new Job() {
            @Override public void run() throws InterruptedException {
                try { j.run(); } catch (IOException e) { TvLog.w("cast", device.name + ": " + e.getMessage()); }
            }
        }, 0);
    }

    @Override void start() {
        // After the caller has filled in the page and its player's headers (the phone asks the stream's server with them).
        main.post(new Runnable() {
            @Override public void run() {
                if (closed) return;
                if (youtube()) later(new Job() { @Override public void run() throws IOException, InterruptedException { openYouTube(); } }, 0);
                else reload(0);
            }
        });
    }

    /** The TV's controls; looked up again if they moved since last time (some TVs change ports when restarted). */
    private Upnp.Tv tv() throws IOException {
        Upnp.Tv t = tv;
        if (t != null) return t;
        if (!device.location.isEmpty()) {
            try { t = Upnp.describe(device.location); } catch (IOException e) { TvLog.i("cast", "not at its last address: " + e.getMessage()); }
        }
        if (t == null || t.av == null) {
            Chromecast.Device d = Upnp.probe(device.host);
            t = d == null || d.location.isEmpty() ? null : Upnp.describe(d.location);
        }
        if (t == null) throw new IOException("no answer");
        tv = t;
        return t;
    }

    // ------------------------------------------------------------------ page videos

    @Override void switchTo(String newUrl, String newType) {
        if (closed || youtube()) return;
        TvLog.i("cast", "switch " + device.name + " to " + TvLog.url(newUrl));
        src = TvRelay.source(newUrl);
        url = newUrl;
        type = newType;
        state.ended = false;
        state.error = null;
        state.playerState = "";
        state.duration = 0;
        state.currentTime = 0;
        main.post(new Runnable() { @Override public void run() { reload(0); } });
        changed();
    }

    /** Sends the video from second [at], unless a newer one is asked for meanwhile. */
    private void reload(final double at) {
        final int g = ++gen;
        later(new Job() { @Override public void run() throws IOException, InterruptedException { load(g, at, true); } }, 0);
    }

    private boolean old(int g) { return closed || g != gen; }

    private void load(int g, double at, boolean fresh) throws IOException, InterruptedException {
        if (old(g)) return;
        Upnp.Tv t;
        try {
            t = tv();
        } catch (IOException e) {
            fail(!device.dial.isEmpty() && device.location.isEmpty()
                    ? device.name + " only lets apps open YouTube on it, not other videos. Use screen mirroring or the HDMI cable for this one."
                    : "Couldn't reach " + device.name + ". Is it on and on the same Wi-Fi?");
            return;
        }
        if (!TvRelay.enabled(c)) { fail("This TV gets videos through your phone, and that's turned off. Turn on “📡 Through the phone” in the TV Browser, then try again."); return; }
        final String video = src;
        if (CastMedia.DASH.equals(type)) { fail("This TV can't play this kind of stream (DASH). Try another server or video, screen mirroring or the HDMI cable."); return; }
        boolean hls = type != null && type.contains("mpegurl");
        Map<String, String> headers = Chromecast.relayHeaders(c, video, pageUrl, sourceHeaders);
        if (fresh) {
            HlsJoin.Plan p = null;
            if (hls) {
                p = plan != null && !plan.live && plan.error == null && at > 0 ? plan : HlsJoin.plan(video, headers);
                if (old(g)) return;
                if (p.error != null) { fail(p.error + " Try another server, screen mirroring or the HDMI cable."); return; }
                TvLog.i("cast", "joining the stream for the TV: " + p.format + (p.live ? ", live" : ", " + Upnp.clock(p.duration)));
            }
            plan = p;
            mimes = mimes(t, p == null ? type : p.format);
            mimeAt = 0;
        }
        String mime = mimes.get(mimeAt);
        offset = plan == null || plan.live ? 0 : plan.startOf(at);
        String to = plan != null ? TvRelay.join(c, device.host, video, plan, mime, offset) : TvRelay.file(c, device.host, video, headers, mime);
        if (old(g)) return;
        url = to;
        played = false;
        stoppedPolls = missedPolls = 0;
        try { Upnp.call(t.av, "Stop", "InstanceID", "0"); } catch (IOException ignored) {} // nothing was playing: fine
        if (!hand(g, t, to, mime)) return;
        askedAt = SystemClock.elapsedRealtime();
        if (plan == null && at > 0) {
            try { Upnp.call(t.av, "Seek", "InstanceID", "0", "Unit", "REL_TIME", "Target", Upnp.clock(at)); } catch (IOException ignored) {}
        }
        wanted = "PLAYING";
        state.connecting = false;
        state.playerState = "BUFFERING";
        state.currentTime = offset;
        state.duration = plan == null ? 0 : plan.duration;
        readVolume(t);
        changed();
        poll(g, 800);
    }

    /** Gives the TV the address and starts it. The first time, the TV may ask its owner to allow the phone. */
    private boolean hand(int g, Upnp.Tv t, String to, String mime) throws InterruptedException {
        IOException last = null;
        for (int go = 0; go < 6; go++) {
            if (old(g)) return false;
            try {
                try {
                    Upnp.call(t.av, "SetAVTransportURI", "InstanceID", "0", "CurrentURI", to, "CurrentURIMetaData", metadata(to, mime, plan != null));
                } catch (Upnp.Refused e) {
                    if (e.code == 401) throw e; // the owner hasn't allowed the phone yet
                    Upnp.call(t.av, "SetAVTransportURI", "InstanceID", "0", "CurrentURI", to, "CurrentURIMetaData", ""); // some want none
                }
                for (int p = 0; ; p++) {
                    try { Upnp.call(t.av, "Play", "InstanceID", "0", "Speed", "1"); break; }
                    catch (Upnp.Refused e) { if (p >= 4) throw e; Thread.sleep(700); } // still opening the video
                }
                state.guardNote = null;
                return true;
            } catch (IOException e) {
                last = e;
                TvLog.w("cast", device.name + ": " + e.getMessage());
                state.guardNote = "If the TV asks to allow this phone, choose Allow with its remote.";
                changed();
                Thread.sleep(retryMs);
            }
        }
        state.guardNote = null;
        if (!old(g)) fail(last instanceof Upnp.Refused
                ? device.name + " refused the video (" + ((Upnp.Refused) last).code + "). If it blocked this phone, allow it in the TV's settings (on Samsung: Network → Expert settings or AllShare Settings → multimedia devices)."
                : "Couldn't reach " + device.name + ". Is it on and on the same Wi-Fi?");
        return false;
    }

    /** The names for this kind of video to try on this TV, the likeliest first. */
    static List<String> mimes(Upnp.Tv t, String kind) {
        List<String> l = new ArrayList<>();
        if ("fmp4".equals(kind)) l.add("video/mp4");
        else if ("aac".equals(kind)) l.add("audio/aac");
        else if (!"ts".equals(kind)) l.add(kind == null || !kind.startsWith("video/") ? "video/mp4" : kind);
        else {
            String sink = "";
            try { sink = Upnp.tag(Upnp.call(t.cm, "GetProtocolInfo"), "Sink"); } catch (IOException ignored) {}
            sink = sink == null ? "" : sink.toLowerCase(Locale.ROOT);
            String[] names = {"video/mp2t", "video/mpeg", "video/vnd.dlna.mpeg-tts"};
            for (String n : names) if (sink.contains(":" + n + ":")) l.add(n);
            for (String n : new String[]{"video/mpeg", "video/mp2t"}) if (!l.contains(n)) l.add(n);
        }
        return l;
    }

    /** What the TV is told about the video. A neutral name, not the page's. */
    static String metadata(String url, String mime, boolean joined) {
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" "
                + "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"><item id=\"0\" parentID=\"-1\" restricted=\"1\"><dc:title>"
                + NEUTRAL_TITLE + "</dc:title><upnp:class>object.item." + (mime.startsWith("audio/") ? "audioItem" : "videoItem") + "</upnp:class><res protocolInfo=\"http-get:*:" + mime + ":"
                + TvRelay.features(joined) + "\">" + Upnp.escape(url) + "</res></item></DIDL-Lite>";
    }

    private void poll(final int g, long ms) {
        later(new Job() { @Override public void run() throws IOException, InterruptedException { look(g); } }, ms);
    }

    private void look(int g) throws IOException, InterruptedException {
        if (old(g)) return;
        Upnp.Tv t = tv();
        String ts, status;
        try {
            String a = Upnp.call(t.av, "GetTransportInfo", "InstanceID", "0");
            ts = String.valueOf(Upnp.tag(a, "CurrentTransportState")).trim();
            status = String.valueOf(Upnp.tag(a, "CurrentTransportStatus")).trim();
            missedPolls = 0;
        } catch (IOException e) {
            if (++missedPolls >= 5) { fail("Lost the connection to " + device.name + "."); return; }
            poll(g, POLL_MS);
            return;
        }
        if (old(g)) return;
        long waited = SystemClock.elapsedRealtime() - askedAt;
        if ("PLAYING".equals(ts) || "PAUSED_PLAYBACK".equals(ts)) {
            stoppedPolls = 0;
            if (!played) { played = true; TvLog.i("cast", device.name + " is playing " + TvLog.url(src)); }
            position(t);
            state.playerState = "PLAYING".equals(ts) ? "PLAYING" : "PAUSED";
        } else if ("TRANSITIONING".equals(ts)) {
            stoppedPolls = 0;
            state.playerState = "BUFFERING";
            if (!played && waited > LOADING_MS) { refused(g); return; }
        } else {
            stoppedPolls++;
            if (played && stoppedPolls >= 2) { // the end, or someone pressed Back on the TV's remote
                state.ended = true;
                state.playerState = "IDLE";
                changed();
                main.post(new Runnable() { @Override public void run() { close(false); } });
                return;
            }
            if (!played && (waited > START_MS || "ERROR_OCCURRED".equals(status) && stoppedPolls >= 2)) { refused(g); return; }
        }
        changed();
        poll(g, POLL_MS);
    }

    private void position(Upnp.Tv t) {
        try {
            String a = Upnp.call(t.av, "GetPositionInfo", "InstanceID", "0");
            double at = Upnp.seconds(Upnp.tag(a, "RelTime")), whole = Upnp.seconds(Upnp.tag(a, "TrackDuration"));
            if (at >= 0) state.currentTime = offset + at;
            if (plan == null && whole > 0) state.duration = whole;
        } catch (IOException ignored) {
        }
        state.timeAt = SystemClock.elapsedRealtime();
    }

    /** The TV didn't play it: once more under the format's other name, then say so. */
    private void refused(int g) throws IOException, InterruptedException {
        String got = TvRelay.whatTheTvGot();
        if (got != null) TvLog.i("relay", got);
        if (mimeAt + 1 < mimes.size()) {
            mimeAt++;
            TvLog.i("cast", "the TV didn't play it as " + mimes.get(mimeAt - 1) + "; trying " + mimes.get(mimeAt));
            load(g, offset, false);
            return;
        }
        fail(TvRelay.upstreamRefused() != null
                ? "The video's server refused your phone (" + TvRelay.upstreamRefused() + "). Try another server, or the HDMI cable."
                : "The TV couldn't play this video. Try another server, screen mirroring or the HDMI cable.");
    }

    // ------------------------------------------------------------------ controls

    @Override void togglePause() {
        final boolean pause = "PLAYING".equals(state.playerState) || "BUFFERING".equals(state.playerState);
        control(new Job() {
            @Override public void run() throws IOException {
                if (youtube()) youTubeControl(pause ? "pause" : "play");
                else if (pause) Upnp.call(tv().av, "Pause", "InstanceID", "0");
                else Upnp.call(tv().av, "Play", "InstanceID", "0", "Speed", "1");
                state.currentTime = state.position();
                state.timeAt = SystemClock.elapsedRealtime();
                state.playerState = pause ? "PAUSED" : "PLAYING";
                changed();
            }
        });
    }

    @Override void seekBy(double seconds) {
        if (youtube()) { Ui.toast(c, "Skip in YouTube with the TV's remote."); return; }
        HlsJoin.Plan p = plan;
        if (p != null && p.live) { Ui.toast(c, "A live stream can't be skipped on this TV."); return; }
        double to = Math.max(0, state.position() + seconds);
        if (state.duration > 0) to = Math.min(to, Math.max(0, state.duration - 1));
        final double at = to;
        state.currentTime = at;
        state.timeAt = SystemClock.elapsedRealtime();
        changed();
        if (p != null) { reload(at); return; } // a joined stream starts again from there
        control(new Job() {
            @Override public void run() throws IOException {
                Upnp.call(tv().av, "Seek", "InstanceID", "0", "Unit", "REL_TIME", "Target", Upnp.clock(at));
            }
        });
    }

    private void readVolume(Upnp.Tv t) {
        try {
            String v = Upnp.tag(Upnp.call(t.rc, "GetVolume", "InstanceID", "0", "Channel", "Master"), "CurrentVolume");
            state.volume = Math.max(0, Math.min(100, Integer.parseInt(String.valueOf(v).trim()))) / 100.0;
            state.fixedVolume = false;
        } catch (IOException | NumberFormatException e) {
            state.fixedVolume = true;
        }
    }

    @Override boolean volumeBy(double delta) {
        if (state.fixedVolume || state.volume < 0) return false;
        // TVs' own volume steps are fine-grained and loud: smaller steps than on a Chromecast.
        final int v = (int) Math.round(Math.max(0, Math.min(1, state.volume + (delta > 0 ? 0.02 : -0.02))) * 100);
        state.volume = v / 100.0;
        control(new Job() {
            @Override public void run() throws IOException {
                Upnp.call(tv().rc, "SetVolume", "InstanceID", "0", "Channel", "Master", "DesiredVolume", String.valueOf(v));
            }
        });
        changed();
        return true;
    }

    @Override void close(final boolean stopOnTv) {
        if (closed) return;
        gen++;
        if (stopOnTv) {
            control(new Job() {
                @Override public void run() throws IOException {
                    if (youtube()) { if (runUrl != null) TvHttp.request("DELETE", runUrl, null, null, 5000); }
                    else if (tv != null) Upnp.call(tv.av, "Stop", "InstanceID", "0");
                }
            });
        }
        super.close(false);
        // The Stop above still goes out: only what was scheduled for later is dropped.
        x.shutdown();
    }

    /** Stops what TV Play left playing on [d] after the app was closed. Never touches anything else on the TV. */
    static int stopRemote(Chromecast.Device d) {
        if (d.location.isEmpty()) return Chromecast.NOTHING_PLAYING;
        try {
            Upnp.Tv t = Upnp.describe(d.location);
            String now = Upnp.tag(Upnp.call(t.av, "GetMediaInfo", "InstanceID", "0"), "CurrentURI");
            if (!TvRelay.looksLikeRelay(now)) return Chromecast.NOTHING_PLAYING;
            Upnp.call(t.av, "Stop", "InstanceID", "0");
            return Chromecast.STOPPED;
        } catch (IOException | RuntimeException e) {
            return Chromecast.UNREACHABLE;
        }
    }

    // ------------------------------------------------------------------ YouTube (DIAL)

    private void openYouTube() throws IOException, InterruptedException {
        String apps = device.dial;
        if (apps.isEmpty()) {
            Chromecast.Device d = Upnp.probe(device.host);
            apps = d == null ? "" : d.dial;
        }
        if (apps.isEmpty()) { youTubeFailed(device.name + " doesn't let apps open YouTube on it."); return; }
        final String app = apps + "YouTube";
        TvHttp.Answer a = TvHttp.get(app);
        if (!a.ok()) { youTubeFailed("YouTube isn't installed on " + device.name + ", or the TV doesn't let apps open it."); return; }
        String screen = "running".equals(Upnp.tag(a.body, "state")) ? Upnp.tag(a.body, "screenId") : null;
        String pairing = java.util.UUID.randomUUID().toString();
        if (screen == null || screen.isEmpty()) {
            Map<String, String> h = new LinkedHashMap<>();
            h.put("Content-Type", "text/plain; charset=\"utf-8\"");
            h.put("Origin", "https://www.youtube.com"); // DIAL servers refuse web pages of other sites by it
            byte[] body = ("pairingCode=" + pairing + "&theme=cl&v=" + ytVideo + "&t=0").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            TvHttp.Answer r = TvHttp.request("POST", app, h, body, 15000);
            if (!r.ok()) { youTubeFailed(device.name + " didn't open YouTube (it answered " + r.code + ")."); return; }
            setRun(r.header("Location"));
            long until = SystemClock.elapsedRealtime() + YOUTUBE_WAIT_MS;
            for (int go = 0; !closed && SystemClock.elapsedRealtime() < until; go++) {
                Thread.sleep(Math.min(1500, retryMs));
                try { screen = Upnp.tag(TvHttp.get(app).body, "screenId"); } catch (IOException ignored) {}
                if ((screen == null || screen.isEmpty()) && go % 2 == 1) screen = YouTubeCast.screenFor(pairing);
                if (screen != null && !screen.isEmpty()) break;
            }
        }
        if (closed) return;
        if (runUrl == null) setRun(app + "/run");
        if (!device.location.isEmpty()) try { readVolume(tv()); } catch (IOException e) { state.fixedVolume = true; }
        else state.fixedVolume = true;
        final Chromecast.YouTubeDone cb = ytDone;
        final String v = ytVideo;
        ytDone = null;
        if (screen == null || screen.isEmpty()) {
            // Started with the video, but the TV doesn't say how to control it.
            ytCurrent = v;
            playing();
            done(cb, true, "YouTube opened on " + device.name + ". Control it with the TV's remote.");
        } else {
            screenId = screen;
            ytVideo = null;
            ytCurrent = v;
            youTubeCommand(v, 0, false, new Chromecast.YouTubeDone() {
                @Override public void done(boolean ok, String message) {
                    if (ok) playing();
                    if (cb != null) cb.done(ok, message);
                }
            });
        }
        watchYouTube(app, 0);
    }

    private void setRun(String u) {
        if (u != null && device.host.equals(TvHttp.localHost(u))) runUrl = u;
    }

    private void playing() {
        state.connecting = false;
        state.playerState = "PLAYING";
        state.currentTime = 0;
        state.timeAt = SystemClock.elapsedRealtime();
        changed();
    }

    /** Notices when YouTube is closed on the TV. */
    private void watchYouTube(final String app, final int gone) {
        later(new Job() {
            @Override public void run() {
                if (closed) return;
                int n = 0;
                try {
                    if ("stopped".equals(Upnp.tag(TvHttp.get(app).body, "state"))) n = gone + 1;
                } catch (IOException e) {
                    n = gone; // a missed answer says nothing
                }
                if (n >= 2) { main.post(new Runnable() { @Override public void run() { close(false); } }); return; }
                watchYouTube(app, n);
            }
        }, 10_000);
    }

    private void youTubeControl(String command) throws IOException {
        if (screenId == null) throw new IOException("the TV doesn't let apps control its YouTube");
        YouTubeCast.Lounge l = lounge;
        if (l == null) { l = YouTubeCast.connect(c, screenId); lounge = l; }
        try {
            YouTubeCast.control(l, command);
        } catch (IOException e) {
            l = YouTubeCast.connect(c, screenId); // sessions expire
            lounge = l;
            YouTubeCast.control(l, command);
        }
    }

    private void youTubeFailed(String why) {
        Chromecast.YouTubeDone cb = ytDone;
        ytDone = null;
        fail(why);
        done(cb, false, why);
    }

    private void done(final Chromecast.YouTubeDone cb, final boolean ok, final String message) {
        // Not through [main]'s queue of this session, which closing empties.
        if (cb != null) new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() { @Override public void run() { cb.done(ok, message); } });
    }
}
