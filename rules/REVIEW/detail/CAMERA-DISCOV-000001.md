# Sony Camera Remote API beta (Smart Remote Control) 发现链路缺失：Description XML 内 ActionList_URL 未被解析

- ID: CAMERA-DISCOV-000001
- Status: Implemented
- Priority: P1
- Created: 2026-11-29
- Owner: —
- Related: `CAMERA-CONNCT-000001` (连接守护), `CAMERA-OPCODE-000001` (PTP opcode 标准优先)

## Background & Goal

用户连接 Sony ILCE-7R（Alpha 7R 第一代，2013 年产品）时，发现层返回 `transportKind=PTP`（端口 15740），连接阶段在 `connectIpWithFallback` 的三条候选（标准 PTP → Fuji 扩展 PTP → Sony HTTP）全部被拒绝。现场 SSDP 响应如下：

```
server: UPnP/1.0 SonyImagingDevice/1.0
location: http://10.0.0.1:64321/DmsDescPush.xml
st: urn:schemas-sony-com:service:XPushList:1
friendlyName: ILCE-7R
modelName: SonyImagingDevice
```

`SonyImagingDevice` 是 Sony **Camera Remote API beta**（又名 Smart Remote Control）模式的固定标识。这套 API 用 HTTP JSON-RPC 暴露拍照控制和文件传输，不是 PTP/IP。Discovery 阶段完全错失了这条路径。

本记录根因、协议背景与修复。

## Sony Camera Remote API beta 协议速览

ILCE-7R 这类老款 Alpha 7 在安装 **Smart Remote Control** PlayMemories 应用后，会进入 `SonyImagingDevice` 模式，对外暴露一套 HTTP JSON-RPC API。协议分层：

| 分层 | 值 |
|------|---|
| **SSDP ST** | `urn:schemas-sony-com:service:XPushList:1`（不是 `ScalarWebAPI`！） |
| **UPnP Location** | `http://<host>:<端口>/<描述>.xml` — 例如 `http://10.0.0.1:64321/DmsDescPush.xml` |
| **Description XML** | `<av:X_ScalarWebAPI_ActionList_URL>` 内含真正的 API base URL，例如 `http://10.0.0.1:10000/sony` |
| **API 端点** | `POST /sony/camera`（拍照控制）, `POST /sony/avContent`（文件浏览 + 下载） |
| **传输协议** | HTTP POST + JSON-RPC 1.0（非 SOAP） |

**关键：** 这套协议有两个独立端口，UPnP 描述端口和 API 端口是分离的：

```
Location:  http://10.0.0.1:64321/DmsDescPush.xml   ← UPnP 描述端点（仅用来拿 XML）
ActionList_URL: http://10.0.0.1:10000/sony         ← 真正的 HTTP JSON-RPC API
```

部分较新型号会同时在 SSDP 响应头里直接发 `X_ScalarWebAPI_ActionList_URL`；而老款（如 ILCE-7R）**只在 Description XML 里发**，不发 header。官方 PDF slide deck 《Ruby Meets Sony Camera Remote API》（tonytonyjan.net/slides/2015-02-19-sonycam/slides.pdf）给出了完整的请求/响应结构示例。

## Finding

### F1. `extractActionListUrl(headers)` 只看 SSDP 响应头，错过 XML 内的值

ILCE-7R 的 SSDP 响应头里根本没有 `X_ScalarWebAPI_ActionList_URL` — 这不是 header case/hyphen 变体，而是相机按设计就没把这个 header 发出来。老款 Smart Remote Control 设备的 API base URL 只存在于 UPnP Description XML 内部：

```xml
<!-- http://10.0.0.1:64321/DmsDescPush.xml -->
<root>
  <device>
    <friendlyName>ILCE-7R</friendlyName>
    <manufacturer>Sony Corporation</manufacturer>
    <modelName>SonyImagingDevice</modelName>
  </device>
  <av:X_ScalarWebAPI_Service>
    <av:X_ScalarWebAPI_ServiceType>camera</av:X_ScalarWebAPI_ServiceType>
    <av:X_ScalarWebAPI_ActionList_URL>
      http://10.0.0.1:10000/sony
    </av:X_ScalarWebAPI_ActionList_URL>
  </av:X_ScalarWebAPI_Service>
</root>
```

`extractActionListUrl` 返回 null 后，`transportKind` 被降级为 `TransportKind.PTP`，整个 `discoverIp` 链路对 SonyImagingDevice 设备宣告失败。

### F2. `fetchDescription` 只解析 3 个字段，完全忽略 namespace

`fetchDescription` 的 XML parser 只匹配 `keys = setOf("friendlyName", "manufacturer", "modelName")`，并且没有启用 `FEATURE_PROCESS_NAMESPACES`。因此：

1. 带 `av:` namespace 前缀的 `av:X_ScalarWebAPI_ActionList_URL` 根本不会被解析
2. 即便把 tag 名加入 `keys`，parser 没有 process-namespaces 时返回的原始 tag 名是 `av:X_ScalarWebAPI_ActionList_URL`（带前缀），而不是 local name `X_ScalarWebAPI_ActionList_URL`

修复需要同时启用 namespace 处理并扩展 keys 集合。

### F3. Location header 端口（64321）不是 API 端口，污染了 `device.port`

