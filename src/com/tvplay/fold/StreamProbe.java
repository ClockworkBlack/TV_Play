package com.tvplay.fold;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Measures a video stream the way a player loads it, to pick the server that plays best on the TV:
 *
 * - Can the TV get it? Asked like a Chromecast's player asks (its own identity and Origin, no page Referer), with the
 *   permission header its player needs (CORS) checked on the playlist and the video pieces. Encryption key fetched too.
 * - Quality: the best quality level's resolution, frame rate, codecs and bitrate; the piece format (TS, fMP4, AAC).
 * - Steadiness: several recent pieces timed one by one (time to first byte, speed, how much faster than real time),
 *   the live playlist checked to keep moving, and (from the tester) a second look a little later.
 *
 * Only https; at most a few MB per look; nothing is kept but the result.
 */
final class StreamProbe {
    private StreamProbe() {}

    static final int CONNECT_MS = 4000, READ_MS = 5000;
    /** A speed reading needs a few seconds of data at most; stop downloading a piece after this. */
    static final long SEGMENT_TIME_MS = 3000;
    /** Pieces timed per look; a look gives up sampling after BUDGET_MS. */
    static final int SAMPLES = 3;
    static final long BUDGET_MS = 25000;
    /** How long to wait before checking that a live playlist moved on (its piece length, within these bounds). */
    static volatile long REFRESH_MIN_MS = 1000, REFRESH_MAX_MS = 6000; // tests shorten these
    /** Tests only: let a local plain-http fake server be measured. */
    static volatile boolean testAllowHttp;
    /** Where the TV's media player runs (its requests carry this Origin; the stream must allow it, CORS). */
    static final String TV_ORIGIN = "https://www.gstatic.com";

    static boolean secure(String url) { return url != null && (url.startsWith("https://") || testAllowHttp && url.startsWith("http://127.0.0.1")); }
    static final int MAX_PLAYLIST = 512 * 1024, MAX_SEGMENT = 2 * 1024 * 1024;

    // ------------------------------------------------------------------ results

    /** One video piece downloaded. */
    static final class Sample {
        boolean ok;
        String error;
        long ttfbMs, ms, bytes, length;
        double segSeconds, mbps;
        boolean complete;

        /** How long the whole piece takes, ms (estimated from its size when the download was cut short). */
        double fullMs() {
            if (complete || length <= 0 || bytes <= 0) return ms;
            return ms * (double) length / bytes;
        }

        /** Download time divided by play time: below 1 keeps up; the lower the safer. 0 if unknown. */
        double realtime() { return segSeconds > 0 ? fullMs() / 1000.0 / segSeconds : 0; }
    }

    /** What one earlier test of a server found, in a few numbers (no addresses). */
    static final class Earlier {
        /** Pieces tried, and how many were trouble (failed, slow, or late). */
        int pieces, troubles;
        /** That test's steadiness, 0-100. */
        int consistency;
        /** It couldn't keep up with the video in that test. */
        boolean slow;
        boolean corsChecked, corsOk;
    }

    static final class Result {
        boolean ok;
        String error;
        /** Time until the first video bytes arrived (playlist + quality level + first piece), ms. */
        long startMs;
        /** Download speed of the pieces, megabits per second: average, slowest, fastest. */
        double mbps, minMbps, maxMbps;
        /** What the stream needs, megabits per second (0 if unknown). */
        double needMbps;
        /** What its playlist says it needs (BANDWIDTH), 0 if it doesn't say; some servers claim far more (or less). */
        double claimedMbps;
        /** The server answers a request like a Chromecast's (its identity, no page Referer). */
        boolean tvOk;
        /** Why the TV-style request was refused, when only the browser-style one worked. */
        String tvError;
        /** The CORS permission the TV's player got (the Access-Control-Allow-Origin answer; "none" if missing). */
        String cors;
        boolean corsChecked, corsOk;
        /** Piece format: ts, fmp4, aac, mp4, webm, dash; null if unknown. */
        String format;
        /** Encryption (AES-128, SAMPLE-AES…), null if none; why the TV couldn't get the key, if so. */
        String encryption, keyError;
        int width, height, variants;
        double fps;
        String codecs;
        boolean live, refreshChecked, advancing;
        double targetDuration;
        final List<Sample> samples = new ArrayList<>();
        int looks = 1;
        /** What happened on this TV before with this stream's server: played / refused, how often. */
        int tvPlayed, tvFailed;
        /** The TV history above is the server family's (other edge servers of the same site), not this host's. */
        boolean tvFamily;
        /** The same, for this server's streams sent to the TV through the phone. */
        int phonePlayed, phoneFailed;
        boolean phoneFamily;
        /** When the live playlist last changed (System.nanoTime); how long it had stood still at the last check, ms. */
        long changedAt, stillMs;
        /** "Through the phone" is on: a server the TV can't get itself still plays (the phone relays it). */
        boolean relayOn;
        /** Where the video starts inside a disguised piece (0: not disguised, or not found). */
        int payloadAt;
        /** The pieces hide their video deeper than the TV's player looks (e.g. inside a real PNG image). */
        boolean hiddenPieces;
        /** Its "playlist" is its player's own JSON document (the phone turns it into HLS for the TV). */
        boolean jsonPlaylist;
        /**
         * What tests of this same server found in the last minutes, newest first. A test times only a handful of
         * pieces, so one hiccup would swing a verdict made on that test alone: verdicts are made on these too, each
         * counting half as much as the one after it.
         */
        final List<Earlier> earlier = new ArrayList<>();

        /** The TV gets and plays it by itself. */
        boolean direct() { return tvOk && !hiddenPieces && !jsonPlaylist; }

        /** It plays on the TV through the phone ("Through the phone" on): the phone fetches it, and unwraps it. */
        boolean viaPhone() { return ok && relayOn && (hiddenPieces ? payloadAt > 0 : !tvOk || jsonPlaylist); }

        /** What the first video piece really is ("TS", "TS after 8 bytes (disguised as PNG)", "unknown: starts …"). */
        String pieces;
        /** Who signed the stream server's certificate (older TVs don't trust every authority). */
        String issuer;
        // For a second look.
        String mediaUrl;
        Map<String, String> headers;
        long lastSequence = -1;
        String lastUri;
        boolean tvStyle;

        int failures() { int n = 0; for (Sample s : samples) if (!s.ok) n++; return n; }

        int okSamples() { int n = 0; for (Sample s : samples) if (s.ok) n++; return n; }

        /** Speed of the slowest piece (or the only reading, for results made by hand). */
        double slowest() { return okSamples() == 0 ? mbps : minMbps; }

        /** Download speed divided by what the stream needs (0 if unknown). */
        double headroom() { return needMbps > 0 ? mbps / needMbps : 0; }

        /** The slowest piece's speed divided by what the stream needs (0 if unknown). */
        double minHeadroom() { return needMbps > 0 ? slowest() / needMbps : 0; }

        /** How much the pieces' speeds vary: standard deviation / average (0 = perfectly even). */
        double variation() {
            List<Double> v = new ArrayList<>();
            for (Sample s : samples) if (s.ok) v.add(s.mbps);
            if (v.size() < 2) return 0;
            double avg = 0;
            for (double x : v) avg += x;
            avg /= v.size();
            if (avg <= 0) return 0;
            double var = 0;
            for (double x : v) var += (x - avg) * (x - avg);
            return Math.sqrt(var / v.size()) / avg;
        }

        /** The worst piece's download time / play time (below 1 keeps up). 0 if unknown. */
        double worstRealtime() {
            double w = 0;
            for (Sample s : samples) if (s.ok) w = Math.max(w, realtime(s));
            return w;
        }

        /**
         * How long getting piece [s] really takes, ms: waiting for its first byte, then all of it. A piece cut short
         * counts at its full size (from the server, else from the stream's bitrate).
         */
        double pieceMs(Sample s) {
            double ms = s.ms;
            if (!s.complete) {
                if (s.length > 0 && s.bytes > 0) ms = s.ms * (double) s.length / s.bytes;
                else if (needMbps > 0 && s.mbps > 0 && s.segSeconds > 0) ms = Math.max(ms, s.segSeconds * needMbps / s.mbps * 1000);
            }
            return ms + s.ttfbMs;
        }

