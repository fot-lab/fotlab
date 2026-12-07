# Android PMCA Toolchain — Docker 镜像设计

> **现状（2026-12-07）**：本文记录的是最初 "JDK 8 + AGP 2.2.3 + platform 10" 方案的设计推演，
> 已被实际实现取代。当前落地的工具链为 **JDK 17 + Gradle 7.6.4 + AGP 7.4.2 + compileSdk 25
> + build-tools 30.0.3 + minSdk 10**，实现在 `pmca/docker-toolchain/Dockerfile`、
> `pmca/docker-toolchain/scripts/install-sdk.sh` 和 `pmca/build.gradle`。两者结论一致：
> pmca 必须与主工程工具链彻底隔离，并在专用镜像内构建。下文涉及 JDK 8 / platform 10 /
> build-tools 25.0.2 / sdkmanager 的部分仅作历史参考，阅读时以当前代码为准。

> 状态: 已实现（工具链版本见上）
> 关联设计: `pmca/agents/design/toolchain-ilce7m1.md`, `pmca/agents/design/architecture.md`
> 关联 Action 规则: `rules/ACTION.md`

---

## 1. 问题背景

`pmca` 模块当前仍通过主工程 Gradle 构建（AGP 8.7.3 / JDK 17 / SDK 36 / Kotlin 2.0），
但 `ilce7m1` flavor 目标设备是 **Sony ILCE-7 (Android 2.3.7 / API 10)**。两者存在不可调和的
工具链冲突（详见 `toolchain-ilce7m1.md` 冲突矩阵）：

| 组件 | API 10 需要 | 现有 | 冲突点 |
|------|------------|------|--------|
| AGP | 2.2.3 | 8.7.3 | AGP 8.x 强制 minSdk ≥ 21 |
| JDK | 8 (Temurin) | 17 | AGP 2.x 在 JDK 9+ 崩溃 |
| Gradle | 2.14.1 | 8.14.5 | AGP 2.x 要求 Gradle 2.14.x |
| compileSdk | 10 | 36 | 需 android-10.jar |
| buildTools | 25.0.2 | 36.0.0 | 25.x 是最后支持 compileSdk 10 的版本 |
| Kotlin | 1.3.72 或纯 Java | 2.0 | Kotlin 2.0 强制 jvmTarget ≥ 1.8 |

**结论**: AGP 8.x 在配置阶段就会拒绝 minSdk 10，pmca 必须从主 Gradle 工程分离出来，
拥有独立的工具链、独立的 Gradle Wrapper 和独立的 CI workflow。

---

## 2. 现有 Docker 基础设施现状

本仓库已有两条独立的 Docker pipeline，均不相互触发：

### 2.1 现有 docker-android（Emulator Runtime）

| 维度 | 值 |
|------|-----|
| workflow | `.github/workflows/docker-android.yaml` |
| 源码位置 | `external/docker-android/`（git submodule） |
| 用途 | Android Emulator 运行时镜像 |
| 消费者 | `smoke_emulator.yaml`（匿名 pull，公开包） |
| 发布 | `ghcr.io/fot-lab/docker-android:api-33` |
| 基础镜像 | `eclipse-temurin:25` |
| 内容 | Emulator system-image + Xvfb/KVM/GPU 依赖 + `start-emulator.sh` ENTRYPOINT |
| 触发隔离 | 仅 `external/docker-android/**` 或自身变更时运行 |
| 主 CI 解耦 | `build.yaml` 用 `paths-ignore` 排除 `external/docker-android/**` |

### 2.2 可复用 vs 不可复用

| 项目 | 可复用 | 不可复用 |
|------|--------|---------|
| Workflow 发布模板（Buildx + GHCR push + metadata-action） | ✅ | — |
| 外部 submodule 组织模式 | ✅（可选，本文改用直接放在仓库内） | — |
| `install_sdk` / `locate_sdk` composite action | — | ❌ 硬编码 runner prebuilt SDK 36 路径 |
| `build_gradle.yaml` reusable workflow | — | ❌ 硬编码 AGP 8.x / JDK 17 / SDK 36 |
| Dockerfile 本身 | — | ❌ Emulator runtime vs 构建工具链，完全不同 |

