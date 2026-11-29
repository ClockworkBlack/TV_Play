# Security

## Reporting a problem

Please use GitHub's **private vulnerability reporting** (Security tab → "Report a vulnerability") instead of
a public issue for anything that could put users at risk.

## Audit summary (version 2.3)

A review of the whole app before it was published. Fixed items are marked ✅; the rest are deliberate trade-offs.

### Secrets and personal data
- ✅ No signing keys, passwords, tokens, accounts or personal details in the repo. `build.sh` creates a key
  with a random password in a git-ignored folder, or uses one you provide through environment variables.
  Passwords are passed to the signer through the environment, not the command line.
- ✅ Settings (saved pages, learned ad sites, last Chromecast TV address) are excluded from cloud backup.
- No analytics, ads, crash reporting or third-party SDKs. The app is plain Java with no libraries.

### Web browser (TV Browser)
- ✅ The browser never shows over the **phone's** lock screen. It only does so on the TV, so the TV keeps
  playing while the phone is locked without letting anyone use the browser on a locked phone.
- ✅ Pages can't read the phone's files (`file://` and `content://` access off).
- ✅ Only `http`, `https` and `about` links are followed. App links (`intent:`, `market:`…) and `data:` pages are refused.
- No JavaScript bridge (`addJavascriptInterface`) is exposed to pages. Bad HTTPS certificates are refused
  (WebView default). Camera and microphone requests are denied. Only protected-video (DRM) playback is allowed.
  Downloads are blocked. JavaScript alerts and prompts are answered automatically so pages can't hang the TV.
- Trade-off: mixed content is in "compatibility" mode and third-party cookies are on, because many video
  players embed from other sites. Google Safe Browsing (WebView default) stays on.

### Chromecast
- The Cast protocol uses device certificates that no public authority signs, so TV Play (like other
  open-source Cast senders) accepts the TV's certificate without checking it. Someone else on your Wi-Fi
  could pretend to be a TV and see the video address you cast (which may include a sign-in token for that video).
- ✅ To limit that, TV Play only connects to private/local network addresses (192.168.x, 10.x, 172.16–31.x,
  link-local, IPv6 unique-local). A fake announcement pointing at an internet address is refused.
- Messages from the TV are size-limited (1 MB) and parsed as JSON only. "Stop Chromecast" only stops TV Play's
  own video player on the TV, never another app.

### Accessibility service (Controller Guard, optional)
- Off until you turn it on. Its key filter is only active during a TV game session, and it only looks at
  game-controller buttons (keyboard and on-screen typing are never seen). It checks which app is in front
  (package names only) and never reads text on screen. It stores nothing and sends nothing anywhere.

### App components
- Screens other apps can open: the main screen plus the targets of the home-screen shortcuts and Quick Settings tile
  (Fix controller, Controller test, Browser remote, Stop Chromecast). None of them read data from the opening app.
  The most another app could do is bring the game back to the front or stop a cast.
- The web page screen, background service and internal screens can't be opened by other apps.
  The accessibility service and tile require system-only permissions.
- All notification actions use immutable `PendingIntent`s.

### Ad blocker updates
- ✅ Downloads use HTTPS from fixed GitHub URLs, are capped at 40 MB and 2 million entries, must look like a
  real list (10,000+ entries), and replace the old list only once fully downloaded. A bad list can at worst
  block too much. Big sites on a built-in safelist are never blocked.

### Lint
- Android lint: 0 errors. Security checks (TrustAllX509TrustManager is intentional and documented above;
  exported components, PendingIntent mutability, JavaScript interfaces, backups, world-readable files): no other findings.
