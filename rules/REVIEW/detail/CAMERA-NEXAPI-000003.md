# Sony ILCE-7R Share 模式 DLNA SCPD 接口规格 — ContentDirectory + ConnectionManager

- ID: CAMERA-NEXAPI-000003
- Category: NEXAPI
- Status: Observation
- Priority: P2
- Created: 2026-12-01
- Owner: —
- Related: [CAMERA-NEXAPI-000001](CAMERA-NEXAPI-000001.md) (ContentDirectory 路由模型), [CAMERA-NEXAPI-000002](CAMERA-NEXAPI-000002.md) (双 Description XML 入口), [CAMERA-DISCOV-000001](CAMERA-DISCOV-000001.md) (SSDP Discovery + XPushList)

## 概述

Sony ILCE-7R Share 模式 MediaServer 在 `http://<ip>:64321/` 下暴露 **两个 SOAP 服务** 的 SCPD（Service Control Protocol Definition），加上后端 HTTP 文件服务（端口 60151）：

| 服务 | SCPD 路径 | controlURL | 核心职责 |
|---|---|---|---|
| **ContentDirectory**（urn:schemas-upnp-org:service:ContentDirectory:1） | `/CdsDesc.xml` | `/upnp/control/ContentDirectory` | 目录浏览、条目查询（仅 4 个动作） |
| **ConnectionManager**（urn:schemas-upnp-org:service:ConnectionManager:1） | `/CmsDesc.xml` | `/upnp/control/ConnectionManager` | MIME 能力宣告、连接管理 |
| **XPushList**（urn:schemas-sony-com:service:XPushList:1） | `/XpushDesc.xml` | `/upnp/control/XPushList` | 事件推送（仅 DmsDescPush.xml 入口可见） |
| **MediaServer HTTP** | — | `http://<ip>:60151/<path>?<query>` | 文件下载（不是 SOAP，是标准 HTTP GET） |

**接口依赖链**（自顶向下）：

```
SSDP M-SEARCH 发现 → Description XML → 读 SCPD 拿 service/controlURL
→ SOAP ConnectionManager.GetProtocolInfo → 读 SourceProtocolInfo 拿 MediaServer 底层 MIME 能力
→ SOAP ContentDirectory.Browse → DIDL-Lite 返回 <container>/<item> + 每个 <item> 的 <res> URL
→ HTTP GET MediaServer HTTP → 按 Browse 返回的 <res> URL 直接下载文件（前缀/后缀装饰性，query 三元组是查表键）
```

**接口依赖链**（自顶向下）：

```
SSDP M-SEARCH 发现 → Description XML → 读 SCPD 拿 service/controlURL
→ SOAP ContentDirectory.Browse → DIDL-Lite 返回 <container>/<item> + 每个 <item> 的 <res> URL
→ HTTP GET MediaServer HTTP → 按 Browse 返回的 <res> URL 直接下载文件（前缀/后缀装饰性，query 三元组是查表键）

ConnectionManager.GetProtocolInfo → 读 SourceProtocolInfo（仅 DLNA profile 宣告，不是完整能力边界）
  ↳ 含 image/arw → 说明 RAW 有正式 DLNA profile 注册
  ↳ 不含 image/arw → 不能推出 MediaServer 不支持 RAW（MP4 反证）
```

**核心设计事实**：Sony Share 模式是一个**严格"声明即存在"的服务端**，但不是传统 UPnP 教程说的"ConnectionManager 宣告所有能力"——真机反证了 MediaServer HTTP 有自己独立的格式注册通道。真正的能力边界仍然由 **ContentDirectory Browse 返回的 `<res>` 集合** 决定：Browse 暴露了什么 `<res>`，MediaServer HTTP 就能 serve 什么。

---

## ContentDirectory SCPD（`/CdsDesc.xml`）

Sony ContentDirectory 严格遵循 UPnP ContentDirectory:1 规范的**最小动作集**——只有 4 个动作，没有 Search、没有 DeleteObject、没有任何厂商扩展。

