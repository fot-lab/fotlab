#!/bin/bash
# Installs Android SDK Platform 25 + Build Tools 25.0.2 + platform-tools
# + cmdline-tools via direct wget + unzip.
#
# Only one build-tools version (25.0.2) — matches compileSdk 25. It ships
# both aapt, aapt2 and dx, so AGP 7.4.2 is fully functional on it.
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
# platform-25_r01 has no android.jar (only stubs-src); r03 does (verified).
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
cat > "$ANDROID_SDK_ROOT/platforms/android-25/source.properties" <<'EOF'
Pkg.Desc=Android SDK Platform 25
Pkg.Revision=3
AndroidVersion.ApiLevel=25
AndroidVersion.CodeName=
AndroidVersion.ExtensionLevel=0
Layoutlib.Api=10
Layoutlib.Revision=1
Platform.Version=7.1.1
EOF

# --- build-tools;25.0.2 (matches compileSdk 25) ---
echo "[3/4] build-tools;25.0.2 ..."
$WGET "https://dl.google.com/android/repository/build-tools_r25.0.2-linux.zip" -O /tmp/bt.zip \
    || die "build-tools 25.0.2 download failed"
unzip -q -d "$ANDROID_SDK_ROOT/build-tools" /tmp/bt.zip
rm /tmp/bt.zip
if [ -d "$ANDROID_SDK_ROOT/build-tools/android-7.1.1" ]; then
    mv "$ANDROID_SDK_ROOT/build-tools/android-7.1.1" "$ANDROID_SDK_ROOT/build-tools/25.0.2"
fi
test -x "$ANDROID_SDK_ROOT/build-tools/25.0.2/aapt" \
    || die "FAIL: build-tools 25.0.2 aapt missing"
test -x "$ANDROID_SDK_ROOT/build-tools/25.0.2/aapt2" \
    || die "FAIL: build-tools 25.0.2 aapt2 missing"
cat > "$ANDROID_SDK_ROOT/build-tools/25.0.2/source.properties" <<'EOF'
Pkg.Desc=Android SDK Build-Tools 25.0.2
Pkg.Revision=25.0.2
EOF

# --- cmdline-tools (optional, installs nothing) ---
echo "[4/4] cmdline-tools 11076708 ..."
$WGET "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip" -O /tmp/cmd.zip \
    || die "cmdline-tools download failed"
mkdir -p "$ANDROID_SDK_ROOT/cmdline-tools/latest"
unzip -q -o -d "$ANDROID_SDK_ROOT/cmdline-tools/latest" /tmp/cmd.zip
if [ -d "$ANDROID_SDK_ROOT/cmdline-tools/latest/cmdline-tools" ]; then
    mv "$ANDROID_SDK_ROOT/cmdline-tools/latest/cmdline-tools"/* \
       "$ANDROID_SDK_ROOT/cmdline-tools/latest/"
    rmdir "$ANDROID_SDK_ROOT/cmdline-tools/latest/cmdline-tools"
fi
rm /tmp/cmd.zip

echo "=== Android SDK install complete ==="