#!/bin/sh
set -eu

PROJECT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
WORKSPACE_DIR=$(CDPATH= cd -- "$PROJECT_DIR/.." && pwd)
SDK_DIR="$WORKSPACE_DIR/work/android-sdk"
SDK_DIR=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$SDK_DIR}}
BUILD_TOOLS="$SDK_DIR/build-tools/35.0.0"
ANDROID_JAR="$SDK_DIR/platforms/android-35/android.jar"
JAVA_DIR=${JAVA_HOME:-}
BUILD_DIR="$PROJECT_DIR/app/build/manual"
OUTPUT_APK=${OUTPUT_APK:-$PROJECT_DIR/dist/SunPathAR-debug.apk}
KEYSTORE=${DEBUG_KEYSTORE:-$PROJECT_DIR/.debug/lumostrack-debug.keystore}

if [ -z "$JAVA_DIR" ]; then
    printf '%s\n' "JAVA_HOME must point to JDK 17 or newer" >&2
    exit 1
fi
if [ ! -f "$ANDROID_JAR" ] || [ ! -x "$BUILD_TOOLS/aapt2" ]; then
    printf '%s\n' "Android SDK Platform 35 and Build Tools 35.0.0 are required" >&2
    exit 1
fi

rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/classes" "$BUILD_DIR/generated" "$BUILD_DIR/dex" \
    "$(dirname "$OUTPUT_APK")" "$(dirname "$KEYSTORE")"

"$BUILD_TOOLS/aapt2" compile --dir "$PROJECT_DIR/app/src/main/res" \
    -o "$BUILD_DIR/resources.zip"

"$BUILD_TOOLS/aapt2" link \
    -o "$BUILD_DIR/app-unsigned.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$PROJECT_DIR/app/src/main/AndroidManifest.xml" \
    --java "$BUILD_DIR/generated" \
    --min-sdk-version 26 \
    --target-sdk-version 35 \
    --version-code 4 \
    --version-name 0.4.0 \
    "$BUILD_DIR/resources.zip"

find "$PROJECT_DIR/app/src/main/java" "$BUILD_DIR/generated" -name '*.java' \
    -print > "$BUILD_DIR/sources.txt"

"$JAVA_DIR/bin/javac" -source 8 -target 8 \
    -classpath "$ANDROID_JAR" \
    -d "$BUILD_DIR/classes" \
    @"$BUILD_DIR/sources.txt"

"$JAVA_DIR/bin/jar" cf "$BUILD_DIR/classes.jar" -C "$BUILD_DIR/classes" .

env JAVA_HOME="$JAVA_DIR" PATH="$JAVA_DIR/bin:/usr/bin:/bin" "$BUILD_TOOLS/d8" \
    --lib "$ANDROID_JAR" \
    --min-api 26 \
    --output "$BUILD_DIR/dex" \
    "$BUILD_DIR/classes.jar"

cp "$BUILD_DIR/app-unsigned.apk" "$BUILD_DIR/app-with-dex.apk"
zip -q -j "$BUILD_DIR/app-with-dex.apk" "$BUILD_DIR/dex/classes.dex"
"$BUILD_TOOLS/zipalign" -f 4 "$BUILD_DIR/app-with-dex.apk" "$BUILD_DIR/app-aligned.apk"

if [ ! -f "$KEYSTORE" ]; then
    "$JAVA_DIR/bin/keytool" -genkeypair -v \
        -keystore "$KEYSTORE" \
        -storepass android \
        -alias androiddebugkey \
        -keypass android \
        -keyalg RSA \
        -keysize 2048 \
        -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US"
fi

env JAVA_HOME="$JAVA_DIR" PATH="$JAVA_DIR/bin:/usr/bin:/bin" "$BUILD_TOOLS/apksigner" sign \
    --ks "$KEYSTORE" \
    --ks-pass pass:android \
    --key-pass pass:android \
    --out "$OUTPUT_APK" \
    "$BUILD_DIR/app-aligned.apk"

env JAVA_HOME="$JAVA_DIR" PATH="$JAVA_DIR/bin:/usr/bin:/bin" "$BUILD_TOOLS/apksigner" verify --verbose "$OUTPUT_APK"
printf '%s\n' "$OUTPUT_APK"
