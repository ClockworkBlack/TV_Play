# TV Play

**Download:** [TV-Play-4.20.apk](https://github.com/ClockworkBlack/TV_Play/raw/main/download/TV-Play-4.20.apk) (Android 11+). Checksums in [download/](download/README.md).

An Android helper for playing games and showing apps or web pages on a TV from a Samsung Galaxy phone
(built and tested around the Galaxy Z Fold series and Samsung DeX), with a PS5 DualSense controller.

It fixes the everyday annoyances of phone-to-TV gaming:

- **Controller stops working on the TV game in DeX.** TV Play sends the controller back to the game: an optional
  accessibility service ("Controller Guard") does it automatically; a Quick Settings tile, a home-screen shortcut
  and a double-tap on the black phone screen during games do it by hand.
- **Sound plays on the phone or a wired controller instead of the TV.** Checks where game sound goes, plays a test
  chime on the TV, and walks you through fixing it.
- **Picture doesn't fill the TV.** Tells DeX (the TV gets its own screen) apart from Screen mirroring, picks the TV's
  best resolution and refresh rate, and turns on the TV's low-lag game mode (ALLM) during games when the TV offers it.
  **Smooth first:** the sharpest resolution the TV offers at 60 Hz; if a hub only carries 4K at 30 Hz, TV Play uses
  1080p 60 Hz and says why. **Films without judder:** in the TV Browser, TV Play measures the video's frame rate and
  switches the TV to a matching rate (24 Hz for films, 50 Hz for 25/50 fps TV) when the TV offers it, then back when the
  video stops (Tools → Settings to turn off). **Best settings for this TV** (main screen → TV → Details, and Picture
  check) lists what TV Play does by itself and what to set in the TV's menu.
- **Games and any app full screen on the TV**, while the phone stays free for other things. Game files open straight
  into the game in ARMSX2, NetherSX2 (AetherSX2) and PPSSPP. Other emulators and game-streaming apps (RetroArch, Dolphin,
  DuckStation, Lemuroid, Moonlight, Steam Link, PS Remote Play, Xbox Game Pass, GeForce NOW) are offered when installed,
  and **+ Add app** puts any other app on the list.
- **TV Browser:** a web page on the TV with a phone remote (touchpad, typing, controller support), ad and pop-up
  blocking that learns, and saved pages. **🔗 Copy link** copies the page you're on (hold it to share); **📋 Paste link**
  opens a link you copied.
- **Smart TVs without Chromecast** (a 2015 Samsung, and most Samsung, LG, Sony, Panasonic, Philips… since about 2010):
  main screen → **📡 Connect & cast to a TV** → **🔗 Connect a smart TV or Chromecast**. TV Play finds the TV on the Wi-Fi;
  if the router keeps them apart, **TV not listed?** connects by the TV's IP address. The first time, choose **Allow** if the
  TV asks. Then page videos and channels play on it with the usual remote (pause, skip, volume, stop, switch server).
  These TVs can't open websites' https streams, so the video always goes through your phone, which joins the stream's pieces
  into one plain video (nothing is re-encoded): keep the phone on the Wi-Fi. **YouTube** opens in the TV's own YouTube app
  when the TV allows that (DIAL). What these TVs can't do: DASH streams, streams that send their sound separately, and
  copy-protected ones; live streams can't be skipped in. Games and whole apps need Wireless DeX or the cable, as before.
- **Chromecast:** sends the video a web page is playing to a TV with Chromecast built in; the TV streams it itself and
  the phone is free. Stop it from the main screen, the notification, the browser remote or a home-screen shortcut.
  **Switching is one tap:** after you cast, the page stays open on the phone (muted). Pick another server or video
  on it and the blue bar says **Switch <TV> to this video**; tap it and the same TV plays the new one (no TV chooser).
  **☰ videos** lists everything the page loaded, newest first, with the one on the TV marked, plus **Send to a
  different TV**. The browser remote has **🎞 Switch video** and **📺 Switch TV** (also for YouTube casts). Back closes
  the page; the TV keeps playing.
  **Protected from other devices** (on by default): if another phone on the Wi-Fi pauses, skips, stops, replaces or
  changes the volume of your cast, TV Play undoes it, and other phones only see the name "TV Play".
  **Google Home:** every cast TV Play starts (page videos and YouTube) is an ordinary Cast session, so the TV and what
  it's playing show in Google's Google Home app like any other cast. **Find the TV in Google Home** (Tools → Connect & cast to a TV,
  the browser remote and Privacy & data, and once after your first cast) names the exact TV, opens Google Home and shows how to
  turn off "Let others control your cast media" for it.
- **Main-screen Tools**, grouped: **🌐 Open the browser (web & YouTube)** is the one tile that opens the TV Browser;
  **📡 Connect & cast to a TV** has connecting a smart TV, Wireless DeX, Stop and Google Home (the last two once you've cast);
  **⚙ Settings** has the on/off switches (full-screen games, black phone screen, keep running in background, auto
  best picture), with the same defaults as before. In the TV Browser, **🛡 Ad blocker** and **⚙ Page options** (desktop
  site, third-party cookies, Open in Chrome) hold the less-used controls.
- **YouTube on the TV without the YouTube app:** browse or search YouTube inside TV Play on the phone, then tap
  **Play on TV** or **Add to TV queue** on any video; the page stays open for the next pick. The TV's own YouTube app
  plays it (Chromecast TVs), and the remote's pause, skip, volume, stop and protection work as for other casts.
  Pasting a YouTube link and tapping Chromecast works too. (Uses YouTube's TV-remote service, which isn't a public
  API; if YouTube changes it, TV Play says so.)
- **Watch on phone:** while something plays on the Chromecast TV, tap **📱 Watch on this phone too** (main screen,
  browser remote or notification) to see it on the phone as well, for example to check in from another room. It
  starts muted, stays within a few seconds of the TV, pauses and switches video with it, and shrinks to a small
  picture-in-picture window when you leave. The phone streams its own copy (so it uses data and battery while open);
  the TV keeps playing whatever you do, and closing it never stops the TV. Works for page videos and YouTube casts.
  Streams are asked for the way the site's own page asks (its address as Referer, the browser's identity and cookies).
  If the phone's built-in player still can't play one, a browser player (hls.js) running as part of the site's page
  tries next; if that can't either (or for DASH), **🌐 Use the site's player** opens the page the video came from, so
  its own player plays it here. (A Chromecast can't send its picture back to the phone, so the phone always streams
  its own copy.)
- **Show on TV without a TV screen** (a TV with only Chromecast): the page opens on the phone with the blue
  Chromecast bar, so its video goes to the TV in one more tap. Wireless DeX help is one tap away.
- **Channels:** save the links you watch as numbered channels (＋ Add channel, with 📋 Paste link) and switch with
  one tap from the browser remote or the 📺 button on the page. Without a TV screen the channel opens on the phone
  straight away; while casting, the TV switches to the channel's video by itself once the page plays it (same
  connection). Hold a channel to rename, reorder, copy or remove it. Up to 50.
  **Channels play on** (under the Channels heading): a Chromecast TV you pick, the TV screen (cable, Wireless DeX or
  Miracast), or ask each time. With a Chromecast TV (or while casting), tapping a channel changes the TV's channel
  directly: a hidden page opens the site out of sight (on the channel's server), starts its video and sends the
  video to the TV; the website never takes over the phone. Hold a channel for **Start on server…** (from the
  servers found on its page), **Test this channel's servers** (the best can become its server, or play now), and
  **Open its page on the phone**. **🔍 Find channels on a website** reads a site (or searches words such as team
  names) and lists the links that look like games or streams; tick the ones to add. Each channel tile has
  **🛰 Server** and **⚡ Test** buttons that work without playing the channel.
  Before a video goes to the TV, TV Play checks the server lets a TV in; if it doesn't, or the TV then reports it
  can't play the stream, the next server is tried by itself, and the one that works becomes the channel's server. While casting, **🛰 Switch server** in the remote
  lists the stream page's servers (found out of sight) to switch or test, even with the page closed.
- **Servers:** on pages with server buttons ("Server 1", "Mirror 2"…), **🛰** switches server with one tap and the
  TV follows. **⚡ Test which server is best now** tries each server (muted; the TV keeps playing; up to 8 s each,
  measured in the background while the next one loads). Each server is checked the way the TV asks for video
  (📺 plays on the TV) and, if refused, the way the page's player did (⚠ browser only). It ranks them by
  whether they keep up with the stream's quality and how fast they start; **Use** picks one. **📌** makes a channel
  always start on a server, for when the usual one goes down.
- **What a server test measures** (each server, the way the TV's player would load it): whether the TV may fetch it
  (no page Referer; the CORS permission its player needs; an encryption key it can reach), the picture (resolution,
  frame rate, codecs, bitrate, quality levels) and the piece format, and steadiness: several recent pieces timed
  (slowest / average / fastest speed, how much faster than real time), the live playlist checked to keep moving, and a
  second look later. Ranked: plays on the TV → keeps up → steadiness (weighed a little above picture quality) → picture
  quality → quick start, plus
  what your TV actually did with that stream server before. Every server's score is shown in the results, and every
  figure goes to the log. **Use** only saves the server for the
  channel; nothing starts playing. **⚡ Test channels' servers…** tests several channels (or all) one after another,
  then **Use best for all**.
- **Silent while testing:** the hidden page never loads audio or video: pieces are refused by their address and, when
  the address doesn't say, by their content (which also finds playlists hidden behind addresses like `/m/<token>`,
  or dressed up as a script or picture under a video-like path, like `/live/<game>/1234.js`). A check the server
  refuses because no page was named (no Referer) is asked once more as from the player's frame.
- **The same answer when you test again:** a test times only a handful of pieces per server, so one hiccup could
  swing a server by hundreds of points and change the pick from one test to the next. So: (1) each server is judged
  with its tests of the last 30 minutes too (the newest counts most), so testing again adds to what's known;
  (2) nothing is all-or-nothing on one piece: the "steady" bonus shrinks with the share of troubled pieces (failed,
  slower than 1.5× what the stream needs, or longer to get than to play) instead of vanishing at the first;
  (3) picture quality from a bitrate is one smooth scale, so 1.4 and 1.6 Mbps are the same picture; (4) servers
  within 30 points of each other are a tie, and the one picked before stays; (5) a server that couldn't keep up has
  to keep up twice in a row; (6) a server whose answer to the TV's player (CORS) changes between tests is marked
  "may not always play". And a playlist of the server before (its master, a quality level) still reloading after a
  switch is never taken for the next server's video.
- **Too slow is too slow:** a server whose pieces take longer to get than to play (waiting for the first byte
  included, and still so without its single slowest piece, or with two pieces or more late) would keep stopping to load, so it ranks below every server that keeps up, through the phone too ("✗ too slow to keep up"). A live
  playlist that stopped moving (the newest check decides; standing still for less than a piece and a half doesn't
  count yet) ranks low as well, and a playlist whose claimed bitrate is
  far off what its pieces carry is judged by its pieces.
- **The TV is told the stream's real format** (TS, fMP4 or packed audio); fMP4 streams used to be refused at once.
  If the format can't be read and the TV refuses, it's asked once more without a format, to work it out itself.
- **📡 Through the phone:** when the TV can't get a stream itself (the server only lets the website's own player in,
  or the TV's player refuses it), the phone fetches it the way the website does and hands it to the TV over your
  Wi-Fi: on the same cast, by itself. Only that TV can fetch from it; it stops when the cast ends. Keep the phone on
  the same Wi-Fi (it uses some battery). The server tester shows such servers as "📡 plays through your phone",
  after the ones the TV gets itself. On by default; the Remote's "📡 Through the phone" button turns it off. Whatever
  screen starts the cast (a channel, the TV Browser, Watch on phone), the phone asks for the stream with the headers the
  page's own player sent; if the stream's server still refuses the phone, it says so and the TV isn't blamed.
- **A player's own JSON playlist:** some players get their live stream as a JSON list of pieces instead of an HLS
  playlist. TV Play recognizes it, the server tester measures it like any playlist ("📡 plays through your phone (its
  playlist is its player's own JSON…)"), and a cast goes through the phone, which hands the TV a plain HLS playlist.
- **Video hidden inside images:** some servers wrap every video piece in a real PNG or WebP image. A few bytes of
  that the TV copes with; a whole image it doesn't. TV Play finds the video inside, the server tester says so
  ("📡 plays through your phone (its video is hidden inside images…)"), and such streams go through the phone from
  the start, unwrapped. Each TS piece is read whole by the phone, checked packet by packet (its tables and their
  checksums, the streams it carries, scrambled packets, whether the video starts where a decoder can), repaired
  where it can be (images woven in between its parts taken out, anything else that isn't TS left out; whichever
  lines up more of it), and sent with its exact size. The first piece's check, and where its packets are and what
  lies between them, go to the log; if the TV refuses the stream anyway, so does everything it asked the phone for.
- **Video that is a picture's pixels:** some servers send each piece as a real PNG picture (colour noise) whose
  decoded pixels are the video, behind a small header (a 4-letter tag and the length). The phone decodes the picture
  (inflate, then undo each row's filter) and hands the TV the plain video; the server tester recognises such pieces
  too ("TS in the pixels of a PNG picture"). Refusals recorded through the phone before this was possible are
  dropped once.
- **A sample for working out a new disguise:** when a relayed server's pieces still don't read as video, the
  phone keeps one sample in Downloads/TV Play: the piece as the server sent it, and a text file with what was found
  in it and the player page that unwraps it (its HTML and scripts). Once per app start, at most three in all.
- **Switching servers while casting:** the server switched away from keeps reloading its playlists for a moment;
  the TV no longer follows to those, only to the new server's own video.
- **Server tests on a slow connection or in the background:** a server whose page didn't react to the click is
  clicked once more; one whose frames are still loading gets up to 20 s instead of 10; and the hidden page keeps
  running at full priority while TV Play is in the background. Out of sight it keeps a TV-sized viewport and acts as
  if on screen, so players that load lazily or wait for a visible page still switch servers. The second click on a
  server presses like a finger (pointer, mouse and touch events) on the copy of the button that's on show, and a page
  that stops reacting altogether is loaded afresh once and the server tried again.
- **Channel changes don't misfire:** after a switch the TV may still answer about the previous video (its old player
  id, a cancelled older request, its last error); none of that counts as the new channel failing any more.
- **Your TV's refusals count per site:** a server the TV refused twice and never played (or the same site's other
  edge servers) ranks below every server that plays, and a channel change tries another server first. Plays through
  the phone are counted apart: the TV refusing a server by itself doesn't count against it going through the phone.
- **Server tests run in the background:** start one (a channel tile's ⚡, the 🛰 list, or hold 🛰 on a page) and carry
  on: other apps, other menus, the page itself. TV Play's notification shows the progress and the result (tap it for
  the list; "Stop test" ends it), and so does a yellow line above the channels.
- **Log:** Tools → **🧾 Log** (also at the bottom of the TV Browser and in the server dialogs) shows what channels,
  servers, the tester and casting did, and any errors, to copy or share when something doesn't work.
- **Open the page** (Show on TV without a TV screen) opens the website on the phone to search and browse normally;
  whatever plays on the TV is left alone.
- **Getting around:** the blue **←** on a page goes to the TV Browser menu (the page keeps playing); the menu has
  **← Home** for TV Play's main screen and **Back to the page →**.
- **Copy and paste links on the page:** hold a link to copy, open or share it (holding text still selects it). The
  🔗 button copies or shares the page's own link, or goes to a link you copied (words around it are fine).
- **Back to the page:** tap the cast's title in the browser remote to reopen the page the video came from (or the
  YouTube video's page) on the phone. The TV keeps playing untouched, and the phone's copy of the video stays muted.
- **Wireless DeX:** with a Miracast TV, works like the cable. Explains why Smart View screen mirroring can't keep things
  playing in the background, and what to use instead.
- **Picture check:** six test patterns for overscan, aspect ratio, colour, dark and bright detail, and sharpness.

TV Play doesn't include games, BIOS files or emulators. Use games you own.

## Requirements

- Android 11 or newer (minSdk 30, targetSdk 36). Best on Samsung phones with DeX.
- For the cable setup: a USB-C hub with HDMI out, with **DeX** on (not Screen mirroring).
- Wireless DeX needs a TV that supports Miracast screen mirroring. Playing videos over Wi-Fi needs a TV with Chromecast or DLNA (most smart TVs).
- Optional: a PS5 DualSense (Bluetooth or USB), an emulator such as ARMSX2.

## Build

No Gradle. Needs a JDK 17 or 21 (tested with 21), `zip`, and the Android SDK with `platforms;android-36` and
`build-tools;36.x` (the newest installed build-tools is used).

```bash
export ANDROID_HOME=/path/to/android-sdk
./build.sh                    # -> build/TVPlay.apk
```

- The ad/pop-up blocklists ship in `assets/`, unmodified, with their licenses (see [Credits](#credits)).
  `scripts/fetch-blocklists.sh` updates the bundled copies (needs `curl`). In the app they only update when you tap
  **Update block list** (TV Browser → **🛡 Ad blocker**); TV Play never updates them on its own.
- Signing: with no settings, `build.sh` creates a personal key in `keystore/` (git-ignored) with a random password.
  **Keep that folder**: Android only installs an update over an existing install if it's signed with the same key.
  To use your own key, set `TVPLAY_KEYSTORE`, `TVPLAY_KEY_ALIAS`, `TVPLAY_STORE_PASS` (and `TVPLAY_KEY_PASS` if different).

Install with `adb install -r build/TVPlay.apk`, or copy the APK to the phone and open it.

## Tests

Robolectric tests run on a computer, no phone needed (JDK 17+, Maven, network on the first run):

```bash
tests/run-tests.sh
```

174 tests cover launching on the TV display, controller refocus, mirroring detection, the browser and ad blocker,
the Chromecast protocol (against a fake TV and hostile ones), smart TVs over DLNA and DIAL (against a fake TV), YouTube on the TV (against a fake TV and a fake YouTube service), the Google Home helper, Watch on phone, the UI,
and the security fixes (`SecurityTest`).
Screenshots go to `tests/build/pics`.

## Permissions and privacy

| Permission | Why |
| --- | --- |
| Internet | TV Browser, Chromecast, blocklist updates |
| Network / Wi-Fi state, multicast | Finding Chromecast and other smart TVs on your Wi-Fi |
| Foreground service, notifications | Keeps a game/page/cast running and controllable while you use other apps |
| Wake lock | Keeps the phone awake while a cast goes 📡 through the phone (only then) |
| Vibrate | Controller rumble test |
| Hide overlay windows (Android 12+, no prompt) | Other apps can't draw over the browser remote (a fake keyboard, say) while you type a password |
| Accessibility (optional, you turn it on) | Controller Guard: during a TV session Android passes key presses through it; it acts only on game-controller buttons (typing is ignored, never read or kept) to send them back to the game |

TV Play can also see which installed apps have a launcher icon, to offer them in **+ Add app**.

TV Play has no accounts, analytics, ads or trackers, and sends nothing to the developer. It never goes online on its
own: it only connects when you use a feature: the pages you open (with the system WebView's Google Safe Browsing
checks), Google Search when what you type in the TV Browser isn't a web address, looking for Chromecast and other smart TVs on your
Wi-Fi, sending a video to the TV you pick, telling YouTube's TV-remote service (youtube.com) which video to play on
your TV when you use YouTube on the TV (with a random remote id that is new each time TV Play starts, never saved),
for a cast that goes 📡 through the phone, fetching that stream for your TV (and answering only that TV on your
Wi-Fi), and downloading the ad-blocking lists from GitHub (StevenBlack/hosts and HaGeZi) when you tap **Update block list**
(with a generic User-Agent, not your phone's model).

In the TV Browser, third-party cookies are off unless you turn them on (TV Browser → **⚙ Page options**), and a blocked pop-up's ad site is never contacted. While the phone is locked, a page on the TV keeps playing
but can't be used until you unlock (△ still plays and pauses).

Settings stay on the phone and are left out of cloud backups. **Tools → Privacy & data** shows what's kept and clears it
(cookies and logins, site data, cache and history, saved lists, the last TV you cast to). When a TV page's password box is
selected, what you type on the phone is hidden and the keyboard doesn't learn it; **Hide typing** does the same by hand.

Security: reviewed against all 24 OWASP MASVS v2.1 controls. 2.9 re-checked every earlier claim against the code and
fixed what didn't hold; results, trade-offs and fixes are in [SECURITY.md](SECURITY.md).

## Project layout

```
AndroidManifest.xml, res/, src/   the app (plain Java, no libraries)
assets/                           bundled blocklists + assets/licenses/ (credits and license texts)
build.sh                          build + sign
scripts/fetch-blocklists.sh       updates the bundled blocklists
tests/                            Robolectric tests (run-tests.sh, pom.xml for test libraries)
```

## Credits

The ad blocker uses two community blocklists, included unmodified with their licenses:

- Ad/tracker hosts: [StevenBlack/hosts](https://github.com/StevenBlack/hosts) by Steven Black and contributors, MIT license.
  It merges several sources with their own terms, two of them non-commercial only.
- Pop-up ad domains: [HaGeZi DNS Blocklists](https://github.com/hagezi/dns-blocklists) by HaGeZi and contributors, GPL-3.0.

Full credits, the source list and license texts: [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and `assets/licenses/`.
In the app: **Tools → Credits & licenses**.

Not affiliated with Samsung, Sony, Google or any emulator project. "DeX", "DualSense", "PlayStation" and
"Chromecast" are trademarks of their owners.
