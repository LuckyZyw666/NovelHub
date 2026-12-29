#!/bin/sh
# Build an independently installable Android test package from macOS or Linux.
set -eu
cd "$(dirname "$0")/.."
cache="$PWD/target/android"
if [ -x "$cache/amazon-corretto-17.jdk/Contents/Home/bin/java" ]; then
    export JAVA_HOME="$cache/amazon-corretto-17.jdk/Contents/Home"
    export PATH="$JAVA_HOME/bin:$PATH"
fi
gradle="$PWD/android/gradlew"
if [ -x "$cache/gradle-8.10.2/bin/gradle" ]; then
    gradle="$cache/gradle-8.10.2/bin/gradle"
    export GRADLE_USER_HOME="$cache/gradle-home"
fi
if [ -d "$cache/sdk/build-tools/35.0.0" ]; then
    export ANDROID_HOME="$cache/sdk"
    export ANDROID_USER_HOME="$cache/android-home"
fi
tools="${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK directory}/build-tools/35.0.0"

python3 android/core.py
"$gradle" -p android -PsideBySide=true :other-engine:test :app:testDebugUnitTest :app:assembleDebug "$@"
apk=android/app/build/outputs/apk/debug/app-debug.apk
"$tools/apksigner" verify --verbose "$apk"
"$tools/zipalign" -c -P 16 4 "$apk"
python3 android/verify-apk.py "$apk"
"$tools/aapt2" dump badging "$apk" | grep "^package: name='com\.novelhub\.android\.debug'"
mkdir -p dist/android
name=NovelHub-debug-arm64-v8a.apk
cp "$apk" "dist/android/$name"
(cd dist/android && shasum -a 256 "$name" > "$name.sha256")
echo "APK: $PWD/dist/android/$name"