---

## 3. 设计目标

### 3.1 android-pmca-toolchain 镜像

| 维度 | 值 |
|------|-----|
| 用途 | **构建工具链**（不是 Emulator runtime） |
| 基础镜像 | `eclipse-temurin:8-jdk` |
| Android SDK | Platform 10 + Build Tools 25.0.2 + platform-tools |
| Gradle | 预缓存 2.14.1（镜像构建时预热 wrapper dist） |
| ENTRYPOINT | 空（默认 shell `/bin/bash`，供 `gradle` 命令使用） |
| 发布 | `ghcr.io/fot-lab/android-pmca-toolchain:api-10` |
| 消费者 | 改造后的 `pmca_build.yaml`（`container:` 拉取） |

### 3.2 架构分离

```
external/
├── docker-android/              ← 现有，保持不变
│   ├── Dockerfile               (JDK 25 + Emulator runtime)
│   └── ...
└── (其他 submodule)

pmca/
├── docker-toolchain/            ← 新建，pmca 专属
│   ├── Dockerfile
│   └── scripts/
│       └── install-sdk.sh
├── agents/design/               ← 设计文档
├── agents/action/               ← 本文档 + BUILD.md
└── src/                         ← 业务代码

.github/workflows/
├── docker-android.yaml          ← 现有，不改动
├── docker-pmca-toolchain.yaml   ← 新建：镜像构建 pipeline
├── build.yaml                   ← 现有，不改动（paths-ignore 已含 pmca）
├── pmca_build.yaml              ← 改造：container 内构建
├── build_gradle.yaml            ← 现有，不改动
└── (其他现有 workflow)
```

### 3.3 门禁隔离矩阵

| 触发路径 | docker-android.yaml | docker-pmca-toolchain.yaml | build.yaml | pmca_build.yaml |
|----------|:--:|:--:|:--:|:--:|
| `external/docker-android/**` | ✅ | ❌ | ❌ (ignore) | ❌ |
| `pmca/docker-toolchain/**` | ❌ | ✅ | ❌ | ❌ |
| `pmca/**` (非 docker-toolchain) | ❌ | ❌ | ❌ (ignore) | ✅ |
| `app/**`, 根目录 Gradle 等 | ❌ | ❌ | ✅ | ❌ |
| `.github/workflows/docker-pmca-toolchain.yaml` | ❌ | ✅ | ❌ | ❌ |

**关键**: 没有任何 workflow 的 paths 或 paths-ignore 被修改以容纳新 pipeline。
`build.yaml` 已通过 `paths-ignore` 排除 `pmca/**`，pmca 的任何变更（包括 docker-toolchain）
都不会误触发主 app CI。

---

## 4. Dockerfile 详细设计

### 4.1 基础镜像选择

```dockerfile
FROM eclipse-temurin:8-jdk
```

- 必须用完整 JDK 8（不是 JRE），AGP 2.2.3 需要 Java 编译器
- **绝对不能用 JDK 11+** — AGP 2.x 在 modules 系统上崩溃（已知问题）

### 4.2 Android SDK 安装策略

Google Repository 会逐步归档旧版本 SDK。`platforms;android-10` 和 `build-tools;25.0.2`
可能已从 sdkmanager 默认通道隐藏。Dockerfile 采用**双通道策略**：

**通道 1 (优先)**: `sdkmanager --install "platforms;android-10" "build-tools;25.0.2"`

**通道 2 (fallback)**: 如果 sdkmanager 报 package not found，手动下载归档 zip：

