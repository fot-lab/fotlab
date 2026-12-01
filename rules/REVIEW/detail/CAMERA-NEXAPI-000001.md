# Sony ILCE-7R DLNA ContentDirectory 原始文件选择器 — 真机 DIDL-Lite 结构与 `DlnaResourceSelector.originalResource()` 优先级错配

- ID: CAMERA-NEXAPI-000001
- Status: Implemented
- Priority: P1
- Created: 2026-11-30
- Owner: —
- Related: [CAMERA-DISCOV-000001](CAMERA-DISCOV-000001.md) (发现链路), [CAMERA-OPCODE-000001](CAMERA-OPCODE-000001.md) (opcode affinity), `FOTLAB-SURVEY-000005` (Sony HTTP JSON-RPC avContent 调研), `CAMERA-NEXAPI-000002` (ILCE-7 / ILCE-7R body-level capability 调研)

## Background & Goal

ILCE-7R 在 "Share" 模式下暴露纯 DLNA MediaServer（ContentDirectory SOAP on port 64321）。我们于 2026-11-29 引入了 `DLNA_IP_SONY_NEX` 传输路径（commit `e6dcf5b`），随后在 11-30 又大改了 `DlnaResourceSelector`，加入 RAW 容器优先 + PN_ORIGINAL + JPEG_LRG + fallback 的 4 级资源选择链。

缩略图跑通了，但下载始终拿到缩略图尺寸的文件而非原始文件。本文通过真机 curl 逐级 Browse，拿到完整的 DIDL-Lite item 结构，定位根因并给出修复方向。

## Sony Wi-Fi 两条独立通道与 ILCE-7R 能力边界

理解"为什么 Sony 文档说早期机型不支持文件传输，但我们仍然能拿到原始文件"的关键，是区分两条完全独立的 Wi-Fi 文件传输通道。

### 通道 A — Smart Remote Control（HTTP JSON-RPC）

相机启动 PlayMemories Camera Apps（Smart Remote Control）后暴露的 JSON-RPC 2.0 over HTTP POST。

| 字段 | 值 |
|---|---|
| 发现标识 | `urn:schemas-sony-com:service:ScalarWebAPI:1` 或 `XPushList:1` |
| API 端口 | **10000**（ActionList_URL 内声明） |
| 端点 | `/sony/camera`（控制 + LiveView + 拍摄）、`/sony/avContent`（文件浏览 + 下载） |
| 协议 | HTTP POST + JSON-RPC 2.0 body，无状态，无 keepalive |

**ILCE-7R 在此通道下的能力边界**：

Sony 官方 API 参考文档（Camera Remote API 官方 PDF）第 12 页脚注 *21 明确列出 ILCE-7、ILCE-7R、ILCE-5000、ILCE-5100、ILCE-6000、NEX 系列、HX 系列共 13 款机型 **"Transferring images 功能组 don't support"**——这一组 API 包含 `avContent` 端点的全部 7 个方法（`getSchemeList` / `getSourceList` / `getContentCount` / `getContentList` / `deleteContent` / Remote playback 三件套）。

**实测 dump 交叉印证**（`external/sony_camera_api/doc/a7r_{intellegent,aperture,manual}.txt`）：

三个 ILCE-7R 实测快照分别有 61 / 65 / 66 个 camera 端点方法，但**没有一个 dump 里出现 `setCameraFunction` 或任何 `avContent` 方法名**。对比较新型号（as100、qx10 等）的 dump，它们的 `getAvailableCameraFunction()` 返回 `['Remote Shooting', ['Remote Shooting', 'Contents Transfer']]`——能切换到 Contents Transfer 状态，解锁 avContent 端点。ILCE-7R 连 `setCameraFunction` 都不在 camera 端点方法列表里，意味着客户端根本无法通过 API 切换到 Contents Transfer 状态。

**结论：Sony 文档准确——Smart Remote Control 模式下 ILCE-7R 确实不支持 HTTP 文件传输。**

### 通道 B — Share 模式（DLNA ContentDirectory + XPushList）

按相机的"分享"按钮后触发的纯 UPnP MediaServer。**这条通道在文档里完全没有被覆盖**，但实际是 ILCE-7R 文件传输的真正入口。

| 字段 | 值 |
|---|---|
| 发现标识 | `urn:schemas-upnp-org:service:ContentDirectory:1` + `urn:schemas-sony-com:service:XPushList:1` |
| 服务端口 | **64321**（DD.xml URL 内声明） |
| 控制端点 | `/upnp/control/ContentDirectory`（SOAP `Browse`）、`/upnp/control/XPushList`（事件） |
| 协议 | SOAP 1.1 over HTTP POST，`SOAPACTION` 带引号 |

**Share 模式下 ILCE-7R 的 DD.xml**（真机样本，见 `CAMERA-DISCOV-000001.md` 步骤 9）：

```xml
<deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>
<X_DLNADOC>DMS-1.50</X_DLNADOC>
<modelName>SonyImagingDevice</modelName>
<!-- serviceList 只有三项，无 ScalarWebAPI、无 DigitalImaging -->
<serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
<serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
<serviceType>urn:schemas-sony-com:service:XPushList:1</serviceType>
```

