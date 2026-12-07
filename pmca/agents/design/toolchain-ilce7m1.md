# ilce7m1 Flavor 工具链版本约束

> 目标设备: Sony ILCE-7 / ILCE-7 a (PMCA 设备), 运行 **Android 2.3.7 (Gingerbread)**
> API Level: **10**
> 参考: `external/PMCADemo/` 使用 AGP 2.2.3 / compileSdkVersion 10 / Java 1.6

---

## 1. 核心约束

Sony ILCE-7 / ILCE-7 系列相机内部运行的 PMCA 框架基于 **Android 2.3.7 (API Level 10)**。
这意味着任何要在该设备上运行的 APK 必须:

| 约束项 | 值 |
|--------|-----|
| `minSdkVersion` | **10** |
| `targetSdkVersion` | **10** 或更高 (PMCA 内部兼容) |
| `compileSdkVersion` | **10** (需要 `android-10.jar`) |
| 字节码格式 | **Java 6 (JVM 1.6)** |
| Android Framework API | **仅 API Level 10 及以下存在的类/方法** |

---

## 2. 当前工具链 vs 目标约束 — 冲突矩阵

当前 pmca module (共享主 app Gradle 工程):

| 组件 | 当前版本 | API 10 兼容? | 问题 |
|------|---------|-------------|------|
| AGP | 8.7.3 | ❌ **不兼容** | AGP 8.x 强制 `minSdk >= 21`, 编译期拦截 |
| Kotlin | 2.0.21 | ❌ **不兼容** | Kotlin 2.0 强制 `jvmTarget = 1.8` 最低, 无法生成 JVM 1.6 字节码 |
| compileSdk | 36 | ❌ **不兼容** | 需要 `compileSdkVersion 10` |
| JDK | 17 | ❌ **不兼容** | AGP 2.x / 3.x 只支持 JDK 6–8 |
| Java source | 17 | ❌ **不兼容** | 需要 `sourceCompatibility JavaVersion.VERSION_1_6` |
| Gradle | 8.x (推断) | ❌ **不兼容** | AGP 2.2.3 需要 Gradle 2.14.x, AGP 3.6 需要 Gradle 6.x |
| Compose | (未启用) | ❌ **不可用** | Compose 最低 minSdk 21 |
| AndroidX | core-ktx:1.15.0 | ❌ **不可用** | AndroidX 最低 minSdk 14; core-ktx 1.15.0 最低 23 |
| Material3 | — | ❌ **不可用** | Material Components 最低 minSdk 21 |
| Coroutines | 1.9.0 | ❌ **不可用** | kotlinx-coroutines 最低需要 minSdk 14 (部分更低但不完整) |
| DataStore | 1.1.1 | ❌ **不可用** | 最低 minSdk 14 |
| ViewBinding / DataBinding | (未启用) | ⚠️ 部分可用 | DataBinding 在 API 10 上有早期版本支持 |

**结论**: 当前 pmca module **无法** 在共享 Gradle 工程下编译出 API 10 的 APK。
AGP 8.x 在 build 配置阶段就会拒绝 minSdk 10。

---

## 3. 架构决策: pmca 作为独立 Gradle 工程

由于 AGP 版本不兼容 (AGP 8.x 不支持 API 10), pmca 模块必须从主 Gradle 工程中**分离**出来，
成为独立的 Gradle root project，拥有自己的工具链、Gradle Wrapper 和版本配置。

### 3.1 目录结构调整

```
fotlab/                         ← 根仓库
├── app/                        ← 主 app, AGP 8.7.3, minSdk 26, 保持不变
├── pmca/                       ← 独立 Gradle root project
│   ├── settings.gradle         ← (新增) pmca 自己的 settings
│   ├── build.gradle            ← (重写) 独立 AGP 配置
│   ├── gradle/wrapper/         ← (新增) pmca 自己的 Gradle Wrapper
│   ├── src/
│   │   ├── main/
│   │   ├── ilce7m1/
│   │   └── ilce7m2/
│   └── ...
├── build.gradle.kts            ← 主 app root build, 移除 include(":pmca")
├── settings.gradle.kts         ← 主 app settings, 移除 include(":pmca")
└── gradle/                     ← 主 app 的 gradle wrapper + libs.versions.toml
```

