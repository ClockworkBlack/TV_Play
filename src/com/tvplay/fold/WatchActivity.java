package com.tvplay.fold;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Rational;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.VideoView;

import java.util.Locale;

/**
 * "Watch on phone": plays what TV Play is casting on the phone too, so you can keep an eye on it from another room.
 *
 * The phone streams the same video itself (the TV is untouched and keeps playing on its own), starts muted, and
 * follows the TV: same spot (within a few seconds), paused when the TV is paused, the new video when you switch.
 * Leaving the screen shrinks it to a small picture-in-picture window. Closing it never stops the TV.
 *
 * Page videos (HLS streams and .mp4/.webm files) play in a native player; YouTube casts play the same video on
 * YouTube's mobile site. DASH-only streams can't play on the phone's built-in player, which it says.
 */
public class WatchActivity extends Activity {
    static final int SYNC_MS = 2000;
    /** Seek the phone when it's this far from the TV (seconds). */
    static final double MAX_DRIFT = 3.0;

    private final Handler h = new Handler(Looper.getMainLooper());
    private FrameLayout stage;
    private LinearLayout controls;
    private TextView status, muteButton, siteButton;
    VideoView video;
    WebView web;
    private MediaPlayer mp;
    private boolean prepared;
    boolean muted = true;
    /** What's on the phone now: the cast's video address, or "yt:" + YouTube id. */
    String showing;
    private boolean inPip;

    private final Runnable sync = new Runnable() {
        @Override public void run() { syncNow(); h.postDelayed(this, SYNC_MS); }
    };
    private final Chromecast.Listener castListener = new Chromecast.Listener() {
        @Override public void changed(Chromecast.State s) { h.post(new Runnable() { @Override public void run() { follow(); } }); }
    };

    static Intent intent(Context c) { return new Intent(c, WatchActivity.class); }

    /** True if what's casting now can be shown on the phone. */
    static boolean canWatch() {
        Chromecast.Session s = Chromecast.session();
        if (s == null || s.isClosed() || s.state.error != null) return false;
        if (s.youtube()) return YouTubeCast.isId(s.youTubeVideo());
        return playable(s.sourceUrl(), s.type) || s.sourcePage() != null; // else the site's own player
    }

    static boolean playable(String url, String type) {
        if (url == null || !url.startsWith("https://")) return false;
        return !CastMedia.DASH.equals(type);
    }

