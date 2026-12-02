#!/usr/bin/env bash
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
ANDROID_JAR="${ANDROID_JAR:-/data/user/0/com.agy/files/studioyayo/antigravity-android/tools/android.jar}"
BUILD="$APP_DIR/build"
KEYSTORE="${KEYSTORE:-$APP_DIR/freellm-lan.jks}"
KS_PASS="${KS_PASS:-freellmlan}"
KS_ALIAS="${KS_ALIAS:-freellmlan}"

if [ ! -f "$ANDROID_JAR" ]; then
  echo "ERROR: android.jar not found at $ANDROID_JAR (set ANDROID_JAR=/path/to/android.jar)" >&2
  exit 1
fi

rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/obj" "$BUILD/dex" "$BUILD/res_compiled"

aapt2 compile --dir "$APP_DIR/res" -o "$BUILD/res_compiled/resources.zip"

aapt2 link \
  -I "$ANDROID_JAR" \
  --manifest "$APP_DIR/AndroidManifest.xml" \
  -A "$APP_DIR/assets" \
  --java "$BUILD/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  -o "$BUILD/unsigned.apk" \
  "$BUILD/res_compiled/resources.zip"

find "$APP_DIR/src" "$BUILD/gen" -name "*.java" > "$BUILD/sources.txt"
javac -source 11 -target 11 -encoding UTF-8 \
  -classpath "$ANDROID_JAR" \
  -d "$BUILD/obj" \
  @"$BUILD/sources.txt"

d8 --min-api 26 --lib "$ANDROID_JAR" --output "$BUILD/dex" $(find "$BUILD/obj" -name "*.class")

python3 - "$BUILD/unsigned.apk" "$BUILD/dex/classes.dex" <<'PYEOF'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "a", compression=zipfile.ZIP_DEFLATED) as zf:
    zf.write(sys.argv[2], "classes.dex")
PYEOF

zipalign -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"

if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -storepass "$KS_PASS" \
    -keypass "$KS_PASS" \
    -alias "$KS_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=FreeLLM LAN, OU=Local, O=FreeLLM LAN, L=Local, ST=Local, C=PL"
fi

VERSION_NAME=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$APP_DIR/AndroidManifest.xml" | head -n 1)
VERSION_NAME="${VERSION_NAME:-1.0.0}"
OUT_APK="$BUILD/FreeLLM-LAN-${VERSION_NAME}-signed.apk"
apksigner sign \
  --ks "$KEYSTORE" \
  --ks-pass "pass:$KS_PASS" \
  --ks-key-alias "$KS_ALIAS" \
  --key-pass "pass:$KS_PASS" \
  --out "$OUT_APK" \
  "$BUILD/aligned.apk"

apksigner verify --verbose --print-certs "$OUT_APK"
echo "Built: $OUT_APK"