### 3.2 主工程的变更

主工程 `settings.gradle.kts` 中移除:
```kotlin
// 删除这行:
include(":pmca")
```

之后 pmca 可以独立构建:
```bash
# 在 pmca/ 目录下执行
cd pmca && ./gradlew assembleIlce7m1Debug
```

---

## 4. ilce7m1 Flavor 工具链版本矩阵

### 4.1 AGP 选择

| AGP 版本 | 最低 minSdk | 最高 minSdk | Kotlin 兼容 | JDK 要求 | Gradle 要求 | 推荐? |
|----------|-----------|-----------|-------------|---------|------------|------|
| **2.2.3** (PMCADemo 使用) | 1 | 任意 | Kotlin 1.0–1.1 (或用 Java) | JDK 6–8 | Gradle 2.14.x | ✅ **首选** — 经过 PMCADemo 实测验证 |
| 2.3.x / 2.4.x | 1 | 任意 | Kotlin 1.1 | JDK 6–8 | Gradle 2.14.x | ✅ 可用 |
| 3.0.x | 1 | 任意 | Kotlin 1.1–1.2 | JDK 8 | Gradle 4.x | ✅ 可用 |
| 3.6.4 | 1 | 任意 | Kotlin 1.3.72 | JDK 8 | Gradle 6.x | ⚠️ 可用但较新 |
| 4.0.x+ | **14** | 任意 | Kotlin 1.3+ | JDK 8–11 | Gradle 6.x+ | ❌ minSdk 强制 ≥ 14 |

**推荐 AGP 2.2.3** — 与 PMCADemo 完全一致，Sony PMCA 设备上已实测多年。

### 4.2 完整工具链版本

| 组件 | 推荐版本 | 说明 |
|------|---------|------|
| **AGP** | `2.2.3` | `com.android.tools.build:gradle:2.2.3` |
| **Gradle Wrapper** | `2.14.1` | AGP 2.2.x 要求 |
| **JDK** | **OpenJDK 8 (Temurin 8)** | AGP 2.x 支持 JDK 6–8, 不支持 JDK 11+ |
| **compileSdkVersion** | `10` | `android-10.jar` (Android SDK Platform 10) |
| **buildToolsVersion** | `25.0.2` | PMCADemo 使用此版本; 25.x 是最后一个支持 compileSdk 10 的 Build Tools |
| **minSdkVersion** | `10` | API Level 10 = Android 2.3.7 |
| **targetSdkVersion** | `10` | 与 compileSdk 一致即可 |
| **Java sourceCompatibility** | `1.6` | `JavaVersion.VERSION_1_6` |
| **Java targetCompatibility** | `1.6` | `JavaVersion.VERSION_1_6` |
| **Kotlin** | `1.3.72` (可选) | 需要独立配置; Kotlin 2.x 不可用; 推荐 Java 纯代码 |

### 4.3 Android SDK 组件

需要安装:
- `platforms;android-10` (Android SDK Platform 10)
- `build-tools;25.0.2` (Build Tools 25.0.2)

**注意**: Android SDK Manager 的仓库可能已归档这些旧版本。
如果 SDK Manager GUI 里找不到，需要手动下载或配置旧仓库地址。

---

## 5. 推荐 build.gradle (ilce7m1 flavor 配置)

