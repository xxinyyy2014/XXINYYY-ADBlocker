#!/bin/bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
ANDROID_JAR="${ANDROID_JAR:-/opt/android-platform-34/android-34-ext12/android.jar}"
BUILD="$ROOT/build"
OUT="${OUT:-$ROOT/adblock-app.apk}"
KS="${KS:-$ROOT/keystore.jks}"
KS_PASS="${KS_PASS:-dshadblock}"
KEY_ALIAS="${KEY_ALIAS:-dshadblock}"
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$ROOT/gen"
rm -rf "$ROOT/gen"/*
echo "[1/7] aapt generate R.java"
aapt package -f -m -J gen -M "$ROOT/AndroidManifest.xml" -S "$ROOT/res" -A "$ROOT/assets" -I "$ANDROID_JAR"
echo "[2/7] javac"
javac -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$ANDROID_JAR" -classpath "$ANDROID_JAR" \
  -d "$BUILD/classes" $(find "$ROOT/src" "$ROOT/gen" -name '*.java')
echo "[3/7] dx"
dalvik-exchange --dex --output="$BUILD/classes.dex" "$BUILD/classes"
echo "[4/7] package"
aapt package -f -M "$ROOT/AndroidManifest.xml" -S "$ROOT/res" -A "$ROOT/assets" \
  -I "$ANDROID_JAR" -F "$BUILD/unsigned.apk"
(cd "$BUILD" && zip -q -j unsigned.apk classes.dex)
mkdir -p "$BUILD/native/lib/arm64-v8a"
cp "$ROOT/build-tools/libvpnhelper.so" "$BUILD/native/lib/arm64-v8a/libvpnhelper.so"
cp "$ROOT/build-tools/libmihomo.so" "$BUILD/native/lib/arm64-v8a/libmihomo.so"
(cd "$BUILD/native" && zip -q -r ../unsigned.apk lib)
echo "[5/7] zipalign"
zipalign -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"
echo "[6/7] sign"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -storetype PKCS12 -alias "$KEY_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=DSH AdBlock,O=DSH,C=CN" >/dev/null 2>&1
fi
apksigner sign --ks "$KS" --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --v1-signing-enabled true --v2-signing-enabled true --out "$OUT" "$BUILD/aligned.apk"
echo "[7/7] verify"
apksigner verify --verbose --print-certs "$OUT" | head -20
echo "BUILT $OUT"
