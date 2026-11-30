package com.tvplay.fold;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.KeyguardManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.content.Intent;
import android.os.SystemClock;
import android.view.Display;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A full-screen web page on the TV. It lives in its own window on the TV, so the phone stays free
 * for other apps while the page keeps playing. Control it from the phone (Browser remote) or with
 * the controller: left stick = pointer, ✕ = click, ○ = back, △ = play/pause, right stick = scroll.
 */
public class TvBrowserActivity extends Activity {
    static final String EXTRA_URL = "com.tvplay.fold.URL";
    /** Set by the remote when you chose "show it here on the phone" while mirroring. */
    static final String EXTRA_ON_PHONE = "com.tvplay.fold.ON_PHONE";

    /** Opened from the Chromecast button: the page shows on the phone with a "Send to TV" bar. */
    static final String EXTRA_CAST = "com.tvplay.fold.CAST";
    /** Opened to pick YouTube videos for the TV: phone layout of YouTube, with Play on TV / Add to TV queue. */
    static final String EXTRA_YOUTUBE = "com.tvplay.fold.YOUTUBE";
    /** Reopened from the remote to see the page a cast came from: the phone's copy stays quiet, the TV is untouched. */
    static final String EXTRA_SOURCE = "com.tvplay.fold.SOURCE";
    /** With EXTRA_SOURCE, from "Watch on phone": play the site's own player here, sound allowed. */
    static final String EXTRA_WATCH = "com.tvplay.fold.WATCH";
    /** Opened by tapping a channel: while casting, the TV follows to this page's video. */
    static final String EXTRA_CHANNEL = "com.tvplay.fold.CHANNEL";
    /** With EXTRA_CHANNEL: when nothing is casting yet, cast the channel's video to the channels' Chromecast TV by itself. */
    static final String EXTRA_AUTOCAST = "com.tvplay.fold.AUTOCAST";
    /** "Open the page": just browse here. The TV is left alone (no following, no switching). */
    static final String EXTRA_BROWSE = "com.tvplay.fold.BROWSE";
    static final String YOUTUBE_HOME = "https://m.youtube.com/";

    /** Told when the browser was sent to the TV but Android put it on the phone. */
    static volatile Runnable onLandedOnPhone;

    private static WeakReference<TvBrowserActivity> current = new WeakReference<>(null);

    static TvBrowserActivity current() {
        TvBrowserActivity a = current.get();
        return a == null || a.isFinishing() || a.isDestroyed() ? null : a;
    }

    private final Handler h = new Handler(Looper.getMainLooper());
    private FrameLayout root, customBox;
    private WebView web;
    private View cursor, customView;
    private WebChromeClient.CustomViewCallback customCallback;
    private TextView note;
    private float cx = -1, cy = -1, vx, vy, sv;
    private boolean ticking;
    private String mobileUa, desktopUa;
    private DisplayManager dm;
    private OnBackInvokedCallback backCallback;

    // Chromecast: video addresses this page loaded (the TV can play these by itself)
    private final List<CastMedia.Found> media = new java.util.concurrent.CopyOnWriteArrayList<>();
    private boolean castMode;
    private TextView castBar, videosBtn;
    private LinearLayout castRow;
    private TextView linkBtn, chBtn, menuBtn, srvBtn;

