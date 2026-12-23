# Security

## Reporting a problem

Please use GitHub's **private vulnerability reporting** (Security tab → "Report a vulnerability") instead of
a public issue for anything that could put users at risk.

## Review against OWASP MASVS v2.1 (TV Play 4.0)

TV Play was reviewed against all 24 controls of the
[OWASP Mobile Application Security Verification Standard (MASVS) v2.1](https://mas.owasp.org/MASVS/), the
standard Google's [MASA](https://appdefensealliance.dev/masa) assessment is built on, plus the security
behaviour changes for apps targeting Android 15 and 16. This is a self-review (source code, the built APK's
manifest and automated tests), **not** an independent MASA certification.

**2.9 was a fresh review.** Every claim the 2.4 to 2.8 reviews made was checked against the code again, not
taken on trust. Several were wrong: see [Earlier claims that were wrong](#earlier-claims-that-were-wrong). Each fix
below has a regression test in `SecurityTest`. Eleven of the fixes (problems 1–5 and 7–10, clearing the last page, and
explicit Safe Browsing) were also run as behaviour-only checks against the unchanged 2.8 code: every one fails
there and passes on 2.9.

**What TV Play is, for scoping:** a free, open-source app with no accounts, no server of its own and no
third-party code libraries. It shows web pages and apps on a TV, sends videos to Chromecast TVs on the local
network, and downloads public ad-blocking lists from GitHub.

Result key: ✅ meets the control · ➖ not applicable · ⚠️ meets it with a documented trade-off

| Control | Result | How TV Play meets it |
| --- | :---: | --- |
| **STORAGE-1** Stores sensitive data securely | ✅ | No credentials or personal data of its own. Settings live in app-private storage (`MODE_PRIVATE`). Website logins are the WebView's own cookie store. |
| **STORAGE-2** Prevents leakage of sensitive data | ✅ | No logging. No cloud backup (Android 11 rules + Android 12+ extraction rules). No external storage. Passwords typed for a TV page are masked, never learned by the keyboard, and the screen is blocked from screenshots and the recent-apps preview while they're shown. What was typed while hidden is cleared from the phone's box when hiding ends and when you leave the screen, never shown in clear. **Copy link** marks links that look like they carry a key or sign-in (token=, code=, sig=…, or a user:password@) as sensitive, so Android's clipboard preview hides them. Notifications have a lock-screen version without page or video names. Web pages can't read the phone's files. |
| **CRYPTO-1** Strong, current cryptography | ➖ | No custom cryptography. Network encryption is the platform's TLS. |
| **CRYPTO-2** Key management | ➖ | No keys in the app. Signing keys are kept out of the repository; `build.sh` creates a 3072-bit RSA key with a random password (or uses yours) and signs with APK Signature Scheme v3 (no old v1/JAR signature; check with `apksigner verify --verbose`). |
| **AUTH-1/2/3** Authentication | ➖ | No accounts, logins or local lock. Website logins are handled by the sites themselves. TV Play relies on the phone's lock: while it's locked, a page on the TV keeps playing but can't be used. |
| **NETWORK-1** Secures all network traffic | ⚠️ | `network_security_config.xml`: encrypted traffic only (the TV Browser follows it too) and only the system's trusted certificates, so certificates installed by a user or a device-management profile aren't trusted. HTTPS pages can't load plain-HTTP parts. **Trade-off:** Chromecast's protocol uses device certificates no public authority signs, so the Cast connection can't verify the TV's identity (same as other open-source Cast senders). Mitigation: TV Play only connects to local-network addresses, and only sends the video address under the neutral name "TV Play". Casts are protected from other devices on the Wi-Fi (see "Changed in 2.6" below). |
| **NETWORK-2** Identity pinning for the developer's own endpoints | ➖ | There are none. Fixed third-party endpoints, all HTTPS with system certificates: the public blocklists on GitHub (only when you tap **Update block list**; validated for size, entry count, atomic replace) and YouTube's TV-remote ("Lounge") service on youtube.com (only when you play a YouTube video on the TV; answers size-limited, no redirects followed). |
| **PLATFORM-1** Uses IPC securely | ✅ | Only the launcher screen is exported. Home-screen shortcuts, the Quick Settings tile and the notification buttons start their screens as TV Play itself (launchers can only start shortcuts through Android's `LauncherApps`), so those screens aren't exported. The accessibility service and tile need system-only permissions. All `PendingIntent`s are immutable and explicit. No content providers or broadcast receivers. Game files are only shared with an emulator (read-only grant) when you picked them yourself. |
| **PLATFORM-2** Uses WebViews securely | ⚠️ | No JavaScript bridge. File and content access off. Safe Browsing on, set explicitly. Bad certificates refused (default). Camera, microphone and location refused; protected-video (DRM) playback allowed, but not for ad and tracker frames. Downloads blocked. Only `http`/`https`/`about` navigation (no `intent:`, `market:` or `data:`). Third-party cookies off unless you turn them on. A crashed page renderer closes just that page, not the app. Never shown over the phone's lock screen; on the TV it is view-only while the phone is locked. Text typed from the phone is passed to pages as an escaped string. **Trade-off:** JavaScript is on, because video sites need it. |
| **PLATFORM-3** Uses the UI securely | ✅ | Password masking and screenshot blocking as above. On Android 12+, other apps' windows (a fake keyboard, say) are hidden while a password is typed, and Android blocks touches through untrusted overlays system-wide. Clear explanation before the accessibility setting is opened. |
| **CODE-1** Requires an up-to-date platform | ⚠️ | Targets Android 16 (API 36), so newer phones get all of its protections. **Android 11 (API 30) stays supported on purpose** so older phones can still use TV Play, even though Android 11 no longer gets security updates. TV Play's own protections (above) work the same on every supported version, except that hiding other apps' windows needs Android 12. |
| **CODE-2** Enforces app updates | ➖ | Open source with no server to enforce updates. New versions come as source on GitHub; build and install the new APK over the old one (same signing key). |
| **CODE-3** No components with known vulnerabilities | ✅ | No third-party code libraries (plain Java and the Android SDK only). Test-only libraries (Robolectric, JUnit) never ship in the APK. Bundled data: two blocklists (see THIRD_PARTY_NOTICES.md). |
| **CODE-4** Validates and sanitizes untrusted input | ✅ | Chromecast: every message on every connection is size-limited (1 MB) and parsed as JSON only; what a TV sends back (its session id) is JSON-quoted, never pasted into messages; **Stop Chromecast** gives up on a TV after 6 seconds; at most 64 TVs are listed; only literal local addresses are contacted. Blocklists: HTTPS, 40 MB (a bigger download is refused) / 2 million entries max, sanity-checked, atomic replace. Emulator game list (from another app): max 500 entries, only `content:`/`file:` locations, length-limited. Typed text into pages: JSON-escaped. YouTube: only 11-character video ids from youtube.com / youtu.be links are sent; the TV's screen id and YouTube's answers are length-limited (512 KB) and parsed as JSON only. |
| **RESILIENCE-1…4** Root/tamper/analysis defenses | ➖ | Open-source app with no secrets, payments or server to protect. MASVS treats these as defense-in-depth for high-value apps. |
| **PRIVACY-1** Minimizes access to sensitive data | ✅ | No location, contacts, camera, microphone, storage or phone permissions. Third-party cookies off by default. The accessibility service only acts on game-controller buttons during a TV session and only looks at which app is in front, never screen text. App list visibility (launcher apps) is only used for the "Add app" picker. |
| **PRIVACY-2** Prevents identification of the user | ✅ | No device or advertising IDs, no analytics, no accounts, nothing sent to the developer. The blocklist download sends a generic User-Agent, not the phone's model and Android build. YouTube's TV service gets a random remote id that is new each time TV Play starts and is never saved. Blocked pop-ups are learned from their address without ever contacting the ad site. Protected-video identifiers aren't given to ad and tracker frames. No background network activity: the app only goes online when you use a feature. |
| **PRIVACY-3** Transparent about data use | ✅ | In-app **Tools → Privacy & data** says what's kept and where data goes (including that searches typed in the TV Browser go to Google, what YouTube's TV service receives, and that TV Play can see which apps have an icon); README "Permissions and privacy"; accessibility disclosure before setup, which says that Android passes key presses through the service during a game. |
| **PRIVACY-4** User control over their data | ✅ | **Privacy & data → Clear data**: browsing data (cookies and logins, site storage, cache, history including the last page), TV Browser lists, last Chromecast TV. Also in the browser remote. |

### Android 15/16 platform checks

- Targets API 36: Android 16's safer-intent and intent-redirection protections apply. No intent from another app is
  ever re-launched (the screen that launches stored intents isn't exported).
- Foreground service declares its type (`specialUse`) with a reason; notification permission is requested.
- Built APK, checked with `aapt2 dump` and `apksigner verify --verbose`: only the launcher screen exported, not
  debuggable, not test-only, cleartext off, backups off, v3 signature.

### Changed in 4.21

- **Smart TVs over DLNA / DIAL** speak plain HTTP on the local network. `network_security_config.xml` still refuses
  cleartext everywhere; **TvHttp** talks to TVs over its own socket and only to literal local-network addresses, follows
  no redirects, and limits answers to 512 KB and a total time.
- **What a TV announces is untrusted:** its description and control addresses must be on the very device that answered, or
  they're ignored; at most 64 are read; names are cut to one line; its XML is read as text (no entities or DTDs).
- **Trade-off:** like Chromecast's, these protocols can't prove a TV's identity, and the video travels unencrypted between
  phone and TV on your Wi-Fi. The TV gets a phone address with a random 128-bit path that answers only that TV, never the
  website's address, and the neutral name "TV Play".

### Changed in 4.20

- **PngVideo** decodes PNG pieces in memory (zlib via `java.util.zip.Inflater`, row filters undone) to get the video
  hidden in their pixels. 8-bit, non-interlaced images only; a picture whose decoded size would pass 64 MB is not
  decoded (no decompression bomb). Nothing is written to disk.
- Through-the-phone refusal-only records from before 4.20 are dropped once (`tv.hist.v420`).

### Changed in 4.19

- **Relay samples** (`Samples`): when the phone relays a stream whose video pieces don't read as video, it writes
  one piece (as the server sent it) and a text file to Downloads/TV Play through MediaStore (no storage
  permission). The text holds the stream and piece addresses (which may carry the site's access tokens), the
  request headers the player sent except Cookie and Authorization, what TsCheck found, and the player page's HTML
  and up to 8 of its https scripts, fetched once with the player's User-Agent and Referer. Nothing is uploaded; the
  files are yours to share or delete. Once per app start, at most 3 in all; "Clear data → Chromecast" resets the
  count.

### Changed in 4.16

- The phone relay reads each TS video piece whole into memory (at most 48 MB, never written to disk) to check and
  clean it before the TV gets it. The log gets what the first piece held (packet counts, stream types, codec
  profile) and, when the TV refuses a relayed stream, the TV's requests to the relay (kind, short id, status, size):
  no stream addresses beyond what the log already shortened.

### Changed in 4.15

- **Test memory** (`TestMemory`): so that testing a page's servers again gives the same answer, a few numbers of
  each server's last tests are kept for 30 minutes (pieces tried, how many were trouble, a steadiness figure, whether
  it kept up, whether the TV's player was allowed), and which server was picked. No addresses: the page and the
  stream's site appear only as 12-character one-way fingerprints (SHA-256, cut), next to the button's label
  ("Server 2"). At most 3 tests a server and 40 pages; kept with the Cast settings, cleared by "Clear data →
  Chromecast". Nothing is sent anywhere.

### Changed in 4.12

- The request headers a page's player sent for a stream (Referer, Origin…) are kept in memory for the newest 40
  stream addresses, so the phone relay can ask the same way whichever screen started the cast. Never written to disk.
- Through-the-phone records made before 4.12 are dropped once (they recorded the stream server refusing the phone,
  not the TV).

### Changed in 4.11

- The phone relay also accepts a player's JSON list of pieces as the stream's playlist and hands the TV the same
  pieces as an HLS playlist. Same limits as before: only the TV being cast to, only that stream's addresses, https
  upstream, nothing stored.

### Changed in 4.10

- When a content check finds a JSON document, the log names its keys (never their values) and whether it mentions a
  playlist, to learn how such players get their stream.

### Changed in 4.9

- A content check on the hidden page that the server refused (HTTP 403) without a Referer is sent once more with the
  address of the frame the page loaded last as its Referer, as the browser would. Only on the hidden page; the log
  names which headers went along (names only, never their values).

### Changed in 4.8

- On the hidden page only, a server click that got no reaction is repeated as a full press (pointer, mouse and touch
  events made by the page's own script, never real input to the phone), and a page that stopped reacting is
  reloaded once per test. Nothing new is fetched beyond the page itself.

### Changed in 4.7

- On the hidden page, a request named like a script or picture is checked by its first bytes too when its path looks
  like video (`/live/`, `/hls/`, `.ts`…) and a script or player fetched it, the same check unnamed requests get: a
  playlist is found, audio or video is refused (and the rest of that folder without another fetch). On the visible
  page such requests are only looked at; nothing is blocked there.
- The TV history keeps plays through the phone apart (keys `phone:<host>`), still host names only, still cleared by
  "Clear data → Chromecast". An address of a relay that has stopped is never recorded.

### Changed in 4.6

- The hidden page gets a 1280×720 viewport when no screen shows it, and before each server click a small script on
  that page makes it behave as visible (page visibility, animation frames) and loads its lazy frames at once. Only on
  the hidden page TV Play itself drives; nothing is sent anywhere.

### Changed in 4.4

- The hidden page (server tests, channel changes) asks Android to keep its renderer at normal priority while it is
  out of sight (`setRendererPriorityPolicy(IMPORTANT, waivedWhenNotVisible=false)`), so background tests don't
  stall. It still exists only while a test or channel change runs.

### Changed in 4.3

- **Disguised video:** some servers put a real image (PNG, WebP) in front of each video piece. TV Play now reads the
  image's own structure to find where the video starts. The format check before casting may fetch up to 768 KB of one
  piece for this (4 KB when the piece is plain video). The phone relay holds back at most 3 MB of a piece while it
  looks, then hands the TV only the video. Nothing is stored.
- **Through the phone from the start:** when that check finds the server refuses the TV, or the video sits deeper
  inside images than the TV's player looks, the cast goes through the phone at once (same relay, same limits as 4.2)
  instead of first failing on the TV.

### Changed in 4.2

- **Through the phone** (`TvRelay`, on by default; Remote → "📡 Through the phone…" turns it off). When the TV can't
  get a stream itself (its server refuses the TV, or the TV's player refuses it), the phone fetches it the way the
  website does and hands it to the TV over your Wi-Fi:
  - A small HTTP server on the phone's **Wi-Fi address only**, on a random port, while a cast uses it. It answers
    **only the TV being cast to** (connections from any other address are closed) and only under a random 128-bit
    path. Plain HTTP on your local network is needed because the TV can't trust a certificate from the phone; what
    travels on the Wi-Fi is the video itself.
  - It serves **only** the stream it was given and the playlists, pieces and keys that stream lists (at most 4,000
    addresses, in memory), each fetched by the phone over **https** with the website player's own headers (Referer,
    Origin, User-Agent) and that site's cookies. The TV never gets the cookies or headers.
  - Playlists are rewritten to the phone's addresses; video pieces disguised as images are handed over as plain
    video (encrypted pieces are passed on untouched). Nothing is stored.
  - It stops a few seconds after the cast ends, when turned off, or when nothing asked for 3 minutes. While it runs
    it keeps the phone's processor and Wi-Fi awake (new permission: `WAKE_LOCK`), inside the existing foreground
    notification, which says "through your phone".
- The server tester ranks servers the TV can't get itself as "📡 plays through your phone" (after the ones the TV
  gets itself) when this is on.

### Changed in 4.1

- **TV history** now also counts per server family (the host minus its first part, e.g. `prod-e3.example.st` →
  `example.st`; not for shared names like dynamic-DNS or big CDN domains), so a refusal on one edge server counts for
  the next one the same site hands out. At most 80 entries; still cleared by "Clear data → Chromecast".
- **Content checks** on the hidden page now send the hidden browser's own User-Agent, and an Origin (taken from the
  page's Referer) when the address is on another site, as the browser itself would. Each server switch gets its own
  budget of 80 checks. Outcomes (e.g. "HTTP 403") go to the app-private log, without query strings.
- **Service workers:** TV Play registers a WebView service-worker client that only notes video-like addresses a page's
  service worker fetches, for the log; it changes and blocks nothing.
- **Format check before casting** also logs what the first piece really is (format, or its first 8 bytes and content
  type) and who signed the stream server's certificate (issuer organization only). Nothing else is kept.

### Changed in 4.0

- **Measuring like the TV:** TV-style requests now carry the Origin of the Chromecast's media player
  (`https://www.gstatic.com`) so the CORS answer can be checked; AES-128 key addresses are fetched the same way. Up to
  3 pieces per look (2 MB / 3 s each) plus a second look; https only; nothing kept but the figures.
- **TV history** (`TvHistory`): stream server host names only, with how often each played or was refused on your TV
  (at most 40), kept with the Cast settings and cleared by "Clear data → Chromecast". Used to rank servers.
- **Content checks:** on the hidden page, a GET from a frame whose address doesn't say what it is (not a script,
  style, image or document) is fetched once more by TV Play (first 4 KB, with the page's headers and cookies for that
  address) to see whether it's a playlist (recognized) or audio/video (refused with 404, so nothing plays out loud).
  The visible page does the same in the background for video-looking addresses, and when video pieces arrive with no
  known playlist; nothing is blocked there. At most 80 / 60 checks per page load.
- **Format check before casting:** each HLS stream's playlist and one piece's first 4 KB, TV-style, so the TV is told
  the right format. Results are kept in memory only (at most 60).

### Changed in 3.9

- **Background server tests** (`ServerJobs`): the test's hidden page is owned by the app, not a screen, and keeps
  working while you're elsewhere; the existing foreground-service notification keeps TV Play running for it and
  shows its progress and result (no new permission). It's unloaded when the test ends or you stop it.
- The hidden page now lets video playlists load (blocking them broke sites' players) and refuses only the pieces of
  video and audio and whole video files (404), so it still makes no sound and uses almost no data.
- The log records what the TV answered when it refuses a video (message type and error code).

### Changed in 3.8

- **TV check and tester requests:** a Chromecast-style request (Chromecast User-Agent, no Referer/Origin), and for
  the tester's "browser only" check the request headers the page's own player sent for that video (as WebView
  reported them; they stay in memory for the test). Both https only, size- and time-limited.
- The log also notes which frames and video-like addresses a server loaded when it showed no video (without queries).

### Changed in 3.7

- **Log** (`TvLog`): app-private file, at most ~600 lines, excluded from backups, cleared by "Clear data → TV Play's
  log". Links are logged without their `?query`/`#fragment` (where tokens live), also inside error messages. Never
  sent anywhere; you copy or share it yourself.
- **Hidden channel page** (`StreamFinder`): a WebView behind the channel screen with the browser's hardening (no
  file/content access, no mixed content, Safe Browsing, no geolocation, third-party cookies as you set them). Pop-ups
  are refused (`onCreateWindow` returns false), the page can't leave its site on its own (only its server links you
  chose), ad hosts are blocked, and video and audio downloads are stopped as soon as their address is seen (silent,
  almost no data). It's unloaded as soon as it's done, and when you leave the screen.
- **Find channels** reads links from the page you choose (or a DuckDuckGo HTML search for words you type, which sends
  those words to DuckDuckGo). Search redirect links are unwrapped; only http(s) links; nothing is added until you tick it.
- **Open the page** opens the website for browsing only: no following, no automatic sending to the TV, and the page
  isn't muted.

### Changed in 3.6

- **Channels cast by themselves** only to the Chromecast TV you picked for channels (kept with the other Cast
  settings, cleared by "Clear data → Chromecast"), only for a channel you just tapped, once, within two minutes.
- **Starting the video by itself:** TV Play starts a page's video element, or taps the middle of the biggest player
  frame, up to three times. These taps aren't counted as yours, so the pop-up and redirect blockers still apply.
- **Servers:** server buttons are found by their text in the page (at most 12) and clicked by the page's own handler;
  a channel's chosen server is stored with the channel list (cleared with it).
- **Server tester:** downloads each server's playlist and one piece of video (at most 4 MB per server) over https
  only, with the site page's headers, with short timeouts. Nothing is kept. While it runs the TV isn't switched.

### Changed in 3.5

- **Channels** are the saved pages, stored as before in app preferences (excluded from cloud backup, cleared by
  "Clear data → TV Browser lists"). Only http(s) links up to 2,000 characters, names up to 60, at most 50. The
  automatic TV switch only happens for a channel you just picked, only while a page cast is on, only once, and only
  within two minutes; it reuses the open connection to the same TV (ad-host videos are never picked).

### Changed in 3.4

- **Watch on phone fallbacks.** The built-in player now sends the headers the site's page would (Referer and Origin
  of the page the cast came from, the WebView's User-Agent, and the WebView's cookies for the stream's own address
  only). Next comes a browser player: hls.js 1.7.4 (Apache-2.0, shipped unmodified in `assets/player`, never
  downloaded at run time) in a WebView with the same hardening as the YouTube view, loaded with the site's page as
  its base address so the stream sees the site's Origin. It can't navigate anywhere, the stream address is
  JSON-quoted into the page, and `</script` in the library is escaped. Last, "Use the site's player" opens the
  source page in TV Play's browser (ad blocker, Safe Browsing) with sound allowed. None of this sends anything to
  the TV.

### Changed in 3.3

- **Copy and paste links in the page view.** The clipboard is read only when you tap "Paste a link and go"
  (Android shows its own notice). Copied links that look like they carry a key are marked sensitive so the clipboard
  preview hides them (Android 13+). Only http(s) links are offered; opening one goes through the same page loading,
  ad blocker and Safe Browsing as typing it. Disabled while the phone is locked.

### Changed in 3.1

- **Tap the cast's title to reopen its page.** The page address is kept in memory with the cast only (never saved,
  never sent to the TV; the TV still gets only the neutral title "TV Play"). Only http(s) pages open. Reopening sends
  nothing to the TV (tested), keeps the phone's copy muted (YouTube: paused), and never silently replaces another
  page open in TV Play's browser: you choose TV Play or another browser app.

