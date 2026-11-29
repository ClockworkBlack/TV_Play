package com.tvplay.fold;

import android.net.Uri;

import java.util.List;
import java.util.Locale;

/** Spots video addresses a web page loads (HLS .m3u8, DASH .mpd, plain .mp4/.webm) so they can go to a Chromecast. */
final class CastMedia {
    private CastMedia() {}

    static final String HLS = "application/x-mpegurl", DASH = "application/dash+xml", MP4 = "video/mp4", WEBM = "video/webm";

    static final class Found {
        final String url, type;
        Found(String url, String type) { this.url = url; this.type = type; }
        String label() {
            Uri u = Uri.parse(url);
            String kind = HLS.equals(type) ? "Stream" : DASH.equals(type) ? "Stream (DASH)" : "Video file";
            return kind + " from " + (u.getHost() == null ? "?" : u.getHost());
        }
        String base() {
            int q = url.indexOf('?');
            String b = q < 0 ? url : url.substring(0, q);
            int s = b.lastIndexOf('/');
            return s < 0 ? b : b.substring(0, s + 1);
        }
    }

    /** What kind of video this address is, or null if it isn't one the TV could play. */
    static Found classify(Uri u) {
        if (u == null) return null;
        String scheme = u.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) return null;
        String path = u.getPath() == null ? "" : u.getPath().toLowerCase(Locale.ROOT);
        String url = u.toString();
        if (path.endsWith(".m3u8") || path.endsWith(".m3u") || path.contains(".m3u8/")) return new Found(url, HLS);
        if (path.endsWith(".mpd")) return new Found(url, DASH);
        if (path.endsWith(".mp4") || path.endsWith(".m4v")) return new Found(url, MP4);
        if (path.endsWith(".webm")) return new Found(url, WEBM);
        // Some players hide the type in the query: .../playlist?type=m3u8, ...?format=hls
        String q = u.getEncodedQuery() == null ? "" : u.getEncodedQuery().toLowerCase(Locale.ROOT);
        if (q.contains("m3u8") || q.matches(".*(^|&)(format|type|ext)=hls(&|$).*")) return new Found(url, HLS);
        return null;
    }

    /** A playlist loaded right after another from the same folder is one of its quality levels, not a new video. */
    static boolean isPart(Found f, List<Found> already) {
        if (!HLS.equals(f.type) && !DASH.equals(f.type)) {
            // Players often re-request the same file with a different token.
            for (Found o : already) if (o.base().equals(f.base()) && o.type.equals(f.type) && stem(o).equals(stem(f))) return true;
            return false;
        }
        for (Found o : already) if (o.type.equals(f.type) && (f.url.startsWith(o.base()) || o.base().equals(f.base()))) return true;
        return false;
    }

    private static String stem(Found f) {
        int q = f.url.indexOf('?');
        return q < 0 ? f.url : f.url.substring(0, q);
    }

    /**
     * The one to cast: the newest stream (when you switch to another server, its stream is the one you want), streams
     * (a master playlist, with every quality) before single video files. Quality levels never get here (isPart).
     */
    static Found best(List<Found> l) {
        if (l == null || l.isEmpty()) return null;
        for (int i = l.size() - 1; i >= 0; i--) if (HLS.equals(l.get(i).type)) return l.get(i);
        for (int i = l.size() - 1; i >= 0; i--) if (DASH.equals(l.get(i).type)) return l.get(i);
        return l.get(l.size() - 1);
    }
}
