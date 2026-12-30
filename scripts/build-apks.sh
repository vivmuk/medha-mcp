#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
export ANDROID_SDK_ROOT="${ANDROID_HOME}"
export PATH="$ANDROID_HOME/platform-tools:$PATH"

echo "==> Building native Kotlin APKs (:wear and :mobile)..."
gradle -p "$ROOT_DIR/android" :wear:assembleDebug :mobile:assembleDebug --no-daemon

mkdir -p "$ROOT_DIR/dist-apks"
cp "$ROOT_DIR/android/wear/build/outputs/apk/debug/wear-debug.apk" "$ROOT_DIR/dist-apks/medha-wear.apk"
cp "$ROOT_DIR/android/mobile/build/outputs/apk/debug/mobile-debug.apk" "$ROOT_DIR/dist-apks/medha-mobile.apk"

ls -lh "$ROOT_DIR/dist-apks/"

AAPT2="$(find "$ANDROID_HOME/build-tools" -name aapt2 | sort -V | tail -n 1 || true)"
if [[ -n "$AAPT2" ]]; then
  echo "==> Verifying Wear OS APK manifest/permissions:"
  "$AAPT2" dump badging "$ROOT_DIR/dist-apks/medha-wear.apk" | grep -E "^(package:|sdkVersion:|targetSdkVersion:|uses-permission:|application-label:)" | head -n 20
  echo "==> Verifying Mobile APK manifest/permissions:"
  "$AAPT2" dump badging "$ROOT_DIR/dist-apks/medha-mobile.apk" | grep -E "^(package:|sdkVersion:|targetSdkVersion:|uses-permission:|application-label:)" | head -n 20
fi
echo "==> Done! APKs ready in $ROOT_DIR/dist-apks/"
