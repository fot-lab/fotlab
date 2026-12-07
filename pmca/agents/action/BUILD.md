# PMCA — 打包与安装指南

> PMCA (PlayMemories Camera Apps) 是 Sony 智能相机上的 Android 应用框架。Sony 相机**不支持直接安装 `.apk`**，必须使用专用的 `.spk` 包格式。本仓库集成了 PMCA-RE 工具链（位于 `external/Sony-PMCA-RE/`）用于打包和安装。

---

## 1. SPK 格式

`.spk` 是 Sony 相机的应用安装包格式，本质上是一个**加密的 APK 容器**。Sony 相机内置的 `ScalarAInstaller` 应用负责解密 SPK 并通过系统 PackageManager 安装 APK。

### 1.1 文件结构

```
+-------------------+
| Magic: "1spk"      | (4 bytes)
| keyOffset: 0      | (int32, =0)
+-------------------+
| keySize            | (int32)
| (RSA-encrypted    |
|  AES key)          | (256 bytes)
+-------------------+
| (AES-ECB encrypted|
|  APK data)         |
+-------------------+
```

### 1.2 加密方案

| 环节 | 算法 | 说明 |
|------|------|------|
| AES 密钥 | 128-bit，固定 | PMCA-RE 使用从官方 SPK 文件中提取的样本密钥（`sampleSpkKey`），所有自打包 SPK 使用同一密钥 |
| APK 数据加密 | AES-128-ECB + PKCS#7 padding | 分块加密，每块 0x100000 (1 MiB) 字节 |
| RSA 加密 | 2048-bit，e=65537 | 将 AES 密钥用硬编码的 RSA 公钥加密后写入 SPK，相机端用内置私钥解密得到 AES 密钥 |

**关键特性**：AES 密钥在所有 PMCA-RE 打包的 SPK 中都是相同的（来自 `external/Sony-PMCA-RE/pmca/spk/constants.py`），所以 PMCA-RE 既能打包也能解包任何用该密钥加密的 SPK。

### 1.3 扩展名与 MIME

- 扩展名：`.1.spk`（常量 `extension` 的值）
- MIME：`application/vnd.sony.spk.package-archive`

---

## 2. PMCA-RE 工具链

### 2.1 仓库位置

```
external/Sony-PMCA-RE/          # git submodule，跟踪上游 main
├── pmca-console.py             # 命令行主入口
├── pmca-gui.py                 # GUI 主入口
├── requirements.txt            # Python 依赖
├── certs/
│   └── localtest.me.pem        # 自签名 TLS 证书（本地模拟 Market 服务器）
└── pmca/
    ├── spk/                    # SPK 加解密模块 ← 打包核心
    ├── installer/              # USB 安装通信模块
    ├── marketserver/           # 本地 HTTPS 模拟 Market 服务器
    ├── xpd/                    # XPD 任务文件生成
    └── ...
```

### 2.2 依赖

```
pip install -r external/Sony-PMCA-RE/requirements.txt
```

核心依赖：
- `pycryptodomex` — AES/RSA 加解密
- `tlslite-ng` — 本地 HTTPS 服务器
- `pyusb` + `libusb` 或系统原生驱动 — USB 通信
- `comtypes` / `pywin32` — Windows 原生 USB 驱动支持

### 2.3 pmca-console 关键命令

| 命令 | 功能 | 本项目用途 |
|------|------|-----------|
| `apk2spk <in.apk> <out.1.spk>` | APK → SPK 转换 | **打包** |
| `spk2apk <in.1.spk> <out.apk>` | SPK → APK 解包 | 逆向分析官方 SPK |
| `install -f <apk>` | 通过 USB 在相机上安装 APK | **安装调试** |
| `info` | 显示连接的相机信息 | 确认设备连接 |
| `market -t <token>` | 从 Sony 官方商店下载应用 | 辅助参考 |

---

## 3. 打包流程（APK → SPK）

### 3.1 完整命令

```bash
# 前提：已安装 requirements.txt 中的依赖
python external/Sony-PMCA-RE/pmca-console.py apk2spk \
    pmca/build/outputs/apk/release/pmca-ilce7m1-release.apk \
    dist/pmca.ilce7m1.1.spk
```

### 3.2 直接用 Python 调用（等价方式）

```python
import sys
sys.path.insert(0, 'external/Sony-PMCA-RE')

from pmca import spk

with open('pmca-ilce7m1-release.apk', 'rb') as f:
    apk_data = f.read()

spk_data = spk.dump(apk_data)

with open('pmca.ilce7m1.1.spk', 'wb') as f:
    f.write(spk_data)
```

### 3.3 底层实现

`pmca/spk/__init__.py` 的 `dump()` 函数：