### State Variables

| Name | DataType | sendEvents | 含义 | 备注 |
|---|---|---|---|---|
| `A_ARG_TYPE_ObjectID` | string | no | Browse 的 ObjectID 参数 | `0` = 根容器；PhotoRoot 起实际路径如 `02_00_20261130_01_01` |
| `A_ARG_TYPE_Result` | string | no | Browse 的 Result 输出 | DIDL-Lite XML（HTML 实体转义） |
| `A_ARG_TYPE_BrowseFlag` | string | no | Browse 模式 | `BrowseMetadata` / `BrowseDirectChildren`（allowedValueList 固定二选一） |
| `A_ARG_TYPE_Filter` | string | no | 返回字段过滤 | `*` = 全部；Sony 也接受空串 |
| `A_ARG_TYPE_SortCriteria` | string | no | 排序 | **必填**——不能省略，必须传空串 `<SortCriteria></SortCriteria>`，否则 HTTP 500 |
| `A_ARG_TYPE_Index` | ui4 | no | 分页起始索引 | |
| `A_ARG_TYPE_Count` | ui4 | no | 分页数量 | |
| `A_ARG_TYPE_UpdateID` | ui4 | no | 内容更新 ID | Sony 固定值，用于客户端缓存失效判断 |
| `SearchCapabilities` | string | no | Search 能力 | **空串**——Sony 不支持 Search |
| `SortCapabilities` | string | no | 排序能力 | **空串**——Sony 不支持排序 |
| `SystemUpdateID` | ui4 | **yes** | 系统更新 ID | sendEvents=yes，客户端可订阅内容变更事件 |

### Actions

#### `Browse`（核心，唯一数据获取通道）

| Argument | Direction | RelatedStateVariable | 备注 |
|---|---|---|---|
| `ObjectID` | **in** | A_ARG_TYPE_ObjectID | 起始 ObjectID |
| `BrowseFlag` | **in** | A_ARG_TYPE_BrowseFlag | `BrowseDirectChildren`（最常用） |
| `Filter` | **in** | A_ARG_TYPE_Filter | `*` |
| `StartingIndex` | **in** | A_ARG_TYPE_Index | 通常 `0` |
| `RequestedCount` | **in** | A_ARG_TYPE_Count | 通常 `100`（Sony 单卡实测不超过几百条） |
| `SortCriteria` | **in** | A_ARG_TYPE_SortCriteria | **必填空串** |
| `Result` | out | A_ARG_TYPE_Result | DIDL-Lite XML，HTML 实体转义 |
| `NumberReturned` | out | A_ARG_TYPE_Count | 本批次返回条数 |
| `TotalMatches` | out | A_ARG_TYPE_Count | 总匹配条数 |
| `UpdateID` | out | A_ARG_TYPE_UpdateID | 内容版本号 |

**SOAP 模板**（必须 1:1 照搬，Sony SOAP 解析器做了严格校验）：

```xml
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"
            s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:Browse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
      <ObjectID>%s</ObjectID>
      <BrowseFlag>BrowseDirectChildren</BrowseFlag>
      <Filter>*</Filter>
      <StartingIndex>0</StartingIndex>
      <RequestedCount>100</RequestedCount>
      <SortCriteria></SortCriteria>
    </u:Browse>
  </s:Body>
</s:Envelope>
```

**curl 调用**：

```bash
curl -sD - -X POST "http://${CAMERA_IP}:64321/upnp/control/ContentDirectory" \
    -H "Content-Type: text/xml; charset=utf-8" \
    -H "SOAPACTION: \"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\"" \
    --data-binary @browse_envelope.xml
```

**成功返回**：SOAP `<Result>` 内嵌 DIDL-Lite XML（HTML 实体转义），包含 `<container>`（目录）和 `<item>`（文件）。每个 `<item>` 有 1+ 个 `<res>` 元素，每个 `<res>` 有 URL、size、protocolInfo。

#### 其他三个动作（信息查询）

