# Third-party notices

TV Play's own code uses no third-party libraries. The ad blocker ships two community blocklists,
included **unmodified** in `assets/` with their licenses in `assets/licenses/`. Both are packaged into the APK,
and the app shows these credits under **Tools → Credits & licenses** and in the browser remote.
The lists are only updated by hand: in the app with **Update block list** (downloads from the same addresses), and in
this repository with `scripts/fetch-blocklists.sh`. TV Play never updates them on its own.

Thank you to the maintainers and contributors of these projects.

## StevenBlack/hosts — `assets/adhosts.txt`

- Project: https://github.com/StevenBlack/hosts (unified hosts: adware + malware)
- Author: Steven Black and contributors
- License: MIT, Copyright © 2026 Steven Black. Full text: [`assets/licenses/StevenBlack-hosts-LICENSE.txt`](assets/licenses/StevenBlack-hosts-LICENSE.txt)

The unified file merges the sources below. Each source's own license applies to its data
([source table](https://github.com/StevenBlack/hosts#sources-of-hosts-data-unified-in-this-variant)):

| Source | License |
| --- | --- |
| [Steven Black's ad-hoc list](https://github.com/StevenBlack/hosts/blob/master/data/StevenBlack/hosts) | MIT |
| [AdAway](https://adaway.org/) | CC BY 3.0 |
| [FadeMind add.2o7Net, add.Dead, add.Risk, add.Spam, UncheckyAds](https://github.com/FadeMind/hosts.extras) | MIT |
| [Mitchell Krog – Badd Boyz Hosts](https://github.com/mitchellkrogza/Badd-Boyz-Hosts) | MIT |
| [hostsVN](https://github.com/bigdargon/hostsVN) | MIT |
| [KADhosts](https://github.com/FiltersHeroes/KADhosts) | CC BY-SA 4.0 |
| [minecraft-hosts](https://github.com/jamiemansfield/minecraft-hosts) | CC0-1.0 |
| [MVPS hosts file](https://winhelp2002.mvps.org/) | CC BY-NC-SA 4.0 (non-commercial) |
| [Dan Pollock – someonewhocares.org](https://someonewhocares.org/hosts/) | Non-commercial use with attribution |
| [Tiuxo hostlist – ads](https://github.com/tiuxo/hosts) | CC BY 4.0 |
| [Peter Lowe – pgl.yoyo.org](https://pgl.yoyo.org/adservers/) | No license stated |

**Non-commercial sources:** two sources allow non-commercial use only. TV Play and these lists are shared
free of charge. If you distribute TV Play or the lists commercially, check those sources' terms first
(or build with a different list).

## HaGeZi DNS Blocklists — Pop-Up Ads — `assets/popuphosts.txt`

- Project: https://github.com/hagezi/dns-blocklists
- Author: HaGeZi and contributors
- License: GNU General Public License v3.0. Full text: [`assets/licenses/HaGeZi-dns-blocklists-LICENSE.txt`](assets/licenses/HaGeZi-dns-blocklists-LICENSE.txt)
- Disclaimer: https://github.com/hagezi/dns-blocklists/blob/main/README.md#disclaimer

The list is redistributed unmodified, as a separate data file alongside TV Play, with its license as the
GPL-3.0 requires. The GPL-3.0 covers the list as HaGeZi publishes it; HaGeZi notes that some of its inputs
have their own terms.

## hls.js — `assets/player/hls.light.min.js`

- Project: https://github.com/video-dev/hls.js (version 1.7.4, light build, from npm, unmodified)
- Copyright (c) 2017 Dailymotion and contributors; parts (c) 2013-2015 Brightcove
- License: Apache License 2.0. Notice and full text: [`assets/licenses/hls.js-LICENSE.txt`](assets/licenses/hls.js-LICENSE.txt)
- Used by **Watch on phone** to play HLS streams in a browser player when the phone's built-in player can't.

## YouTube on the TV

TV Play's own code talks to YouTube's TV-remote ("Lounge") service. No code was copied; the protocol steps follow
what these open-source projects document: [ytlounge](https://pypi.org/project/ytlounge/) and
[yttv](https://pypi.org/project/yttv/) (MIT), [ytcast](https://github.com/MarcoLucidi01/ytcast) and
[casttube](https://github.com/ur1katz/casttube). YouTube is a trademark of Google LLC; TV Play isn't affiliated with it.

## No warranty

Both lists are provided "as is", without warranty. They may miss some ads or block a site by mistake.
In TV Play, use **Open blocked page** to get past a wrong block, and report list errors to the list's project.
