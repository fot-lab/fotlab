#!/bin/bash
# Installs Android SDK Platform 25 + Build Tools 30.0.3 (+ legacy 25.0.2)
# + platform-tools via direct wget + unzip.
#
# Why not sdkmanager: inside BuildKit it exits 1 with only "FATAL" and no
# actionable message (its JAVA_HOME / proxy assumptions do not hold in a bare
# build stage). The dl.google.com archive URLs below are stable and verified.
#
# Layout fixups are mandatory: Google's zips unpack into a codename directory
# (android-7.1.1 / android-11.0.0), while AGP looks for the API level / revision
# (platforms/android-25, build-tools/30.0.3). Platform directories additionally
# need a source.properties — AGP 7 resolves the compileSdk target through it.
set -euo pipefail

die() { echo "FATAL: $*" >&2; exit 1; }
WGET="wget -q --tries=3 --timeout=60"

echo "=== Android SDK install (wget + unzip) ==="

mkdir -p "$ANDROID_SDK_ROOT"
cd "$ANDROID_SDK_ROOT"

# --- platform-tools ---
echo "[1/5] platform-tools ..."
$WGET "https://dl.google.com/android/repository/platform-tools-latest-linux.zip" -O /tmp/pt.zip \
    || die "platform-tools download failed"
unzip -q /tmp/pt.zip -d "$ANDROID_SDK_ROOT"
rm /tmp/pt.zip
test -x "$ANDROID_SDK_ROOT/platform-tools/adb" || die "FAIL: adb missing"

# --- platforms;android-25 ---
# platform-25_r01 has no android.jar (only stubs-src); r03 does (verified).
echo "[2/5] platforms;android-25 ..."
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

# AGP resolves compileSdk 25 through source.properties; the archive may not
# ship it under this layout, so make it explicit and deterministic.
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

# --- build-tools;30.0.3 (AGP 7.4 minimum) ---
echo "[3/5] build-tools;30.0.3 ..."
$WGET "https://dl.google.com/android/repository/build-tools_r30.0.3-linux.zip" -O /tmp/bt30.zip \
    || die "build-tools 30.0.3 download failed"
unzip -q -d "$ANDROID_SDK_ROOT/build-tools" /tmp/bt30.zip
rm /tmp/bt30.zip
if [ -d "$ANDROID_SDK_ROOT/build-tools/android-11" ]; then
    mv "$ANDROID_SDK_ROOT/build-tools/android-11" "$ANDROID_SDK_ROOT/build-tools/30.0.3"
elif [ -d "$ANDROID_SDK_ROOT/build-tools/android-11.0.0" ]; then
    mv "$ANDROID_SDK_ROOT/build-tools/android-11.0.0" "$ANDROID_SDK_ROOT/build-tools/30.0.3"
fi
test -x "$ANDROID_SDK_ROOT/build-tools/30.0.3/aapt2" \
    || die "FAIL: build-tools 30.0.3 aapt2 missing"
cat > "$ANDROID_SDK_ROOT/build-tools/30.0.3/source.properties" <<'EOF'
Pkg.Desc=Android SDK Build-Tools 30.0.3
Pkg.Revision=30.0.3
EOF

# --- build-tools;25.0.2 (kept: legacy aapt for the API-10 device path) ---
echo "[4/5] build-tools;25.0.2 ..."
$WGET "https://dl.google.com/android/repository/build-tools_r25.0.2-linux.zip" -O /tmp/bt.zip \
    || die "build-tools 25.0.2 download failed"
unzip -q -d "$ANDROID_SDK_ROOT/build-tools" /tmp/bt.zip
rm /tmp/bt.zip
if [ -d "$ANDROID_SDK_ROOT/build-tools/android-7.1.1" ]; then
    mv "$ANDROID_SDK_ROOT/build-tools/android-7.1.1" "$ANDROID_SDK_ROOT/build-tools/25.0.2"
fi
test -x "$ANDROID_SDK_ROOT/build-tools/25.0.2/aapt" \
    || die "FAIL: build-tools 25.0.2 aapt missing"

# --- cmdline-tools (for optional adb/sdkmanager use, installs nothing) ---
echo "[5/5] cmdline-tools 11076708 ..."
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