| Action | 输入 | 输出 | 实测返回值 |
|---|---|---|---|
| `GetSearchCapabilities` | 无 | `SearchCaps` (string) | **空串** |
| `GetSortCapabilities` | 无 | `SortCaps` (string) | **空串** |
| `GetSystemUpdateID` | 无 | `Id` (ui4) | 整数（如 `1`） |

### Sony 缺失的 ContentDirectory 标准动作

以下是 UPnP ContentDirectory:1 规范存在但 Sony SCPD **未声明**的动作——Share 模式 MediaServer 只读：

| 缺失动作 | 规范用途 | 对我们的影响 |
|---|---|---|
| **`Search`** | 按过滤器搜索条目 | ❌ **无法按文件名直接搜**，只能 Browse 下钻 |
| **`DeleteObject`** | 删除容器或条目 | ❌ DLNA 无法删除文件——所有删除必须走 PTP 通道 |
| **`CreateObject`** | 创建容器 | ❌ 无法通过 DLNA 在卡上建文件夹 |
| **`UpdateObject`** | 更新条目元数据 | ❌ 无法改标题/标签 |
| **`DestroyObject`** | 删除对象（同 DeleteObject） | ❌ |

### 真机 DIDL-Lite item 结构（Browse 返回）

Sony Browse 对 JPEG item 返回 **4 个 `<res>`**，对 MP4 item 返回 **2 个 `<res>`**：

**JPEG item（DSC03201.JPG 起）**：

| # | `<res>` URL 前缀 | protocolInfo 第 4 字段 | 含义 | 实测 size |
|---|---|---|---|---|
| 1 | `ORG_` | `*`（通配） | **全分辨率原图**（7360×4912, ≈5.9MB, A7R v1 高画质 JPEG） | 5996544 B |
| 2 | `LRG_` | `JPEG_LRG` | 大尺寸预览 | 约 2MB |
| 3 | `SM_` | `JPEG_SM` | 小尺寸预览 | 约 100KB |
| 4 | `TN_` | `JPEG_TN` | 缩略图 | 约 10KB |

URL 结构：`http://<ip>:60151/ORG_DSC03201.JPG?!objectId?!http-get:*:image/jpeg:*?!size!!!!`
query 参数是 Sony 自定义的 `!field!field!...!` 格式（URL-encoded 后 `%21...%21...%21`）。

**MP4 item（MAH02036.MP4 起）**：

| # | `<res>` URL 前缀 | protocolInfo | 含义 |
|---|---|---|---|
| 1 | **无前缀** | `video/mp4` | 主视频 |
| 2 | `JPEG_TN_` | `image/jpeg` | 视频缩略图 |

URL 结构：`http://<ip>:60151/MAH02036.MP4?!objectId?!http-get:*:video/mp4:*?!size!!!!?!duration!...!`
——MP4 无前缀，query 多了 duration 字段。

---

## ConnectionManager SCPD（`/CmsDesc.xml`）

ConnectionManager 是 MediaServer 的**DLNA profile 宣告**层——`SourceProtocolInfo` state variable 声明 MediaServer 注册过 DLNA profile 的 MIME 类型。**注意：真机反证了 SourceProtocolInfo 不是 MediaServer HTTP 的完整能力边界**——MAH02036.MP4 的 `<res>`（`video/mp4`）不在 SourceProtocolInfo 里但能正常下载。Sony 可能只宣告带 DLNA.ORG_PN token 的格式（JPEG_TN/SM/LRG 都有），通配项（`image/jpeg:*`）和无 PN token 的格式（MP4 主视频）由 MediaServer HTTP 独立注册，不走 ConnectionManager 宣告。

### State Variables