        /** Piece [s]'s fetch time / play time (below 1 keeps up). 0 if unknown. */
        double realtime(Sample s) { return s.segSeconds > 0 ? pieceMs(s) / 1000.0 / s.segSeconds : 0; }

        /**
         * All measured pieces' fetch time / their play time together (above 1: the TV, fetching one piece after another,
         * falls behind). Speeds averaged piece by piece would let one fast piece hide slow ones. 0 if unknown.
         */
        double keepUpRatio() { return keepUpRatio(false); }

        /** The same, leaving out the single slowest piece when [dropWorst] and at least three were measured. */
        double keepUpRatio(boolean dropWorst) {
            double[] fp = fetchPlay(dropWorst);
            return fp[1] > 0 ? fp[0] / fp[1] : 0;
        }

        /** {fetch time, play time} of the measured pieces together, ms. */
        double[] fetchPlay(boolean dropWorst) {
            double fetch = 0, play = 0, worst = -1, worstPlay = 0;
            int n = 0;
            for (Sample s : samples) {
                if (!s.ok || s.segSeconds <= 0 || s.bytes <= 0) continue;
                double f = pieceMs(s);
                fetch += f;
                play += s.segSeconds * 1000;
                if (f / s.segSeconds > worst) { worst = f / s.segSeconds; worstPlay = s.segSeconds; }
                n++;
            }
            if (dropWorst && n >= 3) { fetch -= worst * worstPlay; play -= worstPlay * 1000; }
            return new double[]{fetch, play};
        }


        /** Pieces that took longer to get than to play (their first byte's wait included). */
        int latePieces() {
            int n = 0;
            for (Sample s : samples) if (s.ok && realtime(s) > 1) n++;
            return n;
        }

        /** The pieces' download time / play time on average (above 1: it can't keep up). 0 if unknown. */
        double averageRealtime() {
            double sum = 0;
            int n = 0;
            for (Sample s : samples) if (s.ok && realtime(s) > 0) { sum += realtime(s); n++; }
            return n == 0 ? 0 : sum / n;
        }

        /**
         * A piece that would trouble a player: it failed, came less than 1.5× as fast as the stream needs, or took
         * longer to get than to play (waiting for its first byte included).
         */
        boolean trouble(Sample s) {
            if (!s.ok) return true;
            double rt = realtime(s);
            if (needMbps > 0) return s.mbps < needMbps * 1.5 || rt > 1;
            return rt > 0 ? rt > 0.67 : s.mbps < 3;
        }

        /** Pieces tried in this test (1 for a result made by hand from a speed alone). */
        int piecesNow() { return samples.isEmpty() ? 1 : samples.size(); }

        /** How many of them were trouble. */
        int troublesNow() {
            if (samples.isEmpty()) return (needMbps > 0 ? mbps < needMbps * 1.5 : mbps < 3) ? 1 : 0;
            int n = 0;
            for (Sample s : samples) if (trouble(s)) n++;
            return n;
        }

        /**
         * The share of pieces that are trouble, estimated from this test and the earlier ones. A handful of pieces
         * proves little, so the estimate starts from "probably fine" and moves with the evidence: no trouble in 5
         * pieces gives 5%, one in 5 gives 15%, one in 15 (three tests) 9%.
         */
        double troubleRate() {
            double t = troublesNow(), n = piecesNow(), w = 1;
            for (Earlier e : earlier) { w *= EARLIER_WEIGHT; t += e.troubles * w; n += e.pieces * w; }
            return (t + 0.5) / (n + 5);
        }

        /** An earlier test counts this much of the one after it. */
        static final double EARLIER_WEIGHT = 0.5;
        /** Steady up to this share of troubled pieces; no steadiness bonus left at NOT_STEADY_RATE. */
        static final double STEADY_RATE = 0.10, NOT_STEADY_RATE = 0.25;

        /** Its pieces arrive without trouble (as far as this test and the earlier ones show), and a live playlist kept moving. */
        boolean steady() { return ok && !stalled() && troubleRate() <= STEADY_RATE + 1e-9; }

        /** 0-300 for the score: all of it while steady, less the more of its pieces are trouble (no cliff at one hiccup). */
        double steadyPoints() {
            if (!ok || stalled()) return 0;
            double left = (NOT_STEADY_RATE - troubleRate()) / (NOT_STEADY_RATE - STEADY_RATE);
            return 300 * Math.max(0, Math.min(1, left));
        }

        /** The TV's player is allowed sometimes and sometimes not: the server's CORS answer changed between tests. */
        boolean corsVaries() {
            if (!corsChecked) return false;
            for (Earlier e : earlier) if (e.corsChecked && e.corsOk != corsOk) return true;
            return false;
        }

        /** This test in a few numbers, to judge the next test of this server with. */
        Earlier snapshot() {
            Earlier e = new Earlier();
            e.pieces = piecesNow();
            e.troubles = troublesNow();
            e.consistency = consistencyNow();
            e.slow = cantKeepUpNow();
            e.corsChecked = corsChecked;
            e.corsOk = corsOk;
            return e;
        }

        /**
         * Even on average it arrives slower than it plays: on the TV (or through the phone) it would keep stopping to
         * load, whatever else is good about it.
         */
        boolean cantKeepUp() {
            if (!ok) return false;
            if (cantKeepUpNow()) return true;
            // It kept up this time, but not in the test before: a server that's too slow every other minute is too
            // slow. It has to keep up twice in a row.
            return !earlier.isEmpty() && earlier.get(0).slow;
        }

        /** The same, going by this test alone. */
        boolean cantKeepUpNow() {
            if (!ok) return false;
            // Slower than it plays overall, and still so without its single worst piece, or with two pieces or
            // more late (one slow answer is a hiccup a player's buffer rides out; a server that's slow throughout,
            // or again and again, isn't).
            double k = keepUpRatio();
            if (k > 0) return k > 1 && (keepUpRatio(true) > 1 || latePieces() >= 2);
            if (needMbps > 0 && mbps > 0) return mbps < needMbps;
            return averageRealtime() > 1;
        }

        /** A live playlist that stopped moving: the TV plays the few pieces it lists, then stops. */
        boolean stalled() { return ok && live && refreshChecked && !advancing; }

        /** How long a stalled playlist had stood still when last checked, seconds (0 if unknown). */
        long stillSeconds() { return stillMs / 1000; }

        /** Notes a check of the live playlist at [at] (System.nanoTime): it [moved] on since the one before, or not. */
        void noteRefresh(boolean moved, long at) {
            if (moved || changedAt == 0) changedAt = at;
            long still = moved ? 0 : (at - changedAt) / 1_000_000;
            // Unchanged for less than its pieces' length (and a half) says nothing yet: a server may refresh it
            // only every piece or so. Stalled only when it stood still clearly longer.
            if (!moved && targetDuration > 0 && still < targetDuration * 1000 * STALL_AFTER_PIECES) return;
            refreshChecked = true;
            advancing = moved;
            stillMs = still;
        }

        /** A live playlist counts as stalled only after standing still this many piece lengths (tests: 0). */
        static volatile double STALL_AFTER_PIECES = 1.5;

        /** The bitrate the pieces really carry: their full size over their play time, the largest seen; 0 if unknown. */
        double piecesMbps() {
            double m = 0;
            for (Sample s : samples) {
                if (!s.ok || s.segSeconds <= 0) continue;
                long size = s.complete ? s.bytes : s.length;
                if (size > 0) m = Math.max(m, size * 8 / 1e6 / s.segSeconds);
            }
            return m;
        }

        /**
         * What the stream needs: what its playlist claims, unless its pieces carry far less or far more (some servers
         * claim five times their real bitrate); then what the pieces carry.
         */
        void settleNeed() {
            double real = piecesMbps();
            if (claimedMbps > 0 && (real <= 0 || claimedMbps <= real * CLAIM_OFF_BY && claimedMbps * CLAIM_OFF_BY >= real)) needMbps = claimedMbps;
            else if (real > 0) needMbps = real;
        }

        /** A playlist's claimed bitrate is set aside when the pieces carry this many times less (or more). */
        static final double CLAIM_OFF_BY = 3;

