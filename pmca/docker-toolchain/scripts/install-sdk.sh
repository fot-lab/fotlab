#!/bin/bash
# Installs Android SDK Platform 10 + Build Tools 25.0.2 + platform-tools.
#
# Strategy: try sdkmanager first (preferred). If it fails because Google has
# archived these old packages, fall back to direct zip downloads from
# dl.google.com. Every wget has explicit error handling so we don't silently
# exit from set -e on a single failed download.

# Deliberately NOT using `set -e` — we handle each failure explicitly via die().
set -uo pipefail

die() { echo "FATAL: $*" >&2; exit 1; }

WGET="wget -q --tries=3 --timeout=30"

echo "=== Android SDK install ==="

# --- 1. cmdline-tools ---
CMD_LINE_VERSION="11076708_latest"   # Nov 2024 release — can still install archived SDKs
echo "[1/4] Installing cmdline-tools ${CMD_LINE_VERSION} ..."
$WGET "https://dl.google.com/android/repository/commandlinetools-linux-${CMD_LINE_VERSION}.zip" \
    -O /tmp/cmdline-tools.zip || die "cmdline-tools download failed"
mkdir -p "$ANDROID_SDK_ROOT/cmdline-tools"
unzip -q -d "$ANDROID_SDK_ROOT/cmdline-tools" /tmp/cmdline-tools.zip \
    || die "cmdline-tools unzip failed"
mv "$ANDROID_SDK_ROOT/cmdline-tools/cmdline-tools" "$ANDROID_SDK_ROOT/cmdline-tools/latest"
rm /tmp/cmdline-tools.zip

export PATH="$ANDROID_SDK_ROOT/cmdline-tools/latest/bin:$ANDROID_SDK_ROOT/platform-tools:$PATH"

yes | sdkmanager --licenses > /dev/null 2>&1 || true

# --- 2. Try sdkmanager install ---
SDK_OK=true
echo "[2/4] Trying sdkmanager install (preferred path) ..."
if ! yes | sdkmanager --install \
        "platform-tools" \
        "platforms;android-10" \
        "build-tools;25.0.2" > /tmp/sdk-install.log 2>&1; then
    echo "sdkmanager exited with non-zero code — see /tmp/sdk-install.log"
    cat /tmp/sdk-install.log
    SDK_OK=false
fi

# Also treat "package not found" as failure even if exit code 0
if [ "$SDK_OK" = "true" ] && ! grep -q "Installing: platforms;android-10" /tmp/sdk-install.log; then
    echo "sdkmanager did not install android-10 — fallback needed"
    SDK_OK=false
fi

# --- 3. Fallback: direct zip download ---
if [ "$SDK_OK" != "true" ] || [ ! -f "$ANDROID_SDK_ROOT/platforms/android-10/android.jar" ]; then
    echo "[3/4] Falling back to direct zip download (Google may have archived these packages)"

    mkdir -p "$ANDROID_SDK_ROOT/platforms/android-10"
    mkdir -p "$ANDROID_SDK_ROOT/build-tools/25.0.2"
    mkdir -p "$ANDROID_SDK_ROOT/platform-tools"

    # Platform 10 — archive URL, may have nested platform/android-10/ layout
    echo "  Downloading platform-10_r02.zip ..."
    $WGET "https://dl.google.com/android/repository/platform-10_r02.zip" -O /tmp/platform-10.zip \
        || die "platform-10_r02.zip download failed — check if dl.google.com is reachable"
    unzip -q -d /tmp/p10 /tmp/platform-10.zip || die "platform-10.zip unzip failed"
    # Layout variants: `platforms/android-10/*` or `android-10/*`
    android10_src=$(find /tmp/p10 -type d -name "android-10" | head -1)
    if [ -n "$android10_src" ]; then
        cp -r "$android10_src"/* "$ANDROID_SDK_ROOT/platforms/android-10/" \
            || die "copy android-10 contents failed"
    else
        # Last-ditch: the zip may unpack files directly
        cp -r /tmp/p10/* "$ANDROID_SDK_ROOT/platforms/android-10/" 2>/dev/null || true
    fi
    rm -rf /tmp/p10 /tmp/platform-10.zip

    # Build Tools 25.0.2 — archive URL
    echo "  Downloading build-tools_r25.0.2-linux.zip ..."
    $WGET "https://dl.google.com/android/repository/build-tools_r25.0.2-linux.zip" -O /tmp/bt25.zip \
        || die "build-tools_r25.0.2-linux.zip download failed"
    unzip -q -d "$ANDROID_SDK_ROOT/build-tools/25.0.2" /tmp/bt25.zip \
        || die "build-tools unzip failed"
    rm /tmp/bt25.zip

    # Platform Tools
    echo "  Downloading platform-tools-latest-linux.zip ..."
    $WGET "https://dl.google.com/android/repository/platform-tools-latest-linux.zip" -O /tmp/pt.zip \
        || die "platform-tools download failed"
    unzip -q -d "$ANDROID_SDK_ROOT" /tmp/pt.zip || die "platform-tools unzip failed"
    rm /tmp/pt.zip

    echo "[3/4] Fallback install complete"
else
    echo "[3/4] sdkmanager install succeeded — no fallback needed"
fi

# --- 4. Verify ---
echo "[4/4] Final verification ..."
test -f "$ANDROID_SDK_ROOT/platforms/android-10/android.jar" \
    || die "FAIL: android-10.jar missing at $ANDROID_SDK_ROOT/platforms/android-10/"
test -x "$ANDROID_SDK_ROOT/build-tools/25.0.2/aapt" \
    || test -x "$ANDROID_SDK_ROOT/build-tools/25.0.2/aapt2" \
    || die "FAIL: aapt/aapt2 missing at $ANDROID_SDK_ROOT/build-tools/25.0.2/"
test -x "$ANDROID_SDK_ROOT/platform-tools/adb" \
    || die "FAIL: adb missing at $ANDROID_SDK_ROOT/platform-tools/"

echo "=== Android SDK install complete ==="