| 组件 | 归档 zip URL | 解压目标 |
|------|-------------|---------|
| Platform 10 | `https://dl.google.com/android/repository/platform-10_r02.zip` | `$ANDROID_SDK_ROOT/platforms/android-10/` |
| Build Tools 25.0.2 | `https://dl.google.com/android/repository/build-tools_r25.0.2-linux.zip` | `$ANDROID_SDK_ROOT/build-tools/25.0.2/` |
| Platform Tools | `https://dl.google.com/android/repository/platform-tools-latest-linux.zip` | `$ANDROID_SDK_ROOT/platform-tools/` |

### 4.3 Gradle 预热

```bash
# 预下载 Gradle 2.14.1 到 wrapper dist 缓存
mkdir -p /root/.gradle/wrapper/dists
cd /tmp && gradle wrapper --gradle-version 2.14.1
```

这样 pmca 独立工程首次执行 `./gradlew` 时不需要重新下载 wrapper。
注意：镜像构建时不安装 AGP 2.2.3 — AGP 是 Gradle 插件，Gradle 在构建时自动从
mavenCentral 拉取。

### 4.4 完整 Dockerfile

```dockerfile
FROM eclipse-temurin:8-jdk

ENV DEBIAN_FRONTEND=noninteractive
ENV JAVA_HOME=/usr/local/openjdk-8
ENV ANDROID_SDK_ROOT=/opt/android
ENV PATH=$JAVA_HOME/bin:$PATH:$ANDROID_SDK_ROOT/cmdline-tools/latest/bin:$ANDROID_SDK_ROOT/platform-tools
ENV ANDROID_PLATFORM=android-10
ENV ANDROID_BUILD_TOOLS=25.0.2

# 基础依赖
RUN apt-get update && apt-get install -y --no-install-recommends \
    wget unzip git ca-certificates file \
    && rm -rf /var/lib/apt/lists/*

# Android SDK 安装（含 fallback）
COPY scripts/install-sdk.sh /opt/
RUN chmod +x /opt/install-sdk.sh && /opt/install-sdk.sh

# 验证关键组件
RUN test -f $ANDROID_SDK_ROOT/platforms/android-10/android.jar \
    || (echo "ERROR: android-10.jar not found" && exit 1)
RUN test -x $ANDROID_SDK_ROOT/build-tools/25.0.2/aapt \
    || (echo "ERROR: aapt (build-tools 25.0.2) not found" && exit 1)

WORKDIR /workspace
```

### 4.5 install-sdk.sh

