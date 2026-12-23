#!/usr/bin/env bash
set -euo pipefail
umask 077

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
if [[ -f "$SCRIPT_DIR/local.env" ]]; then
  # shellcheck disable=SC1091
  source "$SCRIPT_DIR/local.env"
fi

: "${JAVA_HOME:?Set JAVA_HOME in android/local.env or environment}"
: "${ANDROID_BUILD_TOOLS:?Set ANDROID_BUILD_TOOLS in android/local.env or environment}"
: "${ANDROID_JAR:?Set ANDROID_JAR in android/local.env or environment}"
: "${KEYSTORE_PATH:?Set KEYSTORE_PATH in android/local.env or environment}"
: "${KEYSTORE_PASS_FILE:?Set KEYSTORE_PASS_FILE in android/local.env or environment}"
KEY_ALIAS="${KEY_ALIAS:-owner}"
OUT_APK="${OUT_APK:-$SCRIPT_DIR/build/tailbridge-helper.apk}"

export PATH="$JAVA_HOME/bin:$ANDROID_BUILD_TOOLS:$PATH"
BUILD_DIR="$SCRIPT_DIR/build"
rm -rf "$BUILD_DIR/classes" "$BUILD_DIR/dex"
mkdir -p "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$(dirname "$OUT_APK")"

if [[ ! -e "$KEYSTORE_PATH" ]]; then
  mkdir -p "$(dirname "$KEYSTORE_PATH")" "$(dirname "$KEYSTORE_PASS_FILE")"
  openssl rand -hex 24 > "$KEYSTORE_PASS_FILE"
  keytool -genkeypair -alias "$KEY_ALIAS" -keyalg RSA -keysize 3072 -validity 7300 \
    -keystore "$KEYSTORE_PATH" -storepass:file "$KEYSTORE_PASS_FILE" \
    -dname 'CN=TailBridge Local Owner'
fi

javac -encoding UTF-8 -source 8 -target 8 -classpath "$ANDROID_JAR" \
  -d "$BUILD_DIR/classes" "$SCRIPT_DIR"/src/*.java
d8 --lib "$ANDROID_JAR" --min-api 31 --output "$BUILD_DIR/dex" \
  "$BUILD_DIR"/classes/local/tailbridge/helper/*.class
aapt2 link --manifest "$SCRIPT_DIR/AndroidManifest.xml" -I "$ANDROID_JAR" -o "$BUILD_DIR/raw.apk"
(cd "$BUILD_DIR/dex" && zip -q -j "$BUILD_DIR/raw.apk" classes.dex)
zipalign -f 4 "$BUILD_DIR/raw.apk" "$BUILD_DIR/aligned.apk"
apksigner sign --ks "$KEYSTORE_PATH" --ks-pass "file:$KEYSTORE_PASS_FILE" \
  --out "$OUT_APK" "$BUILD_DIR/aligned.apk"
apksigner verify --verbose "$OUT_APK" | head -8
aapt2 dump permissions "$OUT_APK"
echo "Built: $OUT_APK"