        /** True if the playlist's claim was set aside for what the pieces carry. */
        boolean claimSetAside() { return claimedMbps > 0 && needMbps > 0 && Math.abs(needMbps - claimedMbps) > 0.05; }

        boolean drm() { return encryption != null && !encryption.equals("NONE") && !encryption.equals("AES-128"); }

        /** The TV can play it: TV-style requests answered, its player allowed (CORS), the key reachable, no DRM. */
        boolean playsOnTv() { return ok && tvOk && !hiddenPieces && !jsonPlaylist && (!corsChecked || corsOk) && keyError == null && !drm(); }

        /** 0-110: picture quality from the resolution (or the bitrate), plus smooth motion (50/60 fps). */
        int qualityPoints() {
            int q;
            if (height >= 2160) q = 100;
            else if (height >= 1440) q = 90;
            else if (height >= 1080) q = 80;
            else if (height >= 720) q = 60;
            else if (height >= 540) q = 45;
            else if (height >= 480) q = 35;
            else if (height >= 360) q = 20;
            else if (height > 0) q = 10;
            else q = bitratePoints(needMbps);
            return q + (fps >= 49 ? 10 : 0);
        }

        /**
         * Picture quality from the bitrate alone, on one smooth scale (no steps: a stream measured at 1.4 Mbps one
         * time and 1.6 the next is the same picture), set to agree with what live streams of each resolution
         * usually carry: about 2 Mbps for 540p, 4-7 for 720p, 10 and more for 1080p.
         */
        static int bitratePoints(double mbps) {
            double[][] at = {{0, 5}, {0.4, 10}, {0.8, 20}, {1.2, 33}, {2, 45}, {4, 55}, {7, 62}, {10, 70}, {16, 80}};
            if (mbps <= 0) return 30; // unknown: neither good nor bad
            for (int i = 1; i < at.length; i++) {
                if (mbps <= at[i][0]) {
                    double f = (mbps - at[i - 1][0]) / (at[i][0] - at[i - 1][0]);
                    return (int) Math.round(at[i - 1][1] + f * (at[i][1] - at[i - 1][1]));
                }
            }
            return 80;
        }

        /** 0-100: how steadily it arrives (slowest piece's margin, even speeds, no failures, live playlist moving). */
        int consistency() {
            if (!ok) return 0;
            double c = consistencyNow(), n = 1, w = 1;
            for (Earlier e : earlier) { w *= EARLIER_WEIGHT; c += e.consistency * w; n += w; }
            return (int) Math.round(c / n);
        }

        /** The same, going by this test alone. */
        int consistencyNow() {
            if (!ok) return 0;
            double margin = needMbps > 0 ? minHeadroom() : worstRealtime() > 0 ? 1 / worstRealtime() : slowest() / 3;
            double c = Math.min(margin / 3.0, 1.0) * 60;            // 3x faster than needed, even at its slowest: full marks
            c += (1 - Math.min(variation(), 1.0)) * 25;              // even speeds
            if (!stalled()) c += 15;                                 // a live stream that keeps going
            c -= failures() * 20;
            return (int) Math.max(0, Math.min(100, Math.round(c)));
        }

        /**
         * Higher is better. Plays on the TV comes first (by itself, then through the phone), then keeping up with the
         * video, a steady stream, steadiness (weighed a little above picture quality), quality, then a quick start. What this TV did with the stream's
         * server before counts too; for one going through the phone, what it did with it through the phone.
         */
        double score() {
            if (!ok) return -1;
            double s = 0;
            if (direct()) s += 1000;
            else if (viaPhone()) s += 600;                      // plays through the phone: after the ones the TV gets itself
            if (direct() && corsVaries()) s += 200;             // its player is allowed only some of the time
            else if (direct() && (!corsChecked || corsOk)) s += 400;
            if (keyError != null || drm()) s -= 600;
            if (cantKeepUp()) s -= 900;                         // it would keep stopping to load: below all that keep up
            if (stalled()) s -= 700;                            // the TV plays the pieces listed, then stops
            s += steadyPoints();                                // all 300 while steady, less with every troubled piece
            s += qualityPoints();
            s += consistency() * STEADINESS_WEIGHT;          // steadiness counts a little more than picture quality
            s -= Math.min(startMs, 10000) / 1000.0 * 5;
            if (viaPhone()) {
                // The TV's own tries failed for the very reason the phone fixes: only its tries through the phone count.
                s += history(phonePlayed, phoneFailed, false);
            } else {
                s += history(tvPlayed, tvFailed, relayOn);    // your TV keeps refusing it: the phone can still relay it
                if (relayOn && tvPlayed == 0 && tvFailed >= 2) s += history(phonePlayed, phoneFailed, false);
            }
            return Math.max(0, s); // anything that played at all stays above what didn't (-1)
        }

        /** Steadiness (0-100) weighs this much against picture quality (0-110): a picture that never stops beats a sharper one. */
        static final double STEADINESS_WEIGHT = 1.25;

        /** What earlier tries add: up to +180 for plays; down to -900 for refusals (-500 if the phone can relay it). */
        private static double history(int played, int failed, boolean relayable) {
            double s = Math.min(played, 3) * 60;
            if (played == 0 && failed >= 2) s -= relayable ? 500 : 900;
            else if (failed > played) s -= 500;
            else s -= failed * 40;
            return s;
        }

        /** The phone relayed this server's streams before, and the TV refused every one at least twice. */
        boolean phoneRefused() { return phonePlayed == 0 && phoneFailed >= 2; }

        /** "720p60", "1080p", or "~3.4 Mbps" when the resolution isn't given. */
        String quality() {
            if (height > 0) return height + "p" + (fps >= 49 ? String.valueOf(Math.round(fps)) : "");
            if (needMbps > 0) return String.format(Locale.US, "~%.1f Mbps", needMbps);
            return "quality unknown";
        }

        String tvLine() {
            if (viaPhone() && phoneRefused()) return "📡✗ your TV refused this server " + phoneFailed + "× even through your phone";
            if (hiddenPieces && viaPhone()) return "📡 plays through your phone (its video is hidden inside images; the phone unwraps it)";
            if (jsonPlaylist && viaPhone()) return "📡 plays through your phone (its playlist is its player's own JSON; the phone turns it into a normal one)";
            if (jsonPlaylist && !hiddenPieces) return "⚠ its playlist is its player's own JSON: the TV can't read it" + (relayOn ? "" : " (📡 Through the phone is off)");
            if (hiddenPieces) return "⚠ video hidden inside images: the TV can't read it" + (relayOn ? " (and the phone couldn't find the video in them)" : "");
            if (!tvOk && relayOn) return "📡 plays through your phone (the server refuses the TV" + (tvError == null ? "" : ": " + tvError) + ")";
            if (!tvOk) return "⚠ browser only (TV refused" + (tvError == null ? "" : ": " + tvError) + ")";
            if (keyError != null) return "⚠ the TV can't get its key (" + keyError + ")";
            if (drm()) return "⚠ protected (" + encryption + "): won't play on the TV";
            if (corsVaries()) return "📺? may not always play on the TV (the server allows its player only some of the time)";
            if (corsChecked && !corsOk) return "📺? may not play on the TV (its player isn't allowed: CORS " + cors + ")";
            if (tvPlayed == 0 && tvFailed >= 2) return "📺✗ your TV refused this server " + tvFailed + "× (never played)"
                    + (!relayOn ? "" : phoneRefused() ? "; through your phone too (" + phoneFailed + "×)" : "; 📡 goes through your phone");
            return "📺 plays on the TV";
        }

        String steadiness() {
            if (cantKeepUp() && !cantKeepUpNow()) return "✗ too slow to keep up in the test before this one (it kept up this time; twice in a row counts)";
            if (cantKeepUp()) {
                if (keepUpRatio() > 0) return String.format(Locale.US, "✗ too slow to keep up (getting its pieces takes %.0f%% of their play time)", keepUpRatio() * 100);
                if (needMbps > 0) return String.format(Locale.US, "✗ too slow to keep up (it arrives at %.1f Mbps on average; it needs %.1f)", mbps, needMbps);
                return String.format(Locale.US, "✗ too slow to keep up (a piece takes %.0f%% of its play time to arrive, on average)", averageRealtime() * 100);
            }
            if (needMbps > 0) {
                double h = minHeadroom();
                return verdict() + " (slowest piece " + times(h) + " what it needs" + hiccups() + ")";
            }
            double rt = worstRealtime();
            if (rt > 0) return verdict() + String.format(Locale.US, " (slowest piece in %.0f%% of its play time", rt * 100) + hiccups() + ")";
            return steady() ? "steady" : failures() > 0 ? "unsteady" : "";
        }