**关键观察**：Description XML 里同时存在 `<av:X_ScalarWebAPI_ActionList_URL>` 指向 `http://10.0.0.1:10000/sony`——Share 模式相机**同时宣告了 ScalarWebAPI 端点地址**，但 serviceList 里没有 `ScalarWebAPI:1` 条目。我们目前的策略是先试 HTTP avContent（如果有 ActionList_URL），fallback 到 DLNA；真机实测 `:10000/sony/avContent` 的 `getContentList` 在 Share 模式返回什么仍未取证（Open Question）。

### Imaging Edge 在 DLNA 路径上传送降质文件的事实

Sony Imaging Edge Mobile 的 DLNA ContentDirectory 下载路径有一个确定行为：**所有照片（无论 JPEG 还是 RAW 记录）都强制传输约 2 百万像素的 JPEG 版本**。这个行为可从三方面交叉验证：

| 来源 | 证据 |
|---|---|
| Sony 官方帮助文档 | 旧款机型（ILCE-7、ILCE-7R、ILCE-5000/5100/6000、NEX 系列）远程连接时"RAW 图像会被转换为 JPEG 格式发送"是公开声明的限制 |
| 同一条 Share 模式 DLNA 通道 | 所有 4 个 `<res>` 的 MIME 都是 `image/jpeg`，Sony 没有在 ContentDirectory 里暴露任何 `image/arw` 或 `image/x-sony-arw` 条目——**当前卡就是 RAW+JPEG 同时记录（ILCE-7R 单卡槽）**，但 Browse 返回的 DIDL-Lite item title 全是 `.JPG`、`class=object.item.imageItem.photo`，完全没有 ARW item 或 `.ARW` `<res>` |
| 传输内容实际尺寸 | Imaging Edge 从同一 ORG_ URL 下载的数据（或自行降级 LRG_）目标尺寸固定在约 2Mpx（JPEG_LRG 级），不会尝试 ContentDirectory 里可能存在的全分辨率条目 |

这说明 Imaging Edge 采用的是**客户端策略性降级**：它不选择 ContentDirectory 里的全分辨率 JPEG（ORG_ 前缀，见下节），而是主动锁定在 JPEG_LRG 级的降质预览——即便 ORG_ 原始 JPEG URL 是服务端已暴露的。

### 对本项目的含义

我们的选择器修复绕过了这个客户端策略——直接用 DLNA ContentDirectory Browse 返回的 `<res>` URL 做流式下载，按 profile 选中 ORG_ 条目（全分辨率 JPEG），**不再被 Imaging Edge 的降质约束**。

但必须澄清一个关键边界：**ORG_ URL 目前实测返回的是全分辨率 JPEG，不是 ARW**。**当前卡就是 RAW+JPEG 同时记录**（ILCE-7R 单卡槽，相机设置为 RAW+JPEG 输出），但 Browse DIDL-Lite 返回的所有 item title 都是 `.JPG`、`class=object.item.imageItem.photo`，4 个 `<res>` 的 MIME 全是 `image/jpeg`——完全没有 ARW item 或 `.ARW` `<res>`。`ORG_DSC03201.JPG` 解析尺寸 7360×4912、大小 5.9MB，正好对应 A7R v1 高画质 JPEG 输出。ARW 2.0 单文件应 30–40MB 量级、MIME `image/arw` 或 `image/x-sony-arw`，两者均未出现。

Share 模式 ContentDirectory **从根源上过滤掉 RAW 文件**——不是"卡上没 RAW"或"Browse 漏扫"，而是 Sony Share 模式设计上就不对外服务 RAW。Open Question 1 已关闭（见下）。

这条通道的正确定位：**它解决的是"绕过 Imaging Edge 强制降质 → 拿到相机全分辨率 JPEG 原图"的问题，而非"从 Share 模式拿 ARW RAW"的问题。后者对 ILCE-7R 在 Share 模式下已确认不可能。**

## Sony MediaServer HTTP 路由机制 — protocolInfo MIME 是唯一路由键

### route 改写探测的致命缺陷（已更正）

2026-12-01 初版 route 改写探测使用了**裸 `!` 分隔符未 URL-encode**——Sony MediaServer HTTP 直接拒绝格式错误的 query 返回 404，**不是路由表 miss**。所有改写 ObjectID、size、前缀、后缀的测试都因同一原因返回 404，初版路由三层模型基于错误数据，**全部推翻**。

### 正确的 route 改写探测（全 URL-encoded）

2026-12-01 17:07–17:15，使用 DIDL-Lite 原样提取的 URL（全部特殊字符正确 URL-encode：`!`→`%21`、`_`→`%5f`、`/`→`%2f`、`:`→`%3a`）做隔离测试：

