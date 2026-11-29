# Security

## Reporting a problem

Please use GitHub's **private vulnerability reporting** (Security tab → "Report a vulnerability") instead of
a public issue for anything that could put users at risk.

## Review against OWASP MASVS v2.1 (TV Play 2.6)

TV Play was reviewed against all 24 controls of the
[OWASP Mobile Application Security Verification Standard (MASVS) v2.1](https://mas.owasp.org/MASVS/), the
standard Google's [MASA](https://appdefensealliance.dev/masa) assessment is built on, plus the security
behaviour changes for apps targeting Android 15 and 16. This is a self-review (source code, the built APK's
manifest and automated tests), **not** an independent MASA certification.

**2.6 was a fresh review.** Every claim the 2.4 and 2.5 reviews made was checked against the code again, not
taken on trust. Several were wrong: see [Earlier claims that were wrong](#earlier-claims-that-were-wrong). Each fix
below has a regression test in `SecurityTest`. Ten of the fixes (problems 1–5 and 7–9, clearing the last page, and
explicit Safe Browsing) were also run as behaviour-only checks against the unchanged 2.5 code: every one fails
there and passes on 2.6.

**What TV Play is, for scoping:** a free, open-source app with no accounts, no server of its own and no
third-party code libraries. It shows web pages and apps on a TV, sends videos to Chromecast TVs on the local
network, and downloads public ad-blocking lists from GitHub.

Result key: ✅ meets the control · ➖ not applicable · ⚠️ meets it with a documented trade-off

| Control | Result | How TV Play meets it |
| --- | :---: | --- |
| **STORAGE-1** Stores sensitive data securely | ✅ | No credentials or personal data of its own. Settings live in app-private storage (`MODE_PRIVATE`). Website logins are the WebView's own cookie store. |
| **STORAGE-2** Prevents leakage of sensitive data | ✅ | No logging. No cloud backup (Android 11 rules + Android 12+ extraction rules). No external storage. Passwords typed for a TV page are masked, never learned by the keyboard, and the screen is blocked from screenshots and the recent-apps preview while they're shown. What was typed while hidden is cleared from the phone's box when hiding ends and when you leave the screen, never shown in clear. Notifications have a lock-screen version without page or video names. Web pages can't read the phone's files. |
| **CRYPTO-1** Strong, current cryptography | ➖ | No custom cryptography. Network encryption is the platform's TLS. |
| **CRYPTO-2** Key management | ➖ | No keys in the app. Signing keys are kept out of the repository; `build.sh` creates a 3072-bit RSA key with a random password (or uses yours) and signs with APK Signature Scheme v3 (no old v1/JAR signature; check with `apksigner verify --verbose`). |
| **AUTH-1/2/3** Authentication | ➖ | No accounts, logins or local lock. Website logins are handled by the sites themselves. TV Play relies on the phone's lock: while it's locked, a page on the TV keeps playing but can't be used. |
| **NETWORK-1** Secures all network traffic | ⚠️ | `network_security_config.xml`: encrypted traffic only (the TV Browser follows it too) and only the system's trusted certificates, so certificates installed by a user or a device-management profile aren't trusted. HTTPS pages can't load plain-HTTP parts. **Trade-off:** Chromecast's protocol uses device certificates no public authority signs, so the Cast connection can't verify the TV's identity (same as other open-source Cast senders). Mitigation: TV Play only connects to local-network addresses, and only sends the video address. |
| **NETWORK-2** Identity pinning for the developer's own endpoints | ➖ | There are none. The only fixed endpoint is the public blocklists on GitHub over HTTPS, downloaded only when you tap **Update block list**, and validated (size, entry count, atomic replace). |
| **PLATFORM-1** Uses IPC securely | ✅ | Only the launcher screen is exported. Home-screen shortcuts, the Quick Settings tile and the notification buttons start their screens as TV Play itself (launchers can only start shortcuts through Android's `LauncherApps`), so those screens aren't exported. The accessibility service and tile need system-only permissions. All `PendingIntent`s are immutable and explicit. No content providers or broadcast receivers. Game files are only shared with an emulator (read-only grant) when you picked them yourself. |
| **PLATFORM-2** Uses WebViews securely | ⚠️ | No JavaScript bridge. File and content access off. Safe Browsing on, set explicitly. Bad certificates refused (default). Camera, microphone and location refused; protected-video (DRM) playback allowed, but not for ad and tracker frames. Downloads blocked. Only `http`/`https`/`about` navigation (no `intent:`, `market:` or `data:`). Third-party cookies off unless you turn them on. A crashed page renderer closes just that page, not the app. Never shown over the phone's lock screen; on the TV it is view-only while the phone is locked. Text typed from the phone is passed to pages as an escaped string. **Trade-off:** JavaScript is on, because video sites need it. |
| **PLATFORM-3** Uses the UI securely | ✅ | Password masking and screenshot blocking as above. On Android 12+, other apps' windows (a fake keyboard, say) are hidden while a password is typed, and Android blocks touches through untrusted overlays system-wide. Clear explanation before the accessibility setting is opened. |
| **CODE-1** Requires an up-to-date platform | ⚠️ | Targets Android 16 (API 36), so newer phones get all of its protections. **Android 11 (API 30) stays supported on purpose** so older phones can still use TV Play, even though Android 11 no longer gets security updates. TV Play's own protections (above) work the same on every supported version, except that hiding other apps' windows needs Android 12. |
| **CODE-2** Enforces app updates | ➖ | Open source with no server to enforce updates. New versions come as source on GitHub; build and install the new APK over the old one (same signing key). |
| **CODE-3** No components with known vulnerabilities | ✅ | No third-party code libraries (plain Java and the Android SDK only). Test-only libraries (Robolectric, JUnit) never ship in the APK. Bundled data: two blocklists (see THIRD_PARTY_NOTICES.md). |
| **CODE-4** Validates and sanitizes untrusted input | ✅ | Chromecast: every message on every connection is size-limited (1 MB) and parsed as JSON only; what a TV sends back (its session id) is JSON-quoted, never pasted into messages; **Stop Chromecast** gives up on a TV after 6 seconds; at most 64 TVs are listed; only literal local addresses are contacted. Blocklists: HTTPS, 40 MB (a bigger download is refused) / 2 million entries max, sanity-checked, atomic replace. Emulator game list (from another app): max 500 entries, only `content:`/`file:` locations, length-limited. Typed text into pages: JSON-escaped. |
| **RESILIENCE-1…4** Root/tamper/analysis defenses | ➖ | Open-source app with no secrets, payments or server to protect. MASVS treats these as defense-in-depth for high-value apps. |
| **PRIVACY-1** Minimizes access to sensitive data | ✅ | No location, contacts, camera, microphone, storage or phone permissions. Third-party cookies off by default. The accessibility service only acts on game-controller buttons during a TV session and only looks at which app is in front, never screen text. App list visibility (launcher apps) is only used for the "Add app" picker. |
| **PRIVACY-2** Prevents identification of the user | ✅ | No device or advertising IDs, no analytics, no accounts, nothing sent to the developer. The blocklist download sends a generic User-Agent, not the phone's model and Android build. Blocked pop-ups are learned from their address without ever contacting the ad site. Protected-video identifiers aren't given to ad and tracker frames. No background network activity: the app only goes online when you use a feature. |
| **PRIVACY-3** Transparent about data use | ✅ | In-app **Tools → Privacy & data** says what's kept and where data goes (including that searches typed in the TV Browser go to Google, and that TV Play can see which apps have an icon); README "Permissions and privacy"; accessibility disclosure before setup, which says that Android passes key presses through the service during a game. |
| **PRIVACY-4** User control over their data | ✅ | **Privacy & data → Clear data**: browsing data (cookies and logins, site storage, cache, history including the last page), TV Browser lists, last Chromecast TV. Also in the browser remote. |

### Android 15/16 platform checks

- Targets API 36: Android 16's safer-intent and intent-redirection protections apply. No intent from another app is
  ever re-launched (the screen that launches stored intents isn't exported).
- Foreground service declares its type (`specialUse`) with a reason; notification permission is requested.
- Built APK, checked with `aapt2 dump` and `apksigner verify --verbose`: only the launcher screen exported, not
  debuggable, not test-only, cleartext off, backups off, v3 signature.

### Found and fixed in the 2.6 review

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
   privacy-focused browsers do), with **🍪 Third-party cookies** in the browser remote for a sign-in or video that
   needs them.
8. **The pop-up blocker visited the ad.** To learn where a pop-up went, TV Play loaded it in a hidden view, so the ad
   network got the visit, your cookies for it, and usually which site you were on. It now learns the address without
   contacting that site; only hops on the page's own site are followed.
9. **Protected-video identifiers went to any frame.** DRM playback gives the asking site an identifier for the
   phone; ad and tracker frames no longer get it.
10. **Privacy & data left things out.** It now says that searches typed in the TV Browser go to Google, that TV Play
    can see which apps have an icon (for **+ Add app**), and exactly what Controller Guard receives. **Clear data →
    Browsing data** now clears the last page too (it was only in the second, unticked option).
11. Smaller hardening: an oversized blocklist download is refused instead of cut short and used; the pop-up catcher
    has no file or content access and opens no app links; Safe Browsing and "no location" are set explicitly; at most
    64 Chromecast TVs are listed.

### Earlier claims that were wrong

What the 2.5 version of this file said, and what the code actually did:

- *"Chromecast messages: size-limited (1 MB)"*: only during a cast; not on the Stop Chromecast path (problem 1).
- *"[Exported shortcut screens] stay exported so home-screen shortcuts keep working on every launcher"*: launchers
  can only start shortcuts through `LauncherApps`, which runs them as TV Play, so exporting was never needed.
- *"Passwords typed … are masked"*: true only until the next ordinary field (problem 2).
- *"Never shown over the phone's lock screen"* (browser): true for the phone, but on the TV it stayed fully usable
  while the phone was locked (problem 3).
- *"Controller Guard … only sees game-controller buttons"*: during a session Android passes every key press through
  it. It ignores all but controller buttons, but it does receive them. The disclosures now say so.

### Remaining trade-offs

- **Chromecast identity:** someone already on your Wi-Fi could pretend to be a TV and receive what you cast
  (a video address, which may include a sign-in token for that video). Fully verifying Cast devices needs
  Google's device-authentication challenge (`urn:x-cast:com.google.cast.tp.deviceauth`), checked against Google's Cast
  root certificates, which TV Play doesn't implement yet. It's the main thing left to do for NETWORK-1, and needs testing on real
  Chromecast hardware.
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
  `ChromecastTest` has the earlier Chromecast security tests.