| Name | DataType | sendEvents | 含义 |
|---|---|---|---|
| `SourceProtocolInfo` | string | **yes** | MediaServer 能 source（对外服务）的 MIME 列表——逗号分隔 |
| `SinkProtocolInfo` | string | yes | MediaServer 能 sink（接收）的 MIME 列表——Sony Share 模式通常为空（纯 source） |
| `CurrentConnectionIDs` | string | yes | 当前活动连接的 ID 列表 |
| `A_ARG_TYPE_ConnectionStatus` | string | no | 连接状态枚举：OK / ContentFormatMismatch / InsufficientBandwidth / UnreliableChannel / Unknown |
| `A_ARG_TYPE_ConnectionManager` | string | no | ConnectionManager 引用 |
| `A_ARG_TYPE_Direction` | string | no | Input / Output（allowedValueList 固定二选一） |
| `A_ARG_TYPE_ProtocolInfo` | string | no | ProtocolInfo 参数类型 |
| `A_ARG_TYPE_ConnectionID` | i4 | no | 连接 ID（整数） |
| `A_ARG_TYPE_AVTransportID` | i4 | no | AVTransport ID |
| `A_ARG_TYPE_RcsID` | i4 | no | RCS ID |

### Actions

#### `GetProtocolInfo`（最关键）

| Argument | Direction | RelatedStateVariable | 备注 |
|---|---|---|---|
| `Source` | **out** | SourceProtocolInfo | 逗号分隔的 MIME 列表——MediaServer **能对外服务的所有类型** |
| `Sink` | out | SinkProtocolInfo | 逗号分隔的 MIME 列表——Share 模式通常为空 |

**curl 调用**：

```bash
SOAP='<?xml version="1.0" encoding="UTF-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"
            s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:GetProtocolInfo xmlns:u="urn:schemas-upnp-org:service:ConnectionManager:1"/>
  </s:Body>
</s:Envelope>'

printf "$SOAP" | curl -sD - -X POST "http://${CAMERA_IP}:64321/upnp/control/ConnectionManager" \
    -H "Content-Type: text/xml; charset=utf-8" \
    -H "SOAPACTION: \"urn:schemas-upnp-org:service:ConnectionManager:1#GetProtocolInfo\"" \
    --data-binary @- \
    | xmllint --xpath 'string(//*[local-name()="Source"])' - 2>/dev/null
```

**真机返回（ILCE-7R Share 模式，2026-12-01）**：

```
Source = http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_TN;DLNA.ORG_CI=1,
         http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_SM;DLNA.ORG_CI=0,
         http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_LRG;DLNA.ORG_CI=1,
         http-get:*:image/jpeg:*
Sink   = (空)
```

**真机返回的解读**：

- 3 条带 `DLNA.ORG_PN` token 的 JPEG profile + 1 条 `image/jpeg:*` 通配（对应 ORG_）
- **没有 `video/mp4`**——但 DIDL-Lite 里 MAH02036.MP4 主视频 `<res>` 确实存在且能正常下载
- 结论：`SourceProtocolInfo` **不是 MediaServer HTTP 的完整能力边界**。Sony 只宣告有正式 DLNA profile 注册的格式（JPEG_TN/SM/LRG），通配项（`image/jpeg:*`）和无 PN token 的格式（MP4 主视频、未来可能的 ARW）由 MediaServer HTTP 独立注册，不走 ConnectionManager 宣告
- 因此 `GetProtocolInfo` 不含 `image/arw` **不能** 推出 MediaServer 底层不注册 RAW——这个问题必须靠 RAW+JPEG 卡跑 Browse 来验证

#### `GetCurrentConnectionIDs` / `GetCurrentConnectionInfo`

用于管理当前活动的 UPnP 连接，对我们的文件下载流程**无实质影响**——MediaServer HTTP 下载不需要先建立 ConnectionManager 连接。

### ConnectionManager 缺失的动作

Sony CmsDesc.xml 只声明了 3 个动作。UPnP ConnectionManager:1 规范里还有 `PrepareForConnection` / `ConnectionComplete`，Sony **未声明**——再次印证 Share 模式是"直连式"文件服务，不需要预协商连接。

---

## XPushList SCPD（仅 `/DmsDescPush.xml` 入口可见）

