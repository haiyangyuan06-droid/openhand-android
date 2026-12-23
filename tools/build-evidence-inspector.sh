#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
out="$RUNNER_TEMP/openhand-evidence-inspector"
mkdir -p "$out/classes" "$out/dex"
sdk="${ANDROID_HOME:?}"
jar="$sdk/platforms/android-35/android.jar"
bt="$sdk/build-tools/35.0.0"
[ -s "$jar" ] && [ -x "$bt/aapt2" ] && [ -x "$bt/d8" ]
javac -source 8 -target 8 -cp "$jar" -d "$out/classes" "$root/tools/evidence-inspector/NonSuppressingDump.java"
jar cf "$out/classes.jar" -C "$out/classes" .
"$bt/d8" --min-api 24 --lib "$jar" --output "$out/dex" "$out/classes.jar"
"$bt/aapt2" link -I "$jar" --manifest "$root/tools/evidence-inspector/AndroidManifest.xml" -o "$out/unsigned.apk"
(cd "$out/dex"; zip -q "$out/unsigned.apk" classes.dex)
"$bt/zipalign" -f 4 "$out/unsigned.apk" "$out/aligned.apk"
# Ephemeral evidence-helper key only. It is NOT OpenHand's release key, does not sign the app under test.
keytool -genkeypair -keystore "$out/helper.jks" -storepass evidence-test -keypass evidence-test -alias evidence -keyalg RSA -keysize 2048 -validity 2 -dname "CN=Isolated evidence inspector test only" >/dev/null 2>&1
"$bt/apksigner" sign --ks "$out/helper.jks" --ks-pass pass:evidence-test --key-pass pass:evidence-test --out "$out/helper.apk" "$out/aligned.apk"
"$bt/apksigner" verify "$out/helper.apk"
adb install "$out/helper.apk"