| Test | path | query 改了什么 | HTTP | 结论 |
|---|---|---|---|---|
| **baseline** | `ORG_DSC03332.JPG` | 原样（`http-get:*:image/jpeg:*` + ObjectID + size） | ✅ **200** | Content-Length=5505024，完全匹配 DIDL `<res size>` |
| A | ORG_ .JPG | size 5505024 → **0** | ✅ **200** | size 不是路由键 |
| B | ORG_ .JPG | ObjectID 末位 **9→8** | ✅ **200** | ObjectID 不是路由键 |
| C | **RAW_** .JPG | 不变 | ✅ **200** | 前缀装饰性 |
| G | **无前缀** DSC03332.JPG | 不变 | ✅ **200** | 前缀彻底无关 |
| H | ORG_ .**ARW** | MIME → **image/arw** | ❌ **404** | 见下 |
| I | ORG_ .**ARW** | MIME → **image/x-sony-arw** | ❌ **404** | 见下 |
| J | 无前缀 .**ARW** | MIME → **image/arw** | ❌ **404** | 见下 |
| K | 无前缀 .**ARW** | MIME → **image/x-sony-arw** | ❌ **404** | 见下 |
| E | ORG_ .JPG | query 所有字段值清空（只留 `%21%21%21%21%21%21%21`） | ❌ **404** | query 格式不能为空 |
| F | ORG_ .JPG | 完全去掉 query | ❌ **404** | query 必须存在 |

### 修正后的路由模型

```
Sony MediaServer HTTP 路由键 = 仅 query 字段 3（protocolInfo）的 MIME 部分
                              = http-get:*:<MIME>:*

路径 (前缀 ORG_/RAW_/LRG_/无前缀) → 完全装饰性，MediaServer HTTP 不查
后缀 (.JPG/.ARW/.MP4)              → 完全装饰性，MediaServer HTTP 不查
query 字段 1 (ObjectID)             → 不是路由键，ContentDirectory 复制 item 属性
query 字段 5 (size)                 → 不是路由键，ContentDirectory 复制 res 属性
query 格式                          → 必须存在 !...!...!...!...! 结构（URL-encoded 后），空了直接 404
```

### 对 ARW 探测的决定性意义

所有 MIME 为 `image/jpeg` 的改写全 200，所有 MIME 为 `image/arw` 或 `image/x-sony-arw` 的改写全 404——**不管 path 前缀/后缀是什么、不管 ObjectID/size 是什么**。这说明：

1. Sony MediaServer HTTP **路由表里只注册了 `image/jpeg` 和 `video/mp4` 两个 MIME**
2. 注册行为来自 ContentDirectory Browse——**当前卡是 RAW+JPEG 同时记录**（ILCE-7R 单卡槽），但 Browse DIDL-Lite 不暴露 ARW item 或 `.ARW` `<res>` → MediaServer HTTP 就没有 ARW MIME 路由条目
3. **Share 模式 ContentDirectory 从根源上过滤掉 RAW 文件**——不是"Browse 漏扫"，是 Sony Share 模式设计上就不对外服务 RAW

### URL query 参数格式

之前我们看到 `?SID=xxx&CHUNK=1&START=0&END=-1` 是旧版 Share 模式参数；这次 xmllint 解出的原生 URL 用 Sony 自定义的 `!...!...!...!` 格式（URL-encoded 后）：

| item 类型 | query 格式（解码后） |
|---|---|
| **JPEG ORG_**（原始分辨率，PN=* 通配） | `?!objectId?!http-get:*:image/jpeg:*?!size!!!!` |
| **JPEG LRG_/SM_/TN_**（带 PN token） | `?!objectId?!http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_LRG?!size!!!!` |
| **MP4 主视频**（带完整 DLNA profile token） | `?!objectId?!http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_MP_HD_AAC_MPS;DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00500000000000000000000000000000?!size!!duration!!!` |

objectId 本身是 Sony 结构化 ID：`04_02_0596004088_000005_000001_000000`，前缀 `04_02` 代表 item 层级。

### 对我们的代码意味着什么

| 模块 | 影响 |
|---|---|
| `DlnaResourceSelector.originalResource()` | 现有双重条件 `profile == null && ORG_ basename` 仍是对的——虽然前缀装饰性，但 Sony 在 ContentDirectory 里恰好给原始文件用了 `ORG_`，双重条件是最稳定的识别方式 |
| URL 提取与使用 | 必须原样使用 Browse 返回的 URL 中的 **protocolInfo MIME 部分**（query 字段 3）——MIME 是唯一路由键。path 前缀/后缀、ObjectID、size 虽为装饰性（改写可能仍返回同文件），但原样使用最稳定；query 格式必须存在 `!...!...!...!...!` 结构，空了直接 404 |
| ContentDirectory 遍历策略 | MediaServer 的路由表由 Browse 决定——**我们能拿到的文件就是 Browse 返回的那些**，没有绕过 ContentDirectory 直接下载的捷径 |

## 完整原生 DIDL-Lite 结构（2026-12-01，xmllint 解包）

**之前的 bash 脚本用 escape 版 (`&lt;container ...`) 解析失败**，用 `xmllint --xpath 'string(//*[local-name()="Result"])'` 能直接从 SOAP `<Result>` 里取出原生 XML。两个 item 类型的结构差异：