XPushList 是 Sony **厂商扩展服务**（`urn:schemas-sony-com:service:XPushList:1`），用于向客户端推送内容变更事件。具体 SCPD 未独立存盘，但 CAMERA-NEXAPI-000002.md 已确认 4 个 SOAP 动作：

| Action | 方向 | 用途 |
|---|---|---|
| `X_TransferStart` | → Sony 推给客户端 | 新传输开始 |
| `X_GetPushRoot` | 客户端 → Sony | 请求推送根目录 |
| `X_TransferProgress` | Sony 推给客户端 | 传输进度 |
| `X_TransferEnd` | Sony 推给客户端 | 传输结束 |

XPushList **不阻塞文件下载**——我们不需要实现它就能完整跑通 ContentDirectory Browse → MediaServer HTTP GET 下载链路。

---

## MediaServer HTTP 路由层

MediaServer HTTP（端口 60151）不是 SOAP 服务，是标准 HTTP GET 文件下载服务。它的路由机制由 CAMERA-NEXAPI-000001.md 的真机 route 改写探测完全证死：

### 路由三层模型

```
┌─────────────────────────────────────────────────────────────┐
│ Layer 1: URL path 前缀装饰                                   │
│ LRG_/SM_/TN_/ORG_/RAW_/... 都是装饰性的——                   │
│ RAW_DSC03201.JPG 返回的文件 = ORG_DSC03201.JPG 返回的文件    │
│ （都是 5996544 B，完全相同的 JPEG）                           │
├─────────────────────────────────────────────────────────────┤
│ Layer 2: URL path 后缀装饰                                   │
│ .JPG / .ARW / .anything 都是装饰性的——                      │
│ .ARW 返回 404 不是 MediaServer 不支持 RAW，                  │
│ 是 ContentDirectory Browse 从未声明过 .ARW 路由条目          │
├─────────────────────────────────────────────────────────────┤
│ Layer 3: Query 参数 !objectId!protocolInfo!size!...!         │
│ 这是真正的路由查表键——去掉或改错 → HTTP 403                  │
│ Sony 自定义 !-分隔格式（URL-encoded 为 %21...%21）          │
└─────────────────────────────────────────────────────────────┘
```

**核心结论**：MediaServer HTTP **没有任何隐式路由**——完整路由表 = ContentDirectory Browse 返回的所有 `<res>` URL 集合。Browse 没暴露过的 URL 永远 404。

### MediaServer HTTP 和 ConnectionManager/Browse 的关系

```
ConnectionManager.GetProtocolInfo.SourceProtocolInfo
  ├─ 仅宣告 MediaServer 注册过 DLNA profile 的 MIME
  │  └─ 有 image/arw → RAW 有正式 DLNA profile
  │  └─ 无 image/arw → 不能推出 MediaServer 不支持 RAW
  │    （MP4 反证：不在列却能下载）
  │
ContentDirectory.Browse → DIDL-Lite <item>/<res>
  ├─ 决定客户端能看到哪些 <container>/<item>
  ├─ 每个 item 暴露哪些 <res>（MIME + URL 前缀 + size）
  │  ← 这是真正决定 MediaServer HTTP 能 serve 什么的来源
  │
MediaServer HTTP GET <res URL>
  └─ 按 Browse 返回的 URL 直接服务文件（前缀/后缀装饰性，query 是查表键）
```

三层之间的约束是**严格单向的**：Browse 决定 MediaServer HTTP。ConnectionManager 是额外的 profile 宣告层，不构成完整能力边界。

---

## 对现有代码的启示

