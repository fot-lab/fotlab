FROM eclipse-temurin:8-jdk

# ---- Env ----
ENV DEBIAN_FRONTEND=noninteractive
# JAVA_HOME is discovered from the Temurin image at runtime (below),
# not hardcoded — the actual path varies by Temurin release version.
ENV ANDROID_SDK_ROOT=/opt/android
ENV GRADLE_HOME=/opt/gradle
ENV ANDROID_PLATFORM=android-10
ENV ANDROID_BUILD_TOOLS=25.0.2

LABEL maintainer "fotlab"
LABEL description "Android PMCA build toolchain — JDK 8 + Android SDK Platform 10 + Build Tools 25.0.2 + Gradle 2.14.1 (for Sony ILCE-7 / API Level 10)"
LABEL version "1.2.0"

# ---- Base deps + discover JAVA_HOME ----
# Temurin images set JAVA_HOME but we re-export it to make sure PATH
# and subsequent RUN layers see the same value.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        wget \
        unzip \
        git \
        ca-certificates \
        file \
    && rm -rf /var/lib/apt/lists/* \
    && java_home="$(dirname $(dirname $(readlink -f $(which java))))" \
    && echo "Discovered JAVA_HOME=$java_home" \
    && echo "export JAVA_HOME=$java_home" >> /etc/profile.d/java_home.sh \
    && echo "export PATH=\$JAVA_HOME/bin:\$PATH" >> /etc/profile.d/java_home.sh \
    && echo "JAVA_HOME=$java_home" > /tmp/java_home.env

# ---- Gradle 2.14.1 ----
# AGP 2.2.3 REQUIRES Gradle 2.14.x — newer Gradles (3.x+) crash with
# "Could not resolve type id 'ArtifactResolutionResult'".
RUN set -e; \
    . /etc/profile.d/java_home.sh; \
    wget -q "https://services.gradle.org/distributions/gradle-2.14.1-bin.zip" -O /tmp/gradle.zip; \
    unzip -q -d /opt /tmp/gradle.zip; \
    mv /opt/gradle-2.14.1 /opt/gradle; \
    rm /tmp/gradle.zip; \
    gradle --version 2>&1 | head -3

# Make JAVA_HOME / GRADLE_HOME persist as ENV so CMD / ENTRYPOINT layers
# and docker run -e inherit them.
ENV GRADLE_HOME=/opt/gradle
ENV PATH=$ANDROID_SDK_ROOT/cmdline-tools/latest/bin:$ANDROID_SDK_ROOT/platform-tools:/opt/gradle/bin:$PATH

# ---- Android SDK (with archive fallback) ----
COPY scripts/install-sdk.sh /opt/
RUN chmod +x /opt/install-sdk.sh \
    && /opt/install-sdk.sh

# ---- Final smoke check ----
RUN set -e; \
    echo "=== Verification ==="; \
    java -version 2>&1 | head -1; \
    gradle --version 2>&1 | head -1; \
    ls -la "$ANDROID_SDK_ROOT/platforms/android-10/android.jar"; \
    ls -la "$ANDROID_SDK_ROOT/build-tools/25.0.2/aapt" 2>/dev/null \
        || ls -la "$ANDROID_SDK_ROOT/build-tools/25.0.2/aapt2"; \
    ls -la "$ANDROID_SDK_ROOT/platform-tools/adb"; \
    echo "=== All good ==="

WORKDIR /workspace