    /** To TV Play's browser menu, leaving this page open (and any cast playing). */
    void toMenu() {
        startActivity(new Intent(this, BrowserActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }
    /** Casts change (started, switched, stopped): keep the bar's text right. */
    private final Chromecast.Listener castListener = new Chromecast.Listener() {
        @Override public void changed(Chromecast.State st) { updateCastBar(); }
    };

    // Ad blocker state
    private volatile boolean adOn;
    private volatile String currentSite = "";
    private final java.util.Set<String> allowedSites = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private long userLoadUntil, lastInputAt, pendingBlockedAt;
    private String pendingBlocked;
    private String pendingLearned;
    /** Third-party sites this page loaded, with how many requests each (for "Block more ads on this page"). */
    private final ConcurrentHashMapCounter pageSites = new ConcurrentHashMapCounter();

    static final class ConcurrentHashMapCounter extends java.util.concurrent.ConcurrentHashMap<String, Integer> {
        void bump(String k) { merge(k, 1, new java.util.function.BiFunction<Integer, Integer, Integer>() {
            @Override public Integer apply(Integer a, Integer b) { return a + b; } }); }
    }

    private final Runnable hideNote = new Runnable() {
        @Override public void run() { note.animate().alpha(0f).setDuration(500).start(); }
    };
    private final Runnable hideCursor = new Runnable() {
        @Override public void run() { cursor.setVisibility(View.GONE); }
    };
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            boolean moving = Math.abs(vx) > 0.15f || Math.abs(vy) > 0.15f;
            boolean scrolling = Math.abs(sv) > 0.2f;
            if (moving) moveCursorPx(vx * px(16), vy * px(16));
            if (scrolling && web != null) web.scrollBy(0, Math.round(sv * px(28)));
            if (moving || scrolling) h.postDelayed(this, 16); else ticking = false;
        }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) {}
        @Override public void onDisplayChanged(int id) {}
        @Override public void onDisplayRemoved(int id) {
            android.view.Display d = Displays.displayOf(TvBrowserActivity.this);
            if (d == null || d.getDisplayId() == id) finish();
        }
    };

    private float px(float dp) { return dp * getResources().getDisplayMetrics().density; }

    @Override
    @SuppressLint("SetJavaScriptEnabled")
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        TvLog.init(this);
        if (GameLauncher.landedOnPhone(this) && !getIntent().getBooleanExtra(EXTRA_ON_PHONE, false)) {
            // Mirroring: there's no separate TV screen. Don't take over the phone; let the remote explain.
            finish();
            Runnable r = onLandedOnPhone;
            if (r != null) new Handler(Looper.getMainLooper()).post(r);
            return;
        }
        // Keep showing on the TV while the phone is locked, but never over the phone's own lock screen:
        // that would let anyone use the browser (and your logged-in sites) without unlocking.
        Display shownOn = Displays.displayOf(this);
        setShowWhenLocked(shownOn != null && shownOn.getDisplayId() != Display.DEFAULT_DISPLAY);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        try {
            web = new WebView(this);
        } catch (Throwable t) {
            Ui.toast(this, "This phone's WebView isn't available. Update “Android System WebView” in the Play Store.");
            finish();
            return;
        }
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        ws.setSupportZoom(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        // HTTPS pages only load HTTPS parts (plain-HTTP traffic is off app-wide in network_security_config.xml).
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        // Web pages never need the phone's files.
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        // Stated, not left to defaults: Google Safe Browsing checks on, and no location for pages.
        ws.setSafeBrowsingEnabled(true);
        ws.setGeolocationEnabled(false);
        adOn = Prefs.adBlock(this);
        AdBlock.init(this);
        // With the blocker on, pop-up windows come to onCreateWindow, where they are refused.
        ws.setSupportMultipleWindows(adOn);
        ws.setJavaScriptCanOpenWindowsAutomatically(false);
        web.setDownloadListener(new android.webkit.DownloadListener() {
            @Override public void onDownloadStart(String url, String ua, String cd, String mime, long len) {
                show("Download blocked"); // nothing on a TV page should be downloading files
            }
        });
        CookieManager.getInstance().setAcceptCookie(true);
        // Third-party cookies only if you turned them on in the browser remote's Page options (off by default).
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, Prefs.thirdPartyCookies(this));
        mobileUa = ws.getUserAgentString();
        desktopUa = desktopAgent(mobileUa);
        boolean ytPick = getIntent() != null && getIntent().getBooleanExtra(EXTRA_YOUTUBE, false);
        // Picking YouTube videos on the phone: always the phone layout of YouTube.
        ws.setUserAgentString(Prefs.desktopSite(this) && !ytPick ? desktopUa : mobileUa);

        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                String scheme = u.getScheme();
                // Stay on the TV for web links; ignore app links (intent:, market:) that would jump to another app.
                if (!("http".equals(scheme) || "https".equals(scheme) || "about".equals(scheme))) return true;
                if (!adOn || !r.isForMainFrame() || u.getHost() == null) return false;
                String target = AdBlock.site(u.getHost());
                if (allowedSites.contains(target)) return false;
                if (AdBlock.isAdHost(u.getHost())) { blockedNav(u); return true; }
                // Server redirects, and anything while a page you asked for is still loading, are fine.
                if (r.isRedirect() || SystemClock.uptimeMillis() < userLoadUntil) return false;
                if (currentSite.isEmpty() || target.equals(currentSite)) return false;
                // Leaving for another site is only OK when you actually clicked a link to it.
                // Scripts that throw the page somewhere else (the usual ad trick) are stopped.
                if (clickedLinkTo(target)) return false;
                blockedNav(u);
                return true;
            }
            @Override public android.webkit.WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                // Runs on a background thread for every image, script and frame the page asks for.
                if (CastMedia.classify(r.getUrl()) != null && r.getRequestHeaders() != null) {
                    lastStreamHeaders = new java.util.HashMap<>(r.getRequestHeaders());
                    Chromecast.noteHeaders(r.getUrl().toString(), r.getRequestHeaders());
                }
                Servers.noteRequest(r);
                noteMedia(r.getUrl());
                if (castMode && !r.isForMainFrame()) sniffLater(r);
                if (!adOn || r.isForMainFrame()) return null;
                String host = r.getUrl().getHost();
                if (host == null) return null;
                String site = AdBlock.site(host);
                if (!site.equals(currentSite)) pageSites.bump(site);
                if (!AdBlock.isAdHost(host)) return null;
                if (site.equals(currentSite) || allowedSites.contains(site)) return null;
                AdBlock.blocked.incrementAndGet();
                return emptyResponse();
            }
            @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap icon) {
                String host = url == null ? null : Uri.parse(url).getHost();
                if (host != null) {
                    String site = AdBlock.site(host);
                    if (!site.equals(currentSite)) pageSites.clear();
                    currentSite = site;
                    media.clear();
                    switchedFrom.clear();
                    sniffed.clear();
                    synchronized (recent) { recent.clear(); }
                    h.post(new Runnable() { @Override public void run() { updateCastBar(); } });
                }
            }
            @Override public void onPageCommitVisible(WebView v, String url) {
                if (adOn) v.evaluateJavascript(AdBlock.COSMETIC_JS, null);
            }
            @Override public void doUpdateVisitedHistory(WebView v, String url, boolean isReload) {
                // YouTube changes videos without loading a new page; this still fires.
                pageUrl = url;
                updateCastBar();
            }
            @Override public void onPageFinished(WebView v, String url) {
                pageUrl = url;
                updateCastBar();
                if (adOn) v.evaluateJavascript(AdBlock.COSMETIC_JS, null);
                if (userLoadUntil == Long.MAX_VALUE) userLoadUntil = SystemClock.uptimeMillis() + 1500;
                if (url != null && url.startsWith("http")) Prefs.setLastUrl(TvBrowserActivity.this, url);
                TvPlayService.update(TvBrowserActivity.this);
                if (castMode) {
                    h.removeCallbacks(findServers);
                    h.postDelayed(findServers, 1500);
                    h.postDelayed(findServers, 5000);
                    h.postDelayed(findServers, 10000);
                }
            }
            @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail detail) {
                // The page's renderer crashed (a page can cause that) or Android stopped it to free memory. Left
                // unhandled, Android ends all of TV Play with it: a cast, the game session, the black screen.
                if (v == web) closeAfterRendererGone();
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onShowCustomView(View view, CustomViewCallback cb) { showCustom(view, cb); }
            @Override public void onHideCustomView() { hideCustom(); }
            @Override public boolean onCreateWindow(WebView v, boolean dialog, boolean userGesture, android.os.Message resultMsg) {
                // A page wants a new window. Real "open in new tab" links are opened here instead;
                // everything else is a pop-up or pop-under ad and is refused.
                if (userGesture && clickedAnyLink()) {
                    android.os.Message m = new Handler(Looper.getMainLooper(), new Handler.Callback() {
                        @Override public boolean handleMessage(android.os.Message msg) {
                            String url = msg.getData() == null ? null : msg.getData().getString("url");
                            Uri u = url == null ? null : Uri.parse(url);
                            if (u == null || u.getHost() == null || web == null) return true;
                            if (AdBlock.isAdHost(u.getHost()) && !allowedSites.contains(AdBlock.site(u.getHost()))) { blockedNav(u); return true; }
                            userLoadUntil = Long.MAX_VALUE;
                            web.loadUrl(url);
                            return true;
                        }
                    }).obtainMessage();
                    v.requestFocusNodeHref(m);
                    return false;
                }
                AdBlock.blocked.incrementAndGet();
                // Quietly find out where the pop-up was going and learn that site, so its ads are blocked everywhere.
                if (catchPopup(resultMsg)) return true;
                show("Pop-up blocked", 1200);
                return false;
            }
            // Page dialogs would sit on the TV with nobody able to tap them: answer them automatically.
            @Override public boolean onJsAlert(WebView v, String url, String msg, android.webkit.JsResult r) { r.confirm(); return true; }
            @Override public boolean onJsConfirm(WebView v, String url, String msg, android.webkit.JsResult r) { r.cancel(); return true; }
            @Override public boolean onJsPrompt(WebView v, String url, String msg, String def, android.webkit.JsPromptResult r) { r.cancel(); return true; }
            @Override public boolean onJsBeforeUnload(WebView v, String url, String msg, android.webkit.JsResult r) { r.confirm(); return true; }
            @Override public void onPermissionRequest(PermissionRequest request) {
                // Allow protected (DRM) video, which streaming sites need; refuse camera/mic. Not for ad and tracker
                // frames inside the page: protected video gives the asking site an identifier for this phone.
                if (isAdFrame(request.getOrigin(), currentSite)) { request.deny(); return; }
                for (String res : request.getResources()) {
                    if (PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(res)) {
                        request.grant(new String[]{PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID});
                        return;
                    }
                }
                request.deny();
            }
            @Override public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
                cb.invoke(origin, false, false); // pages on the TV never get the phone's location
            }
        });
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // Hold a link: copy, open or share it. Holding text still selects it as usual (Copy in Android's own menu).
        web.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { return linkMenu(); }
        });

        customBox = new FrameLayout(this);
        customBox.setBackgroundColor(Color.BLACK);
        customBox.setVisibility(View.GONE);
        root.addView(customBox, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        cursor = new View(this);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(0xCCFFFFFF);
        g.setStroke(Math.round(px(3)), 0xFF2F6FEB);
        cursor.setBackground(g);
        cursor.setVisibility(View.GONE);
        int cs = Math.round(px(26));
        root.addView(cursor, new FrameLayout.LayoutParams(cs, cs));

        note = new TextView(this);
        note.setTextColor(Color.WHITE);
        note.setTextSize(20);
        note.setBackground(Ui.round(this, 0xE6161B22, 16, 0xFF2F6FEB, 1.5f));
        note.setPadding(Math.round(px(18)), Math.round(px(10)), Math.round(px(18)), Math.round(px(10)));
        note.setAlpha(0f);
        FrameLayout.LayoutParams np = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        np.topMargin = Math.round(px(28));
        root.addView(note, np);

        castMode = getIntent() != null && getIntent().getBooleanExtra(EXTRA_CAST, false);
        castBar = new TextView(this);
        castBar.setTag("cc:bar");
        castBar.setTextColor(Color.WHITE);
        castBar.setTextSize(17);
        castBar.setGravity(Gravity.CENTER);
        castBar.setPadding(Math.round(px(16)), Math.round(px(14)), Math.round(px(16)), Math.round(px(14)));
        castBar.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { castNow(); } });
        castBar.setOnLongClickListener(new View.OnLongClickListener() { @Override public boolean onLongClick(View v) { chooseMedia(); return true; } });
        // Next to it: every video the page has loaded (each server you tried), to pick or switch with one tap.
        videosBtn = new TextView(this);
        videosBtn.setTag("cc:videos");
        videosBtn.setTextColor(Color.WHITE);
        videosBtn.setTextSize(16);
        videosBtn.setGravity(Gravity.CENTER);
        videosBtn.setPadding(Math.round(px(12)), Math.round(px(14)), Math.round(px(12)), Math.round(px(14)));
        videosBtn.setBackground(Ui.round(this, 0xE6161B22, 16, 0xFF2F6FEB, 1.5f));
        videosBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { chooseMedia(); } });
        castRow = new LinearLayout(this);
        castRow.setOrientation(LinearLayout.HORIZONTAL);
        castRow.addView(castBar, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams vbp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
        vbp.leftMargin = Math.round(px(10));
        castRow.addView(videosBtn, vbp);
        srvBtn = new TextView(this);
        srvBtn.setTag("srv:menu");
        srvBtn.setTextColor(Color.WHITE);
        srvBtn.setTextSize(16);
        srvBtn.setGravity(Gravity.CENTER);
        srvBtn.setPadding(Math.round(px(12)), Math.round(px(14)), Math.round(px(12)), Math.round(px(14)));
        srvBtn.setBackground(Ui.round(this, 0xE6161B22, 16, 0xFF2F6FEB, 1.5f));
        srvBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { serverMenu(TvBrowserActivity.this); } });
        srvBtn.setOnLongClickListener(new View.OnLongClickListener() { @Override public boolean onLongClick(View v) { testServers(TvBrowserActivity.this); return true; } });
        srvBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams sbp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
        sbp.leftMargin = Math.round(px(10));
        castRow.addView(srvBtn, sbp);
        FrameLayout.LayoutParams cbp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        int m = Math.round(px(12));
        cbp.setMargins(m, m, m, Math.round(px(28)));
        root.addView(castRow, cbp);

        // On the phone: a small 🔗 button for this page's link (copy, share) and for going to a copied link.
        linkBtn = new TextView(this);
        linkBtn.setTag("link:menu");
        linkBtn.setText("🔗");
        linkBtn.setTextSize(18);
        linkBtn.setGravity(Gravity.CENTER);
        linkBtn.setContentDescription("Link: copy, share or paste");
        linkBtn.setBackground(Ui.round(this, 0xE6161B22, 22, 0xFF2F6FEB, 1.5f));
        linkBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { pageLinkMenu(); } });
        int lb = Math.round(px(44));
        // Bottom corner, above the Chromecast bar: clear of site menus and search buttons at the top.
        FrameLayout.LayoutParams lbp = new FrameLayout.LayoutParams(lb, lb, Gravity.BOTTOM | Gravity.END);
        lbp.setMargins(0, 0, Math.round(px(12)), Math.round(px(104)));
        linkBtn.setAlpha(0.9f);
        root.addView(linkBtn, lbp);
        linkBtn.setVisibility(onPhoneScreen() ? View.VISIBLE : View.GONE);
        chBtn = new TextView(this);
        chBtn.setTag("ch:menu");
        chBtn.setText("📺");
        chBtn.setTextSize(18);
        chBtn.setGravity(Gravity.CENTER);
        chBtn.setContentDescription("Channels: switch or add");
        chBtn.setBackground(Ui.round(this, 0xE6161B22, 22, 0xFF2F6FEB, 1.5f));
        chBtn.setAlpha(0.9f);
        chBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { channelMenu(); } });
        FrameLayout.LayoutParams chp = new FrameLayout.LayoutParams(lb, lb, Gravity.BOTTOM | Gravity.END);
        chp.setMargins(0, 0, Math.round(px(12)), Math.round(px(156)));
        root.addView(chBtn, chp);
        chBtn.setVisibility(onPhoneScreen() ? View.VISIBLE : View.GONE);
        // ← back to TV Play's browser menu (the page keeps playing; "Back to the page" there returns here).
        menuBtn = Ui.navButton(this, "←", new View.OnClickListener() { @Override public void onClick(View v) { toMenu(); } });
        menuBtn.setTag("nav:menu");
        menuBtn.setTextSize(20);
        menuBtn.setPadding(0, 0, 0, Math.round(px(2)));
        menuBtn.setContentDescription("Back to TV Play's menu");
        FrameLayout.LayoutParams mbp = new FrameLayout.LayoutParams(lb, lb, Gravity.BOTTOM | Gravity.END);
        mbp.setMargins(0, 0, Math.round(px(12)), Math.round(px(208)));
        root.addView(menuBtn, mbp);
        menuBtn.setVisibility(onPhoneScreen() ? View.VISIBLE : View.GONE);
        Chromecast.addListener(castListener);

        // YouTube: on a video page, two big buttons to play it on the TV or add it to the TV's queue.
        ytBar = new LinearLayout(this);
        ytBar.setOrientation(LinearLayout.HORIZONTAL);
        ytBar.setTag("yt:bar");
        TextView ytPlay = ytButton("▶  Play on TV", 0xF0E53935, new View.OnClickListener() {
            @Override public void onClick(View v) { youTube(false); }
        });
        ytPlay.setTag("yt:play");
        TextView ytQueue = ytButton("＋  Add to TV queue", 0xE6161B22, new View.OnClickListener() {
            @Override public void onClick(View v) { youTube(true); }
        });
        ytQueue.setTag("yt:queue");
        ytBar.addView(ytPlay, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams qp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        qp.leftMargin = Math.round(px(10));
        ytBar.addView(ytQueue, qp);
        FrameLayout.LayoutParams ybp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        ybp.setMargins(m, m, m, Math.round(px(28)));
        root.addView(ytBar, ybp);
        ytBar.setVisibility(View.GONE);
        updateCastBar();

        setContentView(root);
        if (castMode) Ui.applyInsets(root, 0); else immersive();
        applyPicture();
        applyInset();
        h.postDelayed(fpsPoll, 3000);
        current = new WeakReference<>(this);
        dm = getSystemService(DisplayManager.class);
        if (dm != null) dm.registerDisplayListener(displayListener, h);
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = new OnBackInvokedCallback() {
                @Override public void onBackInvoked() { if (lockedNow()) lockedNote(); else back(); }
            };
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
        String url = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_URL);
        if (saved != null) web.restoreState(saved);
        else if (url != null) load(url);
        if (getIntent() != null && getIntent().getBooleanExtra(EXTRA_SOURCE, false)) quietForCast(getIntent().getBooleanExtra(EXTRA_WATCH, false));
        if (getIntent() != null && getIntent().getBooleanExtra(EXTRA_BROWSE, false)) browseOnly();
        if (getIntent() != null && getIntent().getBooleanExtra(EXTRA_CHANNEL, false)) {
            if (url != null) pageUrl = url;
            armChannelSwitch(getIntent().getBooleanExtra(EXTRA_AUTOCAST, false));
        }
        TvPlayService.start(this);
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        if (intent.getBooleanExtra(EXTRA_CAST, false)) { castMode = true; updateCastBar(); }
        String url = intent.getStringExtra(EXTRA_URL);
        // Don't restart a page that's already open (e.g. tapping Chromecast again while it plays).
        if (url != null && web != null && !url.equals(web.getUrl())) load(url);
        if (intent.getBooleanExtra(EXTRA_SOURCE, false)) quietForCast(intent.getBooleanExtra(EXTRA_WATCH, false));
        if (intent.getBooleanExtra(EXTRA_BROWSE, false)) browseOnly();
        if (intent.getBooleanExtra(EXTRA_CHANNEL, false)) {
            if (url != null) pageUrl = url;
            armChannelSwitch(intent.getBooleanExtra(EXTRA_AUTOCAST, false));
        }
    }

    /** A page you opened to browse: the TV keeps what it plays; this page is an ordinary page (sound too). */
    void browseOnly() {
        castMode = true; // the blue bar stays, for when you do want to send something
        channelAutoUntil = 0;
        autoCastTv = null;
        pageCasting = false;
        ytCasting = false;
        h.removeCallbacks(quietPhone);
        h.removeCallbacks(pausePhone);
        h.removeCallbacks(autoPlay);
        updateCastBar();
    }

    /** Back on the page a cast came from: keep the phone's copy of its video muted (YouTube: paused) while the TV plays. */
    void quietForCast(boolean watch) {
        Chromecast.Session s = Chromecast.session();
        if (s == null || s.isClosed()) return;
        castMode = true;
        if (watch) {
            // Watching here on purpose: the phone's copy may play (with sound if you turn it up).
            pageCasting = false;
            ytCasting = false;
            h.removeCallbacks(quietPhone);
            h.removeCallbacks(pausePhone);
            show("Press ▶ on the page's video to watch it here. The TV keeps playing its own copy.", 4500);
            updateCastBar();
            return;
        }
        if (s.youtube()) {
            ytCasting = true;
            h.removeCallbacks(pausePhone);
            h.postDelayed(pausePhone, 500);
        } else {
            pageCasting = true;
            h.removeCallbacks(quietPhone);
            h.postDelayed(quietPhone, 500);
        }
        show("This is the page the TV's video came from. The TV keeps playing; the video here stays muted.", 4000);
        updateCastBar();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (web != null) web.saveState(out);
    }

    // Deliberately no web.onPause(): the page must keep playing while you use other apps on the phone.

    @Override
    protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        if (dm != null) dm.unregisterDisplayListener(displayListener);
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            try { getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback); } catch (Throwable ignored) {}
        }
        if (current.get() == this) current = new WeakReference<>(null);
        Chromecast.removeListener(castListener);
        if (web != null && root != null) {
            root.removeView(web);
            web.destroy();
            web = null;
        }
        super.onDestroy();
        TvPlayService.update(this);
    }

    // ------------------------------------------------------------------ picture: match the video's frame rate

    /**
     * Measures the frame rate of the video playing on the page (frames shown per second of video). Plain page script,
     * read back with evaluateJavascript (no bridge into the app). 'none' = nothing playing, 'wait' = measuring.
     */
    static final String FPS_JS = "(function(){try{var v=[].slice.call(document.querySelectorAll('video')).filter(function(x){"
            + "return !x.paused&&!x.ended&&x.readyState>2&&x.videoWidth>0})[0];if(!v)return 'none';"
            + "if(!v.requestVideoFrameCallback)return 'wait';var s=v.__tvpFps;"
            + "if(!s){s=v.__tvpFps={t0:-1};var cb=function(now,md){if(s.t0<0||md.mediaTime<s.t0){s.t0=md.mediaTime;s.f0=md.presentedFrames;s.dt=0;}"
            + "else{s.dt=md.mediaTime-s.t0;s.df=md.presentedFrames-s.f0;}v.requestVideoFrameCallback(cb)};v.requestVideoFrameCallback(cb);return 'wait';}"
            + "if(!s.dt||s.dt<2)return 'wait';var r=s.df/s.dt;if(s.dt>8)s.t0=-1;return String(r)}catch(e){return 'none'}})()";

    private int videoModeId = -1, quietPolls;

    private final Runnable fpsPoll = new Runnable() {
        @Override public void run() {
            if (web == null || isFinishing()) return;
            h.postDelayed(this, 3000);
            Display d = Displays.displayOf(TvBrowserActivity.this);
            if (castMode || d == null || d.getDisplayId() == Display.DEFAULT_DISPLAY) return;
            if (!Prefs.bestPicture(TvBrowserActivity.this) || !Prefs.matchFrameRate(TvBrowserActivity.this)) {
                if (videoModeId != -1) { videoModeId = -1; applyPicture(); }
                return;
            }
            web.evaluateJavascript(FPS_JS, new android.webkit.ValueCallback<String>() {
                @Override public void onReceiveValue(String v) { onVideoFps(v == null ? "none" : v.replace("\"", "")); }
            });
        }
    };

    /** A measurement came back: switch the TV to a matching rate, or back to normal once the video has stopped. */
    void onVideoFps(String v) {
        Display d = Displays.displayOf(this);
        if (d == null || d.getDisplayId() == Display.DEFAULT_DISPLAY) return;
        if ("none".equals(v)) {
            if (++quietPolls >= 3 && videoModeId != -1) {
                videoModeId = -1;
                applyPicture();
                show("TV back to " + TvQuality.modeText(TvQuality.bestMode(d)), 2500);
            }
            return;
        }
        double fps;
        try { fps = TvQuality.snapFps(Double.parseDouble(v)); } catch (NumberFormatException e) { return; }
        if (fps <= 0) return;
        quietPolls = 0;
        Display.Mode best = TvQuality.bestMode(d), m = TvQuality.videoMode(d, fps);
        int want = m == null || best == null || m.getModeId() == best.getModeId() ? -1 : m.getModeId();
        if (want == videoModeId) return;
        videoModeId = want;
        applyPicture();
        if (want != -1) show("🎬  TV set to " + TvQuality.modeText(m) + " to match this " + String.format(java.util.Locale.US, "%.3g", fps)
                + " fps video (smoother motion)", 3500);
    }

    /** Best picture for the TV (Tools → Settings), or the video-matching mode while one plays. */
    private void applyPicture() {
        TvQuality.apply(this, false);
        if (videoModeId == -1) return;
        Display d = Displays.displayOf(this);
        if (d == null || d.getDisplayId() == Display.DEFAULT_DISPLAY) return;
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = videoModeId;
            getWindow().setAttributes(lp);
        } catch (Throwable ignored) {
        }
    }

    /** The page's renderer is gone: this WebView can't be used again. Close the page, keep the rest of TV Play running. */
    private void closeAfterRendererGone() {
        WebView v = web;
        web = null;
        h.removeCallbacks(pumpKeys);
        keyQueue.clear();
        hideCustom();
        if (root != null && v != null) root.removeView(v);
        if (v != null) { try { v.destroy(); } catch (Throwable ignored) {} }
        Ui.toast(this, "The web page stopped working, so TV Play closed it. Open it again from the phone.");
        finish();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !castMode) { immersive(); applyPicture(); }
    }

    private void immersive() {
        try {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } catch (Throwable ignored) {
        }
    }

    static String desktopAgent(String ua) {
        String ver = "130.0.0.0";
        if (ua != null) {
            Matcher m = Pattern.compile("Chrome/([0-9.]+)").matcher(ua);
            if (m.find()) ver = m.group(1);
        }
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + ver + " Safari/537.36";
    }

    /** Turns what the user typed into a web address: a URL as-is, otherwise a web search. */
    static String normalize(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        if (t.matches("(?i)^https?://.*")) return t;
        if (!t.contains(" ") && t.contains(".") && !t.endsWith(".")) return "https://" + t;
        return "https://www.google.com/search?q=" + Uri.encode(t);
    }

    // ------------------------------------------------------------------ remote control (from the phone)

    boolean onPhoneScreen() {
        Display d = getWindowManager().getDefaultDisplay();
        return d == null || d.getDisplayId() == Display.DEFAULT_DISPLAY;
    }

    /** Long-press on the page: a menu for the link under your finger. False (not a link) lets text selection work. */
    boolean linkMenu() {
        if (web == null || lockedNow()) return false;
        WebView.HitTestResult r = web.getHitTestResult();
        if (r == null) return false;
        int t = r.getType();
        if (t == WebView.HitTestResult.SRC_ANCHOR_TYPE) {
            showLinkMenu(r.getExtra());
            return true;
        }
        if (t == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
            // A picture that's a link: ask the page for the link's address.
            android.os.Message msg = h.obtainMessage();
            msg.setTarget(new Handler(getMainLooper()) {
                @Override public void handleMessage(android.os.Message m) {
                    Object u = m.getData() == null ? null : m.getData().get("url");
                    showLinkMenu(u == null ? null : u.toString());
                }
            });
            web.requestFocusNodeHref(msg);
            return true;
        }
        return false;
    }

    void showLinkMenu(final String href) {
        if (isFinishing() || href == null || !(href.startsWith("https://") || href.startsWith("http://"))) return;
        Ui.show(Ui.dialog(this).setTitle(href.length() > 120 ? href.substring(0, 120) + "…" : href)
                .setItems(new String[]{"📋  Copy link", "➡  Open here", "↗  Share link"}, new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        if (w == 0) BrowserActivity.copyToClipboard(TvBrowserActivity.this, href);
                        else if (w == 1) load(href);
                        else BrowserActivity.shareText(TvBrowserActivity.this, href);
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    /** The 🔗 button: this page's link (copy, share), or go to a link you copied. */
    void pageLinkMenu() {
        final String here = pageUrl != null && (pageUrl.startsWith("https://") || pageUrl.startsWith("http://")) ? pageUrl : null;
        Ui.show(Ui.dialog(this).setTitle(here == null ? "Link" : (here.length() > 120 ? here.substring(0, 120) + "…" : here))
                .setItems(new String[]{"📋  Copy this page's link", "↗  Share this page's link", "📥  Paste a link and go"},
                        new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        if (w == 2) { pasteAndGo(); return; }
                        if (here == null) { show("This page has no link to copy yet.", 2500); return; }
                        if (w == 0) BrowserActivity.copyToClipboard(TvBrowserActivity.this, here);
                        else BrowserActivity.shareText(TvBrowserActivity.this, here);
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    void pasteAndGo() {
        String u = BrowserActivity.linkFromClipboard(this);
        if (u == null) { show("Nothing to paste. Copy a link first.", 3000); return; }
        load(u);
    }

    void load(String url) {
        if (web == null || url == null) return;
        hideCustom();
        pendingBlocked = null;
        userLoadUntil = Long.MAX_VALUE; // until this page has finished loading
        web.loadUrl(url);
        show("Loading…");
    }

    String titleForRemote() {
        if (web == null) return "";
        String t = web.getTitle();
        return t == null || t.isEmpty() ? urlForRemote() : t;
    }

    // ------------------------------------------------------------------ Chromecast

    void noteMedia(Uri u) {
        final CastMedia.Found f = CastMedia.classify(u);
        if (f == null) return;
        noteFound(f, u);
    }

    // ------------------------------------------------------------------ streams whose address doesn't say so

    private final java.util.ArrayDeque<Object[]> recent = new java.util.ArrayDeque<>();
    private final java.util.Set<String> sniffed = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    /** Folders whose "scripts" or "pictures" turned out to be video pieces. */
    private final java.util.Set<String> mediaFolders = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private volatile long lastSegmentSniff;
    private static final java.util.concurrent.ExecutorService SNIFF = java.util.concurrent.Executors.newFixedThreadPool(2);

    /**
     * Every request the page makes (background thread): addresses that look like video but don't say "m3u8" are
     * checked by content, and when video pieces arrive without any known playlist, the page's recent requests are.
     * Nothing is blocked here: this page plays as usual.
     */
    private void sniffLater(final WebResourceRequest r) {
        Uri u = r.getUrl();
        if (u.getHost() != null && AdBlock.isAdHost(u.getHost())) return;
        if (StreamFinder.isSegment(u)) {
            long now = SystemClock.uptimeMillis();
            if (media.isEmpty() && now - lastSegmentSniff > 20000) {
                lastSegmentSniff = now;
                List<Object[]> l;
                synchronized (recent) { l = new ArrayList<>(recent); }
                java.util.Collections.reverse(l);
                for (int i = 0; i < l.size() && i < 12; i++) sniff((String) l.get(i)[0], (java.util.Map<String, String>) l.get(i)[1]);
            }
            return;
        }
        if (CastMedia.classify(u) != null || !StreamSniff.candidate(r)) return;
        java.util.Map<String, String> hd = r.getRequestHeaders() == null ? null : new java.util.HashMap<>(r.getRequestHeaders());
        if (Servers.videoish(u)) {
            // Video pieces dressed up as scripts or pictures: one check per folder is enough.
            if (StreamSniff.looksStatic(u) && mediaFolders.contains(StreamSniff.folder(u))) return;
            sniff(u.toString(), hd);
            return;
        }
        synchronized (recent) {
            recent.addLast(new Object[]{u.toString(), hd});
            while (recent.size() > 30) recent.removeFirst();
        }
    }

    private void sniff(final String url, final java.util.Map<String, String> headers) {
        if (sniffed.size() > 60 || !sniffed.add(url)) return;
        try {
            SNIFF.execute(new Runnable() {
                @Override public void run() {
                    String kind = StreamSniff.kind(url, headers);
                    Uri su = Uri.parse(url);
                    if (StreamSniff.MEDIA.equals(kind) && StreamSniff.looksStatic(su)) mediaFolders.add(StreamSniff.folder(su));
                    if (StreamSniff.HLS.equals(kind) || StreamSniff.DASH.equals(kind)) {
                        TvLog.i("browser", "a playlist without a playlist address: " + TvLog.url(url));
                        if (headers != null) lastStreamHeaders = headers;
                        Chromecast.noteHeaders(url, headers);
                        noteFound(new CastMedia.Found(url, StreamSniff.castType(kind)), Uri.parse(url));
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {}
    }

    /** The videos of the server switched away from (their playlists, still reloading, aren't the new server's). */
    private final java.util.Set<String> switchedFrom = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    private volatile boolean loggedLeftover;

    void noteFound(final CastMedia.Found f, Uri u) {
        if (u.getHost() != null && AdBlock.isAdHost(u.getHost())) return; // video ads
        if (!switchedFrom.isEmpty() && Servers.leftover(f.url, switchedFrom)) {
            if (!loggedLeftover) { loggedLeftover = true; TvLog.i("channel", "still the server before's video (" + TvLog.url(f.url) + "); waiting for " + currentServer + "'s"); }
            return;
        }
        lastStream = f.url;
        lastStreamAt = SystemClock.uptimeMillis();
        for (CastMedia.Found o : media) if (o.url.equals(f.url)) return;
        if (!CastMedia.isPart(f, media)) media.add(f);
        h.post(new Runnable() {
            @Override public void run() {
                updateCastBar();
                if (channelSwitchArmed()) followChannel();
            }
        });
    }

    /** Until when a channel you switched to sends its video to the TV by itself (0: off). */
    private long channelAutoUntil;
    static final long CHANNEL_AUTO_MS = 120_000;

    boolean channelSwitchArmed() { return channelAutoUntil > SystemClock.uptimeMillis(); }

    /** A channel was opened: while a page video is on the TV, the TV switches to this page's video once it plays. */
    void armChannelSwitch() { armChannelSwitch(Prefs.channelTv(this) != null && "cc".equals(Prefs.channelTarget(this))); }

    /** The Chromecast TV this channel goes to by itself when nothing is casting yet (null: you send it). */
    Chromecast.Device autoCastTv;
    /** Servers of this page already tried automatically (a channel's saved server is clicked once per load). */
    private boolean savedServerApplied;

    void armChannelSwitch(boolean autoCast) {
        castMode = true;
        savedServerApplied = false;
        servers.clear();
        currentServer = null;
        Chromecast.Session s = pageCast();
        autoCastTv = s == null && autoCast ? Prefs.channelTv(this) : null;
        if (s != null) {
            channelAutoUntil = SystemClock.uptimeMillis() + CHANNEL_AUTO_MS;
            show("Channel switched. Starting its video; " + s.device.name + " switches to it by itself.", 4500);
        } else if (autoCastTv != null) {
            channelAutoUntil = SystemClock.uptimeMillis() + CHANNEL_AUTO_MS;
            show("Starting the video; it goes to " + autoCastTv.name + " by itself. If it doesn't start, press ▶.", 4500);
        } else {
            channelAutoUntil = 0;
            show("Channel switched. Start the video (▶), then tap the blue bar to send it to the TV.", 4000);
        }
        scheduleAutoPlay();
        updateCastBar();
    }

    /** The armed channel's video showed up: send it to the TV that's casting, over the same connection. */
    private void followChannel() {
        if (testing) return; // the server tester is trying servers: the TV stays on what it plays
        Chromecast.Session s = pageCast();
        final CastMedia.Found f = bestMedia();
        if (f == null) return;
        if (s == null) {
            Chromecast.Device d = autoCastTv;
            if (d == null || Chromecast.active()) return;
            channelAutoUntil = 0;
            autoCastTv = null;
            TvLog.i("channel", "auto-cast to " + d.name + ": " + TvLog.url(f.url));
            CastUi.start(this, d, f, titleForRemote());
            castStarted();
            return;
        }
        if (f.url.equals(s.sourceUrl())) return;
        channelAutoUntil = 0;
        // Only switch the TV if its server lets the TV in: otherwise the TV would stop playing what works.
        new Thread(new Runnable() {
            @Override public void run() {
                final String refused = StreamProbe.tvRefuses(f.url);
                String viaPhone = null;
                Chromecast.Session cur = Chromecast.session();
                if (refused != null && cur != null && TvRelay.enabled(TvBrowserActivity.this)) {
                    try {
                        viaPhone = TvRelay.relay(TvBrowserActivity.this, cur.device.host, f.url,
                                Chromecast.relayHeaders(TvBrowserActivity.this, f.url, pageUrl, null));
                    } catch (java.io.IOException | RuntimeException e) {
                        TvLog.w("relay", "couldn't start the phone relay: " + e.getMessage());
                    }
                }
                final String relayed = viaPhone;
                h.post(new Runnable() {
                    @Override public void run() {
                        if (isFinishing()) return;
                        if (relayed != null) {
                            TvLog.i("channel", "TV follows through the phone to " + TvLog.url(f.url) + " (it refuses the TV: " + refused + ")");
                            CastUi.sendVideo(TvBrowserActivity.this, new CastMedia.Found(relayed, f.type), titleForRemote(), new Runnable() { @Override public void run() { castStarted(); } });
                            return;
                        }
                        if (refused != null) {
                            TvLog.w("channel", "not switching the TV: " + TvLog.url(f.url) + " refuses the TV (" + refused + ")");
                            show("This server doesn't let the TV in (" + refused + "). The TV keeps what it plays; try another server.", 5000);
                            return;
                        }
                        TvLog.i("channel", "TV follows to " + TvLog.url(f.url));
                        CastUi.sendVideo(TvBrowserActivity.this, f, titleForRemote(), new Runnable() { @Override public void run() { castStarted(); } });
                    }
                });
            }
        }, "tvplay-tvcheck").start();
    }

    // ------------------------------------------------------------------ starting the video by itself

    static final long[] AUTOPLAY_AT = {2500, 6000, 10000};

    private void scheduleAutoPlay() {
        h.removeCallbacks(autoPlay);
        autoPlayTry = 0;
        h.postDelayed(autoPlay, AUTOPLAY_AT[0]);
    }

    private int autoPlayTry;

    /**
     * A channel was picked: until its video plays, try to start it like you would. A video element on the page is
     * started directly; a player inside a frame gets a tap in its middle. These taps don't count as you tapping, so
     * the pop-up blocker still stops anything they might set off.
     */
    private final Runnable autoPlay = new Runnable() {
        @Override public void run() {
            if (web == null || isFinishing() || !channelSwitchArmed() || !media.isEmpty() && pageCast() == null && autoCastTv == null) return;
            if (!media.isEmpty()) return; // a video is loading: nothing to start
            web.evaluateJavascript(PLAY_JS, new android.webkit.ValueCallback<String>() {
                @Override public void onReceiveValue(String r) { tapPlayer(r); }
            });
            TvLog.i("autoplay", "try " + (autoPlayTry + 1) + " on " + TvLog.url(pageUrl));
            if (++autoPlayTry < AUTOPLAY_AT.length) h.postDelayed(this, AUTOPLAY_AT[autoPlayTry] - AUTOPLAY_AT[autoPlayTry - 1]);
        }
    };

    /** Starts a video element if there is one; otherwise returns where the biggest player frame is ("x,y" in CSS px). */
    static final String PLAY_JS = "(function(){var vs=document.querySelectorAll('video');for(var i=0;i<vs.length;i++){"
            + "var v=vs[i];if(v.offsetWidth>80&&v.paused){try{var p=v.play();if(p&&p.catch)p.catch(function(){});}catch(e){}return 'played';}}"
            + "var best=null,area=0,fs=document.querySelectorAll('iframe,video,[class*=player],[id*=player]');"
            + "for(var j=0;j<fs.length;j++){var r=fs[j].getBoundingClientRect();var a=r.width*r.height;if(r.width>160&&r.height>90&&a>area){area=a;best=fs[j];}}"
            + "if(!best)return '';best.scrollIntoView({block:'center'});var b=best.getBoundingClientRect();"
            + "return (b.left+b.width/2)+','+(b.top+b.height/2)+','+(window.devicePixelRatio||1);})()";

    void tapPlayer(String r) {
        if (r == null || web == null) return;
        String[] p = r.replace("\"", "").split(",");
        if (p.length < 3) return;
        try {
            float dpr = Float.parseFloat(p[2]);
            tapAt(Float.parseFloat(p[0]) * dpr, Float.parseFloat(p[1]) * dpr);
        } catch (NumberFormatException ignored) {}
    }

    /** A tap on the page that, unlike the remote's click, isn't counted as you (pop-ups stay blocked). */
    void tapAt(final float x, final float y) {
        if (web == null || x < 0 || y < 0 || x > web.getWidth() || y > web.getHeight()) return;
        final long down = SystemClock.uptimeMillis();
        MotionEvent d = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0);
        d.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        web.dispatchTouchEvent(d);
        d.recycle();
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (web == null) return;
                MotionEvent u = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0);
                u.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                web.dispatchTouchEvent(u);
                u.recycle();
            }
        }, 60);
    }

    // ------------------------------------------------------------------ servers (shared code: Servers)

    /** The page's server buttons ("Server 1", "Mirror 2", …), in page order. */
    final List<String> servers = new ArrayList<>();
    final List<Servers.Server> serverList = new ArrayList<>();
    /** The server you (or TV Play) picked last on this page. */
    String currentServer;
    boolean testing;
    Servers.Test serverTest;

    /** Looks for server buttons a few times while the page and its player load. */
    private final Runnable findServers = new Runnable() {
        @Override public void run() {
            if (web == null || isFinishing() || !castMode) return;
            web.evaluateJavascript(Servers.FIND_JS, new android.webkit.ValueCallback<String>() {
                @Override public void onReceiveValue(String r) { serversFound(Servers.parse(r), true); }
            });
        }
    };

    /** For tests: buttons with these labels. */
    void serversFound(List<String> labels) {
        List<Servers.Server> l = new ArrayList<>();
        for (String s : labels) l.add(new Servers.Server(s, null));
        serversFound(l, true);
    }

    void serversFound(List<Servers.Server> found, boolean log) {
        if (found.size() < 2) return; // one button isn't a choice
        if (log && !Servers.labels(found).equals(servers)) TvLog.i("servers", "found " + Servers.labels(found) + " on " + TvLog.url(pageUrl));
        serverList.clear();
        serverList.addAll(found);
        servers.clear();
        servers.addAll(Servers.labels(found));
        if (currentServer == null) currentServer = found.get(0).label;
        // A channel you set to a server: use it (once per load), the TV follows if it's casting.
        String saved = pageUrl == null ? null : Prefs.channelServer(this, pageUrl);
        if (saved != null && !savedServerApplied && servers.contains(saved) && !saved.equals(currentServer)) {
            savedServerApplied = true;
            chooseServer(saved, false);
        }
        updateCastBar();
    }

    private Servers.Server server(String label) {
        for (Servers.Server s : serverList) if (s.label.equals(label)) return s;
        return new Servers.Server(label, null);
    }

    /** Switches the page to [label]; the TV follows to its video (same TV, same connection). */
    void chooseServer(String label, boolean fromYou) {
        if (web == null || label == null) return;
        if (!label.equals(currentServer)) {
            // What the page plays now is the server before's: its player keeps reloading those playlists for a
            // moment after the switch, and none of them is the new server's video.
            switchedFrom.clear();
            for (CastMedia.Found o : media) switchedFrom.add(o.url);
            if (lastStream != null) switchedFrom.add(lastStream);
            Chromecast.Session cs = pageCast();
            if (cs != null && cs.sourceUrl() != null) switchedFrom.add(cs.sourceUrl());
            loggedLeftover = false;
        }
        currentServer = label;
        media.clear(); // the next video the page loads is this server's
        if (pageCast() != null || autoCastTv != null) channelAutoUntil = SystemClock.uptimeMillis() + CHANNEL_AUTO_MS;
        Servers.select(pageDriver, server(label));
        // The page's buttons sometimes ignore a scripted click: if nothing new loads, press once more like a finger.
        final String chosen = label;
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (isFinishing() || !chosen.equals(currentServer) || !media.isEmpty()) return;
                TvLog.i("servers", chosen + ": nothing new loaded after the click; pressing once more, like a finger");
                Servers.select(pageDriver, server(chosen), true);
            }
        }, 4000);
        if (fromYou) show("Switched to " + label + "." + (pageCast() != null ? " The TV follows once it plays." : ""), 3000);
        h.removeCallbacks(autoPlay);
        autoPlayTry = 0;
        h.postDelayed(autoPlay, AUTOPLAY_AT[0]);
        updateCastBar();
    }

    /** 🛰: pick a server, test them all, or keep one for this channel. [host] shows the dialogs (this page or the remote). */
    void serverMenu(final android.app.Activity host) {
        if (servers.size() < 2) {
            Ui.show(Ui.dialog(host).setTitle("Servers")
                    .setMessage("No server buttons found on this page yet. Start the video first; some sites only show their "
                            + "servers then. Buttons inside the video player itself can't be seen by TV Play.")
                    .setPositiveButton("Look again", new android.content.DialogInterface.OnClickListener() { @Override public void onClick(android.content.DialogInterface d, int w) { h.post(findServers); h.postDelayed(findServers, 2500); } })
                    .setNeutralButton("Log", new android.content.DialogInterface.OnClickListener() { @Override public void onClick(android.content.DialogInterface d, int w) { TvLog.show(host); } })
                    .setNegativeButton("Close", null));
            TvLog.w("servers", "no server buttons found on " + TvLog.url(pageUrl));
            h.post(findServers);
            return;
        }
        final boolean isChannel = pageUrl != null && isChannel(pageUrl);
        final String saved = pageUrl == null ? null : Prefs.channelServer(this, pageUrl);
        final List<String> items = new ArrayList<>();
        for (String s : servers) items.add((s.equals(currentServer) ? "●  " : "○  ") + s + (s.equals(saved) ? "  · channel's server" : ""));
        final ServerJobs jobs = ServerJobs.get(this);
        final boolean mine = jobs.url != null && pageUrl != null && BrowserActivity.samePage(jobs.url, pageUrl);
        items.add(mine && jobs.running ? "⚡  Testing… (" + jobs.step + ") · tap to see"
                : mine && jobs.results != null ? "⚡  Test results · tap to see (hold 🛰 to test again)" : "⚡  Test which server is best now");
        if (isChannel && currentServer != null) items.add("📌  Always start this channel on " + currentServer);
        if (isChannel && saved != null) items.add("✕  Forget the channel's server (" + saved + ")");
        Ui.show(Ui.dialog(host).setTitle("Servers")
                .setItems(items.toArray(new String[0]), new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        int n = servers.size();
                        if (w < n) { chooseServer(servers.get(w), true); return; }
                        if (w == n) {
                            if (mine && (jobs.running || jobs.results != null)) jobs.showResults(host); else testServers(host);
                            return;
                        }
                        String it = items.get(w);
                        if (it.startsWith("📌")) { Prefs.setChannelServer(TvBrowserActivity.this, pageUrl, currentServer); Ui.toast(host, "This channel will start on " + currentServer + "."); }
                        else { Prefs.setChannelServer(TvBrowserActivity.this, pageUrl, null); Ui.toast(host, "The channel starts on the page's own server again."); }
                    }
                })
                .setNeutralButton("Log", new android.content.DialogInterface.OnClickListener() { @Override public void onClick(android.content.DialogInterface d, int w) { TvLog.show(host); } })
                .setNegativeButton("Close", null));
    }

    boolean isChannel(String url) {
        for (String[] p : Prefs.pages(this)) if (BrowserActivity.samePage(p[1], url)) return true;
        return false;
    }

    // ------------------------------------------------------------------ server tester

    /** Every stream address the page asked for, with when (also repeats), for the tester. */
    volatile String lastStream;
    volatile long lastStreamAt;
    volatile java.util.Map<String, String> lastStreamHeaders;
    private android.app.AlertDialog testDialog;
    final java.util.Map<String, StreamProbe.Result> testResults = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, StreamProbe.Result>());

    /** This page, for the shared server code. */
    final Servers.Page pageDriver = new Servers.Page() {
        @Override public void eval(String js, android.webkit.ValueCallback<String> cb) { if (web != null) web.evaluateJavascript(js, cb); }
        @Override public void open(String url) { load(url); }
        @Override public String lastStream() { return lastStream; }
        @Override public long lastStreamAt() { return lastStreamAt; }
        @Override public java.util.Map<String, String> lastStreamHeaders() { return lastStreamHeaders; }
        @Override public String pageUrl() { return pageUrl; }
        @Override public android.content.Context context() { return TvBrowserActivity.this; }
        @Override public void startVideo() {
            if (web != null) web.evaluateJavascript(PLAY_JS, new android.webkit.ValueCallback<String>() {
                @Override public void onReceiveValue(String r) { tapPlayer(r); }
            });
        }
    };

    /**
     * Tests this page's servers in the background (on a copy of the page you don't see): this page, the TV and you
     * carry on. TV Play's notification shows the progress and the result; "Use" then switches this page (the TV follows).
     */
    void testServers(final android.app.Activity host) {
        if (pageUrl == null) return;
        Chromecast.Session s = pageCast();
        String name = "This stream";
        List<String[]> pages = Prefs.pages(this);
        for (int i = 0; i < pages.size(); i++) if (BrowserActivity.samePage(pages.get(i)[1], pageUrl)) name = "CH " + (i + 1);
        ServerJobs.get(this).start(this, pageUrl, name, s == null ? null : s.device);
        show("Testing servers in the background. Carry on; the notification (and 🛰) shows the result.", 4500);
    }

    /** The stream-looking links on this page → tick the ones to add as channels. */
    void channelsFromPage() {
        if (web == null) return;
        web.evaluateJavascript(StreamFinder.LINKS_JS, new android.webkit.ValueCallback<String>() {
            @Override public void onReceiveValue(String r) {
                List<String[]> found = StreamFinder.parseLinks(r, pageUrl);
                TvLog.i("channels", "links on this page: " + found.size());
                ChannelPicker.show(TvBrowserActivity.this, found, null);
            }
        });
    }

    /** Switches this page to another channel in place (no new screen). */
    void switchChannel(String url) {
        if (url == null) return;
        Prefs.setLastUrl(this, url);
        load(url);
        pageUrl = url; // the channel's page from now on, even before it finishes loading
        armChannelSwitch();
    }

    /** 📺: the channel list right on the page, plus adding this page. */
    void channelMenu() {
        final List<String[]> l = Prefs.pages(this);
        String[] items = new String[l.size() + 2];
        for (int i = 0; i < l.size(); i++) {
            boolean on = pageUrl != null && BrowserActivity.samePage(pageUrl, l.get(i)[1]);
            items[i] = (on ? "▶  " : "") + "CH " + (i + 1) + "  ·  " + l.get(i)[0];
        }
        items[l.size()] = "＋  Add this page as a channel";
        items[l.size() + 1] = "🔍  Add channels from this page's links";
        Ui.show(Ui.dialog(this).setTitle(l.isEmpty() ? "Channels" : "Switch channel")
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        if (w < l.size()) { switchChannel(l.get(w)[1]); return; }
                        if (w == l.size() + 1) { channelsFromPage(); return; }
                        String u = pageUrl;
                        if (u == null || !(u.startsWith("https://") || u.startsWith("http://"))) { show("Open a page first.", 2500); return; }
                        String t = titleForRemote();
                        if (Prefs.addChannel(TvBrowserActivity.this, t, u)) show("Added as CH " + Prefs.pages(TvBrowserActivity.this).size() + ".", 2500);
                        else show("Couldn't add it (at most " + Prefs.MAX_CHANNELS + " channels).", 3000);
                    }
                })
                .setNegativeButton("Close", null));
    }

    /** The video address the TV should play, or null if the page hasn't loaded one yet. */
    CastMedia.Found bestMedia() { return CastMedia.best(media); }

    List<CastMedia.Found> foundMedia() { return new ArrayList<>(media); }

    boolean castMode() { return castMode; }

    private void showCastRow(boolean show) {
        int v = show ? View.VISIBLE : View.GONE;
        castRow.setVisibility(v);
        castBar.setVisibility(v);
    }

    /** The page cast that's on the TV now (not YouTube), or null. */
    static Chromecast.Session pageCast() {
        Chromecast.Session s = Chromecast.session();
        return s != null && !s.isClosed() && !s.youtube() ? s : null;
    }

    private void updateCastBar() {
        if (castBar == null) return;
        String vid = castMode ? YouTubeCast.videoId(pageUrl) : null;
        if (ytBar != null) ytBar.setVisibility(vid != null ? View.VISIBLE : View.GONE);
        if (vid != null) { showCastRow(false); return; }
        videosBtn.setVisibility(View.GONE);
        if (srvBtn != null) {
            boolean show = castMode && servers.size() >= 2 && !YouTubeCast.isYouTube(pageUrl);
            srvBtn.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) srvBtn.setText("🛰  " + (currentServer != null && currentServer.length() <= 10 ? currentServer : "Servers"));
        }
        if (castMode && YouTubeCast.isYouTube(pageUrl)) {
            // On YouTube but not on a video yet.
            showCastRow(true);
            castBar.setText("▶  YouTube: tap a video, then “Play on TV”");
            castBar.setBackground(Ui.round(this, 0xE6161B22, 16, 0xFFE53935, 1.5f));
            return;
        }
        showCastRow(castMode);
        if (!castMode) return;
        CastMedia.Found f = bestMedia();
        Chromecast.Session s = pageCast();
        int n = media.size();
        if (n >= 2) {
            videosBtn.setVisibility(View.VISIBLE);
            videosBtn.setText("☰  " + n + " videos");
        }
        boolean primary;
        if (f == null) {
            castBar.setText("📡  Chromecast: press play on the video…");
            primary = false;
        } else if (s != null && f.url.equals(s.url)) {
            castBar.setText("📡  On " + s.device.name + ". Pick another server or video here to switch");
            primary = false;
        } else if (s != null) {
            castBar.setText("📡  Switch " + s.device.name + " to this video");
            primary = true;
        } else {
            castBar.setText("📡  Chromecast: send this video to the TV");
            primary = true;
        }
        castBar.setBackground(Ui.round(this, primary ? 0xF02F6FEB : 0xE6161B22, 16, 0xFF2F6FEB, 1.5f));
        castBar.setEnabled(true);
    }

    // ------------------------------------------------------------------ YouTube

    private LinearLayout ytBar;
    private volatile String pageUrl;
    private boolean ytCasting;

    String pageUrl() { return pageUrl; }

    private TextView ytButton(String label, int color, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        b.setTextSize(16);
        b.setGravity(Gravity.CENTER);
        b.setPadding(Math.round(px(8)), Math.round(px(14)), Math.round(px(8)), Math.round(px(14)));
        b.setBackground(Ui.round(this, color, 16, 0xFFE53935, 1.5f));
        b.setOnClickListener(l);
        return b;
    }

    /** The YouTube video on this page (if any) to the TV: play now, or add to the queue. Keeps the page open for the next pick. */
    void youTube(final boolean queue) {
        String vid = YouTubeCast.videoId(pageUrl);
        if (vid == null) return;
        String t = titleForRemote().replaceAll("\\s*-\\s*YouTube$", "");
        Chromecast.YouTubeDone done = new Chromecast.YouTubeDone() {
            @Override public void done(boolean ok, String message) {
                if (isFinishing()) return;
                show(ok ? message + "  Pick another video to play or queue." : message, 4000);
                if (ok) { ytCasting = true; h.removeCallbacks(pausePhone); h.post(pausePhone); }
            }
        };
        if (queue) CastUi.queueYouTube(this, vid, t, done); else CastUi.playYouTube(this, vid, t, done);
    }

    /** While YouTube plays on the TV, keep the phone's copy of the page quiet so it doesn't play twice. */
    private final Runnable pausePhone = new Runnable() {
        @Override public void run() {
            Chromecast.Session s = Chromecast.session();
            if (!ytCasting || web == null || s == null || !s.youtube()) return;
            web.evaluateJavascript("document.querySelectorAll('video').forEach(function(v){v.pause();v.muted=true;})", null);
            h.postDelayed(this, 1500);
        }
    };

    private void castNow() {
        CastMedia.Found f = bestMedia();
        if (f == null) {
            show("Start the video on the page first (tap its ▶). If the site has several servers, pick one and press play.", 3500);
            return;
        }
        Chromecast.Session s = pageCast();
        if (s != null && f.url.equals(s.url)) { chooseMedia(); return; } // already on the TV: offer the others
        castMedia(f);
    }

    /** Every video this page loaded, newest first (the server you picked last is on top). */
    void chooseMedia() {
        List<CastMedia.Found> l = foundMedia();
        if (l.isEmpty()) { castNow(); return; }
        CastUi.chooseVideo(this, l, titleForRemote(), new Runnable() {
            @Override public void run() { castStarted(); }
        });
    }

    /** Sends [f]: to the TV that's casting now (no need to pick it again), otherwise to a TV you pick. */
    private void castMedia(final CastMedia.Found f) {
        CastUi.sendVideo(this, f, titleForRemote(), new Runnable() {
            @Override public void run() { castStarted(); }
        });
    }

    /**
     * The TV plays the video by itself now. The page stays open (quiet) so you can try another server or video and
     * switch with one tap; Back closes it.
     */
    void castStarted() {
        if (isFinishing() || web == null) return;
        pageCasting = true;
        Chromecast.Session cs = pageCast();
        if (cs != null && pageUrl != null) cs.pageUrl = pageUrl;
        web.evaluateJavascript("document.querySelectorAll('video').forEach(function(v){v.pause();v.muted=true;})", null);
        h.removeCallbacks(quietPhone);
        h.postDelayed(quietPhone, 1500);
        show("Playing on the TV. To switch, pick another server or video here and tap the blue bar. Back closes this page.", 5000);
        updateCastBar();
    }

    private boolean pageCasting;

    /** While a page video plays on the TV, the phone's copy stays muted. Not paused: a server you start must load. */
    private final Runnable quietPhone = new Runnable() {
        @Override public void run() {
            if (!pageCasting || web == null || pageCast() == null) return;
            web.evaluateJavascript("document.querySelectorAll('video').forEach(function(v){v.muted=true;})", null);
            h.postDelayed(this, 1500);
        }
    };

    /** For "Clear data": empties this page's cache and back/forward history. */
    void clearCacheAndHistory() {
        if (web == null) return;
        web.clearCache(true);
        web.clearHistory();
        web.clearFormData();
    }

    // ------------------------------------------------------------------ password fields

    private volatile boolean passwordFocused;

    /** True if the box focused on the TV page is a password field (as of the last check). */
    boolean passwordFocused() { return passwordFocused; }

    /** Finds the focused field, following same-site frames; cross-site frames can't be looked into (reported as "x"). */
    static final String PASSWORD_JS = "(function(){try{var e=document.activeElement;"
            + "for(var i=0;i<5&&e&&(e.tagName==='IFRAME'||e.tagName==='FRAME');i++){try{e=e.contentDocument.activeElement}catch(x){return 'x'}}"
            + "if(!e||e.tagName!=='INPUT')return 'n';var t=(e.type||'').toLowerCase(),a=(e.autocomplete||'').toLowerCase();"
            + "return (t==='password'||a.indexOf('password')>=0||a==='one-time-code')?'p':'n'}catch(x){return 'n'}})()";

    /** Checks the page's focused field; [after] runs on the main thread once known. */
    void checkPasswordFocus(final Runnable after) {
        if (web == null) return;
        web.evaluateJavascript(PASSWORD_JS, new android.webkit.ValueCallback<String>() {
            @Override public void onReceiveValue(String v) {
                passwordFocused = v != null && v.contains("p");
                if (after != null) after.run();
            }
        });
    }

    String urlForRemote() { return web == null || web.getUrl() == null ? "" : web.getUrl(); }

    void back() {
        if (customView != null) { hideCustom(); return; }
        if (web != null && web.canGoBack()) web.goBack();
        else if (castMode) finish(); // the phone page for Chromecast: nothing to go back to, so close it
        else show("Start of this page's history");
    }

    void forward() { if (web != null && web.canGoForward()) web.goForward(); }

    void reload() { if (web != null) { web.reload(); show("Reloading…"); } }

    void zoom(boolean in) {
        if (web == null) return;
        boolean ok = in ? web.zoomIn() : web.zoomOut();
        if (!ok) {
            WebSettings s = web.getSettings();
            s.setTextZoom(Math.max(50, Math.min(250, s.getTextZoom() + (in ? 15 : -15))));
        }
    }

    void page(boolean down) {
        if (web == null) return;
        web.evaluateJavascript("window.scrollBy(0," + (down ? "" : "-") + "Math.round(window.innerHeight*0.8))", null);
    }

    void setDesktop(boolean desktop) {
        if (web == null) return;
        web.getSettings().setUserAgentString(desktop ? desktopUa : mobileUa);
        web.reload();
        show(desktop ? "Desktop site" : "Mobile site");
    }

    void playPause() {
        js("(function(){var v=document.querySelector('video')||document.querySelector('audio');"
                + "if(!v)return 'none';if(v.paused){v.play();return 'play';}v.pause();return 'pause';})()",
                "play", "▶  Playing", "pause", "⏸  Paused", "none", "No video found on this page");
    }

    /** Stretches the page's video over the whole TV (and back). Works even when the site's own button is hard to reach. */
    void fillVideo() {
        js("(function(){var v=document.querySelector('video');if(!v)return 'none';"
                + "if(v.dataset.tvfill){v.style.cssText=v.dataset.tvold||'';delete v.dataset.tvfill;return 'off';}"
                + "v.dataset.tvold=v.style.cssText;v.dataset.tvfill='1';"
                + "v.style.cssText='position:fixed!important;left:0!important;top:0!important;width:100vw!important;height:100vh!important;"
                + "max-width:none!important;max-height:none!important;z-index:2147483647!important;background:#000!important;object-fit:contain!important;';"
                + "return 'on';})()",
                "on", "Video fills the TV", "off", "Video back to normal", "none", "No video found on this page");
    }

    /** Keeps the page inside the TV's visible area if the TV crops the edges (set in Picture check). */
    void applyInset() {
        int pct = Prefs.tvInset(this);
        final int ix = Math.round(getResources().getDisplayMetrics().widthPixels * pct / 100f);
        final int iy = Math.round(getResources().getDisplayMetrics().heightPixels * pct / 100f);
        if (root != null) root.setPadding(ix, iy, ix, iy);
    }

    // ------------------------------------------------------------------ typing from the phone

    private final java.util.ArrayDeque<KeyEvent> keyQueue = new java.util.ArrayDeque<>();
    private final Runnable pumpKeys = new Runnable() {
        @Override public void run() {
            // A few keys per frame: fast, but never floods the page (that's what caused visible hitches).
            for (int i = 0; i < 24 && !keyQueue.isEmpty(); i++) {
                KeyEvent e = keyQueue.poll();
                if (web != null) web.dispatchKeyEvent(e);
            }
            if (!keyQueue.isEmpty()) h.postDelayed(this, 16);
        }
    };

    private void queue(KeyEvent[] events) {
        if (events == null) return;
        boolean idle = keyQueue.isEmpty();
        java.util.Collections.addAll(keyQueue, events);
        if (idle) h.post(pumpKeys);
    }

    private void queueKey(int code, int times) {
        long t = SystemClock.uptimeMillis();
        KeyEvent[] e = new KeyEvent[times * 2];
        for (int i = 0; i < times; i++) {
            e[i * 2] = new KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0);
            e[i * 2 + 1] = new KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0);
        }
        queue(e);
    }

    /** Types [text] into whatever field is selected on the TV page, like a real keyboard would. */
    void typeText(String text) {
        if (web == null || text == null || text.isEmpty()) return;
        if (!web.hasFocus()) web.requestFocus();
        android.view.KeyCharacterMap km = android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD);
        StringBuilder odd = new StringBuilder();
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            String ch = new String(Character.toChars(cp));
            KeyEvent[] ev = km.getEvents(ch.toCharArray());
            if (ev != null) {
                if (odd.length() > 0) { insertJs(odd.toString()); odd.setLength(0); }
                queue(ev);
            } else {
                odd.append(ch); // emoji, accents, etc.
            }
            i += Character.charCount(cp);
        }
        if (odd.length() > 0) insertJs(odd.toString());
    }

    private void insertJs(final String s) {
        // Wait for queued keys first so the text stays in order.
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (!keyQueue.isEmpty()) { h.postDelayed(this, 16); return; }
                if (web != null) web.evaluateJavascript("document.execCommand('insertText',false," + org.json.JSONObject.quote(s) + ")", null);
            }
        }, 16);
    }

    void typeBackspace(int n) { if (web != null && n > 0) queueKey(KeyEvent.KEYCODE_DEL, Math.min(n, 500)); }

    void typeEnter() { if (web != null) queueKey(KeyEvent.KEYCODE_ENTER, 1); }

    /** Picks the page's search box (if it has one) so typing goes there. */
    void focusSearch() {
        js("(function(){var e=document.querySelector('input[type=search],input[name=q],input[name=search],input[aria-label*=earch i],input[placeholder*=earch i],input[type=text],textarea');"
                + "if(!e)return 'none';e.focus();e.scrollIntoView({block:'center'});return 'ok';})()",
                "ok", "Typing into the search box", "none", "No search box found. Click the box on the TV first.");
        if (web != null) web.requestFocus();
    }

    // ------------------------------------------------------------------ ad blocker

    private boolean recentInput() { return SystemClock.uptimeMillis() - lastInputAt < 5000; }

    private int hitType() {
        try {
            WebView.HitTestResult r = web == null ? null : web.getHitTestResult();
            return r == null ? WebView.HitTestResult.UNKNOWN_TYPE : r.getType();
        } catch (Throwable t) {
            return WebView.HitTestResult.UNKNOWN_TYPE;
        }
    }

    private boolean clickedAnyLink() {
        int t = hitType();
        return recentInput() && (t == WebView.HitTestResult.SRC_ANCHOR_TYPE || t == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE);
    }

    /** Did the user just click a real link that leads to [targetSite]? */
    private boolean clickedLinkTo(String targetSite) {
        if (!recentInput()) return false;
        int t = hitType();
        if (t == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) return true; // picture link; address not known here
        if (t != WebView.HitTestResult.SRC_ANCHOR_TYPE) return false;
        String href = web.getHitTestResult().getExtra();
        String host = href == null ? null : Uri.parse(href).getHost();
        return host == null || AdBlock.site(host).equals(targetSite);
    }

    private void blockedNav(Uri u) {
        AdBlock.blocked.incrementAndGet();
        pendingBlocked = u.toString();
        pendingBlockedAt = SystemClock.uptimeMillis();
        String site = AdBlock.site(u.getHost());
        boolean learnedIt = !AdBlock.isAdHost(u.getHost()) && AdBlock.learn(this, u.getHost(), currentSite);
        pendingLearned = learnedIt ? site : null;
        show("Blocked a jump to " + site + (learnedIt ? " (now on your block list)" : "")
                + "   ·   Wanted it? Press Options, or “Open blocked page” on the phone", 4500);
    }

    /**
     * Gives the pop-up a hidden, script-free view just long enough to see where it goes. Nothing is fetched from
     * another site: the address alone says where it was going, so the ad network never gets the visit (or your
     * cookies for it). Only a hop on the page's own site is loaded, to see where it leads.
     */
    private boolean catchPopup(android.os.Message resultMsg) {
        if (resultMsg == null || !(resultMsg.obj instanceof WebView.WebViewTransport)) return false;
        final WebView sniff;
        try {
            sniff = new WebView(this);
        } catch (Throwable t) {
            return false;
        }
        WebSettings ss = sniff.getSettings();
        ss.setJavaScriptEnabled(false);
        ss.setAllowFileAccess(false);
        ss.setAllowContentAccess(false);
        final String page = currentSite;
        final Runnable kill = new Runnable() {
            @Override public void run() { try { sniff.stopLoading(); sniff.destroy(); } catch (Throwable ignored) {} }
        };
        sniff.setWebViewClient(new WebViewClient() {
            boolean done;

            void seen(Uri u) {
                if (done || u == null || u.getHost() == null) return;
                String site = AdBlock.site(u.getHost());
                if (site.equals(page)) return; // a same-site hop (e.g. /go?id=...): wait for where it ends up
                done = true;
                boolean fresh = !allowedSites.contains(site) && !AdBlock.isAdHost(u.getHost()) && AdBlock.learn(TvBrowserActivity.this, u.getHost(), page);
                show(fresh ? "Pop-up blocked · learned " + site + " as an ad site" : "Pop-up blocked", fresh ? 2500 : 1200);
                h.post(kill);
            }

            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (!"http".equals(u.getScheme()) && !"https".equals(u.getScheme())) return true; // no apps, no files
                seen(u);
                return done;
            }
            @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap b) {
                if (url != null && !url.startsWith("about:")) seen(Uri.parse(url));
                if (done) v.stopLoading();
            }
            @Override public android.webkit.WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                // Background thread. Pictures, scripts and frames are never needed.
                if (!r.isForMainFrame()) return emptyResponse();
                if (popupHopOnPageSite(page, r.getUrl())) return null;
                final Uri u = r.getUrl();
                h.post(new Runnable() { @Override public void run() { seen(u); } });
                return emptyResponse(); // learned from the address; never sent to that site
            }
            @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                h.post(kill); // the renderer is shared: don't let this hidden view take TV Play down with it
                return true;
            }
        });
        ((WebView.WebViewTransport) resultMsg.obj).setWebView(sniff);
        resultMsg.sendToTarget();
        h.postDelayed(kill, 8000);
        return true;
    }

    /** For the pop-up catcher: is [u] a web address on the page's own site (safe to follow to see where it leads)? */
    static boolean popupHopOnPageSite(String pageSite, Uri u) {
        if (u == null || u.getHost() == null || pageSite == null || pageSite.isEmpty()) return false;
        if (!"http".equals(u.getScheme()) && !"https".equals(u.getScheme())) return false;
        return AdBlock.site(u.getHost()).equals(pageSite);
    }

    private static android.webkit.WebResourceResponse emptyResponse() {
        return new android.webkit.WebResourceResponse("text/plain", "utf-8", new java.io.ByteArrayInputStream(new byte[0]));
    }

    /** Third-party sites this page loaded that aren't blocked yet, busiest first. */
    java.util.List<String> unblockedPageSites() {
        java.util.List<java.util.Map.Entry<String, Integer>> e = new java.util.ArrayList<>(pageSites.entrySet());
        java.util.Collections.sort(e, new java.util.Comparator<java.util.Map.Entry<String, Integer>>() {
            @Override public int compare(java.util.Map.Entry<String, Integer> a, java.util.Map.Entry<String, Integer> b) { return b.getValue() - a.getValue(); }
        });
        java.util.List<String> out = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, Integer> x : e) {
            String site = x.getKey();
            if (site.isEmpty() || site.equals(currentSite) || AdBlock.isSafeSite(site) || AdBlock.isAdHost(site)) continue;
            out.add(site);
        }
        return out;
    }

    String pageSite() { return currentSite; }

    /** The page the blocker last stopped, if that was within the last minute. */
    String pendingBlocked() {
        return pendingBlocked != null && SystemClock.uptimeMillis() - pendingBlockedAt < 60_000 ? pendingBlocked : null;
    }

    /** "I did want that page": open it and trust that site for the rest of this session. */
    void openBlocked() {
        String url = pendingBlocked();
        if (url == null || web == null) return;
        String host = Uri.parse(url).getHost();
        if (host != null) {
            allowedSites.add(AdBlock.site(host));
            AdBlock.unlearn(this, host); // it wasn't an ad after all
        }
        pendingLearned = null;
        load(url);
    }

    void setAdBlock(boolean on) {
        adOn = on;
        if (web == null) return;
        web.getSettings().setSupportMultipleWindows(on);
        web.reload();
        show(on ? "Ad blocker on" : "Ad blocker off");
    }

    void setThirdPartyCookies(boolean on) {
        if (web == null) return;
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, on);
        web.reload();
        show(on ? "Third-party cookies on" : "Third-party cookies off");
    }

    /**
     * Is [origin] (a frame asking for something) a known ad or tracker site embedded in the page? Checked whether or not
     * the blocker is on. The page's own site is never one: you chose to open it.
     */
    static boolean isAdFrame(Uri origin, String pageSite) {
        String host = origin == null ? null : origin.getHost();
        return host != null && !AdBlock.site(host).equals(pageSite) && AdBlock.isAdHost(host);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            touchLocked = lockedNow();
            if (touchLocked) lockedNote();
            else lastInputAt = SystemClock.uptimeMillis(); // mouse or touch on the TV
        }
        if (touchLocked) return true; // the whole gesture
        return super.dispatchTouchEvent(e);
    }

    // ------------------------------------------------------------------ phone locked
    //
    // The page stays on the TV while the phone is locked, so a video keeps playing, but it can't be used until the
    // phone is unlocked: otherwise anyone with the controller, or a mouse or keyboard plugged into DeX, could use
    // your signed-in sites. (On the phone itself the page never shows over the lock screen at all.)

    private boolean touchLocked;
    private boolean lockedCache;
    private long lockCheckedAt = -1, lockedNoteAt = -1;

    /** Is the phone locked (its PIN, pattern, password or fingerprint is needed)? */
    boolean lockedNow() {
        KeyguardManager km = getSystemService(KeyguardManager.class);
        lockedCache = km != null && km.isDeviceLocked();
        lockCheckedAt = SystemClock.uptimeMillis();
        return lockedCache;
    }

    /** The same, asking Android at most twice a second (mouse and stick movements come in streams). */
    private boolean lockedCached() {
        long now = SystemClock.uptimeMillis();
        return lockCheckedAt >= 0 && now - lockCheckedAt < 500 ? lockedCache : lockedNow();
    }

    private void lockedNote() {
        long now = SystemClock.uptimeMillis();
        if (lockedNoteAt >= 0 && now - lockedNoteAt < 4000) return;
        lockedNoteAt = now;
        show("🔒  Unlock the phone to use this page. △ still plays and pauses.", 3500);
    }

    /** What still works on the TV while the phone is locked: play/pause, filling the TV, volume and media keys. */
    static boolean allowedWhileLocked(KeyEvent e) {
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_VOLUME_UP: case KeyEvent.KEYCODE_VOLUME_DOWN: case KeyEvent.KEYCODE_VOLUME_MUTE:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: case KeyEvent.KEYCODE_MEDIA_PLAY: case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                return true;
            case KeyEvent.KEYCODE_BUTTON_Y: case KeyEvent.KEYCODE_BUTTON_X:
                return Controllers.fromGamepad(e);
            default:
                return false;
        }
    }

    private void js(String code, final String... map) {
        if (web == null) return;
        web.evaluateJavascript(code, new android.webkit.ValueCallback<String>() {
            @Override public void onReceiveValue(String v) {
                String r = v == null ? "" : v.replace("\"", "");
                for (int i = 0; i + 1 < map.length; i += 2) if (map[i].equals(r)) { show(map[i + 1]); return; }
            }
        });
    }

    /** Touchpad on the phone: move the TV pointer by a fraction of the TV's size. */
    void moveCursorFraction(float fx, float fy) {
        moveCursorPx(fx * root.getWidth(), fy * root.getHeight());
    }

    void scrollFraction(float fy) {
        if (web != null) web.scrollBy(0, Math.round(fy * root.getHeight() * 1.5f));
    }

    private void moveCursorPx(float dx, float dy) {
        if (root.getWidth() == 0) return;
        if (cx < 0) { cx = root.getWidth() / 2f; cy = root.getHeight() / 2f; }
        cx = Math.max(0, Math.min(root.getWidth() - 1, cx + dx));
        cy = Math.max(0, Math.min(root.getHeight() - 1, cy + dy));
        cursor.setVisibility(View.VISIBLE);
        cursor.setTranslationX(cx - cursor.getWidth() / 2f);
        cursor.setTranslationY(cy - cursor.getHeight() / 2f);
        h.removeCallbacks(hideCursor);
        h.postDelayed(hideCursor, 6000);
    }

    /** A real tap at the pointer (also counts as the "user gesture" some videos need to start). */
    void click() {
        if (root.getWidth() == 0) return;
        if (cx < 0) moveCursorPx(0, 0);
        final View target = customView != null ? customBox : web;
        if (target == null) return;
        final float x = cx, y = cy;
        final long down = SystemClock.uptimeMillis();
        lastInputAt = down;
        MotionEvent d = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0);
        d.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        target.dispatchTouchEvent(d);
        d.recycle();
        h.postDelayed(new Runnable() {
            @Override public void run() {
                MotionEvent u = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0);
                u.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                target.dispatchTouchEvent(u);
                u.recycle();
            }
        }, 60);
        cursor.animate().scaleX(0.7f).scaleY(0.7f).setDuration(80).withEndAction(new Runnable() {
            @Override public void run() { cursor.animate().scaleX(1f).scaleY(1f).setDuration(80).start(); }
        }).start();
    }

    private void show(String msg) { show(msg, 2200); }

    private void show(String msg, long ms) {
        h.removeCallbacks(hideNote);
        note.animate().cancel();
        note.setText(msg);
        note.setAlpha(1f);
        h.postDelayed(hideNote, ms);
    }

    private void showCustom(View v, WebChromeClient.CustomViewCallback cb) {
        if (customView != null) hideCustom();
        customView = v;
        customCallback = cb;
        customBox.addView(v, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        customBox.setVisibility(View.VISIBLE);
        cursor.bringToFront();
        note.bringToFront();
        immersive();
    }

    private void hideCustom() {
        if (customView == null) return;
        customBox.removeView(customView);
        customBox.setVisibility(View.GONE);
        customView = null;
        if (customCallback != null) {
            try { customCallback.onCustomViewHidden(); } catch (Throwable ignored) {}
        }
        customCallback = null;
    }

    // ------------------------------------------------------------------ controller

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (!allowedWhileLocked(e) && lockedNow()) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) lockedNote();
            return true;
        }
        if (!Controllers.fromGamepad(e)) return super.dispatchKeyEvent(e);
        boolean up = e.getAction() == KeyEvent.ACTION_UP;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_BUTTON_A:
                if (cursor.getVisibility() == View.VISIBLE) {
                    if (up) click();
                    return true;
                }
                lastInputAt = SystemClock.uptimeMillis();
                if (web != null) web.dispatchKeyEvent(new KeyEvent(e.getAction(), KeyEvent.KEYCODE_DPAD_CENTER));
                return true;
            case KeyEvent.KEYCODE_BUTTON_START:
                if (up && pendingBlocked() != null) openBlocked();
                return true;
            case KeyEvent.KEYCODE_BUTTON_B:
                if (up) back();
                return true;
            case KeyEvent.KEYCODE_BUTTON_Y:
                if (up) playPause();
                return true;
            case KeyEvent.KEYCODE_BUTTON_X:
                if (up) fillVideo();
                return true;
            case KeyEvent.KEYCODE_BUTTON_L1:
                if (up) back();
                return true;
            case KeyEvent.KEYCODE_BUTTON_R1:
                if (up) forward();
                return true;
            default:
                cursor.setVisibility(View.GONE);
                return super.dispatchKeyEvent(e);
        }
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if (lockedCached()) { vx = vy = sv = 0; return true; } // no pointer, scrolling or hovering while locked
        if (!Controllers.fromJoystick(e)) return super.dispatchGenericMotionEvent(e);
        vx = e.getAxisValue(MotionEvent.AXIS_X);
        vy = e.getAxisValue(MotionEvent.AXIS_Y);
        sv = e.getAxisValue(MotionEvent.AXIS_RZ);
        if (Math.abs(vx) > 0.15f || Math.abs(vy) > 0.15f || Math.abs(sv) > 0.2f) {
            if (!ticking) { ticking = true; h.post(tick); }
            return true;
        }
        return super.dispatchGenericMotionEvent(e); // D-pad still moves between links
    }
}