```groovy
// pmca/build.gradle — 独立 Gradle 工程
buildscript {
    repositories {
        google()
        mavenCentral()
        // jcenter() 已于 2022 年关闭, 不能用
        maven { url 'https://jitpack.io' }
    }
    dependencies {
        classpath 'com.android.tools.build:gradle:2.2.3'
    }
}

allprojects {
    repositories {
        google()
        mavenCentral()
        maven { url 'https://jitpack.io' }
    }
}

apply plugin: 'com.android.application'

android {
    compileSdkVersion 10
    buildToolsVersion "25.0.2"

    defaultConfig {
        applicationId "io.github.fotlab.pmca.iptp.ilce7m1"
        minSdkVersion 10
        targetSdkVersion 10
        versionCode 1
        versionName "0.1.0-ilce7m1"
    }

    compileOptions {
        sourceCompatibility JavaVersion.VERSION_1_6
        targetCompatibility JavaVersion.VERSION_1_6
    }

    buildTypes {
        release {
            minifyEnabled false
        }
    }
}

dependencies {
    // PMCA SDK stubs — Sony 私有 API 的编译桩
    provided 'com.github.ma1co.OpenMemories-Framework:stubs:-SNAPSHOT'
    // NanoHTTPD — PMCADemo 使用的轻量 HTTP server (jcenter 关闭后需要找替代)
    compile 'org.nanohttpd:nanohttpd:2.3.1'
}
```

---

## 6. AndroidManifest.xml — API 10 兼容写法

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="io.github.fotlab.pmca.iptp">

    <!-- WiFi 权限 (API 10 可用) -->
    <uses-permission android:name="android.permission.ACCESS_WIFI_STATE" />
    <uses-permission android:name="android.permission.CHANGE_WIFI_STATE" />
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />

    <!-- 存储权限 (API 10 用 WRITE_EXTERNAL_STORAGE) -->
    <uses-permission android:name="android.permission.WRITE_EXTERNAL_STORAGE" />
    <uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" />

    <!-- 使用 Sony Direct API 需要的特殊设置 -->
    <uses-feature android:name="com.sony.wifi.direct" android:required="false" />
    <uses-feature android:name="com.sony.scalar" android:required="false" />

    <application android:label="@string/app_name"
                 android:theme="@android:style/Theme.NoTitleBar.Fullscreen">
        <!-- Main Activity, 使用 Activity 或 BaseActivity (不用 AppCompatActivity — AndroidX) -->
        <activity android:name=".MainActivity"
                  android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
