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
    private TextView status, muteButton;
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
        return playable(s.url, s.type);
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
        if (showing != null) pip();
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
        String want = s.youtube() ? "yt:" + s.youTubeVideo() : s.url;
        if (want != null && !want.equals(showing)) load(false);
        else updateStatus(s);
    }

    /** (Re)loads the cast's video on the phone, starting where the TV is. */
    void load(boolean force) {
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
        } else if (!playable(s.url, s.type)) {
            clearStage();
            showing = null;
            status.setText(CastMedia.DASH.equals(s.type)
                    ? "This video uses a format (DASH) the phone's player can't show. It's still playing on the TV."
                    : "This video can't be shown on the phone. It's still playing on the TV.");
            return;
        } else {
            showVideo(s.url, at);
            showing = s.url;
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
        video = new VideoView(this);
        video.setTag("watch:video");
        // Never take audio focus: the phone's copy must not pause your music or other apps.
        video.setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE);
        video.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer p) {
                mp = p;
                prepared = true;
                applyMute();
                if (at > 0 && video.getDuration() > 0) video.seekTo(at * 1000);
                Chromecast.Session s = Chromecast.session();
                if (s == null || !"PAUSED".equals(s.state.playerState)) video.start();
            }
        });
        video.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer p, int what, int extra) {
                status.setText("The phone couldn't play this stream (the site may only allow one viewer). It's still playing on the TV.");
                return true;
            }
        });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        stage.addView(video, lp);
        video.setVideoURI(Uri.parse(url));
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void showYouTube(String id, int at) {
        clearStage();
        web = new WebView(this);
        web.setTag("watch:web");
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true); // YouTube's player needs it
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        ws.setSafeBrowsingEnabled(true);
        ws.setGeolocationEnabled(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false);
        web.setBackgroundColor(Color.BLACK);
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