```bash
#!/bin/bash
set -euo pipefail

echo "=== Installing Android SDK ==="

# --- 1. Download cmdline-tools ---
CMD_LINE_VERSION="11076708_latest"   # 2024-11 版，可安装旧版 SDK
wget -q "https://dl.google.com/android/repository/commandlinetools-linux-${CMD_LINE_VERSION}.zip" -O /tmp/cmdline-tools.zip
mkdir -p $ANDROID_SDK_ROOT/cmdline-tools
unzip -q -d $ANDROID_SDK_ROOT/cmdline-tools /tmp/cmdline-tools.zip
mv $ANDROID_SDK_ROOT/cmdline-tools/cmdline-tools $ANDROID_SDK_ROOT/cmdline-tools/latest
rm /tmp/cmdline-tools.zip

yes | sdkmanager --licenses > /dev/null 2>&1 || true

# --- 2. Try sdkmanager install (preferred path) ---
SDK_OK=true
if ! yes | sdkmanager --install "platform-tools" \
    "platforms;android-10" \
    "build-tools;25.0.2" 2>&1 | tee /tmp/sdk-install.log; then
    SDK_OK=false
fi

# --- 3. Fallback: direct zip download ---
if [ "$SDK_OK" != "true" ] || [ ! -f "$ANDROID_SDK_ROOT/platforms/android-10/android.jar" ]; then
    echo "sdkmanager failed or incomplete — falling back to direct zip download"

    mkdir -p $ANDROID_SDK_ROOT/platforms/android-10
    mkdir -p $ANDROID_SDK_ROOT/build-tools/25.0.2
    mkdir -p $ANDROID_SDK_ROOT/platform-tools

    # Platform 10
    wget -q "https://dl.google.com/android/repository/platform-10_r02.zip" -O /tmp/platform-10.zip
    unzip -q -d /tmp/p10 /tmp/platform-10.zip
    cp -r /tmp/p10/*/* $ANDROID_SDK_ROOT/platforms/android-10/ 2>/dev/null \
        || cp -r /tmp/p10/platforms/android-10/* $ANDROID_SDK_ROOT/platforms/android-10/ 2>/dev/null \
        || true
    rm -rf /tmp/p10 /tmp/platform-10.zip

    # Build Tools 25.0.2
    wget -q "https://dl.google.com/android/repository/build-tools_r25.0.2-linux.zip" -O /tmp/bt25.zip
    unzip -q -d $ANDROID_SDK_ROOT/build-tools/25.0.2 /tmp/bt25.zip
    rm /tmp/bt25.zip

    # Platform Tools
    wget -q "https://dl.google.com/android/repository/platform-tools-latest-linux.zip" -O /tmp/pt.zip
    unzip -q -d $ANDROID_SDK_ROOT /tmp/pt.zip
    rm /tmp/pt.zip
fi

# --- 4. Verify ---
echo "=== Verification ==="
ls -la $ANDROID_SDK_ROOT/platforms/android-10/android.jar
ls -la $ANDROID_SDK_ROOT/build-tools/25.0.2/aapt 2>/dev/null || ls -la $ANDROID_SDK_ROOT/build-tools/25.0.2/aapt2
ls -la $ANDROID_SDK_ROOT/platform-tools/adb
echo "=== Android SDK install complete ==="
```

---

## 5. Workflow 设计

### 5.1 docker-pmca-toolchain.yaml（镜像构建）

复用 `docker-android.yaml` 的发布模式：Buildx + GHCR + metadata-action + GHA cache。

触发: `push main` 或 `pull_request` 时，以下路径变化：
- `pmca/docker-toolchain/**`
- `.github/workflows/docker-pmca-toolchain.yaml`

**关键约束**: 不修改任何现有 workflow 的 paths/paths-ignore。

```yaml
name: Android PMCA Toolchain

on:
  push:
    branches: [main]
    paths:
      - 'pmca/docker-toolchain'
      - 'pmca/docker-toolchain/**'
      - '.github/workflows/docker-pmca-toolchain.yaml'
  pull_request:
    branches: [main]
    paths:
      - 'pmca/docker-toolchain'
      - 'pmca/docker-toolchain/**'
      - '.github/workflows/docker-pmca-toolchain.yaml'

permissions:
  contents: read
  packages: write

jobs:
  build-and-push:
    name: Build & push android-pmca-toolchain (GHCR)
    runs-on: ubuntu-26.04
    steps:
      - name: Check out repository
        uses: actions/checkout@v7
        with:
          fetch-depth: 1
          submodules: false

      - name: Log in to GitHub Container Registry
        uses: docker/login-action@v3
        with:
          registry: ghcr.io
          username: ${{ github.actor }}
          password: ${{ secrets.GITHUB_TOKEN }}

      - name: Set up Docker Buildx
        uses: docker/setup-buildx-action@v3

      - name: Extract image metadata
        id: meta
        uses: docker/metadata-action@v5
        with:
          images: ghcr.io/${{ github.repository_owner }}/android-pmca-toolchain
          tags: |
            type=raw,value=api-10,enable=${{ github.ref == 'refs/heads/main' }}
            type=ref,event=branch
            type=sha

      - name: Build and push
        uses: docker/build-push-action@v6
        with:
          context: pmca/docker-toolchain
          file: pmca/docker-toolchain/Dockerfile
          push: ${{ github.event_name != 'pull_request' }}
          tags: ${{ steps.meta.outputs.tags }}
          labels: ${{ steps.meta.outputs.labels }}
          cache-from: type=gha
          cache-to: type=gha,mode=max
```