        /** "steady ✓ smooth", or what's wrong in a word or two. */
        private String verdict() {
            if (steady()) return "steady ✓ smooth";
            if (stalled()) return "not steady";
            return failures() > 0 ? "unsteady, may buffer" : "may buffer";
        }

        /** "; 1 of 5 pieces failed", "; trouble with 2 of 15 pieces over 3 tests", or nothing. */
        private String hiccups() {
            int t = troublesNow(), n = piecesNow(), tests = 1;
            for (Earlier e : earlier) { t += e.troubles; n += e.pieces; tests++; }
            if (t == 0) return "";
            if (tests == 1) return failures() > 0 ? "; " + failures() + " of " + n + " pieces failed" : "";
            return "; trouble with " + t + " of " + n + " pieces over " + tests + " tests";
        }

        /** "quality 40 · steadiness 92 (3 tests)": what the score is mostly made of, for the results list. */
        String pointsLine() {
            if (!ok) return "";
            return "quality " + qualityPoints() + " · steadiness " + consistency()
                    + (earlier.isEmpty() ? "" : " (" + (earlier.size() + 1) + " tests)");
        }

        /** "1.3×", or "0.04×" for tiny ratios (so they don't read as zero). */
        static String times(double h) { return String.format(Locale.US, h > 0 && h < 0.1 ? "%.2f×" : "%.1f×", h); }

        /** For the results list: what matters, in a few lines. */
        String summary() {
            if (!ok) return "✗ " + (error == null ? "didn't play" : error);
            StringBuilder b = new StringBuilder(tvLine());
            b.append("\n").append(quality());
            if (needMbps > 0 && height > 0) b.append(String.format(Locale.US, " · %.1f Mbps", needMbps));
            String st = steadiness();
            if (!st.isEmpty()) b.append(" · ").append(st);
            b.append(String.format(Locale.US, "\nstarts in %.1f s · %.1f Mbps", startMs / 1000.0, mbps));
            if (okSamples() > 1) b.append(String.format(Locale.US, " (%.0f–%.0f)", slowest(), maxMbps));
            if (needMbps > 0 && height <= 0) b.append(String.format(Locale.US, " for a %.1f Mbps stream", needMbps));
            if (stalled()) b.append(" · ⚠ live playlist stalled").append(stillSeconds() > 0 ? " (no new piece in " + stillSeconds() + " s)" : "");
            if (viaPhone()) {
                if (phonePlayed > 0 || phoneFailed > 0) b.append(" · through your phone before: ").append(phoneHistory());
            } else {
                if (tvPlayed > 0 || tvFailed > 0) b.append(" · on your TV before: ").append(history());
                if (phoneCounts()) b.append(" · through your phone before: ").append(phoneHistory());
            }
            return b.toString();
        }

        String history() { return counts(tvPlayed, tvFailed, tvFamily); }

        String phoneHistory() { return counts(phonePlayed, phoneFailed, phoneFamily); }

        /** A server the TV keeps refusing by itself goes through the phone: then its tries there count (and show). */
        private boolean phoneCounts() { return relayOn && tvPlayed == 0 && tvFailed >= 2 && (phonePlayed > 0 || phoneFailed > 0); }

        static String counts(int played, int failed, boolean family) {
            return (played > 0 ? "played " + played + "×" : "") + (played > 0 && failed > 0 ? ", " : "")
                    + (failed > 0 ? "refused " + failed + "×" : "") + (family ? " (same site's servers)" : "");
        }

        /** Everything measured, for the log. */
        String details() {
            if (!ok) return "✗ " + (error == null ? "didn't play" : error);
            StringBuilder b = new StringBuilder(tvLine());
            if (corsChecked) b.append(" · CORS ").append(cors);
            b.append(" · ").append(quality());
            if (codecs != null) b.append(" ").append(codecs);
            if (variants > 0) b.append(" · ").append(variants).append(" quality level").append(variants == 1 ? "" : "s");
            if (pieces != null) b.append(" · pieces ").append(pieces);
            else if (format != null) b.append(" · ").append(format);
            if (issuer != null) b.append(" · certificate by ").append(issuer);
            if (encryption != null) b.append(" · ").append(encryption).append(keyError == null ? " key ok" : " key: " + keyError);
            if (live) {
                b.append(String.format(Locale.US, " · live, %.0f s pieces", targetDuration));
                if (refreshChecked) b.append(advancing ? ", playlist moving" : ", playlist STALLED")
                        .append(!advancing && stillSeconds() > 0 ? " (unchanged for " + stillSeconds() + " s)" : "");
            } else if (format != null && !format.equals("mp4") && !format.equals("webm")) {
                b.append(" · on demand");
            }
            b.append(String.format(Locale.US, " · starts %.1f s", startMs / 1000.0));
            b.append(String.format(Locale.US, " · speed %.1f/%.1f/%.1f Mbps (slowest/avg/fastest) over %d piece%s in %d look%s, ±%.0f%%",
                    slowest(), mbps, maxMbps, okSamples(), okSamples() == 1 ? "" : "s", looks, looks == 1 ? "" : "s", variation() * 100));
            long ttfbMax = 0;
            for (Sample s : samples) if (s.ok) ttfbMax = Math.max(ttfbMax, s.ttfbMs);
            b.append(" · first byte ≤").append(ttfbMax).append(" ms");
            if (failures() > 0) b.append(" · ").append(failures()).append(" piece").append(failures() == 1 ? "" : "s").append(" failed");
            if (needMbps > 0) {
                b.append(String.format(Locale.US, " · needs %.1f Mbps", needMbps));
                if (claimSetAside()) b.append(String.format(Locale.US, " (what its pieces carry; its playlist claims %.1f)", claimedMbps));
                b.append(", slowest ").append(times(minHeadroom()));
            }
            if (worstRealtime() > 0) b.append(String.format(Locale.US, " · worst piece %.0f%% of play time", worstRealtime() * 100));
            if (keepUpRatio() > 0) b.append(String.format(Locale.US, " · fetching takes %.0f%% of play time", keepUpRatio() * 100));
            if (cantKeepUp()) b.append(" · ✗ can't keep up");
            b.append(steady() ? " · steady" : " · not steady");
            b.append(String.format(Locale.US, " · trouble with %d of %d pieces", troublesNow(), piecesNow()));
            if (!earlier.isEmpty()) {
                int t = 0, n = 0;
                for (Earlier e : earlier) { t += e.troubles; n += e.pieces; }
                b.append(String.format(Locale.US, " (and %d of %d in %d earlier test%s; about %.0f%% of pieces)", t, n, earlier.size(),
                        earlier.size() == 1 ? "" : "s", troubleRate() * 100));
                if (cantKeepUp() && !cantKeepUpNow()) b.append(" · couldn't keep up in the test before");
                if (corsVaries()) b.append(" · CORS answer changes between tests");
            }
            if (viaPhone()) {
                if (phonePlayed > 0 || phoneFailed > 0) b.append(" · through the phone before: ").append(phoneHistory());
                if (tvPlayed > 0 || tvFailed > 0) b.append(" · sent straight to the TV before: ").append(history()).append(" (not counted: the phone fixes that)");
            } else {
                if (tvPlayed > 0 || tvFailed > 0) b.append(" · TV before: ").append(history());
                if (phoneCounts()) b.append(" · through the phone before: ").append(phoneHistory());
            }
            b.append(String.format(Locale.US, " · quality %d, steadiness %d%s, score %.0f", qualityPoints(), consistency(),
                    earlier.isEmpty() ? "" : " (this test " + consistencyNow() + ")", score()));
            return b.toString();
        }

