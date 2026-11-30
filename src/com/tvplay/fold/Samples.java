package com.tvplay.fold;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * When the phone relays a stream whose video pieces it can't make sense of, it keeps one sample for whoever helps
 * you work out how that server hides its video: the piece exactly as the server sent it, and a text file with what
 * was found in it and the player page that unwraps it (its HTML and scripts, which hold the way to undo the
 * disguise). Both go to Downloads/TV Play, nowhere else; nothing is sent anywhere. At most once per app start and
 * MAX times in all ("Clear data → Chromecast" starts the count again).
 */
final class Samples {
    private Samples() {}

    static final String PREF = "relay.samples";
    static final int MAX = 3, MAX_SCRIPTS = 8, MAX_SCRIPT = 3 * 1024 * 1024;
    private static volatile boolean savedThisRun;

    /** A sample may be kept now. */
    static boolean wanted(Context c) { return c != null && !savedThisRun && Prefs.sp(c).getInt(PREF, 0) < MAX; }

    /** Tests only. */
    static void reset() { savedThisRun = false; }

    /**
     * Keeps [piece] (as the server sent it, from [pieceUrl]) and what's known about it, in the background. [headers]
     * are the ones the player sent (its Referer names the player page); [check] is what TsCheck found.
     */
    static void save(final Context c, final byte[] piece, final String pieceUrl, final String streamUrl,
                     final Map<String, String> headers, final String check) {
        if (!wanted(c)) return;
        savedThisRun = true;
        Prefs.sp(c).edit().putInt(PREF, Prefs.sp(c).getInt(PREF, 0) + 1).apply();
        new Thread(new Runnable() {
            @Override public void run() {
                String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
                String base = "tvplay-sample-" + stamp;
                try {
                    write(c, base + "-piece.bin", "application/octet-stream", piece);
                    String player = headers == null ? null : headers.get("Referer");
                    String page = player == null ? null : fetchText(player, headers);
                    List<String[]> scripts = new ArrayList<>();
                    if (page != null) {
                        for (String src : scriptSources(page, player)) {
                            if (scripts.size() >= MAX_SCRIPTS) break;
                            String js = fetchText(src, headers);
                            if (js != null) scripts.add(new String[]{src, js});
                        }
                    }
                    String text = report(Device.appVersion(c), pieceUrl, streamUrl, headers, check, piece.length, player, page, scripts);
                    write(c, base + "-player.txt", "text/plain", text.getBytes(StandardCharsets.UTF_8));
                    TvLog.i("relay", "kept a sample for working out this server's disguise: Downloads/TV Play/" + base
                            + "-piece.bin and -player.txt (" + piece.length / 1024 + " KB piece, player page "
                            + (page == null ? "not fetched" : "and " + scripts.size() + " script" + (scripts.size() == 1 ? "" : "s")) + ")");
                } catch (IOException | RuntimeException e) {
                    TvLog.w("relay", "couldn't keep a sample in Downloads: " + e.getMessage());
                }
            }
        }, "tvplay-sample").start();
    }

    /** The text file: what was found, the request headers (no cookies), the player page and its scripts. */
    static String report(String version, String pieceUrl, String streamUrl, Map<String, String> headers, String check,
                         int pieceBytes, String player, String page, List<String[]> scripts) {
        StringBuilder b = new StringBuilder();
        b.append("TV Play ").append(version).append(" · sample of a relayed stream whose pieces don't read as video\n\n");
        b.append("stream: ").append(streamUrl).append('\n');
        b.append("piece: ").append(pieceUrl).append(" (").append(pieceBytes).append(" bytes, in the -piece.bin file as the server sent it)\n");
        b.append("check: ").append(check).append("\n\n");
        b.append("request headers the player sent:\n");
        if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() == null || e.getKey().equalsIgnoreCase("Cookie") || e.getKey().equalsIgnoreCase("Authorization")) continue;
            b.append("  ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
        }
        b.append("\n===== player page: ").append(player == null ? "(unknown)" : player).append(" =====\n");
        b.append(page == null ? "(couldn't fetch it)\n" : page).append('\n');
        if (scripts != null) for (String[] s : scripts) b.append("\n===== script: ").append(s[0]).append(" =====\n").append(s[1]).append('\n');
        return b.toString();
    }

    private static final Pattern SCRIPT_SRC = Pattern.compile("(?i)<script[^>]*\\bsrc\\s*=\\s*[\"']([^\"']+)[\"']");

    /** The scripts a page loads (resolved against [pageUrl]), https only, each once, in order. */
    static List<String> scriptSources(String html, String pageUrl) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = SCRIPT_SRC.matcher(html);
        while (m.find()) {
            String abs = StreamProbe.resolve(pageUrl, m.group(1).trim().replace("&amp;", "&"));
            if (abs != null && abs.startsWith("https://")) out.add(abs);
        }
        return new ArrayList<>(out);
    }

    private static String fetchText(String url, Map<String, String> headers) {
        if (url == null || !url.startsWith("https://")) return null;
        HttpURLConnection h = null;
        try {
            h = (HttpURLConnection) new URL(url).openConnection();
            h.setConnectTimeout(8000);
            h.setReadTimeout(15000);
            if (headers != null) {
                String ua = headers.get("User-Agent");
                if (ua != null) h.setRequestProperty("User-Agent", ua);
                String ref = headers.get("Referer");
                if (ref != null && !ref.equals(url)) h.setRequestProperty("Referer", ref);
            }
            if (h.getResponseCode() / 100 != 2) return null;
            InputStream in = h.getInputStream();
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0 && o.size() < MAX_SCRIPT) o.write(buf, 0, n);
            return new String(o.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return null;
        } finally {
            if (h != null) h.disconnect();
        }
    }

    /** Writes a file to Downloads/TV Play (no permission needed on Android 10 and later). */
    private static Uri write(Context c, String name, String mime, byte[] data) throws IOException {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/TV Play");
        Uri u = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (u == null) throw new IOException("Downloads isn't available");
        try (OutputStream o = c.getContentResolver().openOutputStream(u)) {
            if (o == null) throw new IOException("Downloads isn't writable");
            o.write(data);
        }
        return u;
    }

    static void clear(Context c) { if (c != null) Prefs.sp(c).edit().remove(PREF).apply(); }
}