### JPEG item（DSC03201.JPG 起，4 个 `<res>`）

```xml
<item id="04_02_0596004088_000005_000001_000000" parentID="03_01_0596004088_000005_000000_000000">
  <dc:title>DSC03201.JPG</dc:title>
  <upnp:class>object.item.imageItem.photo</upnp:class>
  <dc:date>2026-11-28T15:55:31</dc:date>
  <res protocolInfo="http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_LRG;DLNA.ORG_CI=1">
    http://10.0.0.1:60151/LRG_DSC03201.JPG?%2104%5f02...
  </res>
  <res protocolInfo="http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_SM;DLNA.ORG_CI=1">
    http://10.0.0.1:60151/SM_DSC03201.JPG?%2104%5f02...
  </res>
  <res protocolInfo="http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_TN;DLNA.ORG_CI=1">
    http://10.0.0.1:60151/TN_DSC03201.JPG?%2104%5f02...
  </res>
  <res protocolInfo="http-get:*:image/jpeg:*" size="5996544" resolution="7360x4912">
    http://10.0.0.1:60151/ORG_DSC03201.JPG?%2104%5f02...
  </res>
</item>
```

### MP4 item（MAH02036.MP4 起，2 个 `<res>`，无前缀）

```xml
<item id="04_02_0596004088_000001_000001_000000" parentID="03_01_0596004088_000001_000000_000000">
  <dc:title>MAH02036.MP4</dc:title>
  <upnp:class>object.item.videoItem.movie</upnp:class>
  <dc:date>2026-03-29T19:32:08</dc:date>
  <res protocolInfo="http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_MP_HD_AAC_MPS;DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=..."
       size="23218045" duration="0:00:15.360" resolution="1440x1080">
    http://10.0.0.1:60151/MAH02036.MP4?%2104%5f02...
  </res>
  <res protocolInfo="http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_TN;DLNA.ORG_CI=1">
    http://10.0.0.1:60151/MAH02036.MP4?%2104%5f02...
  </res>
</item>
```

### 目录层级（4 层）

```
ObjectID=0 → PhotoRoot (container) → 02_00_* storage (6 子容器)
  → 03_01_* 日期文件夹 (container, childCount=实际文件数)
    → 04_02_* item (photo/movie，直接放这里)
```

### 两通道 AVContent 能力差异

| 维度 | Smart Remote Control 模式 | Share 模式 |
|---|---|---|
| **发现** | ScalarWebAPI（ILCE-7R 可能没有） | XPushList + ContentDirectory（确定有） |
| **avContent `getContentList`** | 官方 *21 脚注列出"不支持 Transferring images" | Description XML 宣告了 `ActionList_URL` 指向 `:10000/sony`，但 serviceList 无 ScalarWebAPI 条目 |
| **avContent `original[]` raw 条目** | 较新型号有；ILCE-7R dump 里无 `setCameraFunction` → 无法切到 Contents Transfer → avContent 整体 gate 掉 | 未实测；`:10000` 端口在 Share 模式下是否响应 `avContent` 方法仍未知 |
| **ContentDirectory Browse** | 这条通道不存在 | **确定可用**，但只暴露有损格式（JPEG 4 尺寸 + MP4 主/缩略） |
| **拿 ARW RAW 的可能性** | 若能绕过 `setCameraFunction` gate，则 avContent 直接返回 | 路由表由 Browse 决定，Browse 从未暴露 RAW → 不可能 |

## 猜测与假设

| # | 猜测 | 依据 | 可验证性 |
|---|---|---|---|
| G1 | Sony MediaServer HTTP 路由键 = 仅 protocolInfo MIME，path 前缀/后缀/ObjectID/size 全装饰性 | route 改写探测（全 URL-encoded）：改 ObjectID→200、改 size→200、改前缀/无前缀→200、改 MIME image/jpeg→image/arw→404 | ✅ 已证 |
| G2 | Share 模式 ContentDirectory 从根源上过滤 RAW 文件 | **当前卡就是 RAW+JPEG 同时记录**（ILCE-7R 单卡槽），但 Browse DIDL-Lite 不暴露 ARW item/`.ARW` `<res>`；route 改写探测改 MIME 为 `image/arw`/`image/x-sony-arw` 全部 404 | ✅ 已证（针对 ILCE-7R Share 模式） |
| G3 | Smart Remote Control 模式下 `setCameraFunction` gate 是 Sony 固件硬限制，ILCE-7R 无法通过任何 API 绕过进入 Contents Transfer 状态 | 三个 ILCE-7R dump（intelligent/aperture/manual）里都没有 `setCameraFunction`；对比较新型号（as100/qx10）dump 里有且能切换 | ✅ 高置信 |
| G4 | Share 模式下 `:10000/sony/avContent` 可能可达，但它返回的内容可能和 Smart Remote 模式相同（gate 掉 Transferring images） | Description XML 同时宣告 ActionList_URL，但 Share 模式 serviceList 无 ScalarWebAPI | 未证：需要 Share 模式下发 `POST /sony/avContent` 探测 |