        /** Recomputes the speed figures from the pieces. */
        void stats() {
            double sum = 0, min = Double.MAX_VALUE, max = 0;
            int n = 0;
            for (Sample s : samples) {
                if (!s.ok) continue;
                sum += s.mbps;
                min = Math.min(min, s.mbps);
                max = Math.max(max, s.mbps);
                n++;
            }
            if (n > 0) { mbps = sum / n; minMbps = min; maxMbps = max; }
        }

        void noteCors(Fetched f) {
            String a = f.acao;
            boolean good = a != null && (a.trim().equals("*") || a.trim().equalsIgnoreCase(TV_ORIGIN));
            if (!corsChecked) { corsChecked = true; corsOk = good; cors = a == null ? "none" : a.trim(); }
            else if (!good) { corsOk = false; cors = a == null ? "none" : a.trim(); }
        }
    }

    static final class Fetched {
        byte[] body;
        long firstByteMs, totalMs, length = -1;
        boolean complete;
        String finalUrl, acao, contentType, issuer;
    }

    /**
     * What a Chromecast sends: its own identity and the Origin of its media player, no Referer from the site's page
     * (the TV's own player fetches the video). Servers that need the page's headers refuse the TV.
     */
    static Map<String, String> tvHeaders() {
        Map<String, String> m = new java.util.HashMap<>();
        m.put("User-Agent", "Mozilla/5.0 (X11; Linux aarch64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/114.0.0.0 Safari/537.36 CrKey/1.56.500000");
        m.put("Accept", "*/*");
        m.put("Origin", TV_ORIGIN);
        return m;
    }

    // ------------------------------------------------------------------ measuring

    /**
     * Measures [url] as the TV would ask for it; if the server refuses that, as the page's player asked for it
     * ([browserHeaders], the request headers the page really sent), so you know it works only in the browser.
     */
    static Result measureForTv(String url, Map<String, String> browserHeaders) {
        Result tv = measure(url, tvHeaders(), true);
        if (tv.ok) { tv.tvOk = true; return tv; }
        if (browserHeaders == null || browserHeaders.isEmpty()) return tv;
        Result br = measure(url, browserHeaders, false);
        if (!br.ok) return tv.error != null && tv.error.equals(br.error) ? tv : br;
        br.tvOk = false;
        br.tvError = tv.error;
        return br;
    }

    /** Tests [url] (HLS, DASH or a plain video file), sending [headers]. Blocking. */
    static Result measure(String url, Map<String, String> headers) { return measure(url, headers, false); }

    static Result measure(String url, Map<String, String> headers, boolean tvStyle) {
        Result r = new Result();
        r.headers = headers;
        r.tvStyle = tvStyle;
        long t0 = System.nanoTime();
        try {
            if (!secure(url)) throw new IOException("not a secure (https) address");
            Fetched f = fetch(url, headers, MAX_PLAYLIST, false);
            r.issuer = f.issuer;
            String text = text(f.body);
            String json = JsonPlaylist.toM3u8(text, f.finalUrl == null ? url : f.finalUrl);
            if (json != null) { text = json; r.jsonPlaylist = true; }
            if (text.startsWith("#EXTM3U")) {
                if (tvStyle) r.noteCors(f);
                String mediaUrl = url;
                List<Variant> vs = variants(text, url);
                if (!vs.isEmpty()) {
                    Variant v = best(vs);
                    r.variants = vs.size();
                    r.claimedMbps = v.bandwidth / 1e6;
                    r.needMbps = r.claimedMbps;
                    r.width = v.width;
                    r.height = v.height;
                    r.fps = v.fps;
                    r.codecs = v.codecs;
                    f = fetch(v.url, headers, MAX_PLAYLIST, false);
                    if (tvStyle) r.noteCors(f);
                    text = text(f.body);
                    mediaUrl = v.url;
                }
                r.mediaUrl = mediaUrl;
                Media m = media(text, mediaUrl);
                long mediaAt = System.nanoTime();
                r.changedAt = mediaAt;
                if (m.segments.isEmpty()) throw new IOException("empty playlist");
                r.live = !m.ended;
                r.targetDuration = m.targetDuration;
                r.encryption = m.keyMethod;
                r.lastSequence = m.mediaSequence;
                r.lastUri = m.segments.get(m.segments.size() - 1).url;
                if (m.mapUri != null) r.format = "fmp4";
                if ("AES-128".equals(m.keyMethod) && m.keyUri != null) {
                    try {
                        Fetched k = fetch(m.keyUri, headers, 4096, false);
                        if (tvStyle) r.noteCors(k);
                        if (k.body.length != 16) r.keyError = "odd key (" + k.body.length + " bytes)";
                    } catch (IOException e) {
                        r.keyError = why(e);
                    }
                }
                List<Segment> pick = pickSegments(m, SAMPLES);
                long before = (System.nanoTime() - t0) / 1_000_000;
                for (Segment s : pick) {
                    if ((System.nanoTime() - t0) / 1_000_000 > BUDGET_MS) break;
                    Sample sm = sample(s, headers, r);
                    if (sm.ok && r.okSamples() == 0) r.startMs = before + sm.ttfbMs;
                    r.samples.add(sm);
                    before = (System.nanoTime() - t0) / 1_000_000;
                }
                if (r.okSamples() == 0) {
                    Sample first = r.samples.isEmpty() ? null : r.samples.get(0);
                    throw new IOException(first == null || first.error == null ? "no video data" : first.error);
                }
                r.stats();
                // What the pieces really carry (a piece cut short: its full size from the server) checks the playlist's claim.
                r.settleNeed();
                if (r.live) refresh(r, mediaAt);
                r.ok = true;
            } else if (text.contains("<MPD")) {
                r.format = "dash";
                if (tvStyle) r.noteCors(f);
                r.startMs = f.firstByteMs;
                r.ok = true;
            } else {
                // A plain video file: its first few MB, timed.
                Segment s = new Segment();
                s.url = url;
                Sample sm = sample(s, headers, r);
                r.samples.add(sm);
                if (!sm.ok) throw new IOException(sm.error == null ? "no video data" : sm.error);
                if (r.format == null || r.format.equals("fmp4")) r.format = "mp4";
                r.startMs = sm.ttfbMs;
                r.corsChecked = false; // plain files play without CORS
                r.stats();
                r.ok = true;
            }
        } catch (IOException | RuntimeException e) {
            r.ok = false;
            r.error = why(e);
        }
        return r;
    }

    /** A second look a little later: the newest pieces again, and whether the live playlist kept moving. */
    static void lookAgain(Result r) {
        if (!r.ok || r.mediaUrl == null || r.headers == null) return;
        try {
            long t0 = System.nanoTime();
            Fetched f = fetch(r.mediaUrl, r.headers, MAX_PLAYLIST, false);
            if (r.tvStyle) r.noteCors(f);
            Media m = media(asHls(f, r.mediaUrl), r.mediaUrl);
            if (m.segments.isEmpty()) throw new IOException("playlist emptied");
            if (r.live && r.lastSequence >= 0) {
                String last = m.segments.get(m.segments.size() - 1).url;
                boolean moved = m.mediaSequence > r.lastSequence || r.lastUri != null && !last.equals(r.lastUri);
                // The newest check decides: a playlist slow to refresh at first that moved since is alive; one that
                // hasn't changed since the last check has stalled.
                r.noteRefresh(moved, t0);
                r.lastSequence = m.mediaSequence;
                r.lastUri = last;
            }
            for (Segment s : pickSegments(m, 2)) {
                if ((System.nanoTime() - t0) / 1_000_000 > BUDGET_MS) break;
                r.samples.add(sample(s, r.headers, r));
            }
            r.looks++;
            r.stats();
            r.settleNeed();
        } catch (IOException | RuntimeException e) {
            Sample bad = new Sample();
            bad.error = "second look: " + why(e);
            r.samples.add(bad);
            r.looks++;
        }
    }

