#!/usr/bin/env bash
#
# AURA build script — no Gradle, no network, fully reproducible on this machine.
#
#   ./build.sh            build, align and sign a release APK
#   ./build.sh --debug    same, but sign with a debug keystore
#
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

BUILD="$ROOT/build"
DIST="$ROOT/dist"
MANIFEST="$ROOT/app/src/main/AndroidManifest.xml"
RES="$ROOT/app/src/main/res"
KOTLIN="$ROOT/app/src/main/kotlin"
LIBS="$ROOT/libs"
JNI="$ROOT/app/src/main/jniLibs"
ANDROID_JAR="${ANDROID_JAR:-/root/sdk/android-34/android.jar}"

AAPT2="${AAPT2:-/usr/lib/android-sdk/build-tools/debian/aapt2}"
ZIPALIGN="${ZIPALIGN:-/usr/lib/android-sdk/build-tools/debian/zipalign}"
APKSIGNER="${APKSIGNER:-/usr/lib/android-sdk/build-tools/debian/apksigner}"
KOTLINC="${KOTLINC:-/opt/kotlinc/bin/kotlinc}"
KOTLIN_STDLIB="${KOTLIN_STDLIB:-/opt/kotlinc/lib/kotlin-stdlib.jar}"
D8_JAR="${D8_JAR:-/root/android-sdk/build-tools/30.0.2/lib/d8.jar}"

VERSION_CODE=55
VERSION_NAME="1.10.0"
APK_NAME="MaxLive-$VERSION_NAME.apk"

DEBUG=0
if [[ "${1:-}" == "--debug" ]]; then DEBUG=1; fi

for tool in "$AAPT2" "$ZIPALIGN" "$APKSIGNER" "$KOTLINC" "$D8_JAR" "$KOTLIN_STDLIB" "$ANDROID_JAR"; do
    if [[ ! -e "$tool" ]]; then
        echo "error: missing build tool: $tool" >&2
        exit 1
    fi
done

echo "==> cleaning"
rm -rf "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$BUILD/app.jar" "$BUILD/rclasses.jar"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$DIST"

echo "==> resources"
"$AAPT2" compile --dir "$RES" -o "$BUILD/res.zip"
"$AAPT2" link \
    -o "$BUILD/base.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$MANIFEST" \
    -R "$BUILD/res.zip" \
    -A "$ROOT/app/src/main/assets" \
    --java "$BUILD/gen" \
    --auto-add-overlay \
    --min-sdk-version 26 \
    --target-sdk-version 34 \
    --version-code "$VERSION_CODE" \
    --version-name "$VERSION_NAME"

echo "==> R.java"
javac -source 1.8 -target 1.8 -d "$BUILD/classes" \
    "$BUILD/gen/com/aura/live/R.java"

echo "==> kotlin"
mapfile -t SOURCES < <(find "$KOTLIN" -name '*.kt' | sort)
"$KOTLINC" \
    -jvm-target 1.8 \
    -nowarn \
    -classpath "$ANDROID_JAR:$BUILD/classes:$LIBS/okhttp-4.12.0.jar:$LIBS/okio-jvm-3.6.0.jar" \
    -d "$BUILD/app.jar" \
    "${SOURCES[@]}"

echo "==> dex"
jar cf "$BUILD/rclasses.jar" -C "$BUILD/classes" .
java -cp "$D8_JAR" com.android.tools.r8.D8 \
    --min-api 26 \
    --lib "$ANDROID_JAR" \
    --output "$BUILD/dex" \
    "$BUILD/rclasses.jar" \
    "$BUILD/app.jar" \
    "$KOTLIN_STDLIB" \
    "$LIBS/okhttp-4.12.0.jar" \
    "$LIBS/okio-jvm-3.6.0.jar"

echo "==> package"
cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
# Pin the dex timestamp so repeated builds are byte-for-byte identical.
touch -t 198001010000 "$BUILD/dex/classes.dex"
(cd "$BUILD/dex" && zip -0 -q "$BUILD/unsigned.apk" classes.dex)

"$ZIPALIGN" -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"

echo "==> sign"
KEYSTORE="${AURA_KEYSTORE:-$ROOT/keystore/aura-release.jks}"
KEY_ALIAS="${AURA_KEY_ALIAS:-aura}"
STORE_PASS="${AURA_KEYSTORE_PASS:-aura-live-release}"
KEY_PASS="${AURA_KEY_PASS:-$STORE_PASS}"

if [[ "$DEBUG" == "1" ]]; then
    KEYSTORE="$BUILD/debug.keystore"
    STORE_PASS="android"
    KEY_PASS="android"
    KEY_ALIAS="androiddebugkey"
    if [[ ! -f "$KEYSTORE" ]]; then
        keytool -genkeypair -v \
            -keystore "$KEYSTORE" -storepass "$STORE_PASS" -keypass "$KEY_PASS" \
            -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
            -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
    fi
elif [[ ! -f "$KEYSTORE" ]]; then
    echo "==> creating release keystore"
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -v \
        -keystore "$KEYSTORE" -storepass "$STORE_PASS" -keypass "$KEY_PASS" \
        -alias "$KEY_ALIAS" -keyalg RSA -keysize 4096 -validity 10000 \
        -dname "CN=AURA, OU=AURA Live, O=AURA, L=Dhaka, C=BD" >/dev/null 2>&1
fi

"$APKSIGNER" sign \
    --ks "$KEYSTORE" \
    --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "pass:$STORE_PASS" \
    --key-pass "pass:$KEY_PASS" \
    --v1-signing-enabled true \
    --v2-signing-enabled true \
    --out "$DIST/$APK_NAME" \
    "$BUILD/aligned.apk"

echo "==> verify"
"$APKSIGNER" verify --verbose --print-certs "$DIST/$APK_NAME" | head -20
"$AAPT2" dump badging "$DIST/$APK_NAME" | head -8

echo
echo "APK: $DIST/$APK_NAME"
cp -f "$DIST/$APK_NAME" "$ROOT/MAX.apk"
echo "Copied: $ROOT/MAX.apk"
ls -lh "$DIST/$APK_NAME" "$ROOT/MAX.apk"