### 5.2 pmca_build.yaml 改造（消费镜像）

改造前: 调用 `build_gradle.yaml`（硬编码 AGP 8.x / JDK 17 / SDK 36）

改造后: 自身变成 container job，在容器内运行独立 Gradle。

```yaml
name: pmca Build

on:
  push:
    branches: [main]
    paths:
      - 'pmca/**'
      - '.github/workflows/pmca_build.yaml'
  pull_request:
    branches: [main]
    paths:
      - 'pmca/**'
      - '.github/workflows/pmca_build.yaml'
  workflow_dispatch:

concurrency:
  group: ${{ github.workflow }}-${{ github.ref }}
  cancel-in-progress: true

permissions:
  contents: read

jobs:
  apk:
    name: pmca APK (ilce7m1)
    runs-on: ubuntu-26.04
    container:
      image: ghcr.io/fot-lab/android-pmca-toolchain:api-10
      options: --user root
    env:
      JAVA_HOME: /usr/local/openjdk-8
      ANDROID_HOME: /opt/android
      ANDROID_SDK_ROOT: /opt/android
    steps:
      - name: Check out repository
        uses: actions/checkout@v7
        with:
          fetch-depth: 0
          submodules: false

      - name: Verify toolchain
        run: |
          echo "=== Toolchain check ==="
          java -version 2>&1
          echo "ANDROID_HOME=$ANDROID_HOME"
          ls -la $ANDROID_HOME/platforms/android-10/android.jar
          ls -la $ANDROID_HOME/build-tools/25.0.2/aapt 2>/dev/null || ls -la $ANDROID_HOME/build-tools/25.0.2/aapt2
          echo "=== Toolchain OK ==="

      # pmca 独立 Gradle 工程尚未初始化时，仅做 toolchain 验证
      # 待 pmca 从主工程分离（toolchain-ilce7m1.md §3）后，此处替换为:
      #   cd pmca && ./gradlew --no-daemon assembleDebug
      #   使用 pmca 自带的 AGP 2.2.3 / Gradle 2.14.1 wrapper
      - name: Placeholder build step
        run: |
          echo "pmca module Gradle separation required before real build."
          echo "See pmca/agents/design/toolchain-ilce7m1.md §3."
          echo "Toolchain verified — ready for when pmca is independent."

      # - name: Run Gradle build
      #   run: |
      #     cd pmca && chmod +x gradlew && ./gradlew --no-daemon assembleIlce7m1Debug
      # - name: Upload APK artifact
      #   uses: actions/upload-artifact@v7
      #   with:
      #     name: pmca-debug-apks
      #     path: pmca/build/outputs/apk/ilce7m1/debug/*.apk
      #     retention-days: 1
```

**注意**: pmca_build.yaml 改造后的 container job 是**占位**。在 pmca 从主 Gradle 工程
分离并具备独立的 `pmca/build.gradle`（AGP 2.2.3）和 `pmca/gradle/wrapper/` 之前，
容器内没有 Gradle Wrapper 可执行。占位步骤只做 toolchain 验证，真正的 Gradle 构建
是下一步。

---

## 6. 为什么不复用现有 build_gradle.yaml

| 项目 | 现有 build_gradle.yaml | pmca 需要 | 冲突 |
|------|----------------------|----------|------|
| JDK | `install_jdk` composite action 设 17 | JDK 8 | 硬编码 |
| SDK | `install_sdk` composite action 期望 runner prebuilt SDK 36 | SDK 10 + BT 25.0.2 | 硬编码 |
| Gradle | `gradle/actions/setup-gradle@v5` 装 8.14.5 | 2.14.1 | 硬编码 |
| AGP | 8.7.3（版本 catalog） | 2.2.3 | Kotlin DSL 插件不同 |
| runner | ubuntu-26.04 host | docker container | 不同执行环境 |

