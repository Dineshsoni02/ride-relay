#!/usr/bin/env bash
# Plain-JVM checks: Maps text parsing and packet layouts. No phone, no bike.
# Uses the classes from the last ./build.sh (and builds first if there are none).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
AJ="$SDK/platforms/android-34/android.jar"
BUILD="${BUILD_DIR:-$ROOT/build}"

[ -d "$BUILD/classes/com" ] || "$ROOT/build.sh" >/dev/null
mkdir -p "$BUILD/test"
javac --release 17 -encoding UTF-8 -cp "$BUILD/classes:$AJ" -d "$BUILD/test" "$ROOT"/test/*.java
java -cp "$BUILD/test:$BUILD/classes:$AJ" com.bajajnav.relay.SanityTest