    /** Waits about one piece's length after the first playlist, then checks a live playlist moved on. */
    private static void refresh(Result r, long mediaAt) {
        long wait = (long) Math.max(REFRESH_MIN_MS, Math.min(REFRESH_MAX_MS, r.targetDuration * 1000));
        long left = wait - (System.nanoTime() - mediaAt) / 1_000_000;
        try {
            if (left > 0) Thread.sleep(left);
            Fetched f = fetch(r.mediaUrl, r.headers, MAX_PLAYLIST, false);
            if (r.tvStyle) r.noteCors(f);
            Media m = media(asHls(f, r.mediaUrl), r.mediaUrl);
            if (m.segments.isEmpty()) return;
            String last = m.segments.get(m.segments.size() - 1).url;
            r.noteRefresh(m.mediaSequence > r.lastSequence || r.lastUri != null && !last.equals(r.lastUri), System.nanoTime());
            r.lastSequence = m.mediaSequence;
            r.lastUri = last;
        } catch (IOException | RuntimeException | InterruptedException ignored) {
        }
    }

    private static Sample sample(Segment s, Map<String, String> headers, Result r) {
        Sample sm = new Sample();
        sm.segSeconds = s.seconds;
        try {
            Fetched f = fetch(s.url, headers, MAX_SEGMENT, true);
            if (r.tvStyle) r.noteCors(f);
            sm.bytes = f.body.length;
            sm.length = f.length;
            sm.complete = f.complete;
            sm.ttfbMs = f.firstByteMs;
            sm.ms = Math.max(1, f.totalMs - f.firstByteMs);
            if (sm.bytes == 0) throw new IOException("empty piece");
            sm.mbps = sm.bytes * 8 / 1e6 / Math.max(0.05, sm.ms / 1000.0);
            if (r.pieces == null) {
                r.pieces = describePiece(f.body, f.contentType);
                int[] d = disguiseOf(f.body, f.complete);
                r.payloadAt = d[0];
                r.hiddenPieces = d[1] == 1 && r.encryption == null;
                if (r.format == null && d[0] > 0) r.format = formatAt(f.body, d[0]);
            }
            if (r.format == null) r.format = sniffFormat(f.body);
            sm.ok = true;
        } catch (IOException | RuntimeException e) {
            sm.error = why(e);
        }
        return sm;
    }

    /** A fetched playlist's text, as HLS (a JSON playlist turned into one). */
    static String asHls(Fetched f, String url) {
        String t = text(f.body);
        String j = JsonPlaylist.toM3u8(t, url);
        return j != null ? j : t;
    }

    static String why(Throwable e) {
        String m = e.getMessage();
        return e instanceof java.net.SocketTimeoutException ? "timed out"
                : m != null && m.startsWith("HTTP ") ? "server said " + m.substring(5) : m == null ? "failed" : m;
    }

    static String text(byte[] b) {
        String s = new String(b, StandardCharsets.UTF_8);
        if (s.startsWith("\uFEFF")) s = s.substring(1);
        return s.trim();
    }

    /** The organization (or name) that signed [c]'s server certificate chain at the top, or null. */
    static String issuer(HttpURLConnection c) {
        if (!(c instanceof javax.net.ssl.HttpsURLConnection)) return null;
        try {
            java.security.cert.Certificate[] cs = ((javax.net.ssl.HttpsURLConnection) c).getServerCertificates();
            if (cs == null || cs.length == 0 || !(cs[cs.length - 1] instanceof java.security.cert.X509Certificate)) return null;
            return dnPart(((java.security.cert.X509Certificate) cs[cs.length - 1]).getIssuerX500Principal().getName());
        } catch (Exception e) {
            return null;
        }
    }

    /** "CN=R11,O=Let's Encrypt,C=US" → "Let's Encrypt" (O, else CN). */
    static String dnPart(String dn) {
        if (dn == null) return null;
        String o = null, cn = null;
        for (String part : dn.split(",(?=[A-Za-z]+=)")) {
            String p = part.trim();
            if (p.startsWith("O=")) o = p.substring(2);
            else if (p.startsWith("CN=")) cn = p.substring(3);
        }
        String r = o != null ? o : cn;
        return r == null ? null : r.replace("\\", "");
    }

    /** Where a TS stream really starts in [b] (its first 3 packets line up), or -1. Looks at the first 2 KB. */
    static int tsStart(byte[] b) { return tsStart(b, 0, 2048, 3); }

    /** The first offset in [from, from+span) where [packets] TS packets in a row line up, or -1. */
    static int tsStart(byte[] b, int from, int span, int packets) {
        if (b == null) return -1;
        int last = (packets - 1) * 188;
        for (int i = Math.max(0, from); i + last < b.length && i < from + span; i++) {
            if ((b[i] & 0xFF) != 0x47) continue;
            boolean all = true;
            for (int k = 1; k < packets && all; k++) all = (b[i + k * 188] & 0xFF) == 0x47;
            if (all) return i;
        }
        return -1;
    }

    /** "PNG", "WEBP", "JPEG", "GIF", "BMP", "a web page" if [b] starts like one; else null. */
    static String imageKind(byte[] b) {
        if (b == null || b.length < 12) return null;
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "PNG";
        if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "WEBP";
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return "JPEG";
        if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8') return "GIF";
        if (b[0] == 'B' && b[1] == 'M') return "BMP";
        if (b[0] == '<') return "a web page";
        return null;
    }

    static final int NEED_MORE = -1;
    /** A disguise longer than this is more than the TV's player copes with (it finds video behind a few bytes). */
    static final int TV_COPES_WITH = 1024;

    private static String formatAt(byte[] b, int at) {
        byte[] px = pixelVideo(b);
        if (px != null) return sniffFormat(px);
        if (at < 0 || at >= b.length) return null;
        return sniffFormat(java.util.Arrays.copyOfRange(b, at, Math.min(b.length, at + 600)));
    }

    /** Video right at [end] (or a TS stream within the next 4 KB): its offset; else -1. */
    private static int locate(byte[] b, int end) {
        if (formatAt(b, end) != null) return end;
        // Image sizes in these disguises aren't always exact: look a little before the end too.
        int from = Math.max(0, end - 256);
        return tsStart(b, from, 4096 + (end - from), 3);
    }

    /**
     * Where the real video starts in a piece's bytes [b]: 0 if it starts right away (or nothing is hidden / found),
     * the offset if it sits behind a disguise (a real PNG or WebP image in front, or other bytes before a TS
     * stream), or NEED_MORE if [b] ends inside the disguise and isn't [complete].
     */
    static int payloadStart(byte[] b, boolean complete) {
        if (b == null || b.length < 12 || sniffFormat(b) != null) return 0;
        String kind = imageKind(b);
        if ("PNG".equals(kind)) {
            // A PNG is a row of chunks (length, type, data, checksum) ending with IEND: the video comes after.
            long off = 8;
            while (true) {
                if (off + 8 > b.length) {
                    // The chunks run past what we have: either a fake PNG (lengths that don't add up) or more is
                    // needed. Video that already lines up in what we have settles it.
                    int ts = tsStart(b, 0, b.length, 4);
                    if (ts > 0) return ts;
                    if (!complete) return NEED_MORE;
                    break;
                }
                int i = (int) off;
                long len = (b[i] & 0xFFL) << 24 | (b[i + 1] & 0xFFL) << 16 | (b[i + 2] & 0xFFL) << 8 | (b[i + 3] & 0xFFL);
                boolean iend = b[i + 4] == 'I' && b[i + 5] == 'E' && b[i + 6] == 'N' && b[i + 7] == 'D';
                off += 12 + len;
                if (iend) {
                    if (off + 4 > b.length) { if (!complete) return NEED_MORE; break; }
                    int at = locate(b, (int) off);
                    if (at > 0) return at;
                    break;
                }
                if (len > 64L * 1024 * 1024) break; // not really a PNG
            }
        } else if ("WEBP".equals(kind)) {
            long size = (b[4] & 0xFFL) | (b[5] & 0xFFL) << 8 | (b[6] & 0xFFL) << 16 | (b[7] & 0xFFL) << 24;
            long end = 8 + size + (size & 1);
            if (end + 4 <= b.length) {
                int at = locate(b, (int) end);
                if (at > 0) return at;
            } else if (!complete && end < 8L * 1024 * 1024 && tsStart(b, 0, b.length, 4) < 0) {
                return NEED_MORE;
            }
        }
        // Anything else in front: the first place where TS packets line up.
        int ts = tsStart(b, 0, b.length, 4);
        if (ts <= 0) ts = tsStart(b, 0, 2048, 3); // a short piece
        if (ts > 0) return ts;
        if (!complete && kind != null) return NEED_MORE;
        return 0;
    }

