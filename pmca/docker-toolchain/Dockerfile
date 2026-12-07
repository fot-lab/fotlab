FROM eclipse-temurin:17-jdk

# ---- Env ----
ENV DEBIAN_FRONTEND=noninteractive
# JAVA_HOME discovered at runtime (Temurin path varies by release).
ENV ANDROID_SDK_ROOT=/opt/android
ENV GRADLE_HOME=/opt/gradle
ENV PATH=$ANDROID_SDK_ROOT/cmdline-tools/latest/bin:$ANDROID_SDK_ROOT/platform-tools:/opt/gradle/bin:$PATH
ENV ANDROID_PLATFORM=android-25
ENV ANDROID_BUILD_TOOLS=30.0.3

LABEL maintainer "fotlab"
LABEL description "Android PMCA build toolchain — JDK 17 (Gradle) + JDK 8 (javac -source 6) + Android SDK Platform 25 + Build Tools 30.0.3 + Gradle 7.6.4 (compileSdk 25, minSdk 10, Java 6 bytecode)"
LABEL version "1.8.0"

# ---- Base deps + JDK 8 (for javac -source 6, last JDK that supports it) ----
# Gradle 7.6.4 + AGP 7.4.2 run on the base JDK 17 (Gradle 7 needs JDK 11+).
# compileJava tasks fork to JDK 8 javac so we can target Java 6 bytecode
# (Dalvik API 10 natively accepts class major 50).
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        wget \
        unzip \
        git \
        openssh-client \
        ca-certificates \
        file \
        openjdk-8-jdk \
    && rm -rf /var/lib/apt/lists/* \
    && java_home="$(dirname $(dirname $(readlink -f $(which java))))" \
    && echo "Discovered JAVA_HOME=$java_home" \
    && echo "export JAVA_HOME=$java_home" >> /etc/profile.d/java_home.sh \
    && echo "export PATH=\$JAVA_HOME/bin:\$PATH" >> /etc/profile.d/java_home.sh \
    && echo "JAVA_HOME=$java_home" > /tmp/java_home.env \
    && jdk8_home="$(dirname $(dirname $(readlink -f $(which javac 8>/dev/null || find /usr/lib/jvm -name javac -path '*bin*' 2>/dev/null | head -1))))" \
    && echo "export JDK8_HOME=$jdk8_home" >> /etc/profile.d/java_home.sh \
    && echo "JDK8_HOME=$jdk8_home" > /tmp/jdk8_home.env \
    && echo "Gradle/AGP will use JDK 17, JavaCompile tasks will fork to JDK 8 at $jdk8_home"

# ---- Gradle 7.6.4 ----
# AGP 7.5.1 requires Gradle 7.5+; 7.6.4 is the last stable in the 7.x line.
RUN set -e; \
    . /etc/profile.d/java_home.sh; \
    wget -q "https://services.gradle.org/distributions/gradle-7.6.4-bin.zip" -O /tmp/gradle.zip; \
    unzip -q -d /opt /tmp/gradle.zip; \
    mv /opt/gradle-7.6.4 /opt/gradle; \
    rm /tmp/gradle.zip; \
    gradle --version 2>&1 | head -3

# ---- Android SDK ----
COPY scripts/install-sdk.sh /opt/
RUN chmod +x /opt/install-sdk.sh \
    && /opt/install-sdk.sh

# ---- Final smoke check ----
RUN set -e; \
    . /etc/profile.d/java_home.sh; \
    echo "=== Verification ==="; \
    java -version 2>&1 | head -1; \
    echo "JDK8_HOME=$JDK8_HOME"; \
    "$JDK8_HOME/bin/javac" -version 2>&1; \
    gradle --version 2>&1 | head -1; \
    ls -la "$ANDROID_SDK_ROOT/platforms/android-25/android.jar"; \
    grep "AndroidVersion.ApiLevel=25" "$ANDROID_SDK_ROOT/platforms/android-25/source.properties"; \
    ls -la "$ANDROID_SDK_ROOT/build-tools/30.0.3/aapt2"; \
    ls -la "$ANDROID_SDK_ROOT/build-tools/30.0.3/aapt"; \
    ls -la "$ANDROID_SDK_ROOT/platform-tools/adb"; \
    echo "=== All good ==="

WORKDIR /workspace