## Evidence — 真机 4 级 Browse 路径

所有 curl 命令发往 `http://10.0.0.1:64321/upnp/control/ContentDirectory`，SOAP `BrowseDirectChildren`，`Filter=*`。

### Level 1 — objectId "0" → PhotoRoot 容器

```xml
<container id="PhotoRoot" restricted="1" parentID="0" childCount="1">
  <dc:title>PhotoRoot</dc:title>
  <upnp:class>object.container</upnp:class>
  <av:mediaClass>P,V</av:mediaClass>
</container>
```

### Level 2 — objectId PhotoRoot → Date 容器

```xml
<container id="02_00_0598434472_000000_000000_000000" childCount="6">
  <dc:title>Date</dc:title>
  <upnp:class>object.container</upnp:class>
  <av:containerClass>photoAllDateTime:1</av:containerClass>
</container>
```

### Level 3 — Date → 日期文件夹容器

```
03_01_0598434472_000001_... title=2026-3-29        childCount=6
03_01_0598434472_000002_... title=2026-10-16      childCount=1
03_01_0598434472_000003_... title=2026-11-1       childCount=2
03_01_0598434472_000004_... title=2026-11-7       childCount=27
03_01_0598434472_000005_... title=2026-11-28      childCount=123  ← 本次实测
03_01_0598434472_000006_... title=2026-11-29      childCount=87
```

### Level 4 — 2026-11-28 → 真正的 `<item>`（核心证据）

每个 item **有 4 个 `<res>`**，顺序和 profile token 完全固定：

| # | protocolInfo | PN token | URL 前缀 | 含义 | 尺寸 |
|---|---|---|---|---|---|
| 1 | `http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_LRG;DLNA.ORG_CI=1` | `JPEG_LRG` | `LRG_` | ≈1920×1080 预览 | — |
| 2 | `http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_SM;DLNA.ORG_CI=1` | `JPEG_SM` | `SM_` | VGA 小图 | — |
| 3 | `http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_TN;DLNA.ORG_CI=1` | `JPEG_TN` | `TN_` | 缩略图 | — |
| 4 | `http-get:*:image/jpeg:*` | **无**（第 4 字段 = `*`） | `ORG_` | **全分辨率 JPEG 原图** | `7360×4912`, `size=5996544` |

**关键发现**：Sony ILCE-7R 的 **全分辨率 JPEG 用 `protocolInfo` 第 4 字段为 wildcard `*` 来标识**，没有 PN profile token。URL 前缀 `ORG_` 是唯一能直接区分原始分辨率文件的文本线索。**注意所有 4 个 `<res>` 的 MIME 字段都是 `image/jpeg`——目前样本里 ContentDirectory 没有暴露任何 ARW RAW**（见 Open Question 1：RAW+JPEG 记录时是否不同）。

以 DSC03201.JPG 为例：

```
res #1  URL: http://10.0.0.1:60151/LRG_DSC03201.JPG?...   PN=JPEG_LRG
res #2  URL: http://10.0.0.1:60151/SM_DSC03201.JPG?...   PN=JPEG_SM
res #3  URL: http://10.0.0.1:60151/TN_DSC03201.JPG?...   PN=JPEG_TN
res #4  URL: http://10.0.0.1:60151/ORG_DSC03201.JPG?...   PN=*   size=5996544  resolution=7360x4912
```

所有 10 个 item（DSC03201–DSC03210）呈现完全相同的 `<res>` 模式——这是 Sony ILCE-7R Share 模式 ContentDirectory 的稳定行为，而非单文件偶然。

## ObjectId 稳定性观察

Sony ContentDirectory objectId 格式是**设备内部生成的结构化 ID**，不以会话为作用域：

```
PhotoRoot → 02_00_0598434472_000000_000000_000000 → 03_01_0598434472_000005_000000_000000
                                                                     → 04_02_0598434472_000005_000001_000000
```

实测跨 WiFi 断连重连后，同一日期文件夹的 objectId 保持不变。但如果卡上新增/删除照片，序号段（`000005` / `000001` 部分）可能变化，导致旧 ID 返回 `NoSuchObject`（UPnP 600 错误）。这意味着我们必须在每次 Browse 时重新从返回里建立 objectId↔handle 映射，不能持久化。

## Root Cause — 选择器优先级错配

当前 `DlnaResourceSelector.originalResource()` 的优先级（commit `c895138`）：

```kotlin
fun originalResource(entry: DlnaEntry): DlnaResource? {
    val usable = entry.resources.filter { it.url.isNotBlank() }
    usable.firstOrNull { it.isRaw }                              // 1. RAW 容器
    usable.firstOrNull { it.profile.equals("PN_ORIGINAL") }      // 2. Sony HTTP token
    usable.firstOrNull { it.profile.equals("JPEG_LRG") }         // 3. ← 这里命中了！LRG_ 预览 ≈ 2M
    return usable.firstOrNull { !it.isThumbnail }                // 4. fallback
}
```