    /** What a video piece really is, for the log: "TS", "fMP4", "TS after 70 bytes (disguised as PNG)", or its first bytes. */
    static String describePiece(byte[] b, String contentType) {
        String f = sniffFormat(b);
        if (f != null) return f.equals("fmp4") ? "fMP4" : f.toUpperCase(Locale.ROOT);
        String looks = imageKind(b);
        byte[] px = pixelVideo(b);
        if (px != null) {
            String pf = sniffFormat(px);
            return (pf == null || pf.equals("ts") ? "TS" : pf.toUpperCase(Locale.ROOT)) + " in the pixels of a PNG picture ("
                    + px.length / 1024 + " KB of video in " + b.length / 1024 + " KB)"
                    + (contentType == null || contentType.isEmpty() ? "" : ", served as " + contentType);
        }
        int at = payloadStart(b, true);
        String type = contentType == null || contentType.isEmpty() ? "" : ", served as " + contentType;
        if (at > 0) {
            String pf = formatAt(b, at);
            return (pf == null || pf.equals("ts") ? "TS" : pf.equals("fmp4") ? "fMP4" : pf.toUpperCase(Locale.ROOT)) + " after " + at + " bytes"
                    + (looks != null ? " (disguised as " + looks + ")" : "") + type;
        }
        return "unknown" + (looks != null ? " (" + looks + ")" : "") + ": starts " + StreamSniff.hex(b, 8) + type
                + (b != null && b.length < 65536 ? " (only " + b.length + " bytes looked at)" : "");
    }

    /**
     * What a piece's disguise means for the TV: {payloadAt, hidden}. Hidden: the video sits deeper than the TV's
     * player looks, or the piece looks like an image and no video was found in it.
     */
    static int[] disguiseOf(byte[] b, boolean complete) {
        if (b == null || sniffFormat(b) != null) return new int[]{0, 0};
        // The video is the picture's pixels: only decoding the whole picture gets it (the phone does that).
        if (complete && pixelVideo(b) != null) return new int[]{b.length, 1};
        int at = payloadStart(b, complete);
        boolean hidden = at >= TV_COPES_WITH || at <= 0 && imageKind(b) != null;
        return new int[]{Math.max(at, 0), hidden ? 1 : 0};
    }

    /** The video a whole PNG piece carries in its pixels (PngVideo), or null; the last answer is kept. */
    static byte[] pixelVideo(byte[] b) {
        if (b == null || !"PNG".equals(imageKind(b))) return null;
        synchronized (PIXELS) {
            if (PIXELS[0] == b) return (byte[]) PIXELS[1];
        }
        byte[] v = PngVideo.decode(b, null);
        synchronized (PIXELS) { PIXELS[0] = b; PIXELS[1] = v; }
        return v;
    }

    private static final Object[] PIXELS = new Object[2];

    /** What the first bytes of a piece say it is: ts, fmp4, aac (packed audio), webm; else null. */
    static String sniffFormat(byte[] b) {
        if (b == null || b.length < 4) return null;
        if ((b[0] & 0xFF) == 0x47 && (b.length < 189 || (b[188] & 0xFF) == 0x47)) return "ts";
        if (b.length >= 8) {
            String box = new String(b, 4, 4, StandardCharsets.ISO_8859_1);
            if (box.equals("ftyp") || box.equals("styp") || box.equals("moof") || box.equals("sidx")
                    || box.equals("emsg") || box.equals("prft")) return "fmp4";
        }
        if (b[0] == 'I' && b[1] == 'D' && b[2] == '3') return "aac";
        if ((b[0] & 0xFF) == 0xFF && ((b[1] & 0xF6) == 0xF0)) return "aac";
        if ((b[0] & 0xFF) == 0x1A && (b[1] & 0xFF) == 0x45 && (b[2] & 0xFF) == 0xDF && (b[3] & 0xFF) == 0xA3) return "webm";
        return null;
    }

    // ------------------------------------------------------------------ quick check before casting

    /** What a quick TV-style look found out about a stream. */
    static final class Info {
        /** Why the TV is refused ("server said 403"), or null. */
        String refused;
        String cors, format, pieces, issuer;
        boolean corsChecked, corsOk, live;
        /** The pieces hide their video deeper than the TV's player looks; where it starts (0 if not found). */
        boolean hidden;
        int payloadAt;
        /** Its playlist is its player's own JSON: the TV can't read it (the phone turns it into HLS). */
        boolean json;
    }

    private static final Map<String, Info> INFO = new ConcurrentHashMap<>();

    /**
     * Quick check before sending a stream to the TV (blocking, a few seconds at most): can a TV-style request get it,
     * is the TV's player allowed (CORS), and what format its pieces are (the TV must be told fMP4).
     */
    static Info inspect(String url) {
        Info cached = url == null ? null : INFO.get(url);
        if (cached != null) return cached;
        Info in = new Info();
        if (!secure(url)) return in;
        Result tmp = new Result();
        try {
            Fetched f = fetch(url, tvHeaders(), MAX_PLAYLIST, false);
            in.issuer = f.issuer;
            String text = text(f.body);
            String json = JsonPlaylist.toM3u8(text, url);
            if (json != null) { text = json; in.json = true; }
            if (text.startsWith("#EXTM3U")) {
                tmp.noteCors(f);
                String mediaUrl = url;
                List<Variant> vs = variants(text, url);
                if (!vs.isEmpty()) {
                    Variant v = best(vs);
                    f = fetch(v.url, tvHeaders(), MAX_PLAYLIST, false);
                    tmp.noteCors(f);
                    text = text(f.body);
                    mediaUrl = v.url;
                }
                Media m = media(text, mediaUrl);
                in.live = !m.ended;
                if (m.mapUri != null) in.format = "fmp4";
                if (!m.segments.isEmpty()) {
                    List<Segment> one = pickSegments(m, 1);
                    try {
                        Fetched seg = fetch(one.get(0).url, tvHeaders(), 4096, true);
                        // Not plain video: look deeper (a real image in front can be many KB).
                        if (sniffFormat(seg.body) == null && !seg.complete) seg = fetch(one.get(0).url, tvHeaders(), INSPECT_DEEP, true);
                        // A picture whose pixels may be the video: decoding needs all of it.
                        if (!seg.complete && "PNG".equals(imageKind(seg.body))) seg = fetch(one.get(0).url, tvHeaders(), MAX_SEGMENT, true);
                        tmp.noteCors(seg);
                        int[] d = disguiseOf(seg.body, seg.complete);
                        in.payloadAt = d[0];
                        in.hidden = d[1] == 1 && m.keyMethod == null;
                        if (in.format == null && d[0] > 0) in.format = formatAt(seg.body, d[0]);
                        if (in.format == null) in.format = sniffFormat(seg.body);
                        if (in.format == null && m.keyMethod == null && tsStart(seg.body, 0, seg.body.length, 4) >= 0) in.format = "ts";
                        in.pieces = describePiece(seg.body, seg.contentType);
                        if (seg.issuer != null && !seg.issuer.equals(in.issuer)) in.issuer = in.issuer + " / pieces: " + seg.issuer;
                    } catch (IOException e) {
                        String w = why(e);
                        in.pieces = "couldn't fetch (" + w + ")";
                        if (w.startsWith("server said 4")) in.refused = w + " (video pieces)";
                    }
                }
                in.corsChecked = tmp.corsChecked;
                in.corsOk = tmp.corsOk;
                in.cors = tmp.cors;
            } else if (f.body.length > 0 && !text.contains("<MPD")) {
                in.format = sniffFormat(f.body);
            }
        } catch (IOException e) {
            String w = why(e);
            if (w.startsWith("server said 4")) in.refused = w;
        } catch (RuntimeException ignored) {
        }
        if (INFO.size() > 60) INFO.clear();
        INFO.put(url, in);
        TvLog.i("tvcheck", TvLog.url(url) + ": " + (in.refused != null ? "refused (" + in.refused + ")" : "ok")
                + " · format " + (in.format == null ? "?" : in.format)
                + (in.pieces == null ? "" : " · pieces " + in.pieces)
                + (in.hidden ? " · hidden too deep for the TV" : "")
                + (in.issuer == null ? "" : " · certificate by " + in.issuer)
                + (in.corsChecked ? " · CORS " + in.cors + (in.corsOk ? "" : " (the TV's player may be refused)") : ""));
        return in;
    }