    /** Seconds to seek the phone to, or NaN when it's close enough (or it's a live stream that can't seek). */
    static double seekTarget(double phone, double tv, boolean live) {
        if (live || Double.isNaN(tv) || tv < 0) return Double.NaN;
        return Math.abs(phone - tv) > MAX_DRIFT ? tv : Double.NaN;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        TvLog.init(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setTitle("Watch on phone");
        LinearLayout root = Ui.vbox(this);
        root.setBackgroundColor(Color.BLACK);
        stage = new FrameLayout(this);
        stage.setBackgroundColor(Color.BLACK);
        root.addView(stage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        controls = Ui.vbox(this);
        controls.setBackgroundColor(Ui.BG);
        controls.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 12));
        status = Ui.text(this, "", 14, Ui.SUB, false);
        status.setTag("watch:status");
        controls.addView(status);
        LinearLayout row = Ui.hbox(this);
        muteButton = button(row, "", true, new View.OnClickListener() {
            @Override public void onClick(View v) { setMuted(!muted); }
        });
        muteButton.setTag("watch:mute");
        button(row, "⟳ Sync", false, new View.OnClickListener() {
            @Override public void onClick(View v) { load(true); }
        }).setTag("watch:sync");
        button(row, "▭ Small", false, new View.OnClickListener() {
            @Override public void onClick(View v) { pip(); }
        }).setTag("watch:pip");
        button(row, "✕ Close", false, new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        }).setTag("watch:close");
        controls.addView(row, Ui.matchWrap(this, 8));
        siteButton = Ui.button(this, "🌐  Use the site's player", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { openSitePlayer(); }
        });
        siteButton.setTextSize(14);
        siteButton.setTag("watch:site");
        siteButton.setVisibility(View.GONE);
        controls.addView(siteButton, Ui.matchWrap(this, 8));
        TextView note = Ui.text(this, "The TV keeps playing by itself; closing this never stops it. Your phone streams its own copy, "
                + "so it uses data (Wi-Fi or mobile) and battery while open.", 12, Ui.DIM, false);
        note.setPadding(0, Ui.dp(this, 8), 0, 0);
        controls.addView(note);
        root.addView(controls, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(root);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        updateMuteLabel();
        load(false);
    }

    private TextView button(LinearLayout row, String label, boolean first, View.OnClickListener l) {
        TextView t = Ui.button(this, label, Ui.NORMAL, l);
        t.setTextSize(14);
        LinearLayout.LayoutParams p = Ui.weight(this, 1f, 0);
        if (!first) p.leftMargin = Ui.dp(this, 6);
        row.addView(t, p);
        return t;
    }

    @Override protected void onStart() {
        super.onStart();
        Chromecast.addListener(castListener);
        h.removeCallbacks(sync);
        h.postDelayed(sync, SYNC_MS);
        if (web != null) web.onResume();
        follow();
        syncNow();
    }

    @Override protected void onStop() {
        super.onStop();
        Chromecast.removeListener(castListener);
        h.removeCallbacks(sync);
        // Out of sight: pause the phone's copy so it doesn't use data in the background (it catches up on return).
        if (video != null) video.pause();
        if (web != null) web.onPause();
        if (inPip) finish(); // the small window was swiped away: you're done watching
    }

    @Override protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        clearStage();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ picture-in-picture

    @Override protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        // Android 12+ shrinks it smoothly by itself (auto-enter); Android 11 needs asking here.
        if (showing != null && android.os.Build.VERSION.SDK_INT < 31) pip();
    }

    /** Android 12+: shrink to the small window smoothly when you leave, while something is showing. */
    private void updatePipParams() {
        if (android.os.Build.VERSION.SDK_INT < 31) return;
        try {
            setPictureInPictureParams(new PictureInPictureParams.Builder().setAspectRatio(new Rational(16, 9))
                    .setAutoEnterEnabled(showing != null).setSeamlessResizeEnabled(true).build());
        } catch (IllegalStateException | IllegalArgumentException ignored) {}
    }

    private void pip() {
        if (!getPackageManager().hasSystemFeature("android.software.picture_in_picture")) {
            Ui.toast(this, "This phone doesn't offer small video windows.");
            return;
        }
        try {
            enterPictureInPictureMode(new PictureInPictureParams.Builder().setAspectRatio(new Rational(16, 9)).build());
        } catch (IllegalStateException | IllegalArgumentException e) {
            Ui.toast(this, "Couldn't open the small window.");
        }
    }

    @Override public void onPictureInPictureModeChanged(boolean pip, Configuration c) {
        super.onPictureInPictureModeChanged(pip, c);
        inPip = pip;
        controls.setVisibility(pip ? View.GONE : View.VISIBLE);
    }

    // ------------------------------------------------------------------ what to show

    /** The cast changed: follow it to a new video, or say it ended. */
    void follow() {
        Chromecast.Session s = Chromecast.session();
        if (s == null || s.isClosed()) {
            if (showing != null || status.getText().length() == 0) {
                clearStage();
                showing = null;
                status.setText("Nothing is casting now. The TV stopped or another app took over.");
            }
            return;
        }
        String want = s.youtube() ? "yt:" + s.youTubeVideo() : s.sourceUrl();
        if (want != null && want.equals(gaveUp)) return; // keep saying why (Sync tries again)
        if (want != null && !want.equals(showing)) load(false);
        else updateStatus(s);
    }

    /** (Re)loads the cast's video on the phone, starting where the TV is. */
    void load(boolean force) {
        if (force) gaveUp = null;
        Chromecast.Session s = Chromecast.session();
        if (s == null || s.isClosed()) { follow(); return; }
        int at = (int) Math.max(0, Math.floor(s.state.position()));
        if (s.youtube()) {
            String id = s.youTubeVideo();
            if (!YouTubeCast.isId(id)) {
                status.setText("Waiting for the TV's YouTube app to start the video…");
                return;
            }
            showYouTube(id, at);
            showing = "yt:" + id;
        } else if (!playable(s.sourceUrl(), s.type)) {
            clearStage();
            showing = null;
            cantPlay(CastMedia.DASH.equals(s.type)
                    ? "This video's format (DASH) can't play in TV Play's phone players."
                    : "This video can't play in TV Play's phone players.");
            return;
        } else {
            siteButton.setVisibility(s.sourcePage() != null ? View.VISIBLE : View.GONE);
            showVideo(s.sourceUrl(), at);
            showing = s.sourceUrl();
        }
        updateStatus(s);
    }

    private void clearStage() {
        if (video != null) { video.stopPlayback(); video = null; }
        mp = null;
        prepared = false;
        if (web != null) { stage.removeView(web); web.destroy(); web = null; }
        if (stage != null) stage.removeAllViews();
    }

    private void showVideo(String url, final int at) {
        clearStage();
        player = 1;
        video = new VideoView(this);
        video.setTag("watch:video");
        // Never take audio focus: the phone's copy must not pause your music or other apps.
        video.setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE);
        video.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer p) {
                mp = p;
                prepared = true;
                h.removeCallbacks(nativeWatchdog);
                applyMute();
                if (at > 0 && video.getDuration() > 0) video.seekTo(at * 1000);
                Chromecast.Session s = Chromecast.session();
                if (s == null || !"PAUSED".equals(s.state.playerState)) video.start();
            }
        });
        final String streamUrl = url;
        video.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer p, int what, int extra) {
                nativeFailed(streamUrl);
                return true;
            }
        });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        stage.addView(video, lp);
        // Ask for the stream the way the site's own page does (its address as Referer, the browser's identity and
        // cookies): many streams refuse anything else, which is why a plain request fails while the TV plays.
        video.setVideoURI(Uri.parse(url), headersFor(this, url, pageOf()));
        // Some streams never answer the built-in player at all: give it a while, then try the next player.
        h.removeCallbacks(nativeWatchdog);
        nativeWatchdog = new Runnable() { @Override public void run() { if (!prepared && video != null) nativeFailed(streamUrl); } };
        h.postDelayed(nativeWatchdog, NATIVE_TIMEOUT_MS);
    }

    static final int NATIVE_TIMEOUT_MS = 12000, WEB_TIMEOUT_MS = 20000;
    private Runnable nativeWatchdog = new Runnable() { @Override public void run() {} };
    /** Which player is on: 1 the phone's built-in one, 2 the browser player (hls.js). */
    int player;

    private String pageOf() {
        Chromecast.Session s = Chromecast.session();
        return s == null ? null : s.sourcePage();
    }

    /** The headers the site's page would send for its video. */
    static java.util.Map<String, String> headersFor(Context c, String url, String page) {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        try { m.put("User-Agent", WebSettings.getDefaultUserAgent(c)); } catch (RuntimeException ignored) {}
        if (page != null && page.startsWith("https://")) {
            m.put("Referer", page);
            Uri p = Uri.parse(page);
            if (p.getHost() != null) m.put("Origin", "https://" + p.getHost());
        }
        try {
            String cookie = CookieManager.getInstance().getCookie(url);
            if (cookie != null && !cookie.isEmpty()) m.put("Cookie", cookie);
        } catch (RuntimeException ignored) {}
        return m;
    }

    /** The built-in player gave up: try the browser player, which plays streams the way websites do. */
    void nativeFailed(String url) {
        TvLog.w("watch", "built-in player failed for " + TvLog.url(url));
        h.removeCallbacks(nativeWatchdog);
        if (isFinishing() || !url.equals(showing) || player != 1) return;
        Chromecast.Session s = Chromecast.session();
        int at = s == null ? 0 : (int) Math.max(0, Math.floor(s.state.position()));
        status.setText("Trying another player…");
        showWebPlayer(url, at);
    }

    /** Neither player could show it: offer the site's own player (the page the video came from). */
    /** The video neither player could show (not retried on its own; Sync tries again). */
    String gaveUp;

    void cantPlay(String why) {
        Chromecast.Session cs = Chromecast.session();
        gaveUp = cs == null ? null : cs.sourceUrl();
        boolean site = pageOf() != null;
        siteButton.setVisibility(site ? View.VISIBLE : View.GONE);
        status.setText(why + " The TV keeps playing. "
                + (site ? "Tap “Use the site's player” to watch it on the site's page here (it streams its own copy)."
                        : "Cast it from TV Play's browser to be able to use the site's own player here."));
    }

    /** Opens the page the video came from on the phone, with its own player and sound allowed. The TV is untouched. */
    void openSitePlayer() {
        String page = pageOf();
        if (page == null) return;
        startActivity(new Intent(this, TvBrowserActivity.class)
                .putExtra(TvBrowserActivity.EXTRA_URL, page)
                .putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true)
                .putExtra(TvBrowserActivity.EXTRA_CAST, true)
                .putExtra(TvBrowserActivity.EXTRA_SOURCE, true)
                .putExtra(TvBrowserActivity.EXTRA_WATCH, true));
        finish();
    }

    private static String hlsJs;

    private String hlsJs() {
        if (hlsJs != null) return hlsJs;
        try (java.io.InputStream in = getAssets().open("player/hls.light.min.js")) {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            hlsJs = new String(b.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            hlsJs = "";
        }
        return hlsJs;
    }

    /** The page the browser player runs in: a bare video element, with hls.js for HLS streams. */
    static String playerHtml(String hlsJs, String url, boolean hls, int at) {
        return "<!doctype html><html><head><meta name=viewport content=\"width=device-width,initial-scale=1\">"
                + "<style>html,body{margin:0;height:100%;background:#000}video{width:100%;height:100%;object-fit:contain}</style>"
                + "</head><body><video id=v playsinline muted autoplay></video>"
                + (hls ? "<script>" + hlsJs.replace("</script", "<\\/script") + "</script>" : "")
                + "<script>(function(){var v=document.getElementById('v'),src=" + org.json.JSONObject.quote(url) + ",at=" + at + ";"
                + "window.__tvpErr='';"
                + "v.addEventListener('loadedmetadata',function(){if(at>0&&isFinite(v.duration)&&v.duration>0)v.currentTime=at;},{once:true});"
                + "v.addEventListener('error',function(){window.__tvpErr='video';});"
                + (hls ? "if(window.Hls&&Hls.isSupported()){var h=new Hls({enableWorker:false});"
                        + "h.on(Hls.Events.ERROR,function(e,d){if(d&&d.fatal)window.__tvpErr=d.type||'fatal';});"
                        + "h.loadSource(src);h.attachMedia(v);}else{v.src=src;}" : "v.src=src;")
                + "var p=v.play();if(p&&p.catch)p.catch(function(){});})();</script></body></html>";
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void showWebPlayer(final String url, int at) {
        clearStage();
        player = 2;
        showing = url;
        web = hardenedWebView();
        web.setTag("watch:player");
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return true; } // a player, not a browser
            @Override public void onPageFinished(WebView v, String u) { syncNow(); }
            @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                if (v == web) { stage.removeView(web); web.destroy(); web = null; showing = null; }
                cantPlay("The player stopped.");
                return true;
            }
        });
        stage.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // Run it as part of the site's page (its address as the base), so the stream sees the same Origin and Referer
        // as when the site plays it.
        String page = pageOf();
        String base = page != null && page.startsWith("https://") ? page : url;
        Chromecast.Session s = Chromecast.session();
        boolean hls = s == null || !CastMedia.MP4.equals(s.type) && !CastMedia.WEBM.equals(s.type);
        web.loadDataWithBaseURL(base, playerHtml(hlsJs(), url, hls, at), "text/html", "utf-8", null);
        webStartedAt = android.os.SystemClock.elapsedRealtime();
    }

    private long webStartedAt;

    /** The browser player reports a fatal error, or never gets going: offer the site's own player. */
    private void checkWebPlayer() {
        if (player != 2 || web == null) return;
        final WebView w = web;
        w.evaluateJavascript("(function(){var v=document.querySelector('video');"
                + "return (window.__tvpErr||'')+'|'+(v?v.readyState:0)+'|'+(v?v.currentTime:0);})()", new android.webkit.ValueCallback<String>() {
            @Override public void onReceiveValue(String r) { if (w == web) webPlayerReport(r); }
        });
    }

    /** "error|readyState|time" from the browser player. */
    void webPlayerReport(String r) {
        if (player != 2 || r == null) return;
        String[] p = r.replace("\"", "").split("\\|");
        boolean err = p.length > 0 && !p[0].isEmpty() && !"null".equals(p[0]);
        boolean going = p.length > 1 && !"0".equals(p[1]) && !"1".equals(p[1]);
        boolean late = android.os.SystemClock.elapsedRealtime() - webStartedAt > WEB_TIMEOUT_MS;
        if (err || (!going && late)) {
            clearStage();
            showing = null;
            player = 0;
            TvLog.w("watch", "browser player: " + r);
            cantPlay("This stream won't play outside the site's own page.");
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private WebView hardenedWebView() {
        WebView w = new WebView(this);
        WebSettings ws = w.getSettings();
        ws.setJavaScriptEnabled(true); // the players need it
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        ws.setSafeBrowsingEnabled(true);
        ws.setGeolocationEnabled(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, false);
        w.setBackgroundColor(Color.BLACK);
        return w;
    }

    private void showYouTube(String id, int at) {
        clearStage();
        player = 0;
        web = hardenedWebView();
        web.setTag("watch:web");
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return !youTubeHost(r.getUrl()); // stay on YouTube (and its sign-in/consent pages)
            }
            @Override public void onPageFinished(WebView v, String url) { syncNow(); }
            @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                if (v == web) { stage.removeView(web); web.destroy(); web = null; showing = null; }
                status.setText("The YouTube page stopped. Tap Sync to reopen it.");
                return true;
            }
        });
        stage.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        web.loadUrl(youTubeUrl(id, at));
    }

    static String youTubeUrl(String id, int at) {
        return "https://m.youtube.com/watch?v=" + id + (at > 0 ? "&t=" + at + "s" : "");
    }

    static boolean youTubeHost(Uri u) {
        if (u == null || !"https".equals(u.getScheme()) || u.getHost() == null) return false;
        String host = u.getHost().toLowerCase(Locale.ROOT);
        for (String ok : new String[]{"youtube.com", "google.com", "gstatic.com"}) {
            if (host.equals(ok) || host.endsWith("." + ok)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ following the TV

    void syncNow() {
        updatePipParams();
        final Chromecast.Session s = Chromecast.session();
        if (s == null || s.isClosed() || showing == null) return;
        final boolean tvPlaying = "PLAYING".equals(s.state.playerState) || "BUFFERING".equals(s.state.playerState);
        final double tv = s.state.position();
        final boolean live = !(s.state.duration > 0);
        if (video != null && prepared) {
            if (tvPlaying && !video.isPlaying()) video.start();
            if (!tvPlaying && "PAUSED".equals(s.state.playerState) && video.isPlaying()) video.pause();
            boolean canSeek = video.getDuration() > 0;
            double target = seekTarget(video.getCurrentPosition() / 1000.0, tv, live || !canSeek);
            if (!Double.isNaN(target)) video.seekTo((int) (target * 1000));
            applyMute();
        } else if (web != null) {
            String js = "(function(){var v=document.querySelector('video');if(!v)return '';"
                    + "v.muted=" + muted + ";"
                    + (tvPlaying ? "if(v.paused)v.play();" : "PAUSED".equals(s.state.playerState) ? "if(!v.paused)v.pause();" : "")
                    + (live ? "" : "if(Math.abs(v.currentTime-" + String.format(Locale.US, "%.1f", tv) + ")>" + MAX_DRIFT
                    + ")v.currentTime=" + String.format(Locale.US, "%.1f", tv) + ";")
                    + "return 'ok';})()";
            web.evaluateJavascript(js, null);
            checkWebPlayer();
        }
        updateStatus(s);
    }

    private void updateStatus(Chromecast.Session s) {
        String where = s.device == null ? "the TV" : s.device.name;
        String clock = CastUi.clock(s.state.position());
        status.setText("📺 " + where + " · " + s.state.text() + (clock.isEmpty() || !(s.state.duration > 0) ? "" : " · " + clock)
                + (muted ? " · 🔇 phone muted" : " · 🔊 phone sound on"));
    }

    void setMuted(boolean m) {
        muted = m;
        applyMute();
        if (web != null) syncNow();
        updateMuteLabel();
        Chromecast.Session s = Chromecast.session();
        if (s != null) updateStatus(s);
    }

    private void applyMute() {
        if (mp != null && prepared) {
            try { mp.setVolume(muted ? 0f : 1f, muted ? 0f : 1f); } catch (IllegalStateException ignored) {}
        }
    }

    private void updateMuteLabel() { muteButton.setText(muted ? "🔊 Sound on" : "🔇 Mute"); }

    boolean inPictureInPicture() { return inPip; }
}