### Changed in 3.0

- **Watch on phone** (`WatchActivity`, not exported). The phone plays the cast's own video address, the same one the
  TV already got, so nothing new is sent to the TV and nothing about the TV is sent anywhere. Only `https://` addresses
  play; DASH and anything else are refused with a message. It never takes audio focus, starts muted, and pauses its
  copy when out of sight, so it doesn't use data in the background. YouTube casts open the same video on
  m.youtube.com in a WebView with the TV Browser's hardening (no file or content access, no mixed content, Safe
  Browsing, no geolocation, no third-party cookies) and navigation limited to youtube.com, google.com and gstatic.com
  over HTTPS. Opening it never sends commands to the TV, and closing it never stops the cast (tested).

### Found and fixed in the 2.9 review

Most serious first.

1. **A device on the Wi-Fi could crash TV Play.** The 1 MB message limit only applied to a running cast. With no
   cast running in TV Play (for example after the app was closed), **Stop Chromecast** (from the main screen, the
   notification, the browser remote or the home-screen shortcut) connects to the last TV and read its answer with
   no limit. A device at the last TV's address could announce a 2 GB message, and TV Play tried to allocate it and
   crashed. Every Cast read now goes through one size-checked reader. Stop also gives up after 6
   seconds, and TV-supplied session ids are JSON-quoted.