    /** The format the TV should be told for [url]'s pieces, once inspect() ran: "fmp4", "aac", "ts", or null. */
    static String segmentFormat(String url) {
        String relayed = TvRelay.original(url);
        if (relayed != null) url = relayed; // through the phone: the pieces are the stream's own (disguise removed)
        Info in = url == null ? null : INFO.get(url);
        return in == null ? null : in.format;
    }

    static final int INSPECT_DEEP = 768 * 1024;

    /** What inspect() found for [url], if it ran; else null. */
    static Info info(String url) { return url == null ? null : INFO.get(url); }

    static boolean inspected(String url) { return url != null && INFO.containsKey(url); }

    /** For tests. */
    static void forget() { INFO.clear(); }

    /**
     * Quick check before sending a video to the TV: can a TV-style request get it? Null if yes (or if it can't tell,
     * e.g. no network), else why not ("server said 403").
     */
    static String tvRefuses(String url) {
        if (!secure(url)) return null;
        return inspect(url).refused;
    }

    // ------------------------------------------------------------------ playlists

    static final class Variant {
        String url, codecs;
        long bandwidth;
        int width, height;
        double fps;
    }

    static final class Segment { String url; double seconds; }

    static final class Media {
        final List<Segment> segments = new ArrayList<>();
        double targetDuration;
        long mediaSequence;
        boolean ended;
        String mapUri, keyMethod, keyUri;
    }

    private static final java.util.regex.Pattern ATTR = java.util.regex.Pattern.compile("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)");

    static Map<String, String> attrs(String line) {
        Map<String, String> m = new java.util.HashMap<>();
        int c = line.indexOf(':');
        if (c < 0) return m;
        java.util.regex.Matcher x = ATTR.matcher(line.substring(c + 1));
        while (x.find()) {
            String v = x.group(2);
            if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length() - 1);
            m.put(x.group(1), v);
        }
        return m;
    }

    /** A master playlist's quality levels (empty for a media playlist). */
    static List<Variant> variants(String m3u8, String base) {
        List<Variant> out = new ArrayList<>();
        String[] lines = m3u8.split("\r?\n");
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i].trim();
            if (!l.startsWith("#EXT-X-STREAM-INF")) continue;
            Map<String, String> a = attrs(l);
            Variant v = new Variant();
            try { v.bandwidth = Long.parseLong(a.containsKey("BANDWIDTH") ? a.get("BANDWIDTH").trim() : "0"); } catch (NumberFormatException e) { v.bandwidth = 0; }
            String res = a.get("RESOLUTION");
            if (res != null && res.contains("x")) {
                try {
                    v.width = Integer.parseInt(res.substring(0, res.indexOf('x')).trim());
                    v.height = Integer.parseInt(res.substring(res.indexOf('x') + 1).trim());
                } catch (NumberFormatException ignored) {}
            }
            try { if (a.containsKey("FRAME-RATE")) v.fps = Double.parseDouble(a.get("FRAME-RATE").trim()); } catch (NumberFormatException ignored) {}
            v.codecs = a.get("CODECS");
            for (int j = i + 1; j < lines.length; j++) {
                String u = lines[j].trim();
                if (u.isEmpty() || u.startsWith("#")) continue;
                v.url = resolve(base, u);
                break;
            }
            if (v.url != null) out.add(v);
        }
        return out;
    }

    /** The best quality level: the highest bitrate. */
    static Variant best(List<Variant> vs) {
        Variant best = null;
        for (Variant v : vs) if (best == null || v.bandwidth > best.bandwidth) best = v;
        return best;
    }

    /** The highest-bandwidth variant of a master playlist, or null if this is already a media playlist. */
    static Variant bestVariant(String m3u8, String base) {
        List<Variant> vs = variants(m3u8, base);
        return vs.isEmpty() ? null : best(vs);
    }

    static Media media(String m3u8, String base) {
        Media m = new Media();
        double dur = 0;
        for (String raw : m3u8.split("\r?\n")) {
            String l = raw.trim();
            if (l.startsWith("#EXTINF:")) {
                try { dur = Double.parseDouble(l.substring(8).split(",")[0].trim()); } catch (NumberFormatException e) { dur = 0; }
            } else if (l.startsWith("#EXT-X-TARGETDURATION:")) {
                try { m.targetDuration = Double.parseDouble(l.substring(22).trim()); } catch (NumberFormatException ignored) {}
            } else if (l.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                try { m.mediaSequence = Long.parseLong(l.substring(22).trim()); } catch (NumberFormatException ignored) {}
            } else if (l.startsWith("#EXT-X-ENDLIST")) {
                m.ended = true;
            } else if (l.startsWith("#EXT-X-MAP")) {
                String u = attrs(l).get("URI");
                if (u != null) m.mapUri = resolve(base, u);
            } else if (l.startsWith("#EXT-X-KEY")) {
                Map<String, String> a = attrs(l);
                m.keyMethod = a.get("METHOD");
                if ("NONE".equals(m.keyMethod)) m.keyMethod = null;
                m.keyUri = a.get("URI") == null ? null : resolve(base, a.get("URI"));
            } else if (!l.isEmpty() && !l.startsWith("#")) {
                Segment s = new Segment();
                s.url = resolve(base, l);
                s.seconds = dur;
                m.segments.add(s);
                dur = 0;
            }
        }
        if (m.targetDuration <= 0) for (Segment s : m.segments) m.targetDuration = Math.max(m.targetDuration, s.seconds);
        return m;
    }

    /**
     * The pieces to time: for live streams the newest ones (a little back from the very end, which may still be
     * arriving at the server), the first ones otherwise.
     */
    static List<Segment> pickSegments(Media m, int n) {
        List<Segment> s = m.segments;
        if (s.isEmpty()) return new ArrayList<>();
        if (m.ended) return new ArrayList<>(s.subList(0, Math.min(n, s.size())));
        int end = Math.max(1, s.size() - 1);           // leave the very newest piece out
        int start = Math.max(0, end - n);
        return new ArrayList<>(s.subList(start, end));
    }

    /** A recent segment for live streams (a few from the end, surely available), the first one otherwise. */
    static Segment pickSegment(String m3u8, String base) {
        Media m = media(m3u8, base);
        if (m.segments.isEmpty()) return null;
        return m.ended ? m.segments.get(0) : m.segments.get(Math.max(0, m.segments.size() - 3));
    }

    static String resolve(String base, String ref) {
        try { return URI.create(base).resolve(ref.replace(" ", "%20")).toString(); } catch (RuntimeException e) { return ref; }
    }

    static Fetched fetch(String url, Map<String, String> headers, int max, boolean binary) throws IOException {
        if (!secure(url)) throw new IOException("not a secure (https) address");
        long t0 = System.nanoTime();
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(CONNECT_MS);
            c.setReadTimeout(READ_MS);
            c.setInstanceFollowRedirects(true); // same-protocol only (https stays https)
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
            int code = c.getResponseCode();
            if (code / 100 != 2) throw new IOException("HTTP " + code);
            Fetched f = new Fetched();
            f.issuer = issuer(c);
            f.finalUrl = c.getURL().toString();
            f.acao = c.getHeaderField("Access-Control-Allow-Origin");
            f.contentType = c.getContentType();
            f.length = c.getContentLengthLong();
            try (InputStream in = c.getInputStream()) {
                java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[32768];
                int n = in.read(buf);
                f.firstByteMs = (System.nanoTime() - t0) / 1_000_000;
                while (n > 0) {
                    int take = Math.min(n, max - b.size());
                    b.write(buf, 0, take);
                    if (b.size() >= max) break;
                    if (binary && (System.nanoTime() - t0) / 1_000_000 - f.firstByteMs > SEGMENT_TIME_MS) break; // enough to know the speed
                    n = in.read(buf);
                }
                f.body = b.toByteArray();
                f.complete = n <= 0;
            }
            f.totalMs = (System.nanoTime() - t0) / 1_000_000;
            return f;
        } finally {
            c.disconnect();
        }
    }
}