真机数据代入后：

| 资源 | profile | isThumbnail | isRaw | 被哪一级选中 |
|---|---|---|---|---|
| LRG_... | `JPEG_LRG` | ✗ | ✗ | **第 3 级** ← 被选为 "original" |
| SM_... | `JPEG_SM` | ✗ | ✗ | — |
| TN_... | `JPEG_TN` | ✓ | ✗ | — |
| ORG_... | **null** (`*`) | ✗ | ✗ | **无任何条件命中** |

**所有条件都跳过了真正的全分辨率 JPEG（第 4 个 `<res>`，profile=null），第 3 级把 JPEG_LRG（≈1920×1080 预览）当成了 original。**

## 为什么之前加的 "wildcard profile" 条件被漏掉了？

回查 `protocolProfile()` 的正则：

```kotlin
private fun protocolProfile(additionalInfo: String): String? {
    val regex = Regex("(?:DLNA\\.ORG_PN|SONY\\.COM_PN)=([^;]+)", RegexOption.IGNORE_CASE)
    return regex.find(additionalInfo)?.groupValues?.getOrNull(1)?.trim()?.ifBlank { null }
}
```

对 Sony 的第 4 个 `<res>`，`protocolInfo = "http-get:*:image/jpeg:*"`：
- `additionalInfo = "*"`（split(':')[3]）
- 正则匹配 `DLNA.ORG_PN=*` 或 `SONY.COM_PN=*` 时，`[^;]+` 会匹配 `*`，但 `.ifBlank { null }` — `"*"` 不是 blank，所以返回 `"*"`
- **然后 `DlnaResource.isThumbnail` 检查 `profile?.equals("JPEG_TN", ...)` 不会误判**（`"*"` ≠ `"JPEG_TN"`）
- **但 `originalResource` 也不会命中**（`profile.equals("JPEG_LRG")` 检查 `"*"` ≠ `"JPEG_LRG"`，且没有 `profile == null || profile == "*"` 这一级）

所以 `profile` 字段会是 `"*"` 而非 `null`。当前选择器没有 `profile == "*"` 的检查条件。

## 额外发现 — 目录层级比预期深一层

我们代码里 `ListObjectsAction.executeDlna()` 直接从 objectId `"0"` 开始 Browse，期望返回的就是 item。但 Sony ContentDirectory 的实际结构是：

```
"0" → PhotoRoot (container) → Date (container) → 日期文件夹 (container) → item
```

**3 层 container 之后才到 item。** 目前代码处理 container/item 分流逻辑是正确的（`DlnaEntry.Type.CONTAINER` → `PtpFormats.ASSOCIATION` → 可展开），所以能看到层级但下载拿到缩略图。如果有其他相机品牌的 DLNA MediaServer 直接把 item 放在 `"0"` 下（更扁平），我们也能处理——但对 Sony 来说我们永远会经历 3 层 container。

## 修复方案（已实现）

实际实现比 F1/F2/F3 更精细：用**双重条件**（`profile == null` AND URL basename 以 `ORG_` 开头）避免对非 Sony MediaServer 的误判。

最终代码（`transport/DlnaContentDirectoryTransport.kt`）：

```kotlin
/**
 * The resource to stream for "original", in order:
 *
 * 1. a RAW container — declared MIME/profile `raw`, or a `.ARW`-style URL suffix;
 * 2. Sony DLNA original — `profile == null` (protocolInfo PN field is wildcard `*`) AND
 *    URL basename starts `ORG_`. Double condition prevents false positive on files that
 *    merely happen to be named ORG_*. PNG_ORIGINAL is a Sony HTTP JSON-RPC token, not a
 *    DLNA ContentDirectory concept, so it is intentionally absent from this path;
 * 3. `JPEG_LRG` — the ~2M rendition camera apps settle for, best effort fallback when
 *    the server does not expose a wildcard original;
 * 4. any non-thumbnail, then any resource at all.
 */
fun originalResource(entry: DlnaEntry): DlnaResource? {
    val usable = entry.resources.filter { it.url.isNotBlank() }
    usable.firstOrNull { it.isRaw }?.let { return it }
    // Sony ILCE-7R DLNA ContentDirectory marks the original file with protocolInfo
    // wildcard PN (`http-get:*:image/jpeg:*` → profile=null) AND URL prefix ORG_.
    usable.firstOrNull { it.profile == null && urlBasename(it.url).startsWith("ORG_", ignoreCase = true) }
        ?.let { return it }
    usable.firstOrNull { it.profile?.equals("JPEG_LRG", ignoreCase = true) == true }?.let { return it }
    return usable.firstOrNull { !it.isThumbnail } ?: usable.firstOrNull()
}
```

与原始 F1 建议的差异：