2. **A hidden password could be shown in clear.** Text typed while masked stayed in the phone's typing box. When the
   TV page moved to an ordinary field, the box switched back to visible text, showing the password and allowing
   screenshots again. It's now cleared from the phone box (the TV page keeps it) when hiding ends and when you
   leave the screen.
3. **The TV Browser was usable over the lock screen.** It stays on the TV while the phone is locked, so a video keeps
   playing. But the controller, or a mouse or keyboard plugged into DeX, could still use the page, and with it your
   signed-in sites, without unlocking. While the phone is locked the page is now view-only: △ (play/pause), □ (fill
   the TV), volume and media keys still work. The code already refused to show the page over the phone's own lock
   screen for exactly this reason.
4. **Shortcut screens were exported without need.** Any app could open "Fix controller", "Test controller", "TV
   Browser" or "Stop Chromecast", and make TV Play connect to the last TV (which reached problem 1). They're no
   longer exported. Shortcuts, the tile and the notification still work, because Android starts them as TV Play.
5. **A crashing web page took down all of TV Play.** Since Android 8, if a page's renderer crashes, or Android stops it
   to free memory, the whole app is killed unless the app handles it. That ended any cast, game session and black
   screen too. Now only the page closes.
6. **"Update block list" told GitHub the phone model.** Android's default User-Agent names the model and exact build
   ("Dalvik/2.1.0 (Linux; U; Android 14; SM-F946B Build/…)"). It now sends `TVPlay`.