| 模块 | 当前做法 | 建议 |
|---|---|---|
| `DlnaContentDirectoryTransport.SOAP_ENVELOPE` | 已 1:1 照搬 Sony 严格格式 | ✅ 保持不动——SortCriteria 必填空串、encodingStyle 属性、完整缩进 |
| `DlnaResourceSelector` | 双重条件 `profile == null && ORG_ basename` 优先选全分辨率 JPEG | ✅ 保持不动——ORG_ 的 protocolInfo 第 4 字段是 `*`（无 PN token），路由模型证死前缀装饰性 |
| `SsdpProbe` | Description XML fallback 链 Push 优先 | ✅ 保持不动——两个入口的 ContentDirectory/ConnectionManager controlURL 相同 |
| **`GetProtocolInfo` 调用** | **未实现** | ℹ️ 可用于确认 Sony 是否给 RAW 注册了 DLNA profile（有 image/arw 说明正式注册过），但不含不能推出不支持——MP4 反证了 SourceProtocolInfo 不是完整能力边界 |
| **Search / DeleteObject** | 可能误以为 Sony 有 | ❌ Sony ContentDirectory 不支持 Search/DeleteObject，DLNA 彻底只读——所有文件操作必须走 PTP 通道 |
| XPushList 实现 | 未实现 | ✅ 不阻塞下载链路，低优先级 |

---

## Open Questions

| # | 问题 | 状态 | 说明 |
|---|---|---|---|
| 1 | **SourceProtocolInfo 为什么不含 MP4** | ❓需解释 | 真机返回仅 3 种带 DLNA.ORG_PN token 的 JPEG profile + 1 个 `image/jpeg:*` 通配，MP4 主视频 protocolInfo 也是无 PN token 的通配但未宣告。推测 Sony 只宣告有正式 DLNA profile 注册的格式，通配项和视频格式由 MediaServer HTTP 独立注册 |
| 2 | **Share 模式 MediaServer HTTP 能否 serve `.ARW`** | ❓**最关键** | ConnectionManager 没宣告 image/arw 但这不构成否定（MP4 反证）。必须用 RAW+JPEG 卡跑 Browse，看是否返回 `.ARW` `<res>`——Browse 暴露了什么，MediaServer HTTP 就能 serve 什么 |
| 3 | **不同 Sony 机型 SCPD 是否相同** | ❓未实测 | ILCE-7M2（已只有 `/desc.xml`）、HX 系列、A7C 等——Search/DeleteObject/SortCriteria 必填等特性是否一致 |
| 4 | **Sony 为什么把 SortCriteria 做成必填** | ❓规格矛盾 | UPnP ContentDirectory:1 规范 SortCriteria 是 optional，Sony SOAP 解析器强制校验空值——这是 Sony SOAP 解析器的非标准行为 |

---

## Acceptance Criteria

- [x] Sony ILCE-7R Share 模式 ContentDirectory SCPD 仅 4 个动作（Browse + 3 信息查询），无 Search/DeleteObject
- [x] SortCriteria 是必填 in argument（空串），省略 → HTTP 500
- [x] ConnectionManager SCPD 仅 3 个动作，无 PrepareForConnection/ConnectionComplete
- [x] MediaServer HTTP 路由表 = Browse 返回的 `<res>` URL 集合（CAMERA-NEXAPI-000001 已证）
- [x] URL 前缀/后缀装饰性，query 三元组是真正查表键（CAMERA-NEXAPI-000001 已证）
- [x] ConnectionManager.SourceProtocolInfo 不是 MediaServer HTTP 的完整能力边界（MP4 反证：不在列却能下载）
- [ ] RAW+JPEG 卡上 Browse 是否暴露 `.ARW` URL（含 MIME `image/arw` / `image/x-sony-arw`）— 这是 Share 模式能否拿 ARW 的决定性验证

---

## Change History

| Date | Change |
|---|---|
| 2026-12-01 | Initial — 从 `/CdsDesc.xml` 和 `/CmsDesc.xml` 完整解析出 ContentDirectory（4 动作 + Search/DeleteObject 缺失 + SortCriteria 必填）和 ConnectionManager（3 动作 + SourceProtocolInfo 为顶层 MIME 声明）SCPD 规格，关联 CAMERA-NEXAPI-000001 路由三层模型建立三层依赖链，指出 GetProtocolInfo 是探测 Share 模式 RAW 能力边界的最快路径。 |