| 项 | F1 建议 | 实际实现 |
|---|---|---|
| wildcard 条件 | `profile == null \|\| profile == "*"`（单一条件） | `profile == null && ORG_ basename`（双重校验） |
| PN_ORIGINAL 作为独立级 | 有（第 3 级） | 没有——PN_ORIGINAL 是 ScalarWebAPI HTTP 路径概念，DLNA 不存在此 token |
| `profile == "*"` 变体 | 覆盖 | 不需要——`protocolProfile()` 正则 `"[^;]+"` 匹配 `*` 后经 `.ifBlank { null }` 保持 null，wildcard 永远归一为 `profile == null` |

## Scope of Fix

| 模块 | 改动 | 复杂度 |
|---|---|---|
| `transport/DlnaContentDirectoryTransport.kt` | `DlnaResourceSelector.originalResource()` 第 2 级优先级改为 `profile == null && ORG_` | 低 |
| `transport/DlnaContentDirectoryTransport.kt` | 新增 `urlBasename()` 辅助函数用于 ORG_ 前缀匹配 | 低（5 行） |
| `transport/DlnaContentDirectoryTransport.kt` | `isThumbnail` — 无需改动（JPEG_TN/JPEG_SM/JPEG_LRG 各自带明确 token，wildcard 不会被误判） | 无 |
| `action/ListObjectsAction.kt` | 无需改动（sizeBytes 链路已就绪，修复后自动命中正确 res） | 无 |
| `action/DownloadAction.kt` | 无需改动（流式下载 + Content-Length 校验已就绪） | 无 |
| `action/ThumbnailAction.kt` | 无需改动（`thumbnail()` 匹配 JPEG_TN/SM profile，Sony 有明确 TN，已正确） | 无 |

## Open Questions

| # | 问题 | 状态 | 说明 |
|---|---|---|---|
| 1 | **Share 模式 ContentDirectory 是否暴露 ARW `<res>`** | ✅ **已关闭** | **当前卡是 RAW+JPEG 同时记录**（ILCE-7R 单卡槽），Browse DIDL-Lite 不暴露 ARW item 或 `.ARW` `<res>` → Share 模式 ContentDirectory 从根源上过滤 RAW。route 改写探测：改 protocolInfo MIME 为 `image/arw` / `image/x-sony-arw` 全部 404（不管 path 前缀/后缀/ObjectID/size），证实 MediaServer HTTP 路由表里没有 ARW MIME 条目 |
| 2 | **Share 模式下 `:10000/sony/avContent` 是否可达** | ❓未实测 | DLNA 通道拿 JPEG 没问题；若 Share 模式下 avContent 可达，可能绕过 ContentDirectory 的 RAW 过滤。Description XML 宣告 ActionList_URL = `http://10.0.0.1:10000/sony` 但 serviceList 无 ScalarWebAPI 条目 |
| 3 | **XPushList 动作是否需要实现** | ⏸️低优先级 | 四个 SOAP 动作提供传输事件通知，不阻塞下载本身 |
| 4 | **ConnectionManager.SourceProtocolInfo 为何不宣告 MP4** | ❓需解释 | 真机返回仅含 3 种带 DLNA.ORG_PN token 的 JPEG profile + 1 个 `image/jpeg:*` 通配，MP4（**有**完整 PN token `AVC_MP4_MP_HD_AAC_MPS`）不在列却能下载。SourceProtocolInfo 宣告范围与 MediaServer HTTP 实际可服务格式不一致，Sony 可能只宣告"推荐"格式 |

## Acceptance Criteria（JPEG 修复部分）

- [x] `DlnaResourceSelector.originalResource(entry)` 对 Sony ILCE-7R item 返回 `ORG_` 前缀的 `<res>`，而非 `LRG_`
- [ ] 下载 DSC03201.JPG 拿到 ≈5996544 字节（ORG_ URL 声明的 size），而非 ≈2M（LRG_ 级） —— 待真机回归
- [x] 缩略图路径仍然拿到 TN_ URL（`DlnaResourceSelector.thumbnail` 不被影响）
- [x] `PtpObject.sizeBytes` 显示正确的 ORG_ res 的 size 属性
- [x] 文件后缀正确（来自 ORG_ URL basename 或 dc:title）

## Acceptance Criteria（ARW RAW 部分 — 已关闭）

- ~~[ ] 若 RAW+JPEG 卡上 Browse 暴露 `.ARW` 后缀 URL（MIME `image/arw` / `image/x-sony-arw`），`DlnaResourceSelector.isRaw` 一级优先正确选中~~ ✅ **已证伪**
- ~~[ ] 下载拿到 ARW 文件而非 JPEG~~ ✅ **已证伪**
- [ ] 若 Share 模式下 `:10000/sony/avContent` 可达（Open Question 2），HTTP JSON-RPC 路径作为备选实现
- [x] Sony MediaServer HTTP 路由键 = 仅 protocolInfo MIME（route 改写探测已证：JPEG MIME 全 200，ARW MIME 全 404，ObjectID/size/prefix/suffix 均不影响）
- [x] Sony MediaServer HTTP query 必须存在 `!...!...!...!...!` 格式（全 URL-encoded），否则 404
- [x] ConnectionManager.SourceProtocolInfo 不是 MediaServer HTTP 的完整能力边界（MP4 有完整 DLNA PN token 却不在列，不在列仍能下载）

