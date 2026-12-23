package com.tvplay.fold;

import static org.junit.Assert.*;

import android.app.Application;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowLooper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/** Smart TVs without Chromecast, against a fake one shaped like a 2015 Samsung: found, plays page videos and YouTube. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@LooperMode(LooperMode.Mode.PAUSED)
public class DlnaTest {
    static final String AV = "urn:schemas-upnp-org:service:AVTransport:1", RC = "urn:schemas-upnp-org:service:RenderingControl:1",
            CM = "urn:schemas-upnp-org:service:ConnectionManager:1";
    Application app;
    HttpServer http;
    DatagramSocket udp;
    String base;
    final List<String> calls = new CopyOnWriteArrayList<>();
    final List<String> posts = new CopyOnWriteArrayList<>();
    volatile String state = "NO_MEDIA_PRESENT", uri = "", meta = "", refuseMime = "none", rel = "0:00:07", volume = "20";
    volatile int askOwner;                   // refuse this many times first, as a TV waiting for "Allow" does
    volatile boolean youTubeOn;
    volatile String cdnReferer;

    static byte[] ts(int seed) { return TsCheckTest.piece(true, false, 0, 42 + seed); }

    @Before public void setUp() throws Exception {
        app = RuntimeEnvironment.getApplication();
        Prefs.sp(app).edit().clear().putBoolean("d.notifask", true).putBoolean(GoogleHome.HINT_PREF, true).commit();
        StreamProbe.forget();
        StreamProbe.testAllowHttp = true;
        TvLog.clear();
        DlnaSession.retryMs = 50;
        http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        http.setExecutor(Executors.newCachedThreadPool());
        base = "http://127.0.0.1:" + http.getAddress().getPort();
        http.createContext("/dmr", ex -> reply(ex, 200, description("[TV] Living &amp; Room", "")));
        http.createContext("/upnp/control/", this::soap);
        http.createContext("/nservice", ex -> {
            ex.getResponseHeaders().add("Application-URL", base + "/ws/apps/");
            reply(ex, 200, "<root><device><friendlyName>[TV] Living Room</friendlyName></device></root>");
        });
        http.createContext("/ws/apps/YouTube", ex -> {
            if ("POST".equals(ex.getRequestMethod())) {
                posts.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                youTubeOn = true;
                ex.getResponseHeaders().add("Location", base + "/ws/apps/YouTube/run");
                reply(ex, 201, "");
            } else if ("DELETE".equals(ex.getRequestMethod())) {
                posts.add("DELETE " + ex.getRequestURI());
                reply(ex, 200, "");
            } else {
                reply(ex, 200, "<service xmlns=\"urn:dial-multiscreen-org:schemas:dial\"><name>YouTube</name><state>" + (youTubeOn ? "running" : "stopped")
                        + "</state><additionalData>" + (youTubeOn ? "<screenId>scr-1</screenId>" : "") + "</additionalData></service>");
            }
        });
        // The website's video server.
        http.createContext("/v/", ex -> {
            String p = ex.getRequestURI().getPath();
            cdnReferer = ex.getRequestHeaders().getFirst("Referer");
            if (p.endsWith("master.m3u8")) reply(ex, 200, "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=3840x2160,CODECS=\"hvc1.1,mp4a.40.2\"\n4k.m3u8\n"
                    + "#EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080,CODECS=\"avc1.640028,mp4a.40.2\"\nhd.m3u8\n");
            else if (p.endsWith("hd.m3u8")) reply(ex, 200, "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\n0.ts\n#EXTINF:10,\n1.ts\n#EXTINF:10,\n2.ts\n#EXT-X-ENDLIST\n");
            else if (p.endsWith("enc.m3u8")) reply(ex, 200, "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:7\n#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n#EXTINF:4,\nenc.ts\n#EXT-X-ENDLIST\n");
            else if (p.endsWith("split.m3u8")) reply(ex, 200, "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",URI=\"a.m3u8\"\n#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO=\"a\"\nhd.m3u8\n");
            else if (p.endsWith("key")) bytes(ex, "0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
            else if (p.endsWith("enc.ts")) bytes(ex, encrypted(ts(0), 7));
            else if (p.endsWith(".mp4")) bytes(ex, new byte[5000]);
            else bytes(ex, ts(p.charAt(p.length() - 4) - '0'));
        });
        http.start();
        udp = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        Thread t = new Thread(() -> {
            try {
                while (true) {
                    DatagramPacket p = new DatagramPacket(new byte[2048], 2048);
                    udp.receive(p);
                    String q = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                    answer(p, q.contains("MediaRenderer") ? base + "/dmr" : base + "/nservice");
                    answer(p, "http://192.0.2.7/evil"); // an address on another device: must never be asked
                }
            } catch (IOException ignored) {
            }
        });
        t.setDaemon(true);
        t.start();
        Upnp.testSearch = new InetSocketAddress(InetAddress.getLoopbackAddress(), udp.getLocalPort());
    }

    @After public void tearDown() {
        Chromecast.stop();
        TvRelay.stop();
        Upnp.testSearch = null;
        StreamProbe.testAllowHttp = false;
        DlnaSession.retryMs = 3000;
        udp.close();
        http.stop(0);
        YouTubeCast.base = "https://www.youtube.com";
    }

    void answer(DatagramPacket to, String loc) throws IOException {
        byte[] b = ("HTTP/1.1 200 OK\r\nLocation: " + loc + "\r\nST: x\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        udp.send(new DatagramPacket(b, b.length, to.getSocketAddress()));
    }

    static String description(String name, String prefix) {
        StringBuilder s = new StringBuilder("<?xml version=\"1.0\"?><root xmlns=\"urn:schemas-upnp-org:device-1-0\"><device><friendlyName>" + name
                + "</friendlyName><modelName>UE48J6300</modelName><serviceList>");
        for (String t : new String[]{RC, CM, AV}) {
            String n = t.split(":")[3];
            s.append("<service><serviceType>").append(t).append("</serviceType><controlURL>").append(prefix).append("/upnp/control/").append(n).append("1</controlURL></service>");
        }
        return s + "</serviceList></device></root>";
    }

    void soap(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String action = ex.getRequestHeaders().getFirst("SOAPACTION").replaceAll(".*#|\"", "");
        if (!action.startsWith("Get")) calls.add(action);
        String out = "";
        switch (action) {
            case "SetAVTransportURI":
                if (askOwner > 0) { askOwner--; reply(ex, 500, "<e><errorCode>401</errorCode></e>"); return; }
                uri = Upnp.tag(body, "CurrentURI"); meta = Upnp.tag(body, "CurrentURIMetaData"); state = "STOPPED"; break;
            case "Play": state = meta.contains(":" + refuseMime + ":") ? "STOPPED" : "PLAYING"; break;
            case "Pause": state = "PAUSED_PLAYBACK"; break;
            case "Stop": state = "STOPPED"; break;
            case "Seek": rel = Upnp.tag(body, "Target"); break;
            case "SetVolume": volume = Upnp.tag(body, "DesiredVolume"); break;
            case "GetVolume": out = "<CurrentVolume>" + volume + "</CurrentVolume>"; break;
            case "GetMediaInfo": out = "<CurrentURI>" + uri + "</CurrentURI>"; break;
            case "GetProtocolInfo": out = "<Source></Source><Sink>http-get:*:video/mp4:*,http-get:*:video/mpeg:DLNA.ORG_PN=MPEG_TS_HD_NA_ISO,http-get:*:video/vnd.dlna.mpeg-tts:*</Sink>"; break;
            case "GetTransportInfo": out = "<CurrentTransportState>" + state + "</CurrentTransportState><CurrentTransportStatus>"
                    + (state.equals("STOPPED") ? "ERROR_OCCURRED" : "OK") + "</CurrentTransportStatus>"; break;
            case "GetPositionInfo": out = "<TrackDuration>0:10:00</TrackDuration><RelTime>" + rel + "</RelTime>"; break;
            default: break;
        }
        reply(ex, 200, "<s:Envelope xmlns:s=\"x\"><s:Body><u:" + action + "Response xmlns:u=\"y\">" + out + "</u:" + action + "Response></s:Body></s:Envelope>");
    }

    static void reply(HttpExchange ex, int code, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(code, b.length == 0 ? -1 : b.length);
        if (b.length > 0) ex.getResponseBody().write(b);
        ex.close();
    }

    static void bytes(HttpExchange ex, byte[] b) throws IOException {
        ex.sendResponseHeaders(200, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    static byte[] encrypted(byte[] b, long seq) {
        try {
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(1, new javax.crypto.spec.SecretKeySpec("0123456789abcdef".getBytes(StandardCharsets.US_ASCII), "AES"),
                    new javax.crypto.spec.IvParameterSpec(java.nio.ByteBuffer.allocate(16).putLong(0).putLong(seq).array()));
            return c.doFinal(b);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    static void await(String what, Callable<Boolean> ok) throws Exception {
        long until = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < until) {
            // The session's clock is Android's, which stands still in tests unless moved.
            ShadowLooper.idleMainLooper(20, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (ok.call()) return;
            Thread.sleep(20);
        }
        fail("never happened: " + what + "\n" + TvLog.text());
    }

    Chromecast.Device samsung() { return new Chromecast.Device("Samsung", "127.0.0.1", "UE48J6300", base + "/dmr", base + "/ws/apps/"); }

    static byte[] download(String url, String[] type) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        assertEquals(200, h.getResponseCode());
        type[0] = h.getContentType();
        type[1] = h.getHeaderField("contentFeatures.dlna.org");
        try (InputStream in = h.getInputStream()) { return in.readAllBytes(); }
    }

    static byte[] join(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }

    @Test public void theSearchFindsTheTvOnceWithBothItsServices() throws Exception {
        List<Chromecast.Device> found = new CopyOnWriteArrayList<>();
        Chromecast.Finder f = new Chromecast.Finder(app, d -> { found.clear(); found.addAll(d); });
        f.start();
        await("found", () -> found.size() == 1 && !found.get(0).location.isEmpty() && !found.get(0).dial.isEmpty());
        Chromecast.Device d = found.get(0);
        assertFalse(d.cast());
        assertEquals("[TV] Living & Room", d.name);
        assertEquals("127.0.0.1", d.host);
        // The same TV over Chromecast: Chromecast wins, whichever came first.
        Chromecast.Device cc = new Chromecast.Device("TV", "127.0.0.1", 8009, null);
        assertTrue(d.merge(cc).cast());
        assertTrue(cc.merge(d).cast());
        f.stop();
        // Remembered with its addresses.
        Chromecast.remember(app, d);
        assertEquals(d.location, Chromecast.lastDevice(app).location);
        Prefs.setChannelTarget(app, "cc", d);
        assertEquals(d.dial, Prefs.channelTv(app).dial);
        assertFalse(Prefs.channelTv(app).cast());
    }

    @Test public void byItsAddress() {
        Chromecast.Device d = Upnp.probe("127.0.0.1");
        assertNotNull(d);
        assertFalse(d.location.isEmpty());
        assertFalse(d.dial.isEmpty());
        assertNull("never the internet", Upnp.probe("8.8.8.8"));
    }

    @Test public void onlyTheAnsweringDeviceIsContacted() throws Exception {
        assertNull(TvHttp.localHost("http://8.8.8.8/x"));
        assertNull(TvHttp.localHost("http://tv.example/x"));
        assertNull(TvHttp.localHost("https://192.168.1.5/x"));
        assertEquals("192.168.1.5", TvHttp.localHost("http://192.168.1.5:9197/dmr"));
        byte[] b = "HTTP/1.1 200 OK\r\nLOCATION: http://192.168.1.9/dmr\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        assertNull(Upnp.location(new DatagramPacket(b, b.length, InetAddress.getByName("192.168.1.5"), 1900)));
        assertNotNull(Upnp.location(new DatagramPacket(b, b.length, InetAddress.getByName("192.168.1.9"), 1900)));
        // Controls that point at another device are ignored.
        assertNull(Upnp.parse(description("x", "http://192.168.1.77"), "http://192.168.1.9/dmr").device());
        Upnp.Tv t = Upnp.parse(description("x", ""), "http://192.168.1.9:9197/dmr");
        assertEquals("http://192.168.1.9:9197/upnp/control/AVTransport1", t.av.control);
    }

    @Test public void aWebsitesStreamReachesTheTvAsOnePlainVideo() throws Exception {
        Chromecast.noteHeaders(base + "/v/master.m3u8", Collections.singletonMap("Referer", "https://site.example/"));
        askOwner = 3; // the TV asks its owner to allow the phone first
        Chromecast.Session s = Chromecast.cast(app, samsung(), base + "/v/master.m3u8", CastMedia.HLS, "Film");
        await("playing", () -> "PLAYING".equals(s.state.playerState));
        assertTrue(uri, uri.endsWith(".ts"));
        assertTrue(meta, meta.contains("http-get:*:video/mpeg:") && meta.contains(">TV Play<") && !meta.contains("Film"));
        assertEquals(base + "/v/master.m3u8", s.sourceUrl());
        assertTrue(s.viaPhone());
        assertEquals(30, s.state.duration, 0.1);
        String[] type = new String[2];
        assertArrayEquals(join(ts(0), ts(1), ts(2)), download(uri, type));
        assertEquals("video/mpeg", type[0]);
        assertTrue(type[1].contains("DLNA.ORG_OP=00"));
        assertEquals("asked as the website's player does", "https://site.example/", cdnReferer);

        // Pause, volume, and a skip (the stream starts again at that piece).
        s.togglePause();
        await("paused", () -> "PAUSED_PLAYBACK".equals(state) && "PAUSED".equals(s.state.playerState));
        assertTrue(s.volumeBy(0.05));
        await("volume", () -> "22".equals(volume));
        String before = uri;
        rel = "0:00:00";
        s.seekBy(12);
        await("skipped", () -> !uri.equals(before) && "PLAYING".equals(s.state.playerState));
        assertTrue(uri, uri.endsWith("-10.ts"));
        assertArrayEquals(join(ts(1), ts(2)), download(uri, type));
        await("position counts from the skip", () -> Math.abs(s.state.currentTime - 10) < 0.01);

        // Stopped after the app was closed: only what TV Play put there.
        assertEquals(Chromecast.STOPPED, DlnaSession.stopRemote(samsung()));
        uri = "http://192.168.1.2/other.mp4";
        assertEquals(Chromecast.NOTHING_PLAYING, DlnaSession.stopRemote(samsung()));
    }

    @Test public void stopReachesTheTvAndTheTvsBackButtonEndsTheCast() throws Exception {
        Chromecast.Session s = Chromecast.cast(app, samsung(), base + "/v/film.mp4", CastMedia.MP4, "Film");
        await("playing", () -> "PLAYING".equals(s.state.playerState));
        assertTrue(uri, uri.endsWith(".mp4"));
        String[] type = new String[2];
        assertEquals(5000, download(uri, type).length);
        assertEquals("video/mp4", type[0]);
        assertTrue(type[1].contains("DLNA.ORG_OP=01"));
        calls.clear();
        Chromecast.stop();
        await("stopped", () -> calls.contains("Stop"));
        assertNull(Chromecast.session());

        Chromecast.Session two = Chromecast.cast(app, samsung(), base + "/v/film.mp4", CastMedia.MP4, "Film");
        await("playing again", () -> "PLAYING".equals(two.state.playerState));
        state = "STOPPED";
        await("ended", two::isClosed);
        assertNull(two.state.error);
    }

    @Test public void anotherFormatNameIsTriedThenItSaysSo() throws Exception {
        refuseMime = "video/mpeg";
        Chromecast.Session s = Chromecast.cast(app, samsung(), base + "/v/hd.m3u8", CastMedia.HLS, "");
        await("playing under the other name", () -> "PLAYING".equals(s.state.playerState));
        assertTrue(meta, meta.contains("video/vnd.dlna.mpeg-tts"));
        Chromecast.Session split = Chromecast.cast(app, samsung(), base + "/v/split.m3u8", CastMedia.HLS, "");
        await("said so", () -> split.state.error != null);
        assertTrue(split.state.error, split.state.error.contains("sound separately"));
    }

    @Test public void encryptedPiecesAreDecrypted() throws Exception {
        HlsJoin.Plan p = HlsJoin.plan(base + "/v/enc.m3u8", null);
        assertNull(p.error, p.error);
        assertEquals("ts", p.format);
        HlsJoin.Reader r = new HlsJoin.Reader(p, 0);
        assertArrayEquals(ts(0), r.next());
        assertNull(r.next());
    }

    @Test public void aLiveStreamContinuesAsItsPlaylistMoves() throws Exception {
        int[] n = {5};
        http.createContext("/live/", ex -> {
            if (ex.getRequestURI().getPath().endsWith(".ts")) { bytes(ex, ts(ex.getRequestURI().getPath().charAt(6) - '0')); return; }
            StringBuilder b = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:" + (n[0] - 5) + "\n");
            for (int i = n[0] - 5; i < n[0]; i++) b.append("#EXTINF:1,\n").append(i).append(".ts\n");
            reply(ex, 200, b.toString());
        });
        HlsJoin.Plan p = HlsJoin.plan(base + "/live/x.m3u8", null);
        assertNull(p.error, p.error);
        assertTrue(p.live);
        HlsJoin.Reader r = new HlsJoin.Reader(p, 0);
        for (int i = 2; i < 5; i++) assertArrayEquals("piece " + i, ts(i), r.next());
        n[0] = 6;
        assertArrayEquals(ts(5), r.next());
        r.close();
    }

    @Test public void youTubeOpensInTheTvsOwnApp() throws Exception {
        List<String> lounge = new CopyOnWriteArrayList<>();
        http.createContext("/api/lounge/pairing/get_lounge_token_batch", ex -> reply(ex, 200, "{\"screens\":[{\"screenId\":\"scr-1\",\"loungeToken\":\"tok\"}]}"));
        http.createContext("/api/lounge/bc/bind", ex -> {
            String b = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (ex.getRequestURI().getRawQuery().contains("RID=1&")) {
                String f = "[[0,[\"c\",\"SID\",\"\",8]],[1,[\"S\",\"GS\"]]]";
                reply(ex, 200, f.length() + "\n" + f + "\n");
            } else { lounge.add(b); reply(ex, 200, "ok"); }
        });
        YouTubeCast.base = base;
        String[] said = {null};
        Chromecast.Session s = Chromecast.castYouTube(app, samsung(), "dQw4w9WgXcQ", "Song", false, (ok, m) -> said[0] = ok + m);
        await("playing", () -> said[0] != null && "PLAYING".equals(s.state.playerState));
        assertTrue(said[0], said[0].startsWith("true"));
        assertTrue(posts.get(0), posts.get(0).contains("v=dQw4w9WgXcQ"));
        assertTrue(lounge.get(0), lounge.get(0).contains("setPlaylist"));
        s.togglePause();
        await("paused", () -> lounge.size() == 2 && lounge.get(1).contains("pause"));
        Chromecast.castYouTube(app, samsung(), "abcdefghijk", "", true, null);
        await("queued", () -> lounge.size() == 3 && lounge.get(2).contains("addVideo"));
        Chromecast.stop();
        await("closed on the TV", () -> posts.contains("DELETE /ws/apps/YouTube/run"));
    }
}