7. **Third-party cookies were forced on.** They're now off by default (Android WebView's own default, and what
   privacy-focused browsers do), with a switch in the TV Browser's **⚙ Page options** for a sign-in or video that
   needs them.
8. **The pop-up blocker visited the ad.** To learn where a pop-up went, TV Play loaded it in a hidden view, so the ad
   network got the visit, your cookies for it, and usually which site you were on. It now learns the address without
   contacting that site; only hops on the page's own site are followed.
9. **Protected-video identifiers went to any frame.** DRM playback gives the asking site an identifier for the
   phone; ad and tracker frames no longer get it.
10. **YouTube could recognise the phone forever.** 2.7 created a random "remote id" once, saved it, and sent it to
    youtube.com on every YouTube cast, so YouTube could link all of them to one phone. It wasn't cleared with your data
    and the Privacy screen didn't mention it. The id is now new each time TV Play starts and never saved; the old saved
    one is deleted (and **Clear data → Last Chromecast TV** removes it too).
11. **Privacy & data left things out.** It now says that searches typed in the TV Browser go to Google, that TV Play
    can see which apps have an icon (for **+ Add app**), and exactly what Controller Guard receives. **Clear data →
    Browsing data** now clears the last page too (it was only in the second, unticked option).
12. Smaller hardening: an oversized blocklist download is refused instead of cut short and used; the pop-up catcher
    has no file or content access and opens no app links; Safe Browsing and "no location" are set explicitly; at most
    64 Chromecast TVs are listed.