```

---

## 7. API 10 不可用的 AndroidX / Jetpack 组件

以下库在 ilce7m1 flavor 中 **完全不可用**，需要在代码层规避:

| 组件 | 最低 minSdk | 替代方案 |
|------|-----------|---------|
| `androidx.core:core-ktx` | 21 (实际) | 自己写 extension function 或用 Android Framework 原生 API |
| `androidx.appcompat:appcompat` | 14 | 继承 `android.app.Activity`, 不用 `AppCompatActivity` |
| `androidx.compose.*` | 21 | **必须用 View 体系** — `android.view.View`, `LinearLayout`, `TextView`, `Button` |
| `androidx.navigation:navigation-compose` | 21 | 手写 Activity/Fragment 跳转或 View 栈 |
| `kotlinx-coroutines-android` | 14 (部分) | 需要 `Thread` + `Handler` + `AsyncTask`; 或用 RxJava (有旧版本) |
| `androidx.datastore:datastore-preferences` | 14 | 用 `SharedPreferences` (API 1 就有) |
| `androidx.room:*` | 21 | 用 `android.database.sqlite.SQLiteDatabase` (API 1 就有) |
| `androidx.lifecycle:*` | 14 | 用 `Activity` / `Fragment` 的原生生命周期回调 |
| `androidx.activity:activity-compose` | 21 | 不存在替代, 完全不用 |
| `Coil` | 14 | 用 `BitmapFactory` + 自己写图片加载 |
| `Material3` / `Material Components` | 21 | 用 `android.widget.Button`, `android.widget.TextView` 等原生控件 |
| `androidx.exifinterface` | 21 | 用 `android.media.ExifInterface` (API 5 就有) |

---

## 8. UI 框架 — View 体系

ilce7m1 flavor **不能用 Compose**。所有 UI 必须用传统 Android View:

```java
// 使用 Activity, 不用 ComponentActivity
public class HomeActivity extends Activity {
    private Handler mainHandler = new Handler(Looper.getMainLooper());
    
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_home);
        
        // findViewById 而不是 ViewBinding (API 10 不支持)
        TextView wifiStatus = (TextView) findViewById(R.id.wifi_status);
        Button startWifi = (Button) findViewById(R.id.start_wifi);
        
        startWifi.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onStartWifi();
            }
        });
    }
    
    // 物理按键处理
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        switch (event.getScanCode()) {
            case ScalarInput.ISV_KEY_UP:
                // 处理上键
                return true;
            // ...
        }
        return super.onKeyDown(keyCode, event);
    }
}
```

---

## 9. 并发模型

没有 Coroutines，也没有 RxJava。用 Android 原生并发:

| 场景 | API 10 可用方案 |
|------|----------------|
| 后台线程 | `java.lang.Thread` / `java.util.concurrent.ExecutorService` |
| 回到主线程 | `android.os.Handler` + `HandlerThread` |
| 异步任务 | `android.os.AsyncTask` (API 3+, 但已 deprecated; 可接受) |
| 定时任务 | `java.util.Timer` / `android.os.Handler.postDelayed` |
| Socket 操作 | `java.net.ServerSocket` / `java.net.Socket` (全 Java, 无限制) |
| mDNS | `java.net.DatagramSocket` / `java.net.MulticastSocket` (全 Java) |

---

## 10. 第三方依赖可用性

PMCADemo 已验证可用:

| 依赖 | 版本 | 说明 |
|------|------|------|
| NanoHTTPD | 2.3.1 | 轻量 HTTP server, 纯 Java, API 10 兼容 |
| OpenMemories Framework stubs | -SNAPSHOT | Sony PMCA API 编译桩 (ScalarInput, DirectManager, DisplayManager) |

**需要注意**: jcenter() 仓库已于 2022 年关闭。
需要找替代仓库 (mvnrepository.com, google(), jitpack.io)。

---

## 11. Gradle Wrapper 配置

```properties
# pmca/gradle/wrapper/gradle-wrapper.properties
distributionBase=GRADLE_USER_HOME
distributionPath=wrapper/dists
zipStoreBase=GRADLE_USER_HOME
zipStorePath=wrapper/dists
distributionUrl=https\://services.gradle.org/distributions/gradle-2.14.1-bin.zip
```

---

## 12. JDK 配置

AGP 2.2.3 只支持 **JDK 6–8**。推荐用 **Temurin 8** (Adoptium/Eclipse Temurin):

```
https://adoptium.net/temurin/releases/?version=8
```

**绝对不能用 JDK 11+** — AGP 2.x 在 JDK 9+ 上会崩溃 (modules 系统变化导致)。

---

## 13. 构建命令

```bash
# 需要 JAVA_HOME 指向 JDK 8
export JAVA_HOME=/path/to/jdk8

# 在 pmca/ 目录下构建
cd pmca

# 生成 Gradle Wrapper
gradle wrapper --gradle-version 2.14.1

# 构建 ilce7m1 debug APK
./gradlew assembleDebug