1. 从 `constants.sampleSpkKey` 取出预定义的 256 字节 RSA 加密 AES 密钥
2. RSA 解密（实际上用公钥"加密"得到 AES key）→ 128-bit 明文 AES 密钥
3. AES-128-ECB + PKCS#7 padding 加密 APK 数据（分块 1 MiB）
4. 拼接 `1spk` Magic Header + 密钥块 + 加密数据块 → 写入文件

### 3.4 打包注意事项

| 项目 | 说明 |
|------|------|
| **APK 兼容性** | Sony 相机运行 Android 2.3.7 ~ 5.x，`minSdkVersion` 建议设为 10。本项目 `pmca/build.gradle.kts` 当前 `minSdk=26`（Android 8.0），高于部分老相机支持范围 |
| **签名** | 相机接受 debug 和 release 签名的 APK，无需用 Sony 官方证书签名 |
| **文件大小** | SPK 包含完整加密后的 APK，体积比原 APK 大 ~padding 开销（最多 +15 字节/1 MiB 块） |
| **多 Flavor** | 本项目 `pmca` 模块按相机型号分 Flavor（`ilce7m1`、`ilce7m2`），每个 Flavor 产出独立 APK → 独立 SPK |

---

## 4. 安装流程

### 4.1 方式 A：pmca-console install（推荐，调试用）

```bash
# 1. 用 USB 连接 Sony 相机，相机设为 Mass Storage 或 MTP 模式
# 2. 执行安装命令：
python external/Sony-PMCA-RE/pmca-console.py install -f pmca/build/outputs/apk/release/pmca-ilce7m1-release.apk
```

工具会自动：
1. 检测 USB 连接的 Sony 设备
2. 自动切换相机到 App Installer 模式（若当前在 Mass Storage/MTP 模式）
3. 在本地启动 HTTPS 模拟 Market 服务器（端口 4443）
4. 通过 XPD 任务文件让相机向本地服务器发起 SSL 连接
5. 相机请求 SPK → 本地服务器用 `spk.dump(apkData)` 实时加密并返回
6. 相机端 ScalarAInstaller 解密 SPK、安装 APK
7. 返回安装结果 JSON

### 4.2 方式 B：直接拷贝 SPK 到相机存储卡

部分相机支持从存储卡读取 SPK 文件：
1. 用 `apk2spk` 生成 `.1.spk` 文件
2. 将 SPK 拷贝到相机存储卡的特定目录（通常为 `/PRIVATE/SONY/APP/` 或相机内置存储）
3. 在相机 App 菜单中选择"安装应用"

### 4.3 方式 C：通过 PMCA Downloader 浏览器插件（原始 Sony 官方方式）

PMCA-RE 的 `install` 命令就是在**本地模拟**这个流程：
1. 访问 Sony App Store（`usb*.php` URL）
2. 生成唯一的 correlation ID
3. 下载 XPD 任务文件（INI 格式 + HMAC-SHA256 校验）
4. 通过 USB 将 XPD 发送给相机
5. 相机通过 USB 建立到 portal URL 的 HTTPS 连接（SSL 在相机端直接加密）
6. 服务器返回 SPK 下载 URL，相机拉取 SPK 并安装

**安全特性**：整个流程**没有 Origin 验证**——PMCA-RE 正是利用这一点，将本地 HTTPS 服务器伪装成 Sony 官方服务器。

### 4.4 相机端 App Installer 切换

如果相机在 Mass Storage 模式下，`install` 命令会调用 `SonyExtCmdCamera.switchToAppInstaller()` 让相机重启到 App Installer 模式，此时相机会在 USB 上暴露为一个特殊的 `SonyMtpAppInstallDevice`。切换需要 ~5 秒，工具内置轮询等待。

---

## 5. 本项目集成点

### 5.1 模块位置

```
pmca/
├── build.gradle.kts          # Gradle 模块，camera Flavor 区分
├── agents/action/BUILD.md     # 本文档
└── src/
    ├── main/                  # 共享代码
    ├── ilce7m1/              # ILCE-7 / ILCE-7 a 专属覆盖层（已激活）
    └── ilce7m2/              # ILCE-7 II 占位（variantFilter 排除）
```

### 5.2 与 PMCA-RE 子模块的关系

PMCA-RE (`external/Sony-PMCA-RE`) 是一个独立的 Python 工具链，通过 git submodule 引入，**不参与 Gradle 构建**。它的职责是：
- **打包侧**：接收 Gradle 产出的 APK，输出加密的 SPK
- **安装侧**：通过 USB 将 APK/SPK 传输到相机

