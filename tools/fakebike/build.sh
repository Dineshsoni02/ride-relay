#!/usr/bin/env bash
# Build the simulated cluster (FakeBike) the same way as the app: aapt2 + javac + d8.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
BT="$SDK/build-tools/35.0.0"
AJ="$SDK/platforms/android-34/android.jar"
OUT="$ROOT/out"
BUILD="$ROOT/build"

for t in aapt2 d8 zipalign apksigner; do
  [ -x "$BT/$t" ] || { echo "missing $BT/$t"; exit 1; }
done
[ -f "$AJ" ] || { echo "missing android.jar at $AJ"; exit 1; }

rm -rf "$BUILD"
mkdir -p "$BUILD/classes" "$OUT"

"$BT/aapt2" link -o "$BUILD/base.apk" --manifest "$ROOT/AndroidManifest.xml" -I "$AJ" \
  --min-sdk-version 31 --target-sdk-version 34

javac --release 17 -encoding UTF-8 -classpath "$AJ" -d "$BUILD/classes" \
  $(find "$ROOT/src" -name '*.java')
"$BT/d8" --lib "$AJ" --min-api 31 --output "$BUILD" $(find "$BUILD/classes" -name '*.class')

cp "$BUILD/base.apk" "$BUILD/app.apk"
( cd "$BUILD" && zip -q -X app.apk classes.dex )
"$BT/zipalign" -f 4 "$BUILD/app.apk" "$BUILD/app-aligned.apk"

# A throwaway key: this app is only ever installed on a test device.
KS="$ROOT/fakebike.jks"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias fakebike -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass android -keypass android \
    -dname "CN=FakeBike, OU=dev, O=dev, L=x, S=x, C=IN"
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias fakebike --out "$OUT/fakebike.apk" "$BUILD/app-aligned.apk"
echo "OK -> $OUT/fakebike.apk"
