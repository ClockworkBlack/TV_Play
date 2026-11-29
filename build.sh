#!/usr/bin/env bash
# Builds and signs TV Play without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
#
# Needs: JDK 17 or 21 (tested with 21), zip, Android SDK with platforms;android-36 and build-tools (36.x).
#   ANDROID_HOME (or ANDROID_SDK_ROOT)  path to the SDK                      (required)
#   BUILD_TOOLS                         build-tools version, e.g. 36.1.0    (default: newest installed)
#
# Signing (pick one):
#   TVPLAY_KEYSTORE, TVPLAY_KEY_ALIAS, TVPLAY_STORE_PASS [, TVPLAY_KEY_PASS]  use your own key
#   (nothing)  a personal key is created once in ./keystore/ (git-ignored) with a random password.
#              Keep that folder: Android only installs updates signed with the same key.
#
# Output: build/TVPlay.apk
set -euo pipefail

P="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ] || [ ! -d "$SDK" ]; then
  echo "Set ANDROID_HOME to your Android SDK folder." >&2
  exit 1
fi
if [ -z "${BUILD_TOOLS:-}" ]; then
  BUILD_TOOLS="$(ls "$SDK/build-tools" 2>/dev/null | sort -V | tail -1)"
fi
BT="$SDK/build-tools/$BUILD_TOOLS"
JAR="$SDK/platforms/android-36/android.jar"
[ -x "$BT/aapt2" ] || { echo "No build-tools found in $SDK/build-tools" >&2; exit 1; }
[ -f "$JAR" ] || { echo "Install the Android 36 platform (platforms;android-36)." >&2; exit 1; }
OUT="$P/build"

# Ad/pop-up blocklists ship in assets/ (see THIRD_PARTY_NOTICES.md). If they're missing, fetch them;
# if that fails (offline), the APK has no bundled lists and the user taps "Update block list" in the app.
if [ ! -s "$P/assets/adhosts.txt" ] || [ ! -s "$P/assets/popuphosts.txt" ]; then
  "$P/scripts/fetch-blocklists.sh" || echo "!! Couldn't fetch blocklists; the APK will rely on \"Update block list\" in the app."
fi
mkdir -p "$P/assets"

rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

echo "== resources"
"$BT/aapt2" compile --dir "$P/res" -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/base.apk" -I "$JAR" \
  --manifest "$P/AndroidManifest.xml" --java "$OUT/gen" -A "$P/assets" \
  --min-sdk-version 30 --target-sdk-version 36 \
  "$OUT/res.zip"

echo "== java"
find "$P/src" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -source 8 -target 8 -bootclasspath "$JAR" -encoding UTF-8 \
  -Xlint:all -Xlint:-options -Xlint:-serial -Xmaxwarns 200 \
  -d "$OUT/classes" @"$OUT/sources.txt" 2>&1 | grep -v '^Picked up' || true
test -f "$OUT/classes/com/tvplay/fold/MainActivity.class"
(cd "$OUT/classes" && jar cf ../classes.jar .)

echo "== dex"
"$BT/d8" --release --min-api 30 --lib "$JAR" --output "$OUT/dex" "$OUT/classes.jar"

echo "== package"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q -X "$OUT/unsigned.apk" classes.dex)
"$BT/zipalign" -P 16 -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "== sign"
if [ -n "${TVPLAY_KEYSTORE:-}" ]; then
  KS="$TVPLAY_KEYSTORE"
  ALIAS="${TVPLAY_KEY_ALIAS:?set TVPLAY_KEY_ALIAS}"
  STOREPASS="${TVPLAY_STORE_PASS:?set TVPLAY_STORE_PASS}"
  KEYPASS="${TVPLAY_KEY_PASS:-$STOREPASS}"
else
  KS="$P/keystore/tvplay.jks"
  ALIAS=tvplay
  PASSFILE="$P/keystore/password.txt"
  if [ ! -f "$KS" ]; then
    mkdir -p "$P/keystore"
    chmod 700 "$P/keystore"
    ( umask 077; head -c 24 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' > "$PASSFILE" )
    keytool -genkeypair -keystore "$KS" -alias "$ALIAS" -keyalg RSA -keysize 3072 -validity 12000 \
      -storepass:file "$PASSFILE" -keypass:file "$PASSFILE" \
      -dname "CN=TV Play" 2>&1 | grep -v '^Picked up' || true
    echo "Created a signing key in keystore/. Back it up: updates must be signed with it."
  fi
  STOREPASS="$(cat "$PASSFILE")"
  KEYPASS="$STOREPASS"
fi
# Passwords go through the environment, not the command line, so other users can't read them from ps.
export TVPLAY_SIGN_STOREPASS="$STOREPASS" TVPLAY_SIGN_KEYPASS="$KEYPASS"
"$BT/apksigner" sign --ks "$KS" --ks-key-alias "$ALIAS" \
  --ks-pass env:TVPLAY_SIGN_STOREPASS --key-pass env:TVPLAY_SIGN_KEYPASS \
  --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true \
  --out "$OUT/TVPlay.apk" "$OUT/aligned.apk"
unset TVPLAY_SIGN_STOREPASS TVPLAY_SIGN_KEYPASS
"$BT/apksigner" verify "$OUT/TVPlay.apk"
ls -la "$OUT/TVPlay.apk"