### Earlier claims that were wrong

What the 2.8 version of this file (and earlier ones) said, and what the code actually did:

- *"Chromecast messages: size-limited (1 MB)"*: only during a cast; not on the Stop Chromecast path (problem 1).
- *"[Exported shortcut screens] stay exported so home-screen shortcuts keep working on every launcher"*: launchers
  can only start shortcuts through `LauncherApps`, which runs them as TV Play, so exporting was never needed.
- *"Passwords typed … are masked"*: true only until the next ordinary field (problem 2).
- *"Never shown over the phone's lock screen"* (browser): true for the phone, but on the TV it stayed fully usable
  while the phone was locked (problem 3).
- *"Controller Guard … only sees game-controller buttons"*: during a session Android passes every key press through
  it. It ignores all but controller buttons, but it does receive them. The disclosures now say so.
- *"a random remote id created on the phone"* (2.7): random, but saved for good and sent on every YouTube cast
  (problem 10).
- *"They stay exported so home-screen shortcuts keep working on every launcher"* and *"JavaScript and third-party
  cookies … needed by video sites"*: listed as trade-offs; neither was needed (problems 4 and 7).
- Test counts: the 2.8 README said 51 tests and this file said 48. There are now 69.

### Earlier releases

#### Changed in 2.8

- **Find the TV in Google Home** helper (Tools → Cast & Chromecast since 2.9, browser remote, Privacy & data, and once after the first cast,
  including YouTube). It names the TV TV Play casts to and opens Google's Google Home app (or its Play Store page) so
  you can turn off "Let others control your cast media". Nothing is sent anywhere; TV Play can't change that setting
  itself, only Google Home can. Casts TV Play starts are standard Cast sessions, so Google Home lists them like any other.
  "Clear data → Chromecast" also resets the one-time tip. The tip only shows on the phone screen, on a screen that
  stays open (if a page closes after casting, the main screen or browser remote shows it while the cast plays).

