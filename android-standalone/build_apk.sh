#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$ROOT/.." && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
BT="$SDK/build-tools/35.0.0"
PLATFORM="$SDK/platforms/android-35/android.jar"
BUILD="$ROOT/build"
DIST="$REPO_ROOT/dist"
OUT_APK="$DIST/PhoneCamStudio-debug.apk"
KEYSTORE="$HOME/.android/debug.keystore"

rm -rf "$BUILD"
mkdir -p "$BUILD/compiled_res" "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$DIST"

echo "[1/6] Compiling resources with aapt2..."
"$BT/aapt2" compile --dir "$ROOT/res" -o "$BUILD/compiled_res.zip"

echo "[2/6] Linking APK resources & generating R.java..."
"$BT/aapt2" link \
  -o "$BUILD/unsigned.apk" \
  -I "$PLATFORM" \
  --manifest "$ROOT/AndroidManifest.xml" \
  --java "$BUILD/gen" \
  "$BUILD/compiled_res.zip"

echo "[3/6] Compiling Java sources with javac..."
find "$ROOT/src" "$BUILD/gen" -name "*.java" > "$BUILD/sources.txt"
javac --release 11 -classpath "$PLATFORM" -d "$BUILD/classes" @"$BUILD/sources.txt"

echo "[4/6] Converting bytecode to DEX with d8..."
"$BT/d8" --lib "$PLATFORM" --output "$BUILD/dex" $(find "$BUILD/classes" -name "*.class")

echo "[5/6] Packaging & zipaligning APK..."
cp "$BUILD/unsigned.apk" "$BUILD/unaligned.apk"
(cd "$BUILD/dex" && zip -u -q "$BUILD/unaligned.apk" classes.dex)
"$BT/zipalign" -f 4 "$BUILD/unaligned.apk" "$BUILD/aligned.apk"

echo "[6/6] Signing & verifying APK..."
if [ ! -f "$KEYSTORE" ]; then
  mkdir -p "$(dirname "$KEYSTORE")"
  keytool -genkeypair -v -keystore "$KEYSTORE" -storepass android -alias androiddebugkey \
    -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias androiddebugkey --out "$OUT_APK" "$BUILD/aligned.apk"

"$BT/apksigner" verify --verbose "$OUT_APK" | head -n 8
ls -lh "$OUT_APK"
echo "APK built successfully: $OUT_APK"
