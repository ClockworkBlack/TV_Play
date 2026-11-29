# TV Play

An Android helper for playing games and showing apps or web pages on a TV from a Samsung Galaxy phone
(built and tested around the Galaxy Z Fold series and Samsung DeX), with a PS5 DualSense controller.

It fixes the everyday annoyances of phone-to-TV gaming:

- **Controller stops working on the TV game in DeX.** TV Play keeps the controller pointed at the game
  (optional accessibility "Controller Guard", a Quick Settings tile and a shortcut to fix it in one tap).
- **Sound plays on the phone instead of the TV.** Checks where audio is going and walks you through fixing it.
- **Picture doesn't fill the TV.** Detects Mirror vs Extend mode and asks the TV for its best mode and low-latency (game) mode.
- **Games and any app full screen on the TV**, while the phone stays free for other things. Works with emulators
  (ARMSX2/AetherSX2, PPSSPP, RetroArch, Dolphin, DuckStation…) and any installed app.
- **TV Browser:** a web page on the TV with a phone remote, ad/pop-up blocking that learns, and smooth typing.
- **Chromecast:** sends the video a web page is playing to a TV with Chromecast built in; the TV streams it itself.
- **Wireless DeX:** detects it and works like the cable; explains why Smart View screen mirroring can't keep things playing in the background.
- **Picture check:** test patterns to set up overscan, sharpness and colour on the TV.

TV Play doesn't include games or emulators. Use games you own.

## Requirements

- Android 11+ (minSdk 30, targetSdk 36). Best on Samsung phones with DeX.
- For the cable setup: a USB-C hub with HDMI out. DeX set to **Extend**, not Mirror.
- Optional: a PS5 DualSense (Bluetooth or USB), an emulator such as ARMSX2.

## Build

No Gradle. Needs a JDK (17+) and the Android SDK (`platforms;android-36`, `build-tools;36.x`).

```bash
export ANDROID_HOME=/path/to/android-sdk
./build.sh                    # -> build/TVPlay.apk
```

- The ad/pop-up blocklists ship in `assets/`, unmodified, with their licenses (see [Credits](#credits)).
  `scripts/fetch-blocklists.sh` updates them; the app also refreshes them itself every few days.
- Signing: with no settings, `build.sh` creates a personal key in `keystore/` (git-ignored) with a random password.
  **Keep that folder**: Android only installs an update over an existing install if it's signed with the same key.
  To use your own key, set `TVPLAY_KEYSTORE`, `TVPLAY_KEY_ALIAS`, `TVPLAY_STORE_PASS` (and `TVPLAY_KEY_PASS` if different).

Install with `adb install -r build/TVPlay.apk`, or copy the APK to the phone and open it.

## Tests

Robolectric tests run on a computer, no phone needed (Maven, network on the first run):

```bash
tests/run-tests.sh
```

They cover launching on the TV display, controller refocus, mirroring detection, the browser and ad blocker,
the Chromecast protocol (against a fake TV), the UI, and the security fixes. Screenshots go to `tests/build/pics`.

## Permissions and privacy

| Permission | Why |
| --- | --- |
| Internet | TV Browser, Chromecast, blocklist updates |
| Network / Wi-Fi state, multicast | Finding Chromecast TVs on your Wi-Fi |
| Foreground service, notifications | Keeps a game/page/cast running and controllable while you use other apps |
| Vibrate | Controller rumble test |
| Accessibility (optional, you turn it on) | Controller Guard: sees game-controller button presses (not keyboard typing) during a TV session to send them back to the game |

TV Play has no accounts, analytics, ads or trackers. The only network requests it makes on its own are the blocklist
updates (every few days) from GitHub (StevenBlack/hosts and HaGeZi). Everything else is what you browse or cast.
Settings stay on the phone and are excluded from cloud backup. **Tools → Privacy & data** shows what's kept and
clears it (cookies and logins, site data, history, saved lists). Passwords typed from the phone are hidden as you type.

Security: reviewed against all 24 OWASP MASVS v2.1 controls; results, trade-offs and fixes are in [SECURITY.md](SECURITY.md).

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
