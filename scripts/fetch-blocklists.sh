#!/usr/bin/env bash
# Downloads the ad / pop-up blocklists bundled into the APK as a starting point.
# The app refreshes them itself every few days (see AdBlock.java), from the same URLs.
#
#   adhosts.txt     StevenBlack/hosts (unified hosts)   https://github.com/StevenBlack/hosts   (MIT; see its readme for its sources)
#   popuphosts.txt  HaGeZi DNS blocklists (pop-up ads)   https://github.com/hagezi/dns-blocklists (GPL-3.0)
#
# These lists are not stored in this repository. Check their licenses before redistributing APKs that bundle them.
set -euo pipefail
DIR="$(cd "$(dirname "$0")/.." && pwd)/assets"
mkdir -p "$DIR"

fetch() {
  local url="$1" out="$2" tmp
  tmp="$(mktemp)"
  curl -fsSL --proto '=https' --max-time 120 --max-filesize 40000000 -o "$tmp" "$url"
  local lines
  lines="$(grep -cv '^[#!]' "$tmp" || true)"
  if [ "${lines:-0}" -lt 10000 ]; then
    echo "$url looks wrong ($lines entries); not using it." >&2
    rm -f "$tmp"
    return 1
  fi
  mv "$tmp" "$DIR/$out"
  echo "$out: $lines entries"
}

fetch "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts" adhosts.txt
fetch "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/popupads-onlydomains.txt" popuphosts.txt