# 构建 ilce7m1 release APK
./gradlew assembleRelease
```

---

## 14. ilce7m2 flavor 策略

ilce7m2 (ILCE-7 II) 可能也是 Android 2.3.7 或更高版本。
如果是 Android 2.3.7 则工具链完全相同。
如果 ILCE-7 II 使用更高 Android 版本，可能需要升级 AGP 到 3.x 或 4.x — 但这是另一个 flavor 的问题。

目前 pmca module 里 ilce7m2 已被 variantFilter 排除，placeholder 状态。
激活时根据实际设备 Android 版本调整工具链。

---

## 15. 开发环境 IDE 配置

Android Studio 新版本默认内置 AGP 8.x 工具链。打开 pmca 独立工程时:

1. File → Open → 选择 `pmca/` 目录 (不要选根仓库)
2. Android Studio 会提示 Gradle 版本太旧 → 可以忽略警告
3. 安装 JDK 8, 在 IDE 中设置: File → Settings → Build, Execution, Deployment → Build Tools → Gradle → **Gradle JDK** 选择 JDK 8
4. 首次 Sync 会下载 Gradle 2.14.1 和 AGP 2.2.3
5. 代码检查/lint 可能大量报错 (新版 lint 不认识旧 API) — 暂时忽略

**推荐**: 也可以用 Android Studio 4.x (2020 年之前的版本)，它对 AGP 2.x 的支持更好。
或者完全用命令行构建 + VS Code 编辑代码。

---

## 16. 与主 app 的代码共享

主 app (`:app`) 和 pmca 模块在不同 Gradle 工程下，不能直接 `implementation project(':pmca')`。

可共享的方式:
- **复制**: opcode 常量、packet framing 等纯数据类直接复制文件 (约 500 行)
- **GitHub submodule**: 如果共享量大，可以拆成独立 repo 加 submodule
- **不共享**: pmca 自己实现一套 PTP/IP protocol (量不大, ~2000 行 Java)

**推荐复制** — PTP/IP protocol 层是纯数据类，无 Android 依赖，且主 app 用 Kotlin, pmca 用 Java，两者语法差异较大，共享反而麻烦。

---

## 17. 迁移步骤

| # | 步骤 | 详情 |
|---|------|------|
| 1 | 确认 JDK 8 可用 | 安装 Temurin 8, 设置 JAVA_HOME |
| 2 | 确认 Android SDK Platform 10 可用 | 可能需要手动下载旧 SDK |
| 3 | pmca 独立 Gradle 工程初始化 | 创建 pmca/settings.gradle, 生成 Gradle 2.14.1 wrapper |
| 4 | 重写 pmca/build.gradle | AGP 2.2.3, compileSdk 10, buildTools 25.0.2, Java 1.6 |
| 5 | 从主工程 settings.gradle.kts 移除 include(":pmca") | pmca 不再是主工程模块 |
| 6 | 验证编译 | `./gradlew assembleDebug` 成功 |
| 7 | 重写 UI | 移除 Compose/AndroidX, 换成 View 体系 + Activity |
| 8 | 实现 PTP/IP protocol | 参考主 app 但用 Java 重写 |
| 9 | 实现 WiFi/DirectManager | 依赖 OpenMemories Framework stubs |
| 10 | 实现按键映射 | 使用 ScalarInput 扫描码 (与 PMCADemo 相同) |
| 11 | 真机部署测试 | adb install 到 ILCE-7 |

---

## 18. 风险与缓解

| 风险 | 概率 | 影响 | 缓解 |
|------|------|------|------|
| AGP 2.2.3 无法在新版 JDK 上运行 | 高 | 构建失败 | 严格使用 JDK 8 |
| Android SDK Platform 10 已归档 | 中 | compileSdk 缺失 | 手动从 `dl.google.com` 下载旧 SDK zip |
| jcenter() 关闭导致依赖找不到 | 中 | 编译缺包 | 全部改用 google() + mavenCentral() + jitpack.io |
| Sony PMCA 私有 API 无文档 | 高 | WiFi/按键功能不可用 | 参考 PMCADemo + OpenMemories Framework stubs |
| Compose/Kotlin 全部不可用 | 高 | UI 开发效率降低 | 接受，用 View + Java 开发 |
| 新版 Android Studio 不兼容 | 中 | IDE 报错 | 用旧版 Android Studio 或 VS Code + command line |

---

## 变更记录

| 日期 | 变更 |
|------|------|
| 2026-12-07 | 初版。确定 ilce7m1 flavor 使用 Android 2.3.7 / API 10, 工具链必须降级为 AGP 2.2.3 + Java 1.6 + JDK 8, pmca 模块从主 Gradle 工程分离为独立工程 |
