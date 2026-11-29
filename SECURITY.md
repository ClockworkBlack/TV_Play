# Security

## Reporting a problem

Please use GitHub's **private vulnerability reporting** (Security tab → "Report a vulnerability") instead of
a public issue for anything that could put users at risk.

## Review against OWASP MASVS v2.1 (TV Play 2.8)

TV Play was reviewed against all 24 controls of the
[OWASP Mobile Application Security Verification Standard (MASVS) v2.1](https://mas.owasp.org/MASVS/), the
standard Google's [MASA](https://appdefensealliance.dev/masa) assessment is built on, plus the security
behaviour changes for apps targeting Android 15 and 16. This is a self-review (source code, built APK, Android lint,
and automated tests), **not** an independent MASA certification.

**What TV Play is, for scoping:** a free, open-source app with no accounts, no server of its own and no
third-party code libraries. It shows web pages and apps on a TV, sends videos to Chromecast TVs on the local
network, and downloads public ad-blocking lists from GitHub.

Result key: ✅ meets the control · ➖ not applicable · ⚠️ meets it with a documented trade-off

| Control | Result | How TV Play meets it |
| --- | :---: | --- |
| **STORAGE-1** Stores sensitive data securely | ✅ | No credentials or personal data of its own. Settings live in app-private storage (`MODE_PRIVATE`). Website logins are the WebView's own cookie store. |
| **STORAGE-2** Prevents leakage of sensitive data | ✅ | No logging. No cloud backup (Android 11 rules + Android 12+ extraction rules). No external storage. Passwords typed for a TV page are masked, never learned by the keyboard, and the screen is blocked from screenshots and the recent-apps preview while they're shown. Notifications have a lock-screen version without page or video names. Web pages can't read the phone's files. |
| **CRYPTO-1** Strong, current cryptography | ➖ | No custom cryptography. Network encryption is the platform's TLS. |
| **CRYPTO-2** Key management | ➖ | No keys in the app. Signing keys are kept out of the repository; `build.sh` creates a 3072-bit RSA key with a random password (or uses yours) and signs with APK Signature Scheme v3. |
| **AUTH-1/2/3** Authentication | ➖ | No accounts, logins or local lock. Website logins are handled by the sites themselves. |
| **NETWORK-1** Secures all network traffic | ⚠️ | `network_security_config.xml`: encrypted traffic only (the TV Browser follows it too) and only the system's trusted certificates, so certificates installed by a user or a device-management profile aren't trusted. HTTPS pages can't load plain-HTTP parts. **Trade-off:** Chromecast's protocol uses device certificates no public authority signs, so the Cast connection can't verify the TV's identity (same as other open-source Cast senders). Mitigation: TV Play only connects to local-network addresses, and only sends the video address under the neutral name "TV Play". Casts are protected from other devices on the Wi-Fi (see "Changed in 2.6"). |
| **NETWORK-2** Identity pinning for the developer's own endpoints | ➖ | There are none. Fixed third-party endpoints, all HTTPS with system certificates: the public blocklists on GitHub (only when you tap **Update block list**; validated for size, entry count, atomic replace) and YouTube's TV-remote ("Lounge") service on youtube.com (only when you play a YouTube video on the TV; answers size-limited, no redirects followed). |
| **PLATFORM-1** Uses IPC securely | ✅ | Only the launcher screen and home-screen shortcut / Quick Settings targets are exported, and none of them read data from the calling app. The accessibility service and tile need system-only permissions. The web page, background service and internal screens aren't exported. All `PendingIntent`s are immutable and explicit. No content providers or broadcast receivers. Game files are only shared with an emulator (read-only grant) when you picked them yourself. |
| **PLATFORM-2** Uses WebViews securely | ⚠️ | No JavaScript bridge. File and content access off. Safe Browsing on (default). Bad certificates refused (default). Camera, microphone and location requests denied; only protected-video (DRM) playback allowed. Downloads blocked. Only `http`/`https`/`about` navigation (no `intent:`, `market:` or `data:`). Never shown over the phone's lock screen. Text typed from the phone is passed to pages as an escaped string. **Trade-off:** JavaScript and third-party cookies are on, because video sites need them. |
| **PLATFORM-3** Uses the UI securely | ✅ | Password masking and screenshot blocking as above. Android 12+ blocks touches through untrusted overlays system-wide. Clear explanation before the accessibility setting is opened. |
| **CODE-1** Requires an up-to-date platform | ⚠️ | Targets Android 16 (API 36), so newer phones get all of its protections. **Android 11 (API 30) stays supported on purpose** so older phones can still use TV Play, even though Android 11 no longer gets security updates. TV Play's own protections (above) work the same on every supported version. |
| **CODE-2** Enforces app updates | ➖ | Open source with no server to enforce updates. New versions come as source on GitHub; build and install the new APK over the old one (same signing key). |
| **CODE-3** No components with known vulnerabilities | ✅ | No third-party code libraries (plain Java and the Android SDK only). Test-only libraries (Robolectric, JUnit) never ship in the APK. Bundled data: two blocklists (see THIRD_PARTY_NOTICES.md). |
| **CODE-4** Validates and sanitizes untrusted input | ✅ | Chromecast messages: size-limited (1 MB), parsed as JSON only. Devices on the network: literal local addresses only. Blocklists: HTTPS, 40 MB / 2 million entries max, sanity-checked. Emulator game list (from another app): max 500 entries, only `content:`/`file:` locations, length-limited. Typed text into pages: JSON-escaped. YouTube: only 11-character video ids from youtube.com / youtu.be links are sent; the TV's screen id and YouTube's answers are length-limited (512 KB) and parsed as JSON only. |
| **RESILIENCE-1…4** Root/tamper/analysis defenses | ➖ | Open-source app with no secrets, payments or server to protect. MASVS treats these as defense-in-depth for high-value apps. |
| **PRIVACY-1** Minimizes access to sensitive data | ✅ | No location, contacts, camera, microphone, storage or phone permissions. The accessibility service only acts on game-controller buttons during a TV session and only looks at which app is in front, never screen text. App list visibility (launcher apps) is only used for the "Add app" picker. |
| **PRIVACY-2** Prevents identification of the user | ✅ | No device or advertising IDs, no analytics, no accounts, nothing sent to the developer. No background network activity: the app only goes online when you use a feature. |
| **PRIVACY-3** Transparent about data use | ✅ | In-app **Tools → Privacy & data** says what's kept and what's sent; README "Permissions and privacy"; accessibility disclosure before setup. |
| **PRIVACY-4** User control over their data | ✅ | **Privacy & data → Clear data**: browsing data (cookies and logins, site storage, cache, history), TV Browser lists, last Chromecast TV. Also in the browser remote. |

### Android 15/16 platform checks

- Targets API 36: Android 16's safer-intent and intent-redirection protections apply. No intent from another app is
  ever re-launched (the screen that launches stored intents isn't exported).
- Foreground service declares its type (`specialUse`) with a reason; notification permission is requested.
- Built APK: not debuggable, not test-only, cleartext off, backups off, v3 signature.

### Fixed in the 2.4 review

1. Passwords typed in the browser remote were shown in clear and could be learned by the keyboard → masked
   automatically when the TV page's focused field is a password (plus a manual "Hide typing"), incognito keyboard,
   screenshots blocked meanwhile.
2. No way to clear browsing data → **Privacy & data** screen with **Clear data**.
3. Network policy only implied by defaults → explicit `network_security_config.xml` (no cleartext, system CAs only);
   mixed content never allowed.
4. Notification could show page / video names on a lock screen set to hide sensitive content → public version.
5. Emulator game list wasn't bounded → limits on count, location type and length.
6. APKs carried an unnecessary old-style v1 (JAR) signature → modern v3 signature only (Android 11+ never uses v1).

### Changed in 2.8

- **Find the TV in Google Home** helper (Tools, browser remote, Privacy & data, and once after the first cast,
  including YouTube). It names the TV TV Play casts to and opens Google's Google Home app (or its Play Store page) so
  you can turn off "Let others control your cast media". Nothing is sent anywhere; TV Play can't change that setting
  itself, only Google Home can. Casts TV Play starts are standard Cast sessions, so Google Home lists them like any other.
  "Clear data → Chromecast" also resets the one-time tip. The tip only shows on the phone screen, on a screen that
  stays open (if a page closes after casting, the main screen or browser remote shows it while the cast plays).

### Changed in 2.7

- **YouTube on the TV** from inside TV Play. What leaves the phone: to the TV, a request to open its YouTube app; to
  youtube.com, the TV's screen id (from its YouTube app), a random remote id created on the phone, the name "TV Play",
  and the video ids you choose. No YouTube account or cookies are used for this. The Cast connection is protected as
  in 2.6 (pause, skip and volume undone; if another app takes over, the YouTube video is started again where it was).
  YouTube shows its own casts to other phones signed in to YouTube on the same Wi-Fi; the Google Home setting below
  limits that.

### Changed in 2.6

- **Chromecast protection from other devices** (on by default, switch in the browser remote): other phones on the same
  Wi-Fi can talk to the TV directly. TV Play now watches its cast and undoes what it didn't ask for: pauses, plays, skips,
  volume and mute changes, another video put into the player, or another app taking over the TV (it restarts the cast
  where it was). It gives up after 6 undos in a minute so it never fights another app forever. While on, pauses from the
  TV's own remote are undone too, so pause with TV Play.
- The page's name is no longer sent to the TV; other phones see "TV Play".
- Limit: the Cast protocol lets any device on the Wi-Fi see that something is casting and, with effort, the video's
  address. To keep other phones out completely: in the Google Home app turn off "Let others control your cast media"
  for the TV, and keep other people's phones off your Wi-Fi or on a guest network.

### Changed in 2.5

- Ad-blocking lists are updated **only** when you tap **Update block list**; there are no automatic downloads.
  TV Play now makes no network connections on its own.

Earlier (2.2): browser over the phone's lock screen, WebView file access, `data:` navigation, Chromecast to non-local
addresses, blocklist size cap, cloud backups.

### Remaining trade-offs

- **Chromecast identity:** someone already on your Wi-Fi could pretend to be a TV and receive what you cast
  (a video address, which may include a sign-in token for that video). Fully verifying Cast devices needs
  Google's device-authentication chain, which TV Play doesn't implement.
- **Chromecast is shared by design:** any device on the same Wi-Fi can see a cast and send commands to the TV.
  TV Play undoes those commands (see 2.6) but can't stop them from being sent; the Google Home setting and network
  separation above can.
- **Exported shortcut screens:** another app could open "Fix controller", "Test controller", "TV Browser" or
  "Stop Chromecast" (the home-screen shortcuts). None of them accept data, so the most it could do is bring the game back to the front or stop a cast.
  They stay exported so home-screen shortcuts keep working on every launcher.
- **JavaScript and third-party cookies** in the TV Browser, needed by video sites.
- **Password fields inside another site's frame** (for example an embedded sign-in box) can't be detected from the page;
  use **Hide typing** for those.

### Decisions and recommendations

- **Android 11 support is kept** (minimum API 30), so older phones can still use TV Play. Android 11 no longer gets
  system security patches, so on those phones keeping the phone's own software as up to date as possible matters more
  than anything an app can do.
- If you publish APKs (for example as GitHub Releases), sign them with a key kept offline and publish the certificate's SHA-256 next to them so users can verify them
  (`apksigner verify --print-certs TVPlay.apk`).

### How to check

- `tests/run-tests.sh` runs 48 tests, including `SecurityTest` (password masking, clear data, network policy,
  lock-screen notification, untrusted input limits, no automatic list updates) and the Chromecast security tests in
  `ChromecastTest` (local-network only, protection from other devices against a fake TV, no endless fights) and
  `YouTubeTest` (only valid video ids accepted, full flow against a fake TV and a fake YouTube service).
- Android lint with its security checks reports no errors.
