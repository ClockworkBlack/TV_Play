package com.tvplay.fold;

import static org.junit.Assert.*;

import android.app.Application;

import com.sun.net.httpserver.HttpServer;

import org.json.JSONObject;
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
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.SocketFactory;

/**
 * "Through the phone": the phone fetches a stream the way the website does (its headers), and hands it to the one TV
 * being cast to, playlists rewritten to the phone's addresses and disguised pieces turned back into plain video.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@LooperMode(LooperMode.Mode.PAUSED)
public class RelayTest {
    Application app;
    HttpServer cdn;
    String base;
    final AtomicInteger refusedNoReferer = new AtomicInteger();

    static byte[] disguisedTs() {
        byte[] b = new byte[70 + 3 * 188];
        b[0] = (byte) 0x89; b[1] = 'P'; b[2] = 'N'; b[3] = 'G';
        for (int i = 0; i < 3; i++) b[70 + i * 188] = 0x47;
        return b;
    }

    /** A real PNG (several KB of chunks, ending with IEND) with a TS stream after it, as some servers send. */
    static byte[] pngThenTs(int imageData, int packets) {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        o.write(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A}, 0, 8);
        chunk(o, "IHDR", new byte[13]);
        byte[] idat = new byte[imageData];
        for (int i = 0; i < idat.length; i++) idat[i] = (byte) (i * 31 + 7); // never three 0x47 188 apart by chance here
        for (int i = 0; i < idat.length; i++) if (idat[i] == 0x47) idat[i] = 0x48;
        chunk(o, "IDAT", idat);
        chunk(o, "IEND", new byte[0]);
        byte[] ts = new byte[packets * 188];
        for (int i = 0; i < packets; i++) ts[i * 188] = 0x47;
        o.write(ts, 0, ts.length);
        return o.toByteArray();
    }

    /** A real PNG, then a real TS piece (tables, H.264 + AAC), then a few bytes that aren't video. */
    static byte[] realPiece() {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        byte[] png = pngThenTs(17000, 0);
        o.write(png, 0, png.length);
        byte[] ts = TsCheckTest.piece(true, false, 0, 42);
        o.write(ts, 0, ts.length);
        o.write(new byte[]{1, 2, 3, 4, 5, 6, 7}, 0, 7);
        return o.toByteArray();
    }

    static byte[] pixelVideo() {
        java.io.ByteArrayOutputStream ts = new java.io.ByteArrayOutputStream();
        for (int k = 0; k < 10; k++) { byte[] pc = TsCheckTest.piece(true, false, 0, 42); ts.write(pc, 0, pc.length); }
        return ts.toByteArray();
    }

    /** A picture whose pixels are a "KWP1" header and the video, as the server that hides its video deepest sends. */
    static byte[] pixelPiece() {
        try {
            byte[] v = pixelVideo();
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(new byte[]{'K', 'W', 'P', '1'}, 0, 4);
            o.write(java.nio.ByteBuffer.allocate(4).putInt(v.length).array(), 0, 4);
            o.write(v, 0, v.length);
            return TsCheckTest.pixelPng(o.toByteArray(), 53);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** A PNG, then packets of video with a byte slipped in after every few (no tables), like the server that hides its video deepest. */
    static byte[] oddPiece() {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        byte[] png = pngThenTs(17000, 0);
        o.write(png, 0, png.length);
        for (int k = 0; k < 60; k++) {
            byte[] p = new byte[188];
            p[0] = 0x47; p[1] = 0x01; p[2] = 0x00; p[3] = (byte) (0x10 | (k & 15));
            o.write(p, 0, 188);
            if (k % 10 == 9) o.write(0x22);
        }
        return o.toByteArray();
    }

    static void chunk(java.io.ByteArrayOutputStream o, String type, byte[] data) {
        int n = data.length;
        o.write(new byte[]{(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n}, 0, 4);
        o.write(type.getBytes(StandardCharsets.ISO_8859_1), 0, 4);
        o.write(data, 0, n);
        o.write(new byte[4], 0, 4);
    }

    @Before public void setUp() throws Exception {
        app = RuntimeEnvironment.getApplication();
        Prefs.sp(app).edit().clear().putBoolean("d.notifask", true).putBoolean(GoogleHome.HINT_PREF, true).commit();
        Chromecast.testSockets = SocketFactory.getDefault();
        StreamProbe.forget();
        StreamProbe.testAllowHttp = true;
        TvLog.clear();
        cdn = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        cdn.createContext("/", ex -> {
            String p = ex.getRequestURI().getPath();
            // Like the servers that refuse the TV: only the website's own player (its Referer) gets the stream.
            if (!p.startsWith("/open/") && !p.startsWith("/deep/") && !p.startsWith("/real/") && !p.startsWith("/odd/") && !p.startsWith("/pix/") && !"https://player.example/embed/1".equals(ex.getRequestHeaders().getFirst("Referer"))) {
                refusedNoReferer.incrementAndGet();
                ex.sendResponseHeaders(403, -1);
                ex.close();
                return;
            }
            byte[] body;
            String type = "application/vnd.apple.mpegurl";
            if (p.endsWith("/master.m3u8")) body = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720\nlow/index.m3u8?t=1\n".getBytes(StandardCharsets.UTF_8);
            else if (p.endsWith("/low/index.m3u8")) body = ("#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:7\n#EXTINF:4,\nseg7.png\n"
                    + "#EXTINF:4,\nhttps://pieces.example/seg8.ts\n").getBytes(StandardCharsets.UTF_8);
            else if (p.equals("/deep/index.m3u8")) body = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:7\n#EXTINF:4,\nbig7.png\n".getBytes(StandardCharsets.UTF_8);
            else if (p.endsWith("/big7.png")) { body = pngThenTs(200000, 40); type = "image/png"; }
            else if (p.equals("/real/index.m3u8")) body = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:7\n#EXTINF:4,\nr7.png\n#EXTINF:4,\nr8.png\n".getBytes(StandardCharsets.UTF_8);
            else if (p.startsWith("/real/r")) { body = realPiece(); type = "image/png"; }
            else if (p.equals("/pix/index.m3u8")) body = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:7\n#EXTINF:4,\npx7\n".getBytes(StandardCharsets.UTF_8);
            else if (p.startsWith("/pix/px")) { body = pixelPiece(); type = "image/png"; }
            else if (p.equals("/odd/index.m3u8")) body = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:7\n#EXTINF:4,\nq7.png\n".getBytes(StandardCharsets.UTF_8);
            else if (p.startsWith("/odd/q")) { body = oddPiece(); type = "image/png"; }
            else if (p.endsWith("/seg7.png")) { body = disguisedTs(); type = "image/png"; }
            else if (p.equals("/open/live.json")) { body = "{\"target_duration\":4,\"segments\":[{\"sn\":7,\"cc\":0,\"duration\":4,\"url\":\"low/seg7.png\"}]}".getBytes(StandardCharsets.UTF_8); type = "application/json"; }
            else if (p.equals("/open/low/seg7.png")) { body = disguisedTs(); type = "image/png"; }
            else { ex.sendResponseHeaders(404, -1); ex.close(); return; }
            ex.getResponseHeaders().add("Content-Type", type);
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(body); }
        });
        cdn.start();
        base = "http://127.0.0.1:" + cdn.getAddress().getPort();
    }

    @After public void tearDown() {
        TvRelay.stop();
        Chromecast.stop();
        cdn.stop(0);
        StreamProbe.testAllowHttp = false;
        Chromecast.testSockets = null;
    }

    static Object[] get(String url, String method) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        int code = c.getResponseCode();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
        if (in != null) { byte[] buf = new byte[8192]; int n; while ((n = in.read(buf)) > 0) b.write(buf, 0, n); }
        Map<String, String> h = new HashMap<>();
        for (Map.Entry<String, java.util.List<String>> e : c.getHeaderFields().entrySet()) if (e.getKey() != null) h.put(e.getKey().toLowerCase(), e.getValue().get(0));
        return new Object[]{code, b.toByteArray(), h};
    }

    @SuppressWarnings("unchecked")
    @Test public void phoneFetchesWithTheWebsitesHeaders_rewritesPlaylists_andUndisguisesPieces() throws Exception {
        Map<String, String> headers = new HashMap<>();
        headers.put("Referer", "https://player.example/embed/1");
        String master = TvRelay.relay(app, "127.0.0.1", base + "/live/master.m3u8", headers);
        assertTrue(master, master.startsWith("http://127.0.0.1:") && master.endsWith(".m3u8"));
        assertTrue(TvRelay.isRelay(master));
        assertEquals(base + "/live/master.m3u8", TvRelay.original(master));
        assertTrue("the path is a long random code", master.matches("http://127\\.0\\.0\\.1:\\d+/[0-9a-f]{32}/\\w+\\.m3u8"));

        Object[] r = get(master, "GET");
        assertEquals(200, r[0]);
        String text = new String((byte[]) r[1], StandardCharsets.UTF_8);
        String variant = text.split("\n")[2];
        assertTrue(text, variant.startsWith(master.substring(0, master.lastIndexOf('/') + 1)) && variant.endsWith(".m3u8"));
        assertEquals("the TV's player is allowed (CORS)", "*", ((Map<String, String>) r[2]).get("access-control-allow-origin"));

        r = get(variant, "GET");
        String media = new String((byte[]) r[1], StandardCharsets.UTF_8);
        assertTrue(media, media.contains("#EXT-X-MEDIA-SEQUENCE:7"));
        String[] lines = media.split("\n");
        String seg = lines[4], other = lines[6];
        assertTrue(seg, seg.endsWith(".ts") && TvRelay.isRelay(seg));
        assertEquals(base + "/live/low/seg7.png", TvRelay.original(seg));
        assertEquals("https://pieces.example/seg8.ts", TvRelay.original(other));

        // The piece comes as a "PNG"; the TV gets the plain video.
        r = get(seg, "GET");
        assertEquals(200, r[0]);
        byte[] piece = (byte[]) r[1];
        assertEquals(3 * 188, piece.length);
        assertEquals(0x47, piece[0] & 0xFF);
        assertEquals("video/mp2t", ((Map<String, String>) r[2]).get("content-type"));
        assertEquals(0, refusedNoReferer.get());
        assertTrue(TvLog.text(), TvLog.text().contains("disguised"));

        // Anything else under the code, or without it: nothing.
        assertEquals(404, get(master.replaceAll("/\\w+\\.m3u8$", "/zz.m3u8"), "GET")[0]);
        assertEquals(404, get(master.replaceAll("/[0-9a-f]{32}/", "/0123456789abcdef0123456789abcdef/"), "GET")[0]);
        // The TV's browser may ask first (CORS / private network).
        r = get(master, "OPTIONS");
        assertEquals(204, r[0]);
        assertEquals("true", ((Map<String, String>) r[2]).get("access-control-allow-private-network"));

        TvRelay.stop();
        assertFalse(TvRelay.isRelay(master));
        try { get(master, "GET"); fail("still answering after stop"); } catch (java.io.IOException expected) {}
    }

    @Test public void onlyTheTvBeingCastTo_mayFetch_andOnlyHttpsStreams() throws Exception {
        InetAddress tv = InetAddress.getByName("192.168.1.20");
        assertTrue(TvRelay.allowed(InetAddress.getByName("192.168.1.20"), tv));
        assertFalse(TvRelay.allowed(InetAddress.getByName("192.168.1.21"), tv));
        assertFalse(TvRelay.allowed(InetAddress.getLoopbackAddress(), tv));
        StreamProbe.testAllowHttp = false;
        try { TvRelay.relay(app, "127.0.0.1", "http://example.com/a.m3u8", null); fail(); } catch (java.io.IOException expected) {}
    }

    @Test public void playlistRewrite_keysInitSectionsRenditions() {
        String in = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",URI=\"audio/en.m3u8\"\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv/1.m3u8\n";
        final StringBuilder kinds = new StringBuilder();
        TvRelay.Namer n = (abs, kind, enc) -> { kinds.append(kind).append(enc ? "e" : "").append(' '); return "R(" + abs + ")"; };
        String out = TvRelay.rewrite(in, "https://cdn.example/live/master.m3u8", n);
        assertTrue(out, out.contains("URI=\"R(https://cdn.example/live/audio/en.m3u8)\""));
        assertTrue(out, out.contains("\nR(https://cdn.example/live/v/1.m3u8)\n"));
        assertEquals("0 0 ", kinds.toString());
        kinds.setLength(0);
        String media = "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4,\na.m4s\n#EXT-X-KEY:METHOD=AES-128,URI=\"/k/1\"\n#EXTINF:4,\nb.m4s\n";
        out = TvRelay.rewrite(media, "https://cdn.example/live/v/1.m3u8", n);
        assertTrue(out, out.contains("URI=\"R(https://cdn.example/k/1)\""));
        assertEquals("init raw, piece, key raw, encrypted piece", "2 1 2e 1e ", kinds.toString());
        assertEquals("encrypted pieces are never touched", 0, TvRelay.disguise(disguisedTs(), true));
        assertEquals(70, TvRelay.disguise(disguisedTs(), false));
    }

    @Test public void tvRefusesTheStream_itGoesThroughThePhone_onTheSameCast() throws Exception {
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        // The stream's server lets the TV in, but the TV's player refuses the stream.
        final Chromecast.Session s = Chromecast.cast(app, new Chromecast.Device("Den TV", "127.0.0.1", tv.ss.getLocalPort(), null),
                base + "/open/master.m3u8", CastMedia.HLS, "CH 1");
        JSONObject load = tv.next("LOAD");
        assertEquals(base + "/open/master.m3u8", load.getJSONObject("media").getString("contentId"));
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"LOAD_FAILED\",\"requestId\":" + load.getInt("requestId") + "}");
        load = tv.next("LOAD");
        if (!TvRelay.isRelay(load.getJSONObject("media").getString("contentId"))) {
            // (when the pieces' format couldn't be read, the TV is first asked once more without naming one)
            tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"LOAD_FAILED\",\"requestId\":" + load.getInt("requestId") + "}");
            load = tv.next("LOAD");
        }
        String via = load.getJSONObject("media").getString("contentId");
        assertTrue(via, TvRelay.isRelay(via));
        assertNull(s.state.error);
        assertTrue(s.viaPhone());
        assertEquals("the stream's own address for the phone's screens", base + "/open/master.m3u8", s.sourceUrl());
        assertEquals(200, get(via, "GET")[0]);
        assertTrue(TvLog.text(), TvLog.text().contains("sending it through the phone"));
        // If even that fails, it says so (and the channel can try another server).
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"LOAD_FAILED\",\"requestId\":" + load.getInt("requestId") + "}");
        ChromecastTest.waitFor(() -> s.state.error != null);
        assertTrue(s.state.error, s.state.error.contains("even through your phone"));
        // The cast ended: the relay stops by itself.
        ShadowLooper.idleMainLooper(6, java.util.concurrent.TimeUnit.SECONDS);
        assertFalse(TvRelay.active());
    }

    @SuppressWarnings("unchecked")
    @Test public void serverRefusesTheTv_orHidesVideoInImages_goesThroughThePhoneFromTheStart() throws Exception {
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        Chromecast.Device d = new Chromecast.Device("Den TV", "127.0.0.1", tv.ss.getLocalPort(), null);
        // Only the website's player gets this one (403 for the TV): the first thing the TV is sent is the phone's address.
        final Chromecast.Session s = Chromecast.cast(app, d, base + "/live/master.m3u8", CastMedia.HLS, "CH 1");
        Map<String, String> player = new HashMap<>();
        player.put("Referer", "https://player.example/embed/1");
        s.sourceHeaders = player;
        String via = tv.next("LOAD").getJSONObject("media").getString("contentId");
        assertTrue(via, TvRelay.isRelay(via));
        assertEquals(200, get(via, "GET")[0]);
        assertTrue(TvLog.text(), TvLog.text().contains("its server refuses the TV"));

        // Video hidden inside real PNG images, deeper than the TV's player looks: through the phone too, unwrapped.
        StreamProbe.Info in = StreamProbe.inspect(base + "/deep/index.m3u8");
        assertTrue(in.pieces, in.hidden && in.payloadAt > 200000);
        assertEquals("ts", in.format);
        assertTrue(in.pieces, in.pieces.startsWith("TS after " + in.payloadAt + " bytes (disguised as PNG)"));
        s.switchTo(base + "/deep/index.m3u8", CastMedia.HLS);
        String deep = tv.next("LOAD").getJSONObject("media").getString("contentId");
        assertTrue(deep, TvRelay.isRelay(deep));
        assertTrue(TvLog.text(), TvLog.text().contains("hidden inside images"));
        String media = new String((byte[]) get(deep, "GET")[1], StandardCharsets.UTF_8);
        String seg = media.split("\n")[4];
        Object[] r = get(seg, "GET");
        byte[] piece = (byte[]) r[1];
        assertEquals("only the video reaches the TV", 40 * 188, piece.length);
        assertEquals(0x47, piece[0] & 0xFF);
        assertEquals("video/mp2t", ((Map<String, String>) r[2]).get("content-type"));
        assertEquals(String.valueOf(40 * 188), ((Map<String, String>) r[2]).get("content-length"));
    }

    @Test public void disguisesWhoseSizesDontAddUp_stillFound_evenInPartOfAPiece() {
        // A "PNG" whose chunk lengths run past the data (as on some servers), video after 16 KB, piece cut short.
        byte[] b = new byte[16537 + 50 * 188];
        b[0] = (byte) 0x89; b[1] = 'P'; b[2] = 'N'; b[3] = 'G'; b[4] = 0x0D; b[5] = 0x0A; b[6] = 0x1A; b[7] = 0x0A;
        b[8] = 0x7F; b[9] = 0; b[10] = 0; b[11] = 0; // a first chunk "longer" than the whole piece
        for (int i = 0; i < 50; i++) b[16537 + i * 188] = 0x47;
        assertEquals(16537, StreamProbe.payloadStart(b, false));
        assertArrayEquals(new int[]{16537, 1}, StreamProbe.disguiseOf(b, false));
        // A WebP whose declared size ends just past where the video starts.
        byte[] w = new byte[33 + 20 * 188];
        System.arraycopy("RIFF".getBytes(StandardCharsets.ISO_8859_1), 0, w, 0, 4);
        w[4] = 25;
        System.arraycopy("WEBPVP8 ".getBytes(StandardCharsets.ISO_8859_1), 0, w, 8, 8);
        for (int i = 0; i < 20; i++) w[33 + i * 188] = 0x47;
        assertEquals(33, StreamProbe.payloadStart(w, true));
        assertEquals(0, StreamProbe.disguiseOf(w, true)[1]);
    }

    @Test public void findsTheVideoBehindADisguise() {
        byte[] deep = pngThenTs(50000, 10);
        int at = StreamProbe.payloadStart(deep, true);
        assertEquals(deep.length - 10 * 188, at);
        assertEquals("cut off inside the image: more is needed", StreamProbe.NEED_MORE, StreamProbe.payloadStart(java.util.Arrays.copyOf(deep, 4096), false));
        assertEquals(1, StreamProbe.disguiseOf(deep, true)[1]);
        // A few bytes in front: the TV's player copes with that itself.
        assertEquals(70, StreamProbe.payloadStart(disguisedTs(), true));
        assertEquals(0, StreamProbe.disguiseOf(disguisedTs(), true)[1]);
        // Plain video: nothing to do. An image with no video in it: hidden, not fixable.
        assertEquals(0, StreamProbe.payloadStart(QualityTest.ts(1880), false));
        byte[] justPng = java.util.Arrays.copyOf(deep, deep.length - 10 * 188);
        assertArrayEquals(new int[]{0, 1}, StreamProbe.disguiseOf(justPng, true));
        // The tester's verdicts.
        StreamProbe.Result r = new StreamProbe.Result();
        r.ok = true; r.tvOk = true; r.hiddenPieces = true; r.payloadAt = at; r.relayOn = true;
        assertFalse(r.playsOnTv());
        assertTrue(r.tvLine(), r.tvLine().startsWith("📡 plays through your phone (its video is hidden inside images"));
        StreamProbe.Result plain = new StreamProbe.Result();
        plain.ok = true; plain.tvOk = true;
        assertTrue(plain.score() > r.score());
        r.relayOn = false;
        assertTrue(r.tvLine(), r.tvLine().startsWith("⚠ video hidden inside images"));
    }

    @Test public void castFromAnyScreen_theRelayAsksAsThePagesPlayerDid() throws Exception {
        String url = base + "/live/master.m3u8";
        // Without the player's headers the stream's server refuses the phone: the relay says so, and it isn't the TV's fault.
        String bare = TvRelay.relay(app, "127.0.0.1", url, Chromecast.relayHeaders(app, url, "https://site.example/game", null));
        assertEquals(502, get(bare, "GET")[0]);
        assertEquals("server said 403", TvRelay.upstreamRefused());
        TvRelay.stop();
        // Found on a page (the browser screens or the hidden page), its player's headers are remembered for the relay.
        Map<String, String> sent = new HashMap<>();
        sent.put("Referer", "https://player.example/embed/1");
        Chromecast.noteHeaders(url, sent);
        Map<String, String> h = Chromecast.relayHeaders(app, url, "https://site.example/game", null);
        assertEquals("https://player.example/embed/1", h.get("Referer"));
        String via = TvRelay.relay(app, "127.0.0.1", url, h);
        assertEquals(200, get(via, "GET")[0]);
        assertNull(TvRelay.upstreamRefused());
    }

    @Test public void phoneRecordsFromBefore412_areDroppedOnce() {
        Prefs.sp(app).edit().putString(TvHistory.PREF, "{\"phone:cdn.example\":[0,2,1],\"cdn.example\":[3,0,1]}").remove(TvHistory.PREF + ".v412").commit();
        assertArrayEquals(new int[]{0, 0, 0}, TvHistory.ofPhone(app, "https://cdn.example/a.json"));
        assertArrayEquals("the TV's own record stays", new int[]{3, 0, 0}, TvHistory.of(app, "https://cdn.example/a.json"));
        TvHistory.failed(app, "https://other.example/x.m3u8", "LOAD_FAILED");
        assertArrayEquals(new int[]{0, 1, 0}, TvHistory.of(app, "https://other.example/x.m3u8"));
    }

    @Test public void jsonPlaylist_theTvGetsItAsHls_throughThePhone() throws Exception {
        String via = TvRelay.relay(app, "127.0.0.1", base + "/open/live.json", new HashMap<>());
        Object[] r = get(via, "GET");
        assertEquals(200, r[0]);
        String text = new String((byte[]) r[1], StandardCharsets.UTF_8);
        assertTrue(text, text.startsWith("#EXTM3U") && text.contains("#EXT-X-MEDIA-SEQUENCE:7") && text.contains("#EXTINF:4.000,"));
        String seg = text.trim().split("\n")[text.trim().split("\n").length - 1];
        assertTrue(seg, TvRelay.isRelay(seg));
        assertEquals(base + "/open/low/seg7.png", TvRelay.original(seg));
        assertEquals(0x47, ((byte[]) get(seg, "GET")[1])[0] & 0xFF);
    }

    @Test public void throughThePhone_whatTheTvDidCountsApart() throws Exception {
        Map<String, String> headers = new HashMap<>();
        headers.put("Referer", "https://player.example/embed/1");
        String stream = "https://prod-e3.edgecdn.example/hmk/a/index.m3u8";
        String via = TvRelay.relay(app, "127.0.0.1", stream, headers);
        assertTrue(TvRelay.looksLikeRelay(via));
        assertFalse(TvRelay.looksLikeRelay(stream));
        TvHistory.played(app, via);
        assertArrayEquals("counted for the stream's own server, through the phone", new int[]{1, 0, 0}, TvHistory.ofPhone(app, stream));
        assertArrayEquals("the TV by itself: nothing new", new int[]{0, 0, 0}, TvHistory.of(app, stream));
        assertArrayEquals("and for the same site's other edge servers", new int[]{1, 0, 1}, TvHistory.ofPhone(app, "https://prod-e5.edgecdn.example/hmk/b/index.m3u8"));
        assertTrue(TvLog.text(), TvLog.text().contains("tvhistory: prod-e3.edgecdn.example through the phone: played"));
        // An address of a relay that has stopped says nothing about any server.
        TvRelay.stop();
        TvHistory.failed(app, via, "LOAD_FAILED");
        assertFalse(Prefs.sp(app).getString(TvHistory.PREF, "").contains("127.0.0.1"));

        // The tester: what the TV did with the server by itself doesn't count for one that goes through the phone.
        StreamProbe.Result r = QualityTest.made(true, true, 1080, 8, 3);
        r.hiddenPieces = true; r.payloadAt = 16582; r.relayOn = true;
        assertTrue(r.viaPhone());
        double clean = r.score();
        r.tvFailed = 1;
        assertEquals(clean, r.score(), 0.001);
        assertTrue(r.details(), r.details().contains("sent straight to the TV before: refused 1× (not counted: the phone fixes that)"));
        // What it did with it through the phone does.
        r.phonePlayed = 2;
        assertTrue(r.score() > clean);
        assertTrue(r.summary(), r.summary().contains("through your phone before: played 2×"));
        r.phonePlayed = 0; r.phoneFailed = 2;
        assertTrue(r.score() < clean - 800);
        assertTrue(r.tvLine(), r.tvLine().startsWith("📡✗ your TV refused this server 2× even through your phone"));
    }

    @Test public void serverTester_ranksPhoneRelayedServersAfterTheOnesTheTvGets() {
        StreamProbe.Result direct = new StreamProbe.Result();
        direct.ok = true; direct.tvOk = true;
        StreamProbe.Result relayed = new StreamProbe.Result();
        relayed.ok = true; relayed.tvOk = false; relayed.relayOn = true; relayed.tvError = "server said 403";
        StreamProbe.Result browserOnly = new StreamProbe.Result();
        browserOnly.ok = true; browserOnly.tvOk = false;
        assertTrue(direct.score() > relayed.score());
        assertTrue(relayed.score() > browserOnly.score() + 500);
        assertTrue(relayed.tvLine(), relayed.tvLine().startsWith("📡 plays through your phone"));
        Map<String, StreamProbe.Result> res = new HashMap<>();
        res.put("Server 2", relayed);
        assertEquals("Server 2", Servers.best(res, java.util.Collections.singletonList("Server 2")));
        assertEquals("Best for the TV now: Server 2 (through your phone)", Servers.title(res, java.util.Collections.singletonList("Server 2")));
    }

    @SuppressWarnings("unchecked")
    @Test public void thePiecesTheTvGets_areCheckedAndCleaned_andWhatItAskedForIsLogged() throws Exception {
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        final Chromecast.Session s = Chromecast.cast(app, new Chromecast.Device("Den TV", "127.0.0.1", tv.ss.getLocalPort(), null),
                base + "/real/index.m3u8", CastMedia.HLS, "CH 1");
        JSONObject load = tv.next("LOAD");
        String via = load.getJSONObject("media").getString("contentId");
        assertTrue(via, TvRelay.isRelay(via));
        String media = new String((byte[]) get(via, "GET")[1], StandardCharsets.UTF_8);
        assertTrue(media + " · " + TvLog.text(), media.split("\n").length > 4);
        String seg = media.split("\n")[4];
        Object[] r = get(seg, "GET");
        byte[] piece = (byte[]) r[1];
        byte[] ts = TsCheckTest.piece(true, false, 0, 42);
        assertArrayEquals("the image in front and the bytes behind are left out", ts, piece);
        assertEquals(String.valueOf(ts.length), ((Map<String, String>) r[2]).get("content-length"));
        String log = TvLog.text();
        assertTrue(log, log.contains("relay: first video piece: 2 KB, 14 packets, 7 bytes behind · PAT first · PMT ok · streams H.264@257 AAC@258 · H.264 High level 4.2"));
        assertTrue(log, log.contains("relay: a piece had bytes that aren't video; the phone kept only the TS packets"));
        for (int k = 0; k < 100 && !TvRelay.whatTheTvGot().contains("piece #"); k++) Thread.sleep(10);
        String got = TvRelay.whatTheTvGot();
        assertTrue(got, got.matches("the TV asked for: playlist #\\w+ → 200, 2 listed; piece #\\w+ → 200, 2 KB \\(unwrapped\\), repaired · its first video piece: 2 KB.*"));
        // The TV refusing it: what it asked for, and what the first piece held, go to the log.
        tv.push("web-5", Chromecast.NS_MEDIA, "{\"type\":\"LOAD_FAILED\",\"requestId\":" + load.getInt("requestId") + "}");
        ChromecastTest.waitFor(() -> s.state.error != null);
        assertTrue(TvLog.text(), TvLog.text().contains("relay: the TV asked for: playlist"));
        Chromecast.stop();
    }

    @Test public void aPieceThatDoesntReadAsVideo_aSampleIsKeptOnce_withThePlayerPage() throws Exception {
        Samples.reset();
        assertTrue(Samples.wanted(app));
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        Chromecast.cast(app, new Chromecast.Device("Den TV", "127.0.0.1", tv.ss.getLocalPort(), null), base + "/odd/index.m3u8", CastMedia.HLS, "CH 1");
        String via = tv.next("LOAD").getJSONObject("media").getString("contentId");
        String media = new String((byte[]) get(via, "GET")[1], StandardCharsets.UTF_8);
        get(media.split("\n")[4], "GET");
        for (int k = 0; k < 200 && !TvLog.text().contains("sample"); k++) Thread.sleep(10);
        String log = TvLog.text();
        assertTrue(log, log.contains("relay: its layout:"));
        assertTrue(log, log.contains("relay: kept a sample") || log.contains("relay: couldn't keep a sample in Downloads"));
        assertFalse("once per app start", Samples.wanted(app));
        assertEquals(1, Prefs.sp(app).getInt(Samples.PREF, 0));
        PrivacyTools.forgetChromecast(app);
        assertEquals(0, Prefs.sp(app).getInt(Samples.PREF, 0));
        Chromecast.stop();
    }

    @Test public void theSampleText_namesThePlayerAndItsScripts_withoutCookies() {
        String html = "<html><script src=\"/js/hls.min.js\"></script><script>var k=1;</script>"
                + "<SCRIPT type='text/javascript' src='https://cdn.example/p.js?v=2&amp;x=1'></SCRIPT><script src=\"http://plain.example/a.js\"></script>"
                + "<script src=\"/js/hls.min.js\"></script></html>";
        java.util.List<String> src = Samples.scriptSources(html, "https://player.example/embed/1");
        assertEquals(java.util.Arrays.asList("https://player.example/js/hls.min.js", "https://cdn.example/p.js?v=2&x=1"), src);
        Map<String, String> h = new java.util.LinkedHashMap<>();
        h.put("Referer", "https://player.example/embed/1");
        h.put("Cookie", "session=secret");
        h.put("User-Agent", "Mozilla/5.0");
        java.util.List<String[]> scripts = new java.util.ArrayList<>();
        scripts.add(new String[]{src.get(0), "function unwrap(b){}"});
        String t = Samples.report("4.19", "https://cdn.example/q7.png", "https://cdn.example/index.m3u8", h, "check", 1234,
                "https://player.example/embed/1", html, scripts);
        assertTrue(t, t.contains("Referer: https://player.example/embed/1\n  User-Agent: Mozilla/5.0\n"));
        assertFalse(t, t.contains("secret"));
        assertTrue(t, t.contains("===== script: https://player.example/js/hls.min.js =====\nfunction unwrap(b){}"));
        assertTrue(t, t.contains("piece: https://cdn.example/q7.png (1234 bytes"));
    }

    @SuppressWarnings("unchecked")
    @Test public void videoInAPicturesPixels_theTvGetsThePlainVideo() throws Exception {
        Samples.reset();
        ChromecastTest.FakeTv tv = new ChromecastTest.FakeTv();
        tv.start();
        Chromecast.cast(app, new Chromecast.Device("Den TV", "127.0.0.1", tv.ss.getLocalPort(), null), base + "/pix/index.m3u8", CastMedia.HLS, "CH 1");
        String via = tv.next("LOAD").getJSONObject("media").getString("contentId");
        assertTrue(via, TvRelay.isRelay(via));
        String media = new String((byte[]) get(via, "GET")[1], StandardCharsets.UTF_8);
        Object[] r = get(media.split("\n")[4], "GET");
        assertArrayEquals(pixelVideo(), (byte[]) r[1]);
        assertEquals("video/mp2t", ((Map<String, String>) r[2]).get("content-type"));
        String log = TvLog.text();
        assertTrue(log, log.contains("relay: the video pieces are pictures whose pixels are the video (video in the image's pixels, behind a \"KWP1\" header"));
        assertTrue(log, log.contains("· PAT first · PMT ok · streams H.264@257 AAC@258"));
        assertFalse("it plays: no sample needed", log.contains("sample"));
        Chromecast.stop();
    }

    @Test public void phoneRefusalsFromBefore420_areDroppedOnce_playsKept() {
        Prefs.sp(app).edit().putBoolean(TvHistory.PREF + ".v412", true).remove(TvHistory.PREF + ".v420")
                .putString(TvHistory.PREF, "{\"phone:pix.example\":[0,6,1],\"phone:ok.example\":[2,1,1],\"pix.example\":[0,1,1]}").commit();
        assertArrayEquals(new int[]{0, 0, 0}, TvHistory.ofPhone(app, "https://pix.example/a.m3u8"));
        assertArrayEquals(new int[]{2, 1, 0}, TvHistory.ofPhone(app, "https://ok.example/a.m3u8"));
        assertArrayEquals("the TV's own record stays", new int[]{0, 1, 0}, TvHistory.of(app, "https://pix.example/a.m3u8"));
        TvHistory.failed(app, "https://pix.example/b.m3u8", "LOAD_FAILED");
        assertArrayEquals("only once", new int[]{0, 2, 0}, TvHistory.of(app, "https://pix.example/b.m3u8"));
    }
}