## Change History

| Date | Change |
| --- | --- |
| 2026-11-30 | Initial draft — 4 级真机 Browse 拿到 DIDL-Lite item 结构，定位 `originalResource` 第 3 级命中 JPEG_LRG 而非第 4 级 wildcard profile，给出 F1/F2/F3 修复方案。 |
| 2026-11-30 | 补充完整通道分析 + Status→Implemented：新增章节"Sony Wi-Fi 两条独立通道与 ILCE-7R 能力边界"，系统解释了① Smart Remote Control（*21 脚注准确，ILCE-7R 的 a7r dump 无 setCameraFunction 故无法进入 Contents Transfer 状态） vs Share 模式 DLNA（真正的文件入口，官方文档未覆盖）；② Imaging Edge 在 DLNA 路径上强制锁定 JPEG_LRG 级降质预览的客户端策略；③ 我们绕过此策略按 ORG_ 全分辨率 JPEG URL 流式下载。更新修复方案为实际代码（双重条件 `profile == null && ORG_ basename`）。 |
| 2026-11-30 | **事实修正**：① 澄清 ORG_ URL 目前实测返回的是全分辨率 JPEG（7360×4912、5.9MB，A7R v1 高画质 JPEG），不是 ARW——ARW 2.0 应 30–40MB 量级且需 `image/arw` MIME，两者均未出现；② 这条通道解决的是"绕过 Imaging Edge 强制降质 → 拿到全分辨率 JPEG 原图"的问题，而非"从 Share 模式拿 ARW RAW"；③ Open Question 1 升为最关键待验证项（RAW+JPEG 卡上 ContentDirectory 是否暴露 ARW `<res>`）；④ Imaging Edge 行为改用 Sony 官方帮助文档陈述，移除具体 Java 代码位置引用。 |
| 2026-12-01 | **路由机制层重大发现**（route 改写探测）：新增三章节——① **Sony MediaServer HTTP 路由三层模型**（前缀装饰、后缀装饰、query parameter 三元组为真正查表键；完整路由表 = Browse 返回的 URL 集合，无隐藏路由）；② **完整原生 DIDL-Lite 结构**（xmllint 解包，JPEG item 4 res + MP4 item 2 res，URL query 用 Sony 自定义 `!...!...!...!` 格式，MP4 无前缀）；③ **两通道 avContent 能力差异对照表**；④ **猜测与假设 G1–G4**（G1/G3 高置信证死）。Open Questions 更新：路由模型已证死收敛为 OQ1/OQ2；Acceptance Criteria 新增路由模型 + URL 使用原样式条目。核心结论更新：Share 模式 MediaServer 不做隐式 MIME 或后缀路由，所有路由条目必须先在 ContentDirectory Browse 里声明。 |
| 2026-12-01 | **ConnectionManager.SourceProtocolInfo 真机探测 + 反证**：GetProtocolInfo 真机返回仅 4 条全 `image/jpeg`（JPEG_TN/SM/LRG 带 DLNA.ORG_PN + `*` 通配），Sink 为空。**关键矛盾**：MAH02036.MP4 `<res>`（`video/mp4`）不在 SourceProtocolInfo 里却能正常下载。→ 推翻之前"GetProtocolInfo 是完整能力边界"的推理链，SourceProtocolInfo 仅宣告有正式 DLNA profile 注册的格式，MediaServer HTTP 有独立的格式注册通道。Open Question 1 从"已证死"回退为"最关键待验证"——Share 模式能不能拿 ARW 仍取决于 RAW+JPEG 卡上 Browse 有没有返回 `.ARW` URL。 |
| 2026-12-01 | **route 改写探测全套修正 — 路由三层模型推翻，MIME 是唯一路由键**：① 初版 route 改写探测（裸 `!` 未 URL-encode）全部返回 404，误以为是路由表 miss——**实际是 Sony 直接拒绝格式错误的 query**；② 正确 URL-encode 后隔离测试（DSC03332.ORG baseline = 200）：改 ObjectID→200、改 size→200、改前缀 ORG_→RAW_→200、**无前缀→200**（前缀彻底无关）；改 MIME `image/jpeg`→`image/arw`/`image/x-sony-arw`→**全部 404**（不管前缀/后缀/ObjectID/size）；③ **核心修正**：路由键 = 仅 query 字段 3（protocolInfo）的 MIME 部分，path 前缀/后缀/ObjectID/size 全是装饰性 metadata；④ **卡类型修正**：当前卡就是 RAW+JPEG 同时记录（ILCE-7R 单卡槽），但 Browse 不暴露 ARW item/`.ARW` `<res>` → Share 模式 ContentDirectory 从根源过滤 RAW；⑤ **MP4 protocolInfo 修正**：MP4 主视频 protocolInfo 第 4 字段有完整 DLNA profile token `AVC_MP4_MP_HD_AAC_MPS`（不是之前文档写的 `*` 通配）；⑥ Open Question 1 关闭（已证伪），Acceptance Criteria 更新。 |