修复 F1/F2 之前的中间版本曾尝试把 `URL(location).port`（64321，UPnP HTTP 描述端点端口）直接写入 `DiscoveredIpDevice.port`。这导致 `IpCameraDiscovery.merge` 把 mDNS 报告的 PTP 默认端口 15740 覆盖成 64321，后续 PTP fallback 也在错误端口上尝试。

正确设计：`device.port` 只承载 PTP 端口语义（来自 mDNS 或默认 15740），HTTP API 端口由 `actionListUrl` 字符串自带（如 `http://10.0.0.1:10000/sony`）。两者职责严格分离。

## Impact / Conflict

- **SonyImagingDevice 模式完全不可用。** 所有安装了 Smart Remote Control 的老款 Sony 相机（ILCE-7R、ILCE-7、ILCE-7S、NEX 系列等）都会走到 F1→F2 路径，transportKind 被判为 PTP，连接必然失败。
- **Discovery 层的端口语义混淆。** F3 暴露了 `device.port` 的设计漏洞：它原本是 PTP 端口，但 SsdpProbe 把它当作 HTTP 端口来填充，导致 merge 后的值既不是真正的 PTP 端口也不是真正的 HTTP 端口。
- **HTTP fallback 需要硬编码兜底。** 即便修完 F1/F2，某些极个别 Sony 相机可能在 Description XML 里也不暴露 ActionList_URL（未安装 Smart Remote Control、固件版本过旧等）。因此 `connectIpWithFallback` 的 HTTP 候选序列必须无条件尝试 `:10000/sony`（Sony 官方规范里的 canonical API 端口），作为最后的兜底。

## Fix

### 1. `fetchDescription` 启用 namespace 处理并扩展 keys 集合

```kotlin
val parser = Xml.newPullParser().apply {
    setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
}
val keys = setOf(
    "friendlyName", "manufacturer", "modelName",
    "X_ScalarWebAPI_ActionList_URL",  // ★ 新增
)
```

启用 `FEATURE_PROCESS_NAMESPACES` 后，`parser.name` 返回的是不带 namespace 前缀的 local name，所以 XML 内的 `<av:X_ScalarWebAPI_ActionList_URL>` 会匹配 `"X_ScalarWebAPI_ActionList_URL"` 这一项。

### 2. `actionListUrl` 双来源（header 优先 → Description XML 兜底）

```kotlin
val actionListUrl = extractActionListUrl(headers)
    ?: description["X_ScalarWebAPI_ActionList_URL"]
```

header 里有的型号直接发（新型 ScalarWebAPI 设备），没有的型号从 Description XML 拿（Camera Remote API beta 设备）。双来源覆盖所有型号。

### 3. SsdpProbe 不再覆盖 `device.port`

SsdpProbe 只设置 host 和 actionListUrl，**不**设置 port。port 字段保持 `DiscoveredIpDevice.port` 的默认值 15740，由 mDNS merge 逻辑在发现非标准 PTP 端口时覆盖。这样 PTP fallback 始终走正确端口。

### 4. `connectIpWithFallback` HTTP 候选加入 `:10000/sony`

```kotlin
val httpCandidates = buildList {
    device.actionListUrl?.let { add(it) }
    add("http://${device.host}:10000/sony")          // ★ Sony canonical API 端口
    add("http://${device.host}:${device.port}/sony")
    add("http://${device.host}/sony")
    add("http://${device.host}:8080/sony")
}
```

### 修复后 ILCE-7R 完整链路

```
Discovery:
  SSDP ST=sddp:all 命中 → Location: http://10.0.0.1:64321/DmsDescPush.xml
  fetchDescription (启用 FEATURE_PROCESS_NAMESPACES)
    → 解析到 X_ScalarWebAPI_ActionList_URL = "http://10.0.0.1:10000/sony"
  extractActionListUrl(headers) → null（header 里没发）
  回退 description map → http://10.0.0.1:10000/sony ✓
  device = { port: 15740, actionListUrl: "http://10.0.0.1:10000/sony", transportKind: HTTP_SONY }

Connect fallback:
  1. PTP/IP std (port 15740) → refused ✓（本来没有 PTP）
  2. PTP/IP Fuji (port 55740) → refused ✓
  3. Sony HTTP:
     a) http://10.0.0.1:10000/sony → POST /sony/camera → ✓ 连接成功！
```

## SonyImagingDevice 模式下的文件传输能力

ILCE-7R 上的 Camera Remote API beta（Smart Remote Control）虽然没有 PTP/IP，但 HTTP API 本身支持 `avContent` 端点，提供 `getContentList`（列出照片/视频）和按 URL 下载文件的能力。`SonyHttpTransport` 已具备 `callAvContent` 方法，后续接线时只需把 `ListObjectsAction` / `DownloadAction` 重定向到 `avContent` 端点即可。

## Change History

- 2026-11-29 — Created。根因定位为三层：① SSDP XPushList 类型设备不发 `X_ScalarWebAPI_ActionList_URL` header，② `fetchDescription` 未启用 namespace 处理且未解析 XML 内的 `X_ScalarWebAPI_ActionList_URL` 元素，③ Location header 的 UPnP 描述端口与 API 端口分离但被错误合并到 `device.port`。修复为 XML parser 扩展、actionListUrl 双来源兜底、SsdpProbe 不覆盖 port、HTTP fallback 加入 `:10000/sony` 作为 Sony canonical API 端口。提交于 commit `179e570` 之后的增量修复。
