#!/usr/bin/env bash
# Compila o APK emissor Cast360 usando o toolchain ja baixado do Free City.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TC="$ROOT/../cidade-livre-xbox360/android-toolchain"
export JAVA_HOME="$TC/jdk17"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$TC/sdk/build-tools/34.0.0"
JAR="$TC/sdk/platforms/android-34/android.jar"
B="$ROOT/android/build"
rm -rf "$B"; mkdir -p "$B/classes" "$B/dex"
"$BT/aapt2" compile --dir "$ROOT/android/res" -o "$B/res.zip"
"$BT/aapt2" link -o "$B/base.apk" -I "$JAR" \
  --manifest "$ROOT/android/AndroidManifest.xml" -R "$B/res.zip" \
  --min-sdk-version 29 --target-sdk-version 34 --version-code 14 --version-name 1.1.1
javac -source 17 -target 17 -cp "$JAR" -d "$B/classes" \
  "$ROOT"/android/java/com/cast360/app/*.java
"$BT/d8" --lib "$JAR" --min-api 29 --output "$B/dex" "$B"/classes/com/cast360/app/*.class
cd "$B/dex" && zip -q "$B/base.apk" classes.dex
"$BT/zipalign" -f 4 "$B/base.apk" "$B/aligned.apk"
"$BT/apksigner" sign --ks "$TC/debug.keystore" --ks-pass pass:android \
  --key-pass pass:android --out "$ROOT/android/Cast360-1.1.1.apk" "$B/aligned.apk"
echo "APK: $ROOT/android/Cast360-1.1.1.apk"
