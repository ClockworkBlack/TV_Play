#!/usr/bin/env bash
# Runs the Robolectric tests (no phone needed). Needs: JDK 17+ (tested with 21), Maven, ANDROID_HOME, network on first run.
#   tests/run-tests.sh            build the app if needed, then run every test
# Screenshots from the picture tests land in tests/build/pics.
set -euo pipefail
T="$(cd "$(dirname "$0")" && pwd)"
P="$(cd "$T/.." && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[ -n "$SDK" ] || { echo "Set ANDROID_HOME" >&2; exit 1; }
JAR="$SDK/platforms/android-36/android.jar"
B="$T/build"

[ -f "$P/build/base.apk" ] && [ -d "$P/build/classes" ] || "$P/build.sh"

# Test libraries (Robolectric, JUnit) from Maven, once.
if [ ! -d "$T/lib" ]; then
  mvn -q -f "$T/pom.xml" dependency:copy-dependencies -DoutputDirectory="$T/lib"
  for aar in "$T"/lib/*.aar; do
    [ -e "$aar" ] || continue
    unzip -p "$aar" classes.jar > "${aar%.aar}.jar"
  done
fi

rm -rf "$B"
mkdir -p "$B/classes" "$B/cfg/com/android/tools" "$B/pics"
# Robolectric wants the manifest with its SDK levels (the build passes them to aapt2 instead).
sed 's|<application|<uses-sdk android:minSdkVersion="30" android:targetSdkVersion="36" />\n\n    <application|' \
  "$P/AndroidManifest.xml" > "$B/AndroidManifest.xml"
cat > "$B/cfg/com/android/tools/test_config.properties" <<EOF
android_merged_manifest=$B/AndroidManifest.xml
android_resource_apk=$P/build/base.apk
android_custom_package=com.tvplay.fold
android_merged_assets=$P/assets
EOF

CP="$(ls "$T"/lib/*.jar | tr '\n' ':')$P/build/classes:$JAR"
javac -nowarn -encoding UTF-8 -d "$B/classes" -cp "$CP" "$T"/src/com/tvplay/fold/*.java
cd "$T"
java -Dsun.net.http.allowRestrictedHeaders=true -Dtvplay.pics="$B/pics" -cp "$B/cfg:$B/classes:$CP" org.junit.runner.JUnitCore \
  com.tvplay.fold.SmokeTest com.tvplay.fold.ChromecastTest com.tvplay.fold.PictureTest com.tvplay.fold.SecurityTest com.tvplay.fold.YouTubeTest com.tvplay.fold.WatchTest com.tvplay.fold.ChannelTest com.tvplay.fold.ServerTest com.tvplay.fold.FinderTest com.tvplay.fold.QualityTest com.tvplay.fold.RelayTest com.tvplay.fold.TsCheckTest com.tvplay.fold.DlnaTest
