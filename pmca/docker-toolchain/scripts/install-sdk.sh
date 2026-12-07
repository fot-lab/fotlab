#!/bin/bash
# Installs Android SDK Platform 25 + Build Tools 25.0.2 + platform-tools.
#
# Platform 25 and Build Tools 25.0.2 are publicly downloadable from
# dl.google.com. Platform 10 was archived (404 on all naming variants), so
# we use compileSdk 25 + minSdk 10 — pmca is pure Java PTP protocol code
# with no API 11+ dependencies, so the APK runs fine on Android 2.3.7.

# Deliberately NOT using `set -e` — we handle failures explicitly via die().
set -uo pipefail

die() { echo "FATAL: $*" >&2; exit 1; }

WGET="wget -q --tries=3 --timeout=30"

echo "=== Android SDK install ==="

# --- 1. cmdline-tools ---
CMD_LINE_VERSION="11076708_latest"
echo "[1/3] Installing cmdline-tools ${CMD_LINE_VERSION} ..."
$WGET "https://dl.google.com/android/repository/commandlinetools-linux-${CMD_LINE_VERSION}.zip" \
    -O /tmp/cmdline-tools.zip || die "cmdline-tools download failed"
mkdir -p "$ANDROID_SDK_ROOT/cmdline-tools"
unzip -q -d "$ANDROID_SDK_ROOT/cmdline-tools" /tmp/cmdline-tools.zip \
    || die "cmdline-tools unzip failed"
mv "$ANDROID_SDK_ROOT/cmdline-tools/cmdline-tools" "$ANDROID_SDK_ROOT/cmdline-tools/latest"
rm /tmp/cmdline-tools.zip

export PATH="$ANDROID_SDK_ROOT/cmdline-tools/latest/bin:$ANDROID_SDK_ROOT/platform-tools:$PATH"

yes | sdkmanager --licenses > /dev/null 2>&1 || true

# --- 2. sdkmanager install ---
echo "[2/3] Installing platform-tools, platforms;android-25, build-tools;25.0.2 ..."
if ! yes | sdkmanager --install \
        "platform-tools" \
        "platforms;android-25" \
        "build-tools;25.0.2"; then
    die "sdkmanager install failed"
fi

# --- 3. Verify ---
echo "[3/3] Verification ..."
test -f "$ANDROID_SDK_ROOT/platforms/android-25/android.jar" \
    || die "FAIL: android-25.jar missing"
test -x "$ANDROID_SDK_ROOT/build-tools/25.0.2/aapt" \
    || test -x "$ANDROID_SDK_ROOT/build-tools/25.0.2/aapt2" \
    || die "FAIL: aapt/aapt2 missing"
test -x "$ANDROID_SDK_ROOT/platform-tools/adb" \
    || die "FAIL: adb missing"

echo "=== Android SDK install complete ==="