#### Changed in 2.7

- **YouTube on the TV** from inside TV Play. What leaves the phone: to the TV, a request to open its YouTube app; to
  youtube.com, the TV's screen id (from its YouTube app), a random remote id (saved for good until 2.9, see problem 10), the name "TV Play",
  and the video ids you choose. No YouTube account or cookies are used for this. The Cast connection is protected as
  in 2.6 (pause, skip and volume undone; if another app takes over, the YouTube video is started again where it was).
  YouTube shows its own casts to other phones signed in to YouTube on the same Wi-Fi; the Google Home setting below
  limits that.

#### Changed in 2.6

- **Chromecast protection from other devices** (on by default, switch in the browser remote): other phones on the same
  Wi-Fi can talk to the TV directly. TV Play now watches its cast and undoes what it didn't ask for: pauses, plays, skips,
  volume and mute changes, another video put into the player, or another app taking over the TV (it restarts the cast
  where it was). It gives up after 6 undos in a minute so it never fights another app forever. While on, pauses from the
  TV's own remote are undone too, so pause with TV Play.
- The page's name is no longer sent to the TV; other phones see "TV Play".
- Limit: the Cast protocol lets any device on the Wi-Fi see that something is casting and, with effort, the video's
  address. To keep other phones out completely: in the Google Home app turn off "Let others control your cast media"
  for the TV, and keep other people's phones off your Wi-Fi or on a guest network.

