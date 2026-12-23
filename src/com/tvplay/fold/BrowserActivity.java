package com.tvplay.fold;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Display;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/** Phone side of the TV Browser: pick a page, then use the phone as a remote (or leave and use other apps). */
public class BrowserActivity extends Activity {
    private final Handler h = new Handler(Looper.getMainLooper());
    private EditText address;
    private TextView nowOn;
    private LinearLayout remoteBox, pagesBox;
    static final String EXTRA_PLAY_URL = "com.tvplay.fold.PLAY_URL", EXTRA_PLAY_SERVER = "com.tvplay.fold.PLAY_SERVER";
    static final String EXTRA_TEST_RESULTS = "com.tvplay.fold.TEST_RESULTS";
    private TextView toPage, targetRow, chStatus, jobStatus;
    private final Runnable jobChanged = new Runnable() { @Override public void run() { updateJob(); renderPages(); } };

    private void updateJob() {
        if (jobStatus == null) return;
        String s = ServerJobs.get(this).status();
        jobStatus.setVisibility(s == null ? View.GONE : View.VISIBLE);
        if (s != null) jobStatus.setText(s);
    }

    /** From the notification: show a finished test, or play a channel on a server picked elsewhere. */
    private void handleExtras(Intent i) {
        if (i == null) return;
        if (i.getBooleanExtra(EXTRA_TEST_RESULTS, false)) {
            i.removeExtra(EXTRA_TEST_RESULTS);
            ServerJobs.get(this).showResults(this);
        }
        String play = i.getStringExtra(EXTRA_PLAY_URL);
        if (play != null) {
            String server = i.getStringExtra(EXTRA_PLAY_SERVER);
            i.removeExtra(EXTRA_PLAY_URL);
            Chromecast.Session s = Chromecast.session();
            Chromecast.Device tv = s != null && !s.isClosed() ? s.device : Prefs.channelTv(this);
            if (tv != null) directPlay(play, tv, server);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleExtras(intent);
    }
    private FrameLayout finderBox;
    StreamFinder finder;

    private void updateTarget() {
        if (targetRow == null) return;
        String t = Prefs.channelTarget(this);
        Chromecast.Device d = Prefs.channelTv(this);
        targetRow.setText("Channels play on: " + ("cc".equals(t) && d != null ? "📡 " + (d.cast() ? "Chromecast · " : "") + d.name
                : "screen".equals(t) ? "🖥 TV screen (cable, Wireless DeX or Miracast)" : "ask each time") + "  ›");
    }

    /**
     * Where channels play: a Chromecast TV (picked from the list, remembered), the TV screen, or ask each time.
     * [then] runs after a choice (e.g. the channel you tapped), or null.
     */
    void chooseTarget(final Runnable then) {
        Chromecast.Device d = Prefs.channelTv(this);
        String[] items = {
                "📡  Smart TV or Chromecast on the Wi-Fi…" + (d != null ? " (now: " + d.name + ")" : ""),
                "🖥  TV screen: cable, Wireless DeX or Miracast",
                "❔  Ask each time"};
        Ui.show(Ui.dialog(this).setTitle("Channels play on")
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface di, int w) {
                        if (w == 0) {
                            CastUi.pickTv(BrowserActivity.this, new CastUi.TvPicked() {
                                @Override public void picked(Chromecast.Device tv) {
                                    Prefs.setChannelTarget(BrowserActivity.this, "cc", tv);
                                    updateTarget();
                                    if (then != null) then.run();
                                }
                            });
                            return;
                        }
                        Prefs.setChannelTarget(BrowserActivity.this, w == 1 ? "screen" : "", null);
                        updateTarget();
                        if (then != null && w == 1) then.run();
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    /** TV Play's main screen. The page (and any cast) keeps playing. */
    void goHome() {
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    /** The page open on the phone (Chromecast pages), brought back as it was. */
    void backToPage() {
        TvBrowserActivity b = TvBrowserActivity.current();
        if (b == null || b.isFinishing() || !b.onPhoneScreen()) { updateNav(); return; }
        startActivity(new Intent(this, TvBrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void updateNav() {
        if (toPage == null) return;
        TvBrowserActivity b = TvBrowserActivity.current();
        toPage.setVisibility(b != null && !b.isFinishing() && b.onPhoneScreen() ? View.VISIBLE : View.GONE);
    }
    private TextView desktopBtn, adBtn, adInfo, blockedBtn;
    private String lastTitle = "";
    private LinearLayout castBox;
    private final List<View> castOnly = new ArrayList<>();
    private TextView castStatus, castPause, castVolDown, castVolUp, castGuard, castRelay;
    private final Chromecast.Listener castListener = new Chromecast.Listener() {
        @Override public void changed(Chromecast.State s) { updateCast(); }
    };

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            updateStatus();
            updateCast();
            checkTypingPrivacy();
            // Check often while you're typing, so a password field is hidden before the first letters.
            h.postDelayed(this, typeBox != null && typeBox.hasFocus() ? 400 : 1500);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        TvLog.init(this);
        Ui.scale = 1f;
        AdBlock.init(this);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        scroll.setClipToPadding(false);
        LinearLayout box = Ui.vbox(this);
        int pd = Ui.dp(this, 18);
        box.setPadding(pd, pd, pd, Ui.dp(this, 30));
        scroll.addView(box);
        Ui.applyInsets(scroll, 0);

        // ← Home (TV Play's main screen)  ·  Back to the page →  (toggle between the menu and the page)
        LinearLayout nav = Ui.hbox(this);
        TextView home = Ui.navButton(this, "←  Home", new View.OnClickListener() {
            @Override public void onClick(View v) { goHome(); }
        });
        home.setTag("nav:home");
        nav.addView(home);
        nav.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        toPage = Ui.navButton(this, "Back to the page  →", new View.OnClickListener() {
            @Override public void onClick(View v) { backToPage(); }
        });
        toPage.setTag("nav:page");
        nav.addView(toPage);
        box.addView(nav, Ui.matchWrap(this, 0));
        box.addView(Ui.text(this, "TV Browser", 24, Ui.TEXT, true), Ui.matchWrap(this, 12));
        TextView sub = Ui.text(this, "Put any web page on the TV. It keeps playing while you use other apps on the phone.", 14, Ui.SUB, false);
        sub.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 12));
        box.addView(sub);

        nowOn = Ui.text(this, "", 15, Ui.TEXT, true);
        box.addView(nowOn);

        address = new EditText(this);
        address.setSingleLine(true);
        address.setHint("Type a website or search");
        address.setHintTextColor(Ui.DIM);
        address.setTextColor(Ui.TEXT);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        // Incognito keyboard: don't learn addresses into the keyboard's suggestions.
        address.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        address.setBackground(Ui.round(this, Ui.CARD_HI, 14, Ui.STROKE, 1));
        address.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        address.setText(Prefs.lastUrl(this));
        address.setSelectAllOnFocus(true);
        address.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int id, KeyEvent e) { showTyped(); return true; }
        });
        box.addView(address, Ui.matchWrap(this, 10));

        LinearLayout row = Ui.hbox(this);
        TextView go = Ui.button(this, "📺  Show on TV", Ui.PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { showTyped(); }
        });
        go.setTag("browser:show");
        TextView paste = Ui.button(this, "📋  Paste link", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { paste(); }
        });
        paste.setTextSize(14);
        paste.setTag("link:paste");
        // Copy the page you're on (on the TV, or on the phone for Chromecast), to paste anywhere. Hold to share it.
        TextView copy = Ui.button(this, "🔗  Copy link", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { copyLink(); }
        });
        copy.setTextSize(14);
        copy.setTag("link:copy");
        copy.setOnLongClickListener(new View.OnLongClickListener() { @Override public boolean onLongClick(View v) { shareLink(); return true; } });
        row.addView(go, Ui.weight(this, 1.4f, 0));
        LinearLayout.LayoutParams pp = Ui.weight(this, 1f, 0);
        pp.leftMargin = Ui.dp(this, 8);
        row.addView(paste, pp);
        LinearLayout.LayoutParams cpp = Ui.weight(this, 1f, 0);
        cpp.leftMargin = Ui.dp(this, 8);
        row.addView(copy, cpp);
        box.addView(row, Ui.matchWrap(this, 10));

        // Channels: your saved links as big tiles. One tap switches to it (and switches the TV, when casting).
        box.addView(Ui.section(this, "📺 Channels"));
        targetRow = Ui.text(this, "", 14, Ui.FOCUS, false);
        targetRow.setTag("ch:target");
        targetRow.setPadding(Ui.dp(this, 4), 0, Ui.dp(this, 4), Ui.dp(this, 8));
        targetRow.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { chooseTarget(null); }
        });
        box.addView(targetRow);
        chStatus = Ui.text(this, "", 14, Ui.TEXT, true);
        chStatus.setTag("ch:status");
        chStatus.setBackground(Ui.round(this, 0xFF1C3A6E, 14, Ui.BLUE_HI, 1.5f));
        chStatus.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));
        chStatus.setVisibility(View.GONE);
        chStatus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (finder != null) finder.stop();
                directGen++; // also drops a check that's still running
                showChStatus(null);
                Ui.toast(BrowserActivity.this, "Stopped");
            }
        });
        box.addView(chStatus, Ui.matchWrap(this, 0));
        jobStatus = Ui.text(this, "", 14, Ui.TEXT, true);
        jobStatus.setTag("job:status");
        jobStatus.setBackground(Ui.round(this, 0xFF2A2410, 14, Ui.YELLOW, 1.5f));
        jobStatus.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));
        jobStatus.setVisibility(View.GONE);
        jobStatus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { ServerJobs.get(BrowserActivity.this).showResults(BrowserActivity.this); }
        });
        LinearLayout.LayoutParams jp = Ui.matchWrap(this, 8);
        box.addView(jobStatus, jp);
        pagesBox = Ui.vbox(this);
        pagesBox.setTag("ch:box");
        box.addView(pagesBox);
        TextView testMany = Ui.button(this, "⚡  Test channels' servers…", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { testChannelsDialog(); }
        });
        testMany.setTextSize(14);
        testMany.setTag("ch:testmany");
        box.addView(testMany, Ui.matchWrap(this, 8));
        TextView find = Ui.button(this, "🔍  Find channels on a website", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { findChannelsDialog(); }
        });
        find.setTextSize(14);
        find.setTag("ch:find");
        box.addView(find, Ui.matchWrap(this, 8));

        TextView cc = Ui.button(this, "📡  Smart TV or Chromecast: play the video on the TV", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { chromecast(); }
        });
        cc.setTag("cc:go");
        box.addView(cc, Ui.matchWrap(this, 10));
        TextView ccSub = Ui.text(this, "No cable needed. Chromecast TVs play the video by themselves; other smart TVs (Samsung, LG, Sony…, also older ones) get it through your phone, so keep it on the Wi-Fi. Either way your phone is free, even locked.", 12, Ui.DIM, false);
        ccSub.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), 0);
        box.addView(ccSub);
        TextView yt = Ui.button(this, "▶  YouTube: pick videos for the TV", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { openYouTube(BrowserActivity.this); }
        });
        yt.setTag("yt:open");
        box.addView(yt, Ui.matchWrap(this, 10));
        buildCastControls(box);

        // Everything else is in two menus, so the screen keeps to what you do most: open a page, cast, YouTube.
        LinearLayout row2 = Ui.hbox(this);
        adBtn = Ui.button(this, "", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { adMenu(); }
        });
        adBtn.setTextSize(14);
        adBtn.setTag("ad:menu");
        desktopBtn = Ui.button(this, "⚙  Page options ›", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { pageOptions(); }
        });
        desktopBtn.setTextSize(14);
        desktopBtn.setTag("page:menu");
        row2.addView(adBtn, Ui.weight(this, 1f, 0));
        LinearLayout.LayoutParams cp = Ui.weight(this, 1f, 0);
        cp.leftMargin = Ui.dp(this, 10);
        row2.addView(desktopBtn, cp);
        box.addView(row2, Ui.matchWrap(this, 10));

        adInfo = Ui.text(this, "", 12, Ui.DIM, false);
        adInfo.setPadding(Ui.dp(this, 4), Ui.dp(this, 6), 0, 0);
        box.addView(adInfo);

        blockedBtn = Ui.button(this, "", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) {
                TvBrowserActivity b = TvBrowserActivity.current();
                if (b != null) b.openBlocked();
                updateStatus();
            }
        });
        blockedBtn.setTextSize(14);
        blockedBtn.setVisibility(View.GONE);
        box.addView(blockedBtn, Ui.matchWrap(this, 10));

        remoteBox = Ui.vbox(this);
        box.addView(remoteBox, Ui.matchWrap(this, 0));
        buildTyping();
        buildRemote();


        TextView tip = Ui.text(this, "Tip: press Home any time and use other apps; the page keeps playing on the TV. Stop it from the TV Play notification or with “Close on TV”.\n\n"
                + "Controller on the TV page: left stick = pointer, ✕ = click, ○ = back, △ = play/pause, □ = fill TV with the video, right stick = scroll, L1 / R1 = back / forward, Options = open a page the blocker stopped.\n\n"
                + "Ad blocker: stops known ad sites, pop-up windows and pages that try to send you somewhere else. If a click does nothing on a page full of ads, the ad ate that click; click again. If it blocks a page you wanted, tap “Open blocked page”.\n\n"
                + "Third-party cookies are off, so sites embedded in pages can't follow you from site to site. If a sign-in box inside a page or an embedded video won't work, turn them on.\n\n"
                + "While the phone is locked, the page keeps playing on the TV but can't be used (△ still plays and pauses). Unlock the phone to use it.\n\n"
                + "Some streaming services only play in their own app or in Chrome; use “Open in Chrome instead” for those.",
                13, Ui.SUB, false);
        tip.setPadding(Ui.dp(this, 4), Ui.dp(this, 20), Ui.dp(this, 4), 0);
        box.addView(tip);
        TextView credits = Ui.text(this, "Ad blocking lists: StevenBlack/hosts (MIT) and HaGeZi (GPL-3.0). Credits & licenses ›", 13, Ui.FOCUS, false);
        credits.setPadding(Ui.dp(this, 4), Ui.dp(this, 14), Ui.dp(this, 4), Ui.dp(this, 8));
        credits.setTag("credits:link");
        credits.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { Credits.show(BrowserActivity.this); } });
        box.addView(credits);
        TextView privacy = Ui.text(this, "🔒 Privacy: clear cookies, logins and browsing data ›", 13, Ui.FOCUS, false);
        privacy.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 8));
        privacy.setTag("privacy:link");
        privacy.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                PrivacyTools.clearDialog(BrowserActivity.this, new Runnable() {
                    @Override public void run() {
                        // Stop showing what was just cleared.
                        address.setText(Prefs.lastUrl(BrowserActivity.this));
                        renderPages();
                        updateStatus();
                    }
                });
            }
        });
        box.addView(privacy);
        TextView log = Ui.text(this, "🧾 Log: what TV Play did and any errors ›", 13, Ui.FOCUS, false);
        log.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 8));
        log.setTag("log:link");
        log.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { TvLog.show(BrowserActivity.this); } });
        box.addView(log);
        // The hidden page that finds channels' videos sits behind the screen (never seen, never touched by you).
        FrameLayout rootFrame = new FrameLayout(this);
        finderBox = new FrameLayout(this);
        rootFrame.addView(finderBox, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rootFrame.addView(scroll, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        finder = new StreamFinder(this, finderBox);
        setContentView(rootFrame);
        handleExtras(getIntent());
    }

    @Override
    protected void onDestroy() {
        if (finder != null) finder.stop();
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        Chromecast.addListener(castListener);
        GoogleHome.hintIfCasting(this); // once, if a cast started where the tip couldn't show
        updateNav();
        updateTarget();
        ServerJobs jobs = ServerJobs.get(this);
        jobs.attach(finderBox); // a background test's page gets this screen's hidden space while it shows
        jobs.listeners.add(jobChanged);
        updateJob();
        updateCast();
        renderPages();
        h.removeCallbacks(poll);
        h.post(poll);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ServerJobs jobs = ServerJobs.get(this);
        jobs.listeners.remove(jobChanged);
        jobs.detach(); // a running test carries on off-screen
        Chromecast.removeListener(castListener);
        h.removeCallbacks(poll);
    }

    private static void setIfChanged(TextView v, CharSequence s) {
        if (!android.text.TextUtils.equals(v.getText(), s)) v.setText(s);
    }

    private static void visibleIf(View v, boolean show) {
        int want = show ? View.VISIBLE : View.GONE;
        if (v.getVisibility() != want) v.setVisibility(want);
    }

    private void updateStatus() {
        TvBrowserActivity b = TvBrowserActivity.current();
        Display tv = Displays.findTv(this);
        boolean ad = Prefs.adBlock(this);
        // While you're typing, leave the counters alone so nothing on screen moves under your fingers.
        boolean typing = (typeBox != null && typeBox.hasFocus()) || address.hasFocus();
        if (!typing) setIfChanged(adBtn, "🛡  Ad blocker: " + (ad ? "On" : "Off") + " ›");
        if (!typing) setIfChanged(adInfo, !ad ? "Ads, pop-ups and forced redirects are not being blocked."
                : String.format(java.util.Locale.US, "Blocked so far: %,d ads, pop-ups and redirects · %,d ad sites on the list (%,d learned from pages you visited)%s · %s",
                AdBlock.blocked.get(), AdBlock.size(), AdBlock.learnedCount(), AdBlock.ready() ? "" : " (loading…)", updatedText()));
        String pend = b == null ? null : b.pendingBlocked();
        String pendHost = pend == null ? null : Uri.parse(pend).getHost();
        visibleIf(blockedBtn, !(pend == null));
        if (pend != null) setIfChanged(blockedBtn, "Open blocked page: " + (pendHost == null ? pend : AdBlock.site(pendHost)));
        if (b != null && b.castMode()) {
            setIfChanged(nowOn, "📡  Open on the phone for Chromecast: " + b.titleForRemote());
            if (nowOn.getCurrentTextColor() != Ui.TEXT) nowOn.setTextColor(Ui.TEXT);
            visibleIf(remoteBox, false);
        } else if (b != null) {
            String t = b.titleForRemote();
            setIfChanged(nowOn, "🌐  On the TV: " + t);
            if (nowOn.getCurrentTextColor() != Ui.GREEN) nowOn.setTextColor(Ui.GREEN);
            visibleIf(remoteBox, true);
            lastTitle = t;
        } else if (tv == null) {
            setIfChanged(nowOn, Displays.mirroring(this) ? "Screen mirroring only (Smart View): the TV copies the phone. Use Wireless DeX in Quick settings for a separate TV screen, or Chromecast below for videos."
                    : "No TV screen connected. Plug in the hub (with DeX on, not Screen mirroring), or use Chromecast below for videos.");
            if (nowOn.getCurrentTextColor() != Ui.YELLOW) nowOn.setTextColor(Ui.YELLOW);
            visibleIf(remoteBox, false);
        } else {
            setIfChanged(nowOn, "Nothing on the TV yet.");
            if (nowOn.getCurrentTextColor() != Ui.SUB) nowOn.setTextColor(Ui.SUB);
            visibleIf(remoteBox, false);
        }
    }

    private String updatedText() {
        long t = AdBlock.lastUpdate(this);
        if (t <= 0) return "using the lists that came with TV Play; tap “Update block list” for newer ones";
        long days = (System.currentTimeMillis() - t) / (24L * 60 * 60 * 1000);
        return "lists updated " + (days <= 0 ? "today" : days == 1 ? "yesterday" : days + " days ago")
                + "; they only update when you tap “Update block list”";
    }

    static final String[] PAGE_OPTIONS = {"Desktop site (TV-sized layouts)", "🍪 Third-party cookies (only if a sign-in or video needs them)"};

    /** Desktop site and third-party cookies as switches, plus "Open in Chrome instead". Defaults unchanged. */
    void pageOptions() {
        boolean[] on = {Prefs.desktopSite(this), Prefs.thirdPartyCookies(this)};
        Ui.show(Ui.dialog(this).setTitle("Page options")
                .setMultiChoiceItems(PAGE_OPTIONS, on, new android.content.DialogInterface.OnMultiChoiceClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w, boolean now) { applyPageOption(w, now); }
                })
                .setNeutralButton("Open in Chrome instead", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { openInChrome(); }
                })
                .setPositiveButton("Done", null));
    }

    void applyPageOption(int which, boolean now) {
        TvBrowserActivity b = TvBrowserActivity.current();
        if (which == 0) {
            Prefs.setDesktopSite(this, now);
            if (b != null) b.setDesktop(now);
        } else {
            Prefs.setThirdPartyCookies(this, now);
            if (b != null) b.setThirdPartyCookies(now);
        }
        updateStatus();
    }

    static final String AD_UPDATE = "Update block list", AD_MORE = "🧹  Block more ads on this page", AD_LEARNED = "Learned sites";

    /** The ad blocker in one place: on/off, update the lists, block more on this page, learned sites. */
    void adMenu() {
        final boolean on = Prefs.adBlock(this);
        final String[] items = {on ? "Turn the ad blocker off" : "Turn the ad blocker on", AD_UPDATE, AD_MORE, AD_LEARNED};
        Ui.show(Ui.dialog(this).setTitle("🛡  Ad blocker: " + (on ? "On" : "Off"))
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        if (w == 0) {
                            Prefs.setAdBlock(BrowserActivity.this, !on);
                            TvBrowserActivity b = TvBrowserActivity.current();
                            if (b != null) b.setAdBlock(!on);
                            updateStatus();
                        } else if (w == 1) updateLists();
                        else if (w == 2) blockMore();
                        else showLearned();
                    }
                })
                .setNegativeButton("Close", null));
    }

    private void updateLists() {
        Ui.toast(this, "Updating the block lists…");
        AdBlock.update(this, new AdBlock.Done() {
            @Override public void done(boolean ok, int count) {
                Ui.toast(BrowserActivity.this, ok ? "Block list updated: " + String.format(java.util.Locale.US, "%,d", count) + " ad sites"
                        : "Couldn't download the list. Check the internet connection.");
                if (!isFinishing()) updateStatus();
            }
        });
    }

    private static final java.util.regex.Pattern ADDY = java.util.regex.Pattern.compile(
            "(^|[.-])(ad|ads|adv|pop|popup|click|clk|cpm|push|banner|track|tracker|traffic|bid|promo|offer|prize|win|tag|serve|serving|metric|stat|stats|count|pixel|affiliate|aff|redirect|rdr|go)([.-]|\\d|s|$)");

    /** Lets you pick which other sites on the current TV page to block; likely ad sites are pre-ticked. */
    private void blockMore() {
        final TvBrowserActivity b = TvBrowserActivity.current();
        if (b == null) { Ui.toast(this, "Open a page on the TV first"); return; }
        final List<String> sites = b.unblockedPageSites();
        if (sites.isEmpty()) {
            Ui.info(this, "Block more ads", "Everything else on this page is already blocked, or it only loads from its own site. If an ad still shows, it comes from the site itself or from the video stream, and can't be removed without breaking the page.");
            return;
        }
        final boolean[] checked = new boolean[sites.size()];
        String[] labels = new String[sites.size()];
        for (int i = 0; i < sites.size(); i++) {
            String name = sites.get(i);
            checked[i] = ADDY.matcher(name).find();
            labels[i] = name;
        }
        Ui.show(Ui.dialog(this).setTitle("Other sites on this page")
                .setMultiChoiceItems(labels, checked, new android.content.DialogInterface.OnMultiChoiceClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w, boolean on) { checked[w] = on; }
                })
                .setPositiveButton("Block ticked", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        int n = 0;
                        for (int i = 0; i < checked.length; i++) if (checked[i]) { AdBlock.block(BrowserActivity.this, sites.get(i)); n++; }
                        if (n > 0) {
                            b.reload();
                            Ui.toast(BrowserActivity.this, "Blocked " + n + " site" + (n > 1 ? "s" : "") + ". If the video stops working, untick it in Learned sites.");
                        }
                        updateStatus();
                    }
                })
                .setNegativeButton("Cancel", null));
        Ui.toast(this, "Ticked = looks like an ad site. Leave the video player's site unticked.");
    }

    private void showLearned() {
        final List<String> l = AdBlock.learnedList();
        if (l.isEmpty()) {
            Ui.info(this, "Learned sites", "None yet. When a page tries to open a pop-up or push you to another site, TV Play adds that site here and blocks it everywhere from then on.");
            return;
        }
        final boolean[] keep = new boolean[l.size()];
        java.util.Arrays.fill(keep, true);
        Ui.show(Ui.dialog(this).setTitle("Learned ad sites (" + l.size() + ")")
                .setMultiChoiceItems(l.toArray(new String[0]), keep, new android.content.DialogInterface.OnMultiChoiceClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w, boolean on) { keep[w] = on; }
                })
                .setPositiveButton("Save", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        for (int i = 0; i < keep.length; i++) if (!keep[i]) AdBlock.unlearn(BrowserActivity.this, l.get(i));
                        updateStatus();
                    }
                })
                .setNeutralButton("Clear all", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { AdBlock.clearLearned(BrowserActivity.this); updateStatus(); }
                })
                .setNegativeButton("Cancel", null));
    }

    private void showTyped() {
        String url = TvBrowserActivity.normalize(address.getText().toString());
        if (url == null) {
            Ui.toast(this, "Type a website first");
            return;
        }
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null) imm.hideSoftInputFromWindow(address.getWindowToken(), 0);
        show(url);
    }

    // ------------------------------------------------------------------ Chromecast

    private void buildCastControls(LinearLayout box) {
        castBox = Ui.card(this);
        castBox.setTag("cc:box");
        castBox.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12));
        castStatus = Ui.text(this, "", 15, Ui.GREEN, true);
        castStatus.setTag("cc:status");
        castStatus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openSource(); }
        });
        castBox.addView(castStatus);
        LinearLayout r1 = Ui.hbox(this);
        castPause = ccButton(r1, "⏸  Pause", new Runnable() { @Override public void run() { Chromecast.Session s = Chromecast.session(); if (s != null) s.togglePause(); } }, true);
        ccButton(r1, "⏪ 30 s", new Runnable() { @Override public void run() { Chromecast.Session s = Chromecast.session(); if (s != null) s.seekBy(-30); } }, false);
        ccButton(r1, "30 s ⏩", new Runnable() { @Override public void run() { Chromecast.Session s = Chromecast.session(); if (s != null) s.seekBy(30); } }, false);
        castBox.addView(r1, Ui.matchWrap(this, 10));
        LinearLayout r2 = Ui.hbox(this);
        castVolDown = ccButton(r2, "🔉 Vol −", new Runnable() { @Override public void run() { vol(-0.05); } }, true);
        castVolUp = ccButton(r2, "🔊 Vol +", new Runnable() { @Override public void run() { vol(0.05); } }, false);
        TextView stop = ccButton(r2, "⏹ Stop casting", new Runnable() {
            @Override public void run() {
                Chromecast.stopAnywhere(BrowserActivity.this, new Chromecast.StopResult() {
                    @Override public void done(int r, String tv) { Ui.toast(BrowserActivity.this, Chromecast.stopText(r, tv)); updateCast(); }
                });
            }
        }, false);
        stop.setTag("cc:stop");
        castBox.addView(r2, Ui.matchWrap(this, 8));
        castGuard = Ui.button(this, "", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean on = !Chromecast.guardOn(BrowserActivity.this);
                Chromecast.setGuard(BrowserActivity.this, on);
                Ui.toast(BrowserActivity.this, on ? "Protected: pauses, skips, stops and volume changes from other devices are undone."
                        : "Protection off: other devices on the Wi-Fi can control this cast.");
                updateCast();
            }
        });
        castGuard.setTextSize(14);
        castGuard.setTag("cc:guard");
        castBox.addView(castGuard, Ui.matchWrap(this, 8));
        castRelay = Ui.button(this, "", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean on = !TvRelay.enabled(BrowserActivity.this);
                TvRelay.setEnabled(BrowserActivity.this, on);
                Ui.toast(BrowserActivity.this, on
                        ? "Streams the TV can't get itself go through your phone (keep it on the same Wi-Fi; it uses its battery)."
                        : "Off: streams the TV can't get itself won't play on the TV.");
                updateCast();
            }
        });
        castRelay.setTextSize(14);
        castRelay.setTag("cc:relay");
        castBox.addView(castRelay, Ui.matchWrap(this, 8));
        TextView tvTip = Ui.text(this, "While protected, pause and skip with TV Play: changes from anywhere else, including the TV's own remote, are undone. "
                + "Other phones can still see that something is casting (shown as “TV Play”). To hide your casts from them too, turn off “Let others control your cast media” for this TV in Google Home (button below).", 12, Ui.SUB, false);
        tvTip.setPadding(Ui.dp(this, 4), Ui.dp(this, 6), Ui.dp(this, 4), 0);
        castBox.addView(tvTip);
        castOnly.add(castGuard);
        castOnly.add(tvTip);
        TextView gh = Ui.button(this, "🏠  Hide casts from other phones (Google Home)", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { GoogleHome.show(BrowserActivity.this); }
        });
        gh.setTextSize(14);
        gh.setTag("cc:home");
        castOnly.add(gh);
        castBox.addView(gh, Ui.matchWrap(this, 8));
        TextView watch = Ui.button(this, "📱  Watch on this phone too", Ui.PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { startActivity(WatchActivity.intent(BrowserActivity.this)); }
        });
        watch.setTextSize(15);
        watch.setTag("cc:watch");
        castBox.addView(watch, Ui.matchWrap(this, 10));
        LinearLayout r3 = Ui.hbox(this);
        TextView vid = ccButton(r3, "🛰  Switch server", new Runnable() { @Override public void run() { switchServer(); } }, true);
        vid.setTag("cc:server");
        TextView sw = ccButton(r3, "📺  Switch TV", new Runnable() { @Override public void run() { switchTv(); } }, false);
        sw.setTag("cc:switch");
        castBox.addView(r3, Ui.matchWrap(this, 8));
        castBox.setVisibility(View.GONE);
        box.addView(castBox, Ui.matchWrap(this, 10));
    }

    private TextView ccButton(LinearLayout row, String label, final Runnable r, boolean first) {
        TextView b = Ui.button(this, label, Ui.NORMAL, new View.OnClickListener() { @Override public void onClick(View v) { r.run(); } });
        b.setTextSize(14);
        LinearLayout.LayoutParams p = Ui.weight(this, 1f, 0);
        if (!first) p.leftMargin = Ui.dp(this, 8);
        row.addView(b, p);
        return b;
    }

    /** Send what's playing to a different Chromecast TV. */
    private void switchTv() {
        Chromecast.Session s = Chromecast.session();
        if (s == null) return;
        if (s.youtube()) {
            // A YouTube cast has no page-video address: start the same YouTube video on the other TV.
            String v = s.youTubeVideo();
            if (v == null) { Ui.toast(this, "Wait until the video plays on the TV, then switch."); return; }
            CastUi.playYouTube(this, v, s.title, new Chromecast.YouTubeDone() {
                @Override public void done(boolean ok, String message) { Ui.toast(BrowserActivity.this, message); updateCast(); }
            });
            return;
        }
        final String page = s.pageUrl;
        CastUi.pick(this, new CastMedia.Found(s.sourceUrl(), s.type), s.title, new Runnable() {
            @Override public void run() {
                Chromecast.Session now = Chromecast.session();
                if (now != null && now.pageUrl == null) now.pageUrl = page; // same video, so same page
                updateCast();
            }
        });
    }

    /**
     * Opens the page the cast came from on the phone. Nothing is sent to the TV: the cast keeps playing as it is.
     * If TV Play's browser already shows another page (maybe on the TV), you choose: replace it, or another browser app.
     */
    void openSource() {
        Chromecast.Session s = Chromecast.session();
        final String src = s == null ? null : s.sourcePage();
        if (src == null) return;
        TvBrowserActivity cur = TvBrowserActivity.current();
        if (cur != null && !cur.isFinishing() && cur.pageUrl() != null && !samePage(src, cur.pageUrl())) {
            Ui.show(Ui.dialog(this).setTitle("Open the cast's page")
                    .setMessage("TV Play's browser is showing another page. The cast on the TV keeps playing either way.")
                    .setPositiveButton("Open in TV Play", new android.content.DialogInterface.OnClickListener() {
                        @Override public void onClick(android.content.DialogInterface d, int w) { openSourceHere(src); }
                    })
                    .setNeutralButton("Other browser", new android.content.DialogInterface.OnClickListener() {
                        @Override public void onClick(android.content.DialogInterface d, int w) {
                            if (!AudioCheck.start(BrowserActivity.this, new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(src)))) {
                                Ui.toast(BrowserActivity.this, "No other browser app found.");
                            }
                        }
                    })
                    .setNegativeButton("Cancel", null));
            return;
        }
        openSourceHere(src);
    }

    private void openSourceHere(String src) {
        startActivity(new Intent(this, TvBrowserActivity.class)
                .putExtra(TvBrowserActivity.EXTRA_URL, src)
                .putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true)
                .putExtra(TvBrowserActivity.EXTRA_CAST, true)
                .putExtra(TvBrowserActivity.EXTRA_SOURCE, true));
    }

    static boolean samePage(String a, String b) {
        return strip(a).equals(strip(b));
    }

    private static String strip(String u) {
        String s = u == null ? "" : u;
        int h = s.indexOf('#');
        if (h >= 0) s = s.substring(0, h);
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    /** The page's server buttons (or, without any, the videos it loaded), to switch what the TV plays. */
    private void switchServer() {
        TvBrowserActivity b = TvBrowserActivity.current();
        Chromecast.Session s = Chromecast.session();
        String page = s == null ? null : s.pageUrl;
        boolean pageOpen = b != null && !b.isFinishing() && b.servers.size() >= 2
                && (page == null || b.pageUrl() != null && samePage(b.pageUrl(), page));
        if (pageOpen) { b.serverMenu(this); return; }
        if (s != null && !s.youtube() && page != null && (page.startsWith("https://") || page.startsWith("http://"))) {
            castServerMenu(page, s.device);
            return;
        }
        switchVideo();
    }

    /**
     * The servers of the page the cast came from (found out of sight; the page isn't opened): switch the TV to one,
     * test them, or keep one for the channel. Nothing changes on the TV until you pick.
     */
    void castServerMenu(final String page, final Chromecast.Device tv) {
        final android.app.AlertDialog wait = busy("Looking for servers", "Reading the stream's page out of sight… The TV keeps playing.");
        finder.listServers(page, new StreamFinder.ServersListener() {
            @Override public void servers(final List<Servers.Server> found) {
                if (wait != null) wait.dismiss();
                if (isFinishing()) return;
                if (found.size() < 2) {
                    Ui.show(Ui.dialog(BrowserActivity.this).setTitle("No servers found")
                            .setMessage("No server buttons showed up on the stream's page.")
                            .setNeutralButton("Log", new android.content.DialogInterface.OnClickListener() {
                                @Override public void onClick(android.content.DialogInterface d, int w) { TvLog.show(BrowserActivity.this); }
                            })
                            .setNegativeButton("Close", null));
                    return;
                }
                final String saved = Prefs.channelServer(BrowserActivity.this, page);
                final boolean channel = channelOf(page)[0].startsWith("CH");
                final List<String> items = new ArrayList<>();
                for (Servers.Server s : found) items.add("▶  " + s.label + (s.label.equals(saved) ? "  · channel's server" : ""));
                items.add("⚡  Test which server is best now");
                Ui.show(Ui.dialog(BrowserActivity.this).setTitle("Switch the TV to")
                        .setItems(items.toArray(new String[0]), new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface d, int w) {
                                if (w == found.size()) { testChannelServers(page, tv); return; }
                                String label = found.get(w).label;
                                if (channel) Prefs.setChannelServer(BrowserActivity.this, page, label);
                                directPlay(page, tv, label);
                            }
                        })
                        .setNegativeButton("Close", null));
            }
        });
    }

    /** Another video or server from the page you cast from, to the same TV. */
    private void switchVideo() {
        Chromecast.Session s = Chromecast.session();
        if (s != null && s.youtube()) { openYouTube(this); return; } // pick the next one on YouTube
        final TvBrowserActivity b = TvBrowserActivity.current();
        if (b == null || b.foundMedia().isEmpty()) {
            Ui.toast(this, "Open the page with 📡 Chromecast (above), pick a server or video and press play, then switch here.");
            return;
        }
        CastUi.chooseVideo(this, b.foundMedia(), b.titleForRemote(), new Runnable() {
            @Override public void run() { if (b.castMode()) b.castStarted(); updateCast(); }
        });
    }

    private void vol(double d) {
        Chromecast.Session s = Chromecast.session();
        if (s != null && !s.volumeBy(d)) Ui.toast(this, "This TV sets its own volume: use the TV remote.");
    }

    private void updateCast() {
        if (castBox == null) return;
        Chromecast.Session s = Chromecast.session();
        visibleIf(castBox, s != null);
        if (s == null) return;
        Chromecast.State st = s.state;
        String time = st.duration > 0 ? "  ·  " + CastUi.clock(st.position()) + " / " + CastUi.clock(st.duration)
                : ("PLAYING".equals(st.playerState) && st.position() > 0 ? "  ·  " + CastUi.clock(st.position()) : "");
        setIfChanged(castStatus, Chromecast.heading(s) + (st.title.isEmpty() || st.error != null ? "" : "\n" + st.title) + time
                + (st.guardNote == null ? "" : "\n🛡 " + st.guardNote)
                + (s.sourcePage() == null ? "" : "\n🔗 Tap to open its page (the TV keeps playing)"));
        castStatus.setClickable(s.sourcePage() != null);
        castStatus.setFocusable(s.sourcePage() != null);
        // Undoing other devices' changes, and Google Home, are Chromecast's.
        for (View v : castOnly) visibleIf(v, s.device.cast());
        setIfChanged(castGuard, Chromecast.guardOn(this) ? "🛡  Protected from other devices: On" : "🛡  Protected from other devices: Off");
        String relay = TvRelay.status();
        setIfChanged(castRelay, (TvRelay.enabled(this) ? "📡  Through the phone when the TV can't get a stream: On" : "📡  Through the phone when the TV can't get a stream: Off")
                + (relay != null ? "\n" + relay : ""));
        castStatus.setTextColor(st.error != null ? Ui.YELLOW : Ui.GREEN);
        setIfChanged(castPause, "PAUSED".equals(st.playerState) ? "▶  Play" : "⏸  Pause");
        castVolDown.setAlpha(st.fixedVolume ? 0.5f : 1f);
        castVolUp.setAlpha(st.fixedVolume ? 0.5f : 1f);
    }

    /** YouTube inside TV Play on the phone: browse or search, then "Play on TV" / "Add to TV queue" on any video. */
    static void openYouTube(android.app.Activity a) {
        a.startActivity(new Intent(a, TvBrowserActivity.class)
                .putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true)
                .putExtra(TvBrowserActivity.EXTRA_CAST, true)
                .putExtra(TvBrowserActivity.EXTRA_YOUTUBE, true)
                .putExtra(TvBrowserActivity.EXTRA_URL, TvBrowserActivity.YOUTUBE_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        Ui.toast(a, "Pick a video, then tap “Play on TV” or “Add to TV queue”. No YouTube app needed.");
    }

    /** The Chromecast button: send the video the page is playing; if no page is open yet, open it here first. */
    private void chromecast() {
        // A YouTube link typed or pasted: straight to the TV's YouTube app, no page needed.
        String typedYt = YouTubeCast.videoId(TvBrowserActivity.normalize(address.getText().toString()));
        if (typedYt != null) {
            CastUi.playYouTube(this, typedYt, "", new Chromecast.YouTubeDone() {
                @Override public void done(boolean ok, String message) { Ui.toast(BrowserActivity.this, message); updateCast(); }
            });
            return;
        }
        TvBrowserActivity b = TvBrowserActivity.current();
        if (b != null && YouTubeCast.videoId(b.pageUrl()) != null) { b.youTube(false); return; }
        CastMedia.Found f = b == null ? null : b.bestMedia();
        if (f != null) {
            final TvBrowserActivity page = b;
            // Casting already: straight to the same TV. The page stays open, so another server or video is one tap away.
            CastUi.sendVideo(this, f, b.titleForRemote(), new Runnable() {
                @Override public void run() { if (page.castMode()) page.castStarted(); updateCast(); }
            });
            return;
        }
        if (b != null && !b.castMode()) {
            Ui.toast(this, "Press play on the video on the TV page first, then tap Chromecast again.");
            return;
        }
        String typed = TvBrowserActivity.normalize(address.getText().toString());
        if (typed == null && b == null) {
            Ui.toast(this, "Type the website with the video first");
            return;
        }
        if (typed != null) Prefs.setLastUrl(this, typed);
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null) imm.hideSoftInputFromWindow(address.getWindowToken(), 0);
        Intent i = new Intent(this, TvBrowserActivity.class)
                .putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true)
                .putExtra(TvBrowserActivity.EXTRA_CAST, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (typed != null) i.putExtra(TvBrowserActivity.EXTRA_URL, typed);
        startActivity(i);
        Ui.toast(this, "Start the video on the page (tap ▶). Then tap the blue “Chromecast: send this video to the TV” bar.");
    }

    private void show(final String url) {
        Display tv = Displays.findTv(this);
        if (tv == null) {
            if (Displays.mirroring(this)) mirrorChoice(url); else noTvChoice(url);
            return;
        }
        Prefs.setLastUrl(this, url);
        address.setText(url);
        // A web page isn't a game: stop steering the controller toward an old game.
        Prefs.endSession(this);
        TvPlayService.start(this);
        Intent i = new Intent(this, TvBrowserActivity.class)
                .putExtra(TvBrowserActivity.EXTRA_URL, url)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        TvBrowserActivity.onLandedOnPhone = new Runnable() {
            @Override public void run() { if (!isFinishing()) mirrorChoice(url); }
        };
        int r = GameLauncher.startOnTv(this, i, tv, Prefs.fullscreenOnTv(this), false);
        if (r == GameLauncher.ON_TV) Ui.toast(this, "On the TV. Use the remote below, or press Home and use other apps.");
        else mirrorChoice(url);
        h.postDelayed(new Runnable() { @Override public void run() { updateStatus(); } }, 800);
    }

    /**
     * No TV screen (no cable, no Wireless DeX), e.g. a TV with only Chromecast: open the page anyway, on the phone,
     * where its video goes to the TV with the blue Chromecast bar. Wireless DeX help is one tap away.
     */
    private void noTvChoice(final String url) {
        Ui.show(Ui.dialog(this).setTitle("No TV screen connected")
                .setMessage("The TV isn't connected as a screen (cable or Wireless DeX), so the page opens here on the phone.\n\n"
                        + "With a Chromecast TV: start the video on the page (tap ▶), then tap the blue “Chromecast: send this video "
                        + "to the TV” bar. The TV plays it by itself and your phone is free.\n\n"
                        + "For the whole page on the TV, connect the cable or Wireless DeX (Miracast TVs).")
                .setPositiveButton("Open the page", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { openPlainPage(url); }
                })
                .setNeutralButton("Wireless DeX help", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { Cast.open(BrowserActivity.this); }
                })
                .setNegativeButton("Cancel", null));
    }

    /** Mirroring (Smart View) can't keep a page on the TV while the phone does other things. Say so, offer the options. */
    private void mirrorChoice(final String url) {
        Ui.show(Ui.dialog(this).setTitle("The TV is copying your phone")
                .setMessage("You're casting with screen mirroring (Smart View asked “app or whole screen”). The TV just shows a copy of the phone, so a page can't keep playing there while you use other apps.\n\n"
                        + "To stream in the background: stop Smart View, then swipe down twice, tap Wireless DeX (not Smart View), pick your TV and tap Start now. The TV gets its own screen and TV Play works like with the cable.\n\n"
                        + "Or watch it now by showing the page full screen on the phone; the mirror puts it on the TV, but you can't use other apps meanwhile.")
                .setPositiveButton("How to switch to DeX", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { Cast.open(BrowserActivity.this); }
                })
                .setNeutralButton("Show on phone", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        startActivity(new Intent(BrowserActivity.this, TvBrowserActivity.class)
                                .putExtra(TvBrowserActivity.EXTRA_URL, url)
                                .putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void openInChrome() {
        String url = TvBrowserActivity.normalize(address.getText().toString());
        if (url == null) url = Prefs.lastUrl(this);
        if (url == null || url.isEmpty()) { Ui.toast(this, "Type a website first"); return; }
        Display tv = Displays.findTv(this);
        if (tv == null) { Help.extend(this); return; }
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (GameLauncher.installed(this, "com.android.chrome")) i.setPackage("com.android.chrome");
        else if (GameLauncher.installed(this, "com.sec.android.app.sbrowser")) i.setPackage("com.sec.android.app.sbrowser");
        Prefs.endSession(this);
        if (GameLauncher.startOnTv(this, i, tv, false) == GameLauncher.ON_PHONE) {
            Ui.toast(this, "It opened on the phone. In DeX, use the window's menu to move it to the TV.");
        }
    }

    /** The page you're on: the one open on the TV (or on the phone for Chromecast), else what's in the address box. */
    String currentLink() {
        TvBrowserActivity b = TvBrowserActivity.current();
        String u = b == null ? null : b.urlForRemote();
        if (u != null && (u.startsWith("https://") || u.startsWith("http://"))) return u;
        return TvBrowserActivity.normalize(address.getText().toString());
    }

    /** Links that look like they carry a sign-in or a key: the clipboard preview hides them (Android 13+). */
    static boolean looksPrivate(String url) {
        String u = url.toLowerCase(java.util.Locale.ROOT);
        return u.matches("^https?://[^/]*@.*") || u.matches(".*[?&#](token|access_token|id_token|code|key|apikey|api_key|auth|sig|signature|session|sid|password|pass)=.*");
    }

    void copyLink() {
        String u = currentLink();
        if (u == null) { Ui.toast(this, "Open a page first, then copy its link."); return; }
        copyToClipboard(this, u);
    }

    void shareLink() {
        String u = currentLink();
        if (u == null) { Ui.toast(this, "Open a page first, then share its link."); return; }
        shareText(this, u);
    }

    /** Copies a link; ones that look like they carry a key are marked sensitive so the clipboard preview hides them. */
    static boolean copyToClipboard(android.app.Activity a, String u) {
        ClipboardManager cm = a.getSystemService(ClipboardManager.class);
        if (u == null || cm == null) return false;
        ClipData clip = ClipData.newPlainText("TV Play link", u);
        if (android.os.Build.VERSION.SDK_INT >= 33 && looksPrivate(u)) {
            android.os.PersistableBundle extra = new android.os.PersistableBundle();
            extra.putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extra);
        }
        cm.setPrimaryClip(clip);
        // Android 13+ shows its own "Copied" confirmation.
        if (android.os.Build.VERSION.SDK_INT < 33) Ui.toast(a, "Link copied: " + u);
        return true;
    }

    static void shareText(android.app.Activity a, String u) {
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, u);
        try { a.startActivity(Intent.createChooser(send, "Share link")); } catch (RuntimeException e) { copyToClipboard(a, u); }
    }

    /** The first web address in the clipboard text (a pasted message can have words around it), or null. */
    static String linkFromClipboard(android.app.Activity a) {
        ClipboardManager cm = a.getSystemService(ClipboardManager.class);
        ClipData c = cm == null ? null : cm.getPrimaryClip();
        if (c == null || c.getItemCount() == 0) return null;
        CharSequence t = c.getItemAt(0).coerceToText(a);
        if (t == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("https?://\\S+").matcher(t);
        if (m.find()) return m.group().replaceAll("[)\\].,;!?'\"]+$", "");
        return TvBrowserActivity.normalize(t.toString().trim());
    }

    private void paste() {
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        ClipData c = cm == null ? null : cm.getPrimaryClip();
        if (c == null || c.getItemCount() == 0 || c.getItemAt(0).coerceToText(this) == null) {
            Ui.toast(this, "Nothing to paste. Copy a link first (Share → Copy link).");
            return;
        }
        address.setText(c.getItemAt(0).coerceToText(this).toString().trim());
        showTyped();
    }

    // ------------------------------------------------------------------ typing

    private EditText typeBox;
    private String sentText = "";
    private boolean typingLive = true;

    /**
     * Typing goes into this phone box first (instant, no lag) and is sent to the selected field on the TV
     * page as keystrokes, a few per frame, instead of the slow keyboard-across-screens path.
     */
    private void buildTyping() {
        remoteBox.addView(Ui.section(this, "Type on the TV page"));
        TextView how = Ui.text(this, "Click a search box on the TV (touchpad) or tap “Find search box”, then type here. Letters appear on the TV as you type.", 13, Ui.SUB, false);
        how.setPadding(Ui.dp(this, 4), 0, Ui.dp(this, 4), Ui.dp(this, 6));
        remoteBox.addView(how);
        typeBox = new EditText(this);
        typeBox.setSingleLine(true);
        typeBox.setHint("Type here…");
        typeBox.setHintTextColor(Ui.DIM);
        typeBox.setTextColor(Ui.TEXT);
        typeBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        // What you type here can be a password for a site: the keyboard must not learn it.
        typeBox.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        typeBox.setTag("type:box");
        typeBox.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean has) { if (has) checkTypingPrivacy(); }
        });
        typeBox.setBackground(Ui.round(this, Ui.CARD_HI, 14, Ui.STROKE, 1));
        typeBox.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        typeBox.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable e) { if (typingLive) sendDiff(e.toString()); }
        });
        typeBox.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int id, KeyEvent e) { enter(); return true; }
        });
        remoteBox.addView(typeBox, Ui.matchWrap(this, 4));
        maskNote = Ui.text(this, "🔒 Password field: letters are hidden, the keyboard won't remember them, and screenshots of this screen are blocked.", 12, Ui.SUB, false);
        maskNote.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), 0);
        maskNote.setVisibility(View.GONE);
        maskNote.setTag("type:masknote");
        remoteBox.addView(maskNote);
        LinearLayout row = Ui.hbox(this);
        TextView find = remoteButton("🔍 Find search box", new Act() { public void run(TvBrowserActivity t) { t.focusSearch(); } });
        TextView del = remoteButton("⌫ Delete", new Act() { public void run(TvBrowserActivity t) { t.typeBackspace(1); } });
        TextView ent = Ui.button(this, "⏎ Enter", Ui.PRIMARY, new View.OnClickListener() { @Override public void onClick(View v) { enter(); } });
        ent.setTextSize(14);
        ent.setMinHeight(Ui.dp(this, 50));
        row.addView(find, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f));
        LinearLayout.LayoutParams p2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        p2.leftMargin = Ui.dp(this, 8);
        row.addView(del, p2);
        LinearLayout.LayoutParams p3 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        p3.leftMargin = Ui.dp(this, 8);
        row.addView(ent, p3);
        remoteBox.addView(row, Ui.matchWrap(this, 8));
        hideBtn = Ui.button(this, "🔒 Hide typing", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) {
                hideTyping = !hideTyping;
                TvBrowserActivity b = TvBrowserActivity.current();
                boolean want = hideTyping || (b != null && !b.castMode() && b.passwordFocused());
                maskedNow = !want; // so applyMask refreshes the button label too
                applyMask(want);
            }
        });
        hideBtn.setTextSize(13);
        hideBtn.setTag("type:hide");
        remoteBox.addView(hideBtn, Ui.matchWrap(this, 6));
    }

    // ------------------------------------------------------------------ typing privacy

    private boolean hideTyping;   // "Hide what I type" switched on by you
    private boolean maskedNow;
    private TextView hideBtn, maskNote;

    private void checkTypingPrivacy() {
        TvBrowserActivity b = TvBrowserActivity.current();
        if (b == null || b.castMode()) { applyMask(hideTyping); return; }
        b.checkPasswordFocus(new Runnable() {
            @Override public void run() {
                TvBrowserActivity now = TvBrowserActivity.current();
                if (!isFinishing()) applyMask(hideTyping || (now != null && now.passwordFocused()));
            }
        });
    }

    /**
     * Password field on the TV page (or "Hide" on): show dots instead of letters, keep the keyboard from
     * learning it, and keep the phone screen out of screenshots and the recent-apps preview.
     */
    void applyMask(boolean mask) {
        if (typeBox == null || mask == maskedNow) return;
        boolean wasMasked = maskedNow;
        maskedNow = mask;
        boolean live = typingLive;
        typingLive = false; // changing how the box looks must not send anything to the TV
        // What was typed while hidden stays hidden: it's cleared from the phone box (the TV page keeps it), never
        // shown in clear once the next, ordinary field is selected.
        if (wasMasked && !mask) forgetTyped();
        int sel = typeBox.getSelectionEnd();
        typeBox.setInputType(InputType.TYPE_CLASS_TEXT
                | (mask ? InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        typeBox.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        typeBox.setHint(mask ? "Password: hidden as you type" : "Type here…");
        if (sel >= 0 && sel <= typeBox.length()) typeBox.setSelection(sel);
        typingLive = live;
        if (mask) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        // Android 12+: no other app's windows (a fake keyboard, say) may draw over this screen while a password is typed.
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            try { getWindow().setHideOverlayWindows(mask); } catch (SecurityException ignored) {}
        }
        if (maskNote != null) maskNote.setVisibility(mask ? View.VISIBLE : View.GONE);
        if (hideBtn != null) hideBtn.setText(hideTyping ? "🔓 Show typing" : "🔒 Hide typing");
    }

    /** Empties the phone's typing box without touching what's already in the TV page's field. */
    private void forgetTyped() {
        boolean live = typingLive;
        typingLive = false;
        typeBox.setText("");
        sentText = "";
        typingLive = live;
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Leaving this screen: a hidden password doesn't stay in the box (or in the screen's saved state).
        if (maskedNow && typeBox != null) forgetTyped();
    }

    boolean typingMasked() { return maskedNow; }

    /** Sends only what changed since last time: deleted letters as Backspace, new ones as keystrokes. */
    private void sendDiff(String now) {
        TvBrowserActivity t = TvBrowserActivity.current();
        if (t == null) { sentText = now; return; }
        int common = 0, max = Math.min(now.length(), sentText.length());
        while (common < max && now.charAt(common) == sentText.charAt(common)) common++;
        t.typeBackspace(sentText.length() - common);
        t.typeText(now.substring(common));
        sentText = now;
    }

    private void enter() {
        TvBrowserActivity t = TvBrowserActivity.current();
        if (t == null) { Ui.toast(this, "Nothing is open on the TV"); return; }
        t.typeEnter();
        // Start fresh for the next search without deleting what's on the TV.
        typingLive = false;
        typeBox.setText("");
        sentText = "";
        typingLive = true;
    }

    // ------------------------------------------------------------------ remote

    private interface Act { void run(TvBrowserActivity b); }

    private TextView remoteButton(String label, final Act a) {
        TextView b = Ui.button(this, label, Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) {
                TvBrowserActivity t = TvBrowserActivity.current();
                if (t == null) { Ui.toast(BrowserActivity.this, "Nothing is open on the TV"); updateStatus(); return; }
                a.run(t);
            }
        });
        b.setTextSize(14);
        b.setMinHeight(Ui.dp(this, 50));
        b.setPadding(Ui.dp(this, 6), Ui.dp(this, 8), Ui.dp(this, 6), Ui.dp(this, 8));
        return b;
    }

    private void buildRemote() {
        remoteBox.addView(Ui.section(this, "Remote"));
        TouchpadView pad = new TouchpadView(this);
        remoteBox.addView(pad, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 210)));

        final AudioManager am = getSystemService(AudioManager.class);
        List<TextView> b = new ArrayList<>();
        b.add(remoteButton("◀ Back", new Act() { public void run(TvBrowserActivity t) { t.back(); } }));
        b.add(remoteButton("▶ Forward", new Act() { public void run(TvBrowserActivity t) { t.forward(); } }));
        b.add(remoteButton("⟳ Reload", new Act() { public void run(TvBrowserActivity t) { t.reload(); } }));
        b.add(remoteButton("⏯ Play/Pause", new Act() { public void run(TvBrowserActivity t) { t.playPause(); } }));
        b.add(remoteButton("⛶ Fill TV", new Act() { public void run(TvBrowserActivity t) { t.fillVideo(); } }));
        b.add(remoteButton("✕ Close on TV", new Act() { public void run(TvBrowserActivity t) { t.finish(); h.postDelayed(new Runnable() { public void run() { updateStatus(); } }, 400); } }));
        b.add(remoteButton("▲ Page up", new Act() { public void run(TvBrowserActivity t) { t.page(false); } }));
        b.add(remoteButton("▼ Page down", new Act() { public void run(TvBrowserActivity t) { t.page(true); } }));
        b.add(remoteButton("☆ Add channel", new Act() { public void run(TvBrowserActivity t) {
            addChannelDialog(t.titleForRemote(), t.urlForRemote());
        } }));
        b.add(remoteButton("− Zoom", new Act() { public void run(TvBrowserActivity t) { t.zoom(false); } }));
        b.add(remoteButton("+ Zoom", new Act() { public void run(TvBrowserActivity t) { t.zoom(true); } }));
        b.add(remoteButton("🔉 / 🔊", new Act() { public void run(TvBrowserActivity t) {
            if (am != null) am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI);
        } }));
        LinearLayout row = null;
        for (int i = 0; i < b.size(); i++) {
            if (i % 3 == 0) {
                row = Ui.hbox(this);
                remoteBox.addView(row, Ui.matchWrap(this, 8));
            }
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i % 3 != 0) p.leftMargin = Ui.dp(this, 8);
            row.addView(b.get(i), p);
        }
    }

    /** The channel tiles: two per row, numbered, the one playing now marked. Hold one for more. */
    private void renderPages() {
        pagesBox.removeAllViews();
        final List<String[]> pages = Prefs.pages(this);
        String now = nowShowing();
        List<View> tiles = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) {
            final String[] p = pages.get(i);
            final int number = i + 1;
            boolean on = now != null && samePage(now, p[1]);
            LinearLayout r = Ui.vbox(this);
            r.setTag("ch:" + number);
            r.setBackground(on ? Ui.round(this, 0xFF1C3A6E, 14, Ui.BLUE_HI, 2f) : Ui.focusable(this, Ui.CARD, 14));
            r.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
            r.setFocusable(true);
            r.setClickable(true);
            TextView n = Ui.text(this, (on ? "▶ " : "") + "CH " + number, 12, on ? Ui.TEXT : Ui.BLUE_HI, true);
            TextView t = Ui.text(this, p[0], 15, Ui.TEXT, true);
            Ui.ellipsize(t, 2);
            r.addView(n);
            r.addView(t);
            // Server and test, right on the tile (they don't play the channel).
            LinearLayout tools = Ui.hbox(this);
            String saved = Prefs.channelServer(this, p[1]);
            TextView srvB = Ui.text(this, "🛰 " + (saved == null ? "Server: default" : saved), 13, Ui.BLUE_HI, true);
            srvB.setTag("ch:srv:" + number);
            srvB.setPadding(0, Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 2));
            srvB.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { chooseChannelServer(p[1]); } });
            TextView testB = Ui.text(this, ServerJobs.get(this).testing(p[1]) ? "⚡ Testing…" : "⚡ Test", 13, Ui.BLUE_HI, true);
            testB.setTag("ch:test:" + number);
            testB.setPadding(0, Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 2));
            testB.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { testChannelServers(p[1], null); } });
            tools.addView(srvB);
            tools.addView(testB);
            r.addView(tools);
            r.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { openChannel(p[1]); } });
            r.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) { channelMenu(p, number, pages.size()); return true; }
            });
            tiles.add(r);
        }
        TextView add = Ui.button(this, "＋  Add channel", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View v) { addChannelDialog(null, null); }
        });
        add.setTextSize(15);
        add.setTag("ch:add");
        tiles.add(add);
        LinearLayout row = null;
        for (int i = 0; i < tiles.size(); i++) {
            if (i % 2 == 0) {
                row = Ui.hbox(this);
                pagesBox.addView(row, Ui.matchWrap(this, 8));
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (i % 2 == 1) lp.leftMargin = Ui.dp(this, 8);
            row.addView(tiles.get(i), lp);
        }
        if (tiles.size() % 2 == 1) row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        if (pages.isEmpty()) {
            TextView hint = Ui.text(this, "Add the links you watch as channels, then switch between them with one tap. "
                    + "While casting, switching a channel switches the TV too once its video starts.", 13, Ui.SUB, false);
            hint.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), 0);
            pagesBox.addView(hint);
        }
    }

    /** The page open now (on the TV, or on the phone for Chromecast), or the page the cast came from. */
    private String nowShowing() {
        TvBrowserActivity b = TvBrowserActivity.current();
        if (b != null && !b.isFinishing() && b.urlForRemote() != null) return b.urlForRemote();
        Chromecast.Session s = Chromecast.session();
        return s == null ? null : s.sourcePage();
    }

    /**
     * Switches to a channel with as little in the way as possible: with a TV screen, the page goes to the TV; without
     * one (Chromecast TVs), it opens on the phone straight away (no questions), in the page that's already open if
     * there is one. While casting, the TV switches to the channel's video as soon as the page plays it.
     */
    void openChannel(final String url) {
        if (url == null) return;
        String target = Prefs.channelTarget(this);
        Chromecast.Session s = TvBrowserActivity.pageCast();
        if (target.isEmpty() && s == null && Displays.findTv(this) == null) {
            // First time (or "ask each time"): where should it play? Then play it there.
            askTarget(url);
            return;
        }
        playChannel(url, target);
    }

    /** "Ask each time": this channel to which TV? */
    private void askTarget(final String url) {
        final Chromecast.Device d = Prefs.channelTv(this);
        List<String> items = new ArrayList<>();
        if (d != null) items.add("📡  " + (d.cast() ? "Chromecast · " : "") + d.name);
        items.add("📡  Smart TV or Chromecast: choose a TV…");
        items.add("🖥  TV screen (cable, Wireless DeX or Miracast)");
        items.add("📱  Just open it on the phone");
        Ui.show(Ui.dialog(this).setTitle("Play this channel on")
                .setItems(items.toArray(new String[0]), new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface di, int w) {
                        int k = d != null ? w : w + 1;
                        if (k == 0) { playChannelOn(url, d); return; }
                        if (k == 1) {
                            CastUi.pickTv(BrowserActivity.this, new CastUi.TvPicked() {
                                @Override public void picked(Chromecast.Device tv) {
                                    // Remembered as the channels' Chromecast TV (still asking each time unless you set it).
                                    Prefs.sp(BrowserActivity.this).edit().putString("ch.cc.name", tv.name).putString("ch.cc.host", tv.host)
                                            .putInt("ch.cc.port", tv.port).putString("ch.cc.loc", tv.location).putString("ch.cc.dial", tv.dial).apply();
                                    playChannelOn(url, tv);
                                }
                            });
                            return;
                        }
                        playChannel(url, k == 2 ? "screen" : "phone");
                    }
                })
                .setNeutralButton("Always…", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface di, int w) {
                        chooseTarget(new Runnable() { @Override public void run() { openChannel(url); } });
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void playChannelOn(String url, Chromecast.Device tv) {
        directPlay(url, tv, null);
    }

    private void showChStatus(String text) {
        if (chStatus == null) return;
        chStatus.setVisibility(text == null ? View.GONE : View.VISIBLE);
        if (text != null) chStatus.setText(text);
    }

    private String[] channelOf(String url) {
        List<String[]> l = Prefs.pages(this);
        for (int i = 0; i < l.size(); i++) if (samePage(l.get(i)[1], url)) return new String[]{"CH " + (i + 1), l.get(i)[0]};
        return new String[]{"Channel", url};
    }

    /**
     * Changes channel on the TV without showing the website: a hidden page opens the channel (on its saved server,
     * or [server]), starts its video, and the video's address goes straight to [tv] (switching the cast that's on,
     * if it's on that TV). YouTube channels go to the TV's YouTube app.
     */
    void directPlay(final String url, final Chromecast.Device tv, String server) {
        directPlay(url, tv, server, new java.util.LinkedHashSet<String>());
    }

    /** [tried]: servers already found to refuse the TV this time (they're skipped). */
    private void directPlay(final String url, final Chromecast.Device tv, String server, final java.util.Set<String> tried) {
        if (url == null || tv == null) return;
        final String[] ch = channelOf(url);
        final String head = "📺  " + ch[0] + " · " + ch[1] + "\n";
        address.setText(url);
        Prefs.setLastUrl(this, url);
        TvLog.i("channel", "direct " + ch[0] + " → " + tv.name + " (" + TvLog.url(url) + ")");
        String yt = YouTubeCast.videoId(url);
        if (yt != null) {
            showChStatus(head + "Opening YouTube on " + tv.name + "…");
            Chromecast.castYouTube(this, tv, yt, ch[1], false, new Chromecast.YouTubeDone() {
                @Override public void done(boolean ok, String message) {
                    showChStatus(null);
                    Ui.toast(BrowserActivity.this, message);
                    if (!ok) TvLog.w("channel", "YouTube: " + message);
                    updateCast();
                    renderPages();
                }
            });
            return;
        }
        final String srv = server != null ? server : tried.isEmpty() ? Prefs.channelServer(this, url) : null;
        showChStatus(head + "Opening the channel" + (srv != null ? " on " + srv : "") + "…  (tap to stop)");
        finder.find(url, srv, new StreamFinder.FindListener() {
            @Override public void status(String text) { showChStatus(head + text + "  (tap to stop)"); }
            @Override public void found(final CastMedia.Found f, final List<Servers.Server> servers) {
                showChStatus(head + "Checking the TV can play it…  (tap to stop)");
                final long gen = ++directGen;
                final boolean another = untried(servers, tried, srv) != null;
                new Thread(new Runnable() {
                    @Override public void run() {
                        final String blocked = StreamProbe.tvRefuses(f.url);
                        final int[] hist = TvHistory.of(BrowserActivity.this, f.url);
                        final int[] phone = TvHistory.ofPhone(BrowserActivity.this, f.url);
                        final java.util.Map<String, String> player = finder.lastStreamHeaders;
                        final boolean knownBad = blocked == null && hist[0] == 0 && hist[1] >= 2;
                        // Through the phone, too, your TV refused it every time: another server first.
                        final boolean phoneBad = phone[0] == 0 && phone[1] >= 2 && another;
                        // The TV can't get this server itself: the phone fetches it the way the website does.
                        String viaPhone = null;
                        if ((blocked != null || knownBad) && TvRelay.enabled(BrowserActivity.this) && !phoneBad) {
                            try {
                                viaPhone = TvRelay.relay(BrowserActivity.this, tv.host, f.url, Chromecast.relayHeaders(BrowserActivity.this, f.url, url, player));
                                TvLog.i("channel", (srv == null ? "default server" : srv) + ": "
                                        + (blocked != null ? "refuses the TV (" + blocked + ")" : "your TV refused it " + hist[1] + "× before") + "; through the phone");
                            } catch (java.io.IOException | RuntimeException e) {
                                TvLog.w("relay", "couldn't start the phone relay: " + e.getMessage());
                            }
                        }
                        final String relayed = viaPhone;
                        h.post(new Runnable() {
                            @Override public void run() {
                                if (gen != directGen || isFinishing()) return;
                                if (relayed != null) {
                                    sendToTv(new CastMedia.Found(relayed, f.type), url, tv, ch, srv, tried, servers, player);
                                    return;
                                }
                                String refused = blocked;
                                if (refused == null && hist[0] == 0 && hist[1] >= 2 && untried(servers, tried, srv) != null) {
                                    // Your TV refused this server (or the same site's other servers) every time: don't
                                    // make it fail again; try another server first.
                                    refused = "your TV refused " + (hist[2] == 1 ? "this site's servers " : "it ") + hist[1] + "× before";
                                }
                                if (refused != null && phoneBad) refused += "; through your phone too, " + phone[1] + "× before";
                                if (refused == null) { sendToTv(f, url, tv, ch, srv, tried, servers, player); return; }
                                // This server won't let the TV in: try the next one by itself.
                                tried.add(srv == null ? "(page default)" : srv);
                                TvLog.w("channel", (srv == null ? "default server" : srv) + " refuses the TV (" + refused + ")");
                                for (Servers.Server s : servers) {
                                    if (tried.contains(s.label)) continue;
                                    showChStatus(head + (srv == null ? "That server" : srv) + " won't play on the TV; trying " + s.label + "…");
                                    directPlay(url, tv, s.label, tried);
                                    return;
                                }
                                showChStatus(null);
                                channelFailed(url, tv, ch, servers.isEmpty()
                                        ? "The video's server refuses the TV (" + refused + "): it only plays inside the website."
                                        : "Every server refuses the TV (" + refused + "): they only play inside the website.");
                            }
                        });
                    }
                }, "tvplay-tvcheck").start();
            }
            @Override public void failed(String why) {
                showChStatus(null);
                channelFailed(url, tv, ch, why);
            }
        });
    }

    private long directGen;

    /** The first server not yet tried (other than [current]), or null. */
    static String untried(List<Servers.Server> servers, java.util.Set<String> tried, String current) {
        if (servers == null) return null;
        for (Servers.Server s : servers) if (!tried.contains(s.label) && !s.label.equals(current)) return s.label;
        return null;
    }

    /** Sends the found video to the TV (switching the cast that's on, if it's on that TV). */
    private void sendToTv(final CastMedia.Found f, final String url, final Chromecast.Device tv, final String[] ch, final String srv,
                          final java.util.Set<String> tried, final List<Servers.Server> servers, java.util.Map<String, String> player) {
                Chromecast.Session s = Chromecast.session();
                if (s != null && !s.isClosed() && !s.youtube() && s.device.host.equals(tv.host) && s.state.error == null) {
                    s.switchTo(f.url, f.type);
                    s.state.title = ch[1]; // the remote shows the new channel's name
                } else {
                    Chromecast.remember(BrowserActivity.this, tv);
                    Prefs.endSession(BrowserActivity.this);
                    s = Chromecast.cast(BrowserActivity.this, tv, f.url, f.type, ch[1]);
                }
                s.pageUrl = url;
                s.sourceHeaders = player;
                showChStatus(null);
                if (!tried.isEmpty() && srv != null) {
                    // A different server than usual worked: the channel starts on it from now on.
                    Prefs.setChannelServer(BrowserActivity.this, url, srv);
                    TvLog.i("channel", ch[0] + " now starts on " + srv);
                    Ui.toast(BrowserActivity.this, ch[0] + " on " + tv.name + " (" + srv + ", which plays on the TV; it's now the channel's server)");
                } else {
                    Ui.toast(BrowserActivity.this, ch[0] + " on " + tv.name + (TvRelay.isRelay(f.url) ? " (through your phone)" : ""));
                }
                updateCast();
                renderPages();
        watchTv(s, url, tv, ch, srv, tried, servers);
    }

    static final long TV_WATCH_MS = 20000;

    /**
     * After a channel's video went to the TV: if the TV says it can't play it within 20 seconds (some streams the TV's
     * player can't, some fail a few seconds in), the next server is tried by itself.
     */
    private void watchTv(final Chromecast.Session s, final String url, final Chromecast.Device tv, final String[] ch, final String srv,
                         final java.util.Set<String> tried, final List<Servers.Server> servers) {
        final long gen = ++directGen;
        final String sent = s.sourceUrl();
        final Chromecast.Listener[] l = new Chromecast.Listener[1];
        final Runnable end = new Runnable() { @Override public void run() { Chromecast.removeListener(l[0]); } };
        l[0] = new Chromecast.Listener() {
            @Override public void changed(Chromecast.State st) {
                if (st != s.state) return;
                if (gen != directGen || isFinishing() || !sent.equals(s.sourceUrl())) { h.removeCallbacks(end); end.run(); return; }
                // Keeps watching even once it plays: some streams start, then fail a few seconds in.
                if (st.error == null) return;
                h.removeCallbacks(end);
                end.run();
                String was = srv == null ? "(page default)" : srv;
                tried.add(was);
                TvLog.w("channel", ch[0] + ": the TV couldn't play " + (srv == null ? "the default server" : srv) + "; looking for another");
                for (Servers.Server next : servers) {
                    if (tried.contains(next.label)) continue;
                    showChStatus("📺  " + ch[0] + " · " + ch[1] + "\nThe TV couldn't play " + (srv == null ? "that server" : srv) + "; trying " + next.label + "…");
                    directPlay(url, tv, next.label, tried);
                    return;
                }
                channelFailed(url, tv, ch, servers.isEmpty() ? "The TV couldn't play this channel's video."
                        : "The TV couldn't play any of this channel's servers.");
            }
        };
        Chromecast.addListener(l[0]);
        h.postDelayed(end, TV_WATCH_MS);
    }

    private void channelFailed(final String url, final Chromecast.Device tv, String[] ch, String why) {
        Ui.show(Ui.dialog(this).setTitle("Couldn't start " + ch[0])
                .setMessage(why + "\n\nThe site may need you to press play, or its server may be down. Open the page to start it "
                        + "yourself (it still goes to " + tv.name + " by itself), or test the servers.")
                .setPositiveButton("Open the page", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { openOnPhone(url, tv); }
                })
                .setNeutralButton("Test servers", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { testChannelServers(url, tv); }
                })
                .setNegativeButton("Log", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { TvLog.show(BrowserActivity.this); }
                }));
    }

    // ------------------------------------------------------------------ channel options: server, tester

    private android.app.AlertDialog busy(String title, String text) {
        final TextView t = Ui.text(this, text, 15, Ui.TEXT, false);
        t.setTag("busy:text");
        t.setPadding(Ui.dp(this, 22), Ui.dp(this, 12), Ui.dp(this, 22), 0);
        return Ui.show(Ui.dialog(this).setTitle(title).setView(t)
                .setNegativeButton("Stop", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { finder.stop(); }
                }));
    }

    private static void busyText(android.app.AlertDialog d, String text) {
        if (d == null) return;
        android.view.View v = d.findViewById(android.R.id.content);
        TextView t = v == null ? null : (TextView) v.findViewWithTag("busy:text");
        if (t != null) t.setText(text);
    }

    /** Which server a channel starts on: the servers found on its page, or the page's own default. */
    void chooseChannelServer(final String url) {
        final android.app.AlertDialog wait = busy("Looking for servers", "Opening the page out of sight to find its server buttons…");
        finder.listServers(url, new StreamFinder.ServersListener() {
            @Override public void servers(final List<Servers.Server> found) {
                if (wait != null) wait.dismiss();
                if (isFinishing()) return;
                if (found.size() < 2) {
                    Ui.show(Ui.dialog(BrowserActivity.this).setTitle("No servers found")
                            .setMessage("No server buttons showed up on this page. Some sites only show them inside the player, where TV Play can't see them.")
                            .setNeutralButton("Log", new android.content.DialogInterface.OnClickListener() {
                                @Override public void onClick(android.content.DialogInterface d, int w) { TvLog.show(BrowserActivity.this); }
                            })
                            .setNegativeButton("Close", null));
                    return;
                }
                String saved = Prefs.channelServer(BrowserActivity.this, url);
                final String[] items = new String[found.size() + 1];
                items[0] = (saved == null ? "●  " : "○  ") + "The page's own default";
                for (int i = 0; i < found.size(); i++) items[i + 1] = (found.get(i).label.equals(saved) ? "●  " : "○  ") + found.get(i).label;
                Ui.show(Ui.dialog(BrowserActivity.this).setTitle("Start " + channelOf(url)[0] + " on")
                        .setItems(items, new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface d, int w) {
                                Prefs.setChannelServer(BrowserActivity.this, url, w == 0 ? null : found.get(w - 1).label);
                                Ui.toast(BrowserActivity.this, w == 0 ? "Starts on the page's default" : "Starts on " + found.get(w - 1).label);
                                renderPages();
                            }
                        })
                        .setNegativeButton("Cancel", null));
            }
        });
    }

    /**
     * Tests a channel's servers in the background: you can leave this screen or use other apps meanwhile. The yellow
     * line here and TV Play's notification show the progress and the result; tap either to see the list.
     */
    void testChannelServers(final String url, final Chromecast.Device playOn) {
        String[] ch = channelOf(url);
        ServerJobs.get(this).start(this, url, ch[0].startsWith("CH") ? ch[0] : "This stream", playOn);
        Ui.toast(this, "Testing in the background. Carry on; the notification shows the result.");
        updateJob();
        renderPages();
    }

    /**
     * Pick channels (or all of them) to test, one after another, in the background. The results list each channel's
     * best server for the TV, with "Use best for all"; nothing starts playing.
     */
    void testChannelsDialog() {
        final List<String[]> pages = Prefs.pages(this);
        if (pages.isEmpty()) { Ui.toast(this, "Add channels first"); return; }
        String[] items = new String[pages.size()];
        final boolean[] on = new boolean[pages.size()];
        for (int i = 0; i < pages.size(); i++) {
            String saved = Prefs.channelServer(this, pages.get(i)[1]);
            items[i] = "CH " + (i + 1) + " · " + pages.get(i)[0] + (saved == null ? "" : "  (now " + saved + ")");
        }
        final android.app.AlertDialog d = Ui.show(Ui.dialog(this).setTitle("Test which channels?")
                .setMultiChoiceItems(items, on, new android.content.DialogInterface.OnMultiChoiceClickListener() {
                    @Override public void onClick(android.content.DialogInterface di, int i, boolean checked) { on[i] = checked; }
                })
                .setPositiveButton("Test", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface di, int w) {
                        List<String[]> pick = new ArrayList<>();
                        for (int i = 0; i < on.length; i++) if (on[i]) pick.add(new String[]{pages.get(i)[1], "CH " + (i + 1)});
                        if (pick.isEmpty()) { Ui.toast(BrowserActivity.this, "Pick at least one channel"); return; }
                        ServerJobs.get(BrowserActivity.this).startMany(BrowserActivity.this, pick);
                        Ui.toast(BrowserActivity.this, "Testing " + pick.size() + " channel" + (pick.size() == 1 ? "" : "s")
                                + " in the background. Carry on; the notification shows the results.");
                        updateJob();
                        renderPages();
                    }
                })
                .setNeutralButton("Select all", null)
                .setNegativeButton("Cancel", null));
        if (d == null) return;
        // "Select all" / "Select none" without closing the list.
        final android.widget.Button all = d.getButton(android.content.DialogInterface.BUTTON_NEUTRAL);
        if (all != null) all.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean every = true;
                for (boolean b : on) every &= b;
                boolean to = !every;
                for (int i = 0; i < on.length; i++) { on[i] = to; d.getListView().setItemChecked(i, to); }
                all.setText(to ? "Select none" : "Select all");
            }
        });
    }

    // ------------------------------------------------------------------ find channels

    /** A website (or words to search) → the stream links on it → tick the ones to add as channels. */
    void findChannelsDialog() {
        LinearLayout v = Ui.vbox(this);
        final EditText site = channelField("", "Website, or words to search (team names…)");
        site.setTag("find:site");
        TvBrowserActivity b = TvBrowserActivity.current();
        String here = b != null && !b.isFinishing() ? b.urlForRemote() : Prefs.lastUrl(this);
        if (here != null && here.startsWith("http")) site.setText(here);
        final EditText only = channelField("", "Only matching (optional, e.g. a team)");
        only.setTag("find:filter");
        v.addView(site);
        v.addView(only, Ui.matchWrap(this, 8));
        TextView note = Ui.text(this, "TV Play opens the page out of sight and lists the links that look like games or streams.", 12, Ui.DIM, false);
        note.setPadding(0, Ui.dp(this, 8), 0, 0);
        v.addView(note);
        Ui.show(Ui.dialog(this).setTitle("Find channels").setView(padded(v))
                .setPositiveButton("Search", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        findChannels(site.getText().toString(), only.getText().toString());
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    void findChannels(String typed, final String filter) {
        String url = StreamFinder.scanUrl(typed);
        if (url == null) { Ui.toast(this, "Type a website or some words first"); return; }
        final android.app.AlertDialog wait = busy("Finding streams", "Reading " + (Uri.parse(url).getHost() == null ? "the page" : Uri.parse(url).getHost()) + "…");
        finder.listLinks(url, new StreamFinder.LinksListener() {
            @Override public void links(List<String[]> found) {
                if (wait != null) wait.dismiss();
                if (isFinishing()) return;
                ChannelPicker.show(BrowserActivity.this, ChannelPicker.filter(found, filter), new Runnable() {
                    @Override public void run() { renderPages(); }
                });
            }
        });
    }

    /**
     * Plays a channel with nothing in the way. "screen": the page goes to the TV screen (cable, Wireless DeX or
     * Miracast). "cc": it opens on the phone and its video goes to the channels' Chromecast TV by itself. While a
     * cast is on, the TV switches to the channel's video (same TV). Otherwise it opens on the phone.
     */
    void playChannel(String url, String target) {
        address.setText(url);
        Prefs.setLastUrl(this, url);
        Display tv = Displays.findTv(this);
        if ("screen".equals(target) || tv != null && !"cc".equals(target) && TvBrowserActivity.pageCast() == null) {
            if (tv != null) { show(url); renderSoon(); return; }
            if ("screen".equals(target)) {
                Ui.show(Ui.dialog(this).setTitle("TV screen not connected")
                        .setMessage("Channels are set to play on the TV screen, but no cable, Wireless DeX or Miracast screen is connected.")
                        .setPositiveButton("Wireless DeX help", new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface d, int w) { Cast.open(BrowserActivity.this); }
                        })
                        .setNeutralButton("Change", new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface d, int w) { chooseTarget(null); }
                        })
                        .setNegativeButton("Open on phone", new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface d, int w) { openOnPhone(Prefs.lastUrl(BrowserActivity.this), null); }
                        }));
                return;
            }
        }
        Chromecast.Session s = Chromecast.session();
        Chromecast.Device on = s != null && !s.isClosed() && s.state.error == null ? s.device
                : "cc".equals(target) ? Prefs.channelTv(this) : null;
        if (on != null) { directPlay(url, on, null); return; }
        openOnPhone(url, null);
    }

    /** The channel's page on the phone; [autoTv] (if any) gets its video by itself when nothing is casting yet. */
    private void openOnPhone(String url, Chromecast.Device autoTv) {
        if (autoTv != null && !"cc".equals(Prefs.channelTarget(this))) {
            // Ask-each-time pick: cast there just this once.
            Prefs.sp(this).edit().putString("ch.cc.name", autoTv.name).putString("ch.cc.host", autoTv.host).putInt("ch.cc.port", autoTv.port).apply();
        }
        startActivity(new Intent(this, TvBrowserActivity.class)
                .putExtra(TvBrowserActivity.EXTRA_URL, url)
                .putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true)
                .putExtra(TvBrowserActivity.EXTRA_CAST, true)
                .putExtra(TvBrowserActivity.EXTRA_CHANNEL, true)
                .putExtra(TvBrowserActivity.EXTRA_AUTOCAST, autoTv != null)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        renderSoon();
    }

    /**
     * The website on the phone, to search and browse like any browser. Whatever plays on the TV is left alone: nothing
     * is sent until you tap the blue Chromecast bar yourself.
     */
    void openPlainPage(String url) {
        if (url == null) return;
        address.setText(url);
        Prefs.setLastUrl(this, url);
        TvLog.i("browser", "open on phone " + TvLog.url(url));
        startActivity(new Intent(this, TvBrowserActivity.class)
                .putExtra(TvBrowserActivity.EXTRA_URL, url)
                .putExtra(TvBrowserActivity.EXTRA_ON_PHONE, true)
                .putExtra(TvBrowserActivity.EXTRA_CAST, true)
                .putExtra(TvBrowserActivity.EXTRA_BROWSE, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        renderSoon();
    }

    private void renderSoon() {
        h.postDelayed(new Runnable() { @Override public void run() { renderPages(); updateNav(); } }, 600);
    }

    private void channelMenu(final String[] p, final int number, final int count) {
        Ui.show(Ui.dialog(this).setTitle("CH " + number + " · " + p[0])
                .setItems(new String[]{"▶  Play", "🛰  Start on server…  (now: " + (Prefs.channelServer(this, p[1]) == null ? "page's default" : Prefs.channelServer(this, p[1])) + ")",
                                "⚡  Test this channel's servers", "🌐  Open its page on the phone", "✎  Rename", "▲  Move up", "▼  Move down", "📋  Copy link", "🗑  Remove"},
                        new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        switch (w) {
                            case 0: openChannel(p[1]); break;
                            case 1: chooseChannelServer(p[1]); break;
                            case 2: testChannelServers(p[1], null); break;
                            case 3: openPlainPage(p[1]); break;
                            case 4: renameDialog(p); break;
                            case 5: Prefs.moveChannel(BrowserActivity.this, p[1], -1); renderPages(); break;
                            case 6: Prefs.moveChannel(BrowserActivity.this, p[1], 1); renderPages(); break;
                            case 7: copyToClipboard(BrowserActivity.this, p[1]); break;
                            default: Prefs.removePage(BrowserActivity.this, p[1]); Prefs.setChannelServer(BrowserActivity.this, p[1], null); renderPages(); break;
                        }
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void renameDialog(final String[] p) {
        final EditText name = channelField(p[0], "Name");
        Ui.show(Ui.dialog(this).setTitle("Rename channel").setView(padded(name))
                .setPositiveButton("Save", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        Prefs.renameChannel(BrowserActivity.this, p[1], name.getText().toString());
                        renderPages();
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    /** Name + link, filled in with the page you're on (if any). 📋 fills the link from the clipboard. */
    void addChannelDialog(String title, String url) {
        if (url == null) {
            TvBrowserActivity b = TvBrowserActivity.current();
            if (b != null && !b.isFinishing()) { url = b.urlForRemote(); title = b.titleForRemote(); }
        }
        if (url != null && !(url.startsWith("https://") || url.startsWith("http://"))) url = null;
        final EditText link = channelField(url == null ? "" : url, "Link (https://…)");
        link.setTag("ch:link");
        final EditText name = channelField(title == null ? "" : title, "Name (optional)");
        name.setTag("ch:name");
        LinearLayout v = Ui.vbox(this);
        v.addView(link);
        TextView paste = Ui.button(this, "📋  Paste link", Ui.NORMAL, new View.OnClickListener() {
            @Override public void onClick(View x) {
                String u = linkFromClipboard(BrowserActivity.this);
                if (u == null) { Ui.toast(BrowserActivity.this, "Nothing to paste. Copy a link first."); return; }
                link.setText(u);
            }
        });
        paste.setTextSize(14);
        paste.setTag("ch:paste");
        v.addView(paste, Ui.matchWrap(this, 8));
        v.addView(name, Ui.matchWrap(this, 8));
        Ui.show(Ui.dialog(this).setTitle("Add channel").setView(padded(v))
                .setPositiveButton("Add", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        String u = TvBrowserActivity.normalize(link.getText().toString());
                        String n = name.getText().toString().trim();
                        if (n.isEmpty() && u != null) { String host = Uri.parse(u).getHost(); n = host == null ? u : host.replaceFirst("^www\\.", ""); }
                        if (u == null || u.startsWith("https://www.google.com/search?") && !link.getText().toString().contains("google.")) {
                            Ui.toast(BrowserActivity.this, "That isn't a link. Paste or type the page's address.");
                            return;
                        }
                        if (!Prefs.addChannel(BrowserActivity.this, n, u)) {
                            Ui.toast(BrowserActivity.this, "Couldn't add it (at most " + Prefs.MAX_CHANNELS + " channels).");
                            return;
                        }
                        renderPages();
                        Ui.toast(BrowserActivity.this, "Added as CH " + Prefs.pages(BrowserActivity.this).size());
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private EditText channelField(String text, String hint) {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setText(text);
        e.setHint(hint);
        e.setTextColor(Ui.TEXT);
        e.setHintTextColor(Ui.DIM);
        e.setTextSize(16);
        e.setSelectAllOnFocus(true);
        return e;
    }

    private View padded(View v) {
        android.widget.FrameLayout f = new android.widget.FrameLayout(this);
        f.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 20), 0);
        f.addView(v);
        return f;
    }

    /** Drag = move the TV pointer, tap = click, two fingers = scroll. */
    static final class TouchpadView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), t = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private float lx, ly, sx, sy;
        private long downAt;
        private boolean moved, twoFinger;

        TouchpadView(Context c) {
            super(c);
            t.setColor(Ui.SUB);
            t.setTextAlign(Paint.Align.CENTER);
            t.setTextSize(14 * c.getResources().getDisplayMetrics().scaledDensity);
        }

        @Override protected void onDraw(Canvas c) {
            float d = getResources().getDisplayMetrics().density;
            r.set(0, 0, getWidth(), getHeight());
            p.setColor(Ui.CARD_HI);
            c.drawRoundRect(r, 18 * d, 18 * d, p);
            c.drawText("Touchpad for the TV", getWidth() / 2f, getHeight() / 2f - 10 * d, t);
            c.drawText("drag = pointer · tap = click · 2 fingers = scroll", getWidth() / 2f, getHeight() / 2f + 14 * d, t);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            TvBrowserActivity b = TvBrowserActivity.current();
            float slop = 10 * getResources().getDisplayMetrics().density;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    lx = sx = e.getX(); ly = sy = e.getY();
                    downAt = SystemClock.uptimeMillis();
                    moved = false; twoFinger = false;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                    twoFinger = true;
                    ly = e.getY(0);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float x = e.getX(0), y = e.getY(0);
                    if (Math.abs(x - sx) > slop || Math.abs(y - sy) > slop) moved = true;
                    if (b != null && getWidth() > 0) {
                        if (twoFinger) b.scrollFraction(-(y - ly) / getHeight());
                        else b.moveCursorFraction((x - lx) / getWidth() * 1.4f, (y - ly) / getHeight() * 1.4f);
                    }
                    lx = x; ly = y;
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    if (!moved && !twoFinger && SystemClock.uptimeMillis() - downAt < 300) {
                        if (b != null) b.click();
                        performClick();
                    }
                    return true;
                default:
                    return true;
            }
        }

        @Override public boolean performClick() { return super.performClick(); }
    }
}
