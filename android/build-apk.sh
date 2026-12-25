#!/usr/bin/env bash
# Builds Overship.apk without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
# Needs a JDK 17 and an Android SDK with platform android-34 + build-tools 34.0.0.
#   ANDROID_HOME=~/Android/Sdk  JAVA_HOME=~/.local/opt/jdk-17  ./build-apk.sh [output.apk]
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
if [ -z "${JAVA_HOME:-}" ] && [ -x "$HOME/.local/opt/jdk-17/bin/javac" ]; then
  export JAVA_HOME="$HOME/.local/opt/jdk-17"
fi
export PATH="${JAVA_HOME:+$JAVA_HOME/bin:}$PATH"
JAVAC="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
KEYTOOL="${JAVA_HOME:+$JAVA_HOME/bin/}keytool"

for f in "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" "$PLATFORM"; do
  [ -e "$f" ] || { echo "missing $f — install SDK packages 'platforms;android-34' and 'build-tools;34.0.0'" >&2; exit 1; }
done
command -v "$JAVAC" >/dev/null || { echo "javac not found — install a JDK 17 (JAVA_HOME)" >&2; exit 1; }

DIST="${1:-$HERE/../dist/Overship.apk}"
OUT="$HERE/build"
rm -rf "$OUT"
mkdir -p "$OUT/compiled_res" "$OUT/gen" "$OUT/classes" "$OUT/dex" "$(dirname "$DIST")"

echo "==> aapt2 compile"
"$BT/aapt2" compile --dir "$HERE/app/src/main/res" -o "$OUT/compiled_res/res.zip"

echo "==> aapt2 link"
"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$PLATFORM" \
  --manifest "$HERE/app/src/main/AndroidManifest.xml" \
  --java "$OUT/gen" \
  --min-sdk-version 29 --target-sdk-version 34 \
  --version-code 7 --version-name 0.7.0 \
  "$OUT/compiled_res/res.zip"

echo "==> javac"
find "$HERE/app/src/main/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
"$JAVAC" -source 8 -target 8 -Xlint:-options -encoding UTF-8 -classpath "$PLATFORM" -d "$OUT/classes" @"$OUT/sources.txt"

echo "==> d8 (dex)"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
"$BT/d8" --release --min-api 29 --lib "$PLATFORM" --output "$OUT/dex" @"$OUT/classes.txt"

echo "==> package + zipalign"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q -X "$OUT/unsigned.apk" classes*.dex)
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

KEYSTORE="$HERE/keystore/overship.keystore"
if [ ! -f "$KEYSTORE" ]; then
  echo "==> creating signing key ($KEYSTORE)"
  mkdir -p "$(dirname "$KEYSTORE")"
  "$KEYTOOL" -genkeypair -keystore "$KEYSTORE" -storepass android -keypass android \
    -alias overship -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Overship, O=Overship, C=US" >/dev/null 2>&1
fi

echo "==> apksigner"
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias overship --min-sdk-version 29 \
  --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true \
  --out "$DIST" "$OUT/aligned.apk"
"$BT/apksigner" verify --print-certs "$DIST" | head -2

echo "==> built $DIST ($(du -h "$DIST" | cut -f1))"