改动 build_gradle.yaml 让它接受 inputs 切换 JDK/SDK/Gradle 版本理论上可行，但：
1. 会让主 app CI 的 toolchain 选择逻辑变复杂
2. AGP 2.2.3 不接受 Gradle Kotlin DSL `gradle/libs.versions.toml`，必须用 Groovy build.gradle
3. pmca 目标是独立 Gradle root project，不该再被主工程的 reusable workflow 束缚

**决策**: pmca_build.yaml 成为**独立 workflow**，不复用 build_gradle.yaml。
toolchain 完全由 docker container 提供，构建逻辑直接 inline。

---

## 7. 门禁隔离验证

以下隔离措施确保新 pipeline 不污染现有 workflow：

| 现有 workflow | 不改动 | 原因 |
|--------------|:------:|------|
| `docker-android.yaml` | ✅ | 路径隔离 + 用途完全独立 |
| `build.yaml` | ✅ | 已有 paths-ignore 包含 `pmca/**` |
| `build_gradle.yaml` | ✅ | pmca 独立后不再调用它 |
| `build_rust.yaml` | ✅ | pmca 无 Rust/JNI |
| `smoke_emulator.yaml` | ✅ | pmca 不需要 Emulator smoke |
| 所有 composite action | ✅ | install_jdk / install_sdk / locate_sdk 不动 |

| 新增文件 | 路径 | 不会触发 |
|---------|------|---------|
| Dockerfile + scripts | `pmca/docker-toolchain/` | build.yaml (paths-ignore pmca) |
| docker-pmca-toolchain.yaml | `.github/workflows/` | docker-android.yaml (路径不匹配) |
| 本文档 | `pmca/agents/action/` | 任何 workflow |

---

## 8. 风险与缓解

| 风险 | 概率 | 影响 | 缓解 |
|------|------|------|------|
| SDK Platform 10 已归档 | 中 | sdkmanager 失败 | Dockerfile 内置 zip fallback 通道 |
| Build Tools 25.0.2 已归档 | 低 | sdkmanager 失败 | 同上 |
| commandlinetools 新版本不支持旧版 sdkmanager --install | 低 | fallback 必须生效 | 双通道策略确保兜底 |
| AGP 2.2.3 从 mavenCentral 下载慢 | 中 | 首次构建超时 | 可选: Dockerfile 预热 Gradle wrapper dist |
| 未来 ilce7m2 需要更高 SDK 工具链 | 低 | 镜像不兼容 | Dockerfile 支持 ARG 覆盖（`ARG SDK_PLATFORM=10`），或扩展为多 tag matrix |
| Container 内 uid/权限 | 低 | workspace 文件归属错误 | pmca_build.yaml 用 `--user root` |

---

## 9. 实施步骤

| # | 步骤 | 产出 | 状态 |
|---|------|------|------|
| 1 | 写设计文档（本文档） | `pmca/agents/action/PMCA-DOCKER-TOOLCHAIN.md` | ✅ |
| 2 | 写 Dockerfile + install-sdk.sh | `pmca/docker-toolchain/` | ✅ |
| 3 | 写 docker-pmca-toolchain.yaml | `.github/workflows/` | ✅ |
| 4 | 改 pmca_build.yaml 用 container | `.github/workflows/` | ✅（占位） |
| 5 | pmca 从主 Gradle 工程分离 | `pmca/build.gradle` + `pmca/settings.gradle` + wrapper | ❌ 待后续 |
| 6 | pmca_build.yaml 替换占位步骤为真实 Gradle build | — | ❌ 待后续 |
| 7 | CI 验证（push → docker-pmca-toolchain → pmca_build） | — | ❌ 待执行 |

---

## 变更记录

| 日期 | 变更 |
|------|------|
| 2026-12-07 | 初版。完成调研 + Dockerfile + install-sdk.sh + 两条 workflow 文件，pmca_build.yaml 含占位步骤。现有 docker-android / build.yaml / build_gradle.yaml 均未改动。 |