两者之间通过文件系统对接：Gradle 产出 `pmca/build/outputs/apk/<variant>/<name>.apk`，PMCA-RE 消费该 APK 并产出 SPK 或直接安装。

### 5.3 CI 集成

`.github/workflows/pmca_build.yaml` 有两个 job，**打包是链路的最后一个节点**：

| Job | 职责 | 产物 |
|-----|------|------|
| `apk` | **在 `android-pmca-toolchain:api-10` 容器内**运行 `gradle assembleIlce7m1Debug`（AGP 7.4.2 / Gradle 7.6.4 / JDK 17 / compileSdk 25 / minSdk 10） | `pmca-debug-apks`（APK，保留 1 天） |
| `spk` | `needs: apk`；**不跑 Gradle / 不装 JDK 与 SDK**，只下载 APK 产物并调用 pmca-re 打包 | `pmca-spk`（`.1.spk`，保留 7 天） |

设计约束：

- **apk job 必须跑在专用镜像里，不能用 runner 自带工具链。** 镜像由 `.github/workflows/docker-pmca-toolchain.yaml` 构建并推送到 GHCR，JDK / SDK / Gradle 版本全部固化在 `pmca/docker-toolchain/`，runner 升级不会影响 pmca。
- **必须是独立 job，不能并入 Gradle step。** pmca-re 是 Python 工具链，与 Gradle 工具链没有任何关系；混在同一个 step 里会让打包失败看起来像构建失败，也会让两种工具链的版本互相污染。
- `spk` job 消费的是 **artifact**，不是同一台 runner 上的 `pmca/build/` 目录，因此打包的一定就是 `apk` job 实际产出的那个 APK。
- 该 job 只 checkout `external/Sony-PMCA-RE` 这一个 submodule（`git submodule update --init --depth 1`）；`apk` job 保持 `submodules: false`。
- 触发路径只包含 pmca 源码 / 工具 / 本工作流；`pmca/docker-toolchain/**` 刻意不列入（镜像变更由 `docker-pmca-toolchain.yaml` 单独负责）。GitHub 不允许同一事件同时声明 `paths` 与 `paths-ignore`，需要排除时只能正向列出路径。

**compileSdk 25 + minSdk 10 的编译约束**（改代码时容易踩）：

- 编译期是 API 25 的 `android.jar`，**不能引用只在更高 API 存在的符号**。例如 `android:exported`（API 31 属性）不能写进 manifest，`Notification.setLatestEventInfo()`（API 23 起从公开 stub 移除）只能通过反射调用。
- 运行期目标仍是 API 10，**不能直接调用 API 11+ 的新 API**（如 `Notification.Builder`）；需要新 API 时必须按 `Build.VERSION.SDK_INT` 分支或反射回退。
- `src/main/java` 里不要出现 Java 8 之后的语法（无 lambda / 无 `var`），`compileOptions` 已固定为 source/target 1.8。

打包入口是 `pmca/tools/pack_spk.py`，它调用 pmca-re 的 `pmca.spk.dump()`（与 `pmca-console.py apk2spk` 完全等价），但**只 import SPK 编解码模块**：

```bash
python3 -m venv .spk-venv
.spk-venv/bin/pip install pycryptodomex          # pmca.spk 唯一的第三方依赖
.spk-venv/bin/python pmca/tools/pack_spk.py \
    pmca-ilce7m1-debug.apk \
    pmca-ilce7m1-debug.1.spk
```

之所以不走 `pmca-console.py apk2spk`：控制台入口 `import` 了 USB / market / installer 整棵命令树（`pyusb`、`tlslite-ng`、`axmlparserpy`），而 `apk2spk` 实际只执行一行 `spk.dump(inFile.read())`。CI 里安装这些无关依赖既是浪费也是失败源。

CI 能做的事到此为止：**安装**仍必须由开发者在本地完成（相机通过 USB 连接 runner 无法自动化），见第 4 节。

---

## 6. 故障排查

| 问题 | 可能原因 | 解决 |
|------|---------|------|
| `No devices found` | USB 驱动未安装 / 相机未在 MTP 或 Mass Storage 模式 | Windows: 使用系统自带 MTP 驱动; Linux: `modprobe usbserial` |
| `Operation timed out` | 相机切换模式耗时过长或不支持 App Installer | 手动在相机菜单中启用应用安装功能 |
| `Warning: This app might not be compatible` | APK 的 minSdkVersion 高于相机 Android 版本 | 将 minSdkVersion 降为 10 |
| `pycryptodome` ImportError | 装了 `pycrypto` 而非 `pycryptodomex` | `pip uninstall pycrypto && pip install pycryptodomex` |
| Linux 下 USB 权限不足 | udev 未配置 | 添加 udev rule 授予 Sony 设备权限 |