#### Changed in 2.5

- Ad-blocking lists are updated **only** when you tap **Update block list**; there are no automatic downloads.
  TV Play now makes no network connections on its own.

Earlier (2.2): browser over the phone's lock screen, WebView file access, `data:` navigation, Chromecast to non-local
addresses, blocklist size cap, cloud backups.

### Remaining trade-offs

- **Chromecast identity:** someone already on your Wi-Fi could pretend to be a TV and receive what you cast
  (a video address, which may include a sign-in token for that video; for YouTube, a fake TV can give its own screen
  id and receive the videos you pick). Fully verifying Cast devices needs
  Google's device-authentication challenge (`urn:x-cast:com.google.cast.tp.deviceauth`), checked against Google's Cast
  root certificates, which TV Play doesn't implement yet. It's the main thing left to do for NETWORK-1, and needs testing on real
  Chromecast hardware.
- **Chromecast is shared by design:** any device on the same Wi-Fi can see a cast and send commands to the TV.
  TV Play undoes those commands (see 2.6 below) but can't stop them from being sent; turning off "Let others control
  your cast media" in Google Home and keeping other phones off your Wi-Fi (or on a guest network) can.
- **JavaScript** in the TV Browser, needed by video sites.
- **Third-party cookies, when you turn them on** for a site that needs them: they stay on for all sites until you
  turn them off again.
- **Password fields inside another site's frame** (for example an embedded sign-in box) can't be detected from the page;
  use **Hide typing** for those.
- **Android 11 support** (below).

### Decisions and recommendations

- **Android 11 support is kept** (minimum API 30), so older phones can still use TV Play. Android 11 no longer gets
  system security patches, so on those phones keeping the phone's own software as up to date as possible matters more
  than anything an app can do.
- If you publish APKs (for example as GitHub Releases), sign them with a key kept offline and publish the certificate's SHA-256 next to them so users can verify them
  (`apksigner verify --print-certs TVPlay.apk`).

### How to check

- `tests/run-tests.sh` runs every test. `SecurityTest` covers each fix above plus the earlier ones: password
  masking, clear data, network policy, lock-screen notification, untrusted input limits, no automatic list updates.
  `ChromecastTest` has the Chromecast security tests (local-network only, protection from other devices, no endless
  fights) and `YouTubeTest` checks that only valid video ids are sent, against a fake TV and a fake YouTube service.
