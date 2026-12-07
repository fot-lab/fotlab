FROM eclipse-temurin:8-jdk

# ---- Env ----
ENV DEBIAN_FRONTEND=noninteractive
ENV JAVA_HOME=/usr/local/openjdk-8
ENV ANDROID_SDK_ROOT=/opt/android
ENV PATH=$JAVA_HOME/bin:$PATH:$ANDROID_SDK_ROOT/cmdline-tools/latest/bin:$ANDROID_SDK_ROOT/platform-tools
ENV ANDROID_PLATFORM=android-10
ENV ANDROID_BUILD_TOOLS=25.0.2

LABEL maintainer "fotlab"
LABEL description "Android PMCA build toolchain — JDK 8 + Android SDK Platform 10 + Build Tools 25.0.2 (for Sony ILCE-7 / API Level 10)"
LABEL version "1.0.0"

# ---- Base deps ----
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        wget \
        unzip \
        git \
        ca-certificates \
        file \
    && rm -rf /var/lib/apt/lists/*

# ---- Android SDK (with archive fallback) ----
COPY scripts/install-sdk.sh /opt/
RUN chmod +x /opt/install-sdk.sh \
    && /opt/install-sdk.sh

# ---- Final smoke check ----
RUN set -e; \
    echo "=== Verification ==="; \
    ls -la "$ANDROID_SDK_ROOT/platforms/android-10/android.jar"; \
    ls -la "$ANDROID_SDK_ROOT/build-tools/25.0.2/aapt" 2>/dev/null \
        || ls -la "$ANDROID_SDK_ROOT/build-tools/25.0.2/aapt2"; \
    ls -la "$ANDROID_SDK_ROOT/platform-tools/adb"; \
    echo "=== All good ==="

WORKDIR /workspace
