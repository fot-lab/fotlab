#!/bin/bash
# Installs Android SDK Platform 25 + Build Tools 25.0.2 + platform-tools
# via direct wget + unzip. sdkmanager silently failed on platforms;android-25
# inside the container with no usable error message (exit 1, just "FATAL").
# Using known-working dl.google.com direct URLs instead — both zip files were
# verified 200 OK from the dl.google.com repository.
set -euo pipefail

die() { echo "FATAL: $*" >&2; exit 1; }
WGET="wget -q --tries=3 --timeout=60"

echo "=== Android SDK install (wget + unzip) ==="

mkdir -p "$ANDROID_SDK_ROOT"
cd "$ANDROID_SDK_ROOT"

# --- platform-tools ---
echo "[1/4] platform-tools ..."
$WGET "https://dl.google.com/android/repository/platform-tools-latest-linux.zip" -O /tmp/pt.zip \
    || die "platform-tools download failed"
unzip -q /tmp/pt.zip -d "$ANDROID_SDK_ROOT"
rm /tmp/pt.zip
test -x "$ANDROID_SDK_ROOT/platform-tools/adb" || die "FAIL: adb missing"

# --- platforms;android-25 ---
# platform-25_r01 has no android.jar (only stubs-src); use r03 which has it (33MB, verified locally).
# All Google platform zips unpack to an android-X.Y.Z/ directory — rename to android-25 for SDK layout.
echo "[2/4] platforms;android-25 ..."
$WGET "https://dl.google.com/android/repository/platform-25_r03.zip" -O /tmp/plat25.zip \
    || die "platform-25 download failed"
mkdir -p "$ANDROID_SDK_ROOT/platforms"
unzip -q -d "$ANDROID_SDK_ROOT/platforms" /tmp/plat25.zip
rm /tmp/plat25.zip
if [ -d "$ANDROID_SDK_ROOT/platforms/android-7.1.1" ]; then
    mv "$ANDROID_SDK_ROOT/platforms/android-7.1.1" "$ANDROID_SDK_ROOT/platforms/android-25"
fi
test -f "$ANDROID_SDK_ROOT/platforms/android-25/android.jar" \
    || die "FAIL: android-25.jar missing after rename"

# --- build-tools;25.0.2 ---
echo "[3/4] build-tools;25.0.2 ..."
$WGET "https://dl.google.com/android/repository/build-tools_r25.0.2-linux.zip" -O /tmp/bt.zip \
    || die "build-tools 25.0.2 download failed"
mkdir -p "$ANDROID_SDK_ROOT/build-tools"
unzip -q -d "$ANDROID_SDK_ROOT/build-tools" /tmp/bt.zip
# Google zips use android-7.1.1/ but the path must be 25.0.2 for sdk layout
if [ -d "$ANDROID_SDK_ROOT/build-tools/android-7.1.1" ]; then
    mv "$ANDROID_SDK_ROOT/build-tools/android-7.1.1" "$ANDROID_SDK_ROOT/build-tools/25.0.2"
fi
rm /tmp/bt.zip
test -x "$ANDROID_SDK_ROOT/build-tools/25.0.2/aapt" \
    || test -x "$ANDROID_SDK_ROOT/build-tools/25.0.2/aapt2" \
    || die "FAIL: aapt/aapt2 missing"

# --- cmdline-tools (for future optional use, does not auto-install anything) ---
echo "[4/4] cmdline-tools 11076708 ..."
$WGET "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip" -O /tmp/cmd.zip \
    || die "cmdline-tools download failed"
mkdir -p "$ANDROID_SDK_ROOT/cmdline-tools/latest"
unzip -q -o -d "$ANDROID_SDK_ROOT/cmdline-tools/latest" /tmp/cmd.zip
# cmdline-tools zip creates cmdline-tools/ inside; flatten to latest/
if [ -d "$ANDROID_SDK_ROOT/cmdline-tools/latest/cmdline-tools" ]; then
    mv "$ANDROID_SDK_ROOT/cmdline-tools/latest/cmdline-tools"/* \
       "$ANDROID_SDK_ROOT/cmdline-tools/latest/"
    rmdir "$ANDROID_SDK_ROOT/cmdline-tools/latest/cmdline-tools"
fi
rm /tmp/cmd.zip

echo "=== Android SDK install complete ==="
