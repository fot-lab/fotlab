# External Study — Sony Camera Remote API beta (HTTP JSON-RPC)

- ID: FOTLAB-SURVEY-000005
- Status: Draft
- Priority: P2
- Created: 2026-11-29
- Owner: —
- Related: [CAMERA-DISCOV-000001](../../REVIEW/detail/CAMERA-DISCOV-000001.md), [FOTLAB-SURVEY-000002](FOTLAB-SURVEY-000002.md)

## Background & Goal

Sony Alpha 7R (ILCE-7R) and many pre-PTP/IP wireless models (ILCE-7M2 and later add PTP/IP) expose file-transfer and camera-control through **Sony Camera Remote API beta**, a stateless HTTP JSON-RPC protocol. Our `feature/camera` module previously assumed all wireless Sony cameras spoke PTP/IP (port 15740) and failed with `ECONNREFUSED` on ILCE-7R because no PTP service listens there. This document records the protocol discovery, endpoint layout, and file-browsing/download chain so future Sony HTTP cameras work on the first try.

## 1. Protocol Overview

| Attribute | Value |
|-----------|-------|
| Transport | HTTP JSON-RPC (no explicit session handshake, no keepalive) |
| JSON-RPC version | 2.0 |
| Canonical API port | **10000** |
| UPnP description port | non-deterministic (device-assigned, see §2) |
| Service endpoints | `/sony/camera` · `/sony/avContent` · `/sony/system` · `/sony/postview` · `/sony/guide` |
| Used by | PlayMemories Mobile, Smart Remote Control (camera-side app), tony tony jan's `sonycam` gem, Imaging Edge Desktop (postview only) |

**Two Sony HTTP families exist — critical distinction:**

| Family | SSDP ST | API | Example |
|--------|---------|-----|---------|
| **ScalarWebAPI** | `urn:schemas-sony-com:service:ScalarWebAPI:1` | header `X_ScalarWebAPI_ActionList_URL` → direct HTTP | ILCE-7M2, ILCE-7M3 |
| **SonyImagingDevice** | `urn:schemas-sony-com:service:XPushList:1` (or `ssdp:all` catch-all) | ActionList_URL buried inside UPnP Description XML, not in SSDP headers | ILCE-7R, ILCE-6000 |

Both converge on the same JSON-RPC endpoints. The difference is **discovery** — SonyImagingDevice never broadcasts `X_ScalarWebAPI_ActionList_URL` in SSDP response headers.

## 2. Discovery Flow

```
Mobile device                         Sony Camera
    |                                     |
    |-- UDP M-SEARCH (SSDP) ------------>|  ST: urn:schemas-sony-com:service:ScalarWebAPI:1
    |                                     |  ST: urn:schemas-sony-com:service:DigitalImaging:1
    |                                     |  ST: ssdp:all
    |                                     |
    |<-- SSDP RESPONSE -------------------|  (two possible forms)
    |                                     |
    |  Form A: ScalarWebAPI               |
    |    ST: urn:schemas-sony-com:service:ScalarWebAPI:1
    |    Location: http://10.0.0.1:49152/desc.xml
    |    X_ScalarWebAPI_ActionList_URL: http://10.0.0.1:10000/sony  ← header has it
    |                                     |
    |  Form B: SonyImagingDevice          |
    |    ST: urn:schemas-sony-com:service:XPushList:1
    |    Location: http://10.0.0.1:64321/DmsDescPush.xml
    |    (no X_ScalarWebAPI_ActionList_URL header)                   ← header missing!
    |                                     |
    |-- GET Location URL ---------------->|  fetchDescription()
    |                                     |
    |                                     |  <root xmlns:av="urn:schemas-sony-com:av">
    |                                     |    <av:X_ScalarWebAPI_Service>
    |                                     |      <av:X_ScalarWebAPI_ServiceType>camera</av>
    |                                     |      <av:X_ScalarWebAPI_ActionList_URL>
    |                                     |        http://10.0.0.1:10000/sony  ← found here
    |                                     |      </av:X_ScalarWebAPI_ActionList_URL>
    |                                     |    </av:X_ScalarWebAPI_Service>
    |                                     |  </root>
```

### 2.1 API base URL resolution order (in our code)

| Priority | Source | Example | Notes |
|----------|--------|---------|-------|
| 1 | SSDP header `X_ScalarWebAPI_ActionList_URL` | `http://10.0.0.1:10000/sony` | Direct hit; SonyImagingDevice **never** broadcasts this |
| 2 | UPnP Description XML `<av:X_ScalarWebAPI_ActionList_URL>` | `http://10.0.0.1:10000/sony` | Requires `XmlPullParser.FEATURE_PROCESS_NAMESPACES`; namespace prefix is stripped so local-name matches |
| 3 | Canonical fallback `:10000/sony` | `http://10.0.0.1:10000/sony` | Sony Camera Remote API beta spec hard-codes port 10000 |

**Never guess**: `:device.port/sony` (device.port is PTP port 15740 or 55740, semantically wrong for HTTP), `:80/sony`, `:8080/sony` — none of these have any protocol basis.

### 2.2 Location header ≠ API port

The `Location:` header in SSDP responses points to the **UPnP Description XML endpoint**, not the JSON-RPC API:

| Camera | Location (UPnP desc) | API (JSON-RPC) |
|--------|---------------------|----------------|
| ILCE-7R | `http://10.0.0.1:64321/DmsDescPush.xml` | `http://10.0.0.1:10000/sony` |
| ILCE-7M2 | `http://10.0.0.1:49152/desc.xml` | `http://10.0.0.1:10000/sony` |

**Never copy `Location`'s port into `device.port`**. Description-port and API-port are always different numbers.

## 3. API Reference — File Transfer Service (`/sony/avContent`)

All avContent APIs POST JSON-RPC 2.0 to `<ActionList_URL>/avContent`. Canonical base is `http://<host>:10000/sony/avContent`.

### 3.1 `getSchemeList` — 列出可用 scheme

| | |
|---|---|
| **Endpoint** | `POST <ActionList_URL>/avContent` |
| **Version** | `1.0` |
| **Purpose** | 获取设备支持的 scheme 列表。Sony 相机只返回 `["storage"]`。 |

**Request**
```json
{ "id": 1, "method": "getSchemeList", "params": [], "version": "1.0" }
```

**Response**
```json
{ "result": [[{ "scheme": "storage" }]], "id": 1 }
```

| Field | Type | Description |
|-------|------|-------------|
| `scheme` | string | 固定 `"storage"` |

### 3.2 `getSourceList` — 列出 scheme 下的 source

| | |
|---|---|
| **Endpoint** | `POST <ActionList_URL>/avContent` |
| **Version** | `1.0` |
| **Purpose** | 获取 scheme 下的 source 列表（即存储卡标识符）。 |

**Request**
```json
{ "id": 2, "method": "getSourceList",
  "params": [{ "scheme": "storage" }], "version": "1.0" }
```

**Response**
```json
{ "result": [[{ "source": "storage:memoryCard1" }]], "id": 2 }
```

| Field | Type | Description |
|-------|------|-------------|
| `source` | string | Sony 单卡相机固定 `"storage:memoryCard1"` |

**后续所有文件操作都用这个 source 作为 URI 前缀**，例如 `"storage:memoryCard1"` 表示存储卡根目录，`"storage:memoryCard1?path=2014-08-18"` 表示某个日期文件夹。

### 3.3 `getContentCount (v1.2)` — 获取内容计数

| | |
|---|---|
| **Endpoint** | `POST <ActionList_URL>/avContent` |
| **Version** | `1.2` |
| **Purpose** | 统计指定 URI 下的内容数量。支持两种视图模式：`"date"`（按日期分组）和 `"flat"`（平铺所有文件）。 |

**Request**
```json
{ "id": 3, "method": "getContentCount",
  "params": [{
      "uri": "storage:memoryCard1",
      "target": "all",
      "view": "date"
  }],
  "version": "1.2" }
```

| Param | Type | Required | Description |
|-------|------|----------|-------------|
| `uri` | string | ✅ | 目标 URI。根目录：`"storage:memoryCard1"`；日期文件夹：`"storage:memoryCard1?path=2014-08-18"` |
| `target` | string | — | `"all"` 返回全部；可选 `"still"` / `"movie_mp4"` / `"movie_xavcs"` 仅计数特定类型 |
| `view` | string | — | `"date"`（按日期视图）或 `"flat"`（平铺视图）。默认 `"date"` |
| `type` | string-array | — | 仅 `"date"` 视图可用的细分过滤器 |

**Response**
```json
{ "result": [{ "count": 7 }], "id": 3 }
```

### 3.4 `getContentList (v1.3)` — 列出文件内容（核心）

| | |
|---|---|
| **Endpoint** | `POST <ActionList_URL>/avContent` |
| **Version** | `1.3` |
| **Purpose** | 分页获取指定 URI 下的文件或子目录列表。最多每次返回 100 条。返回结果包含完整的下载 URL（`content[].url`）。 |

**Request**
```json
{ "id": 4, "method": "getContentList",
  "params": [{
      "uri": "storage:memoryCard1",
      "stIdx": 0,
      "cnt": 50,
      "view": "date",
      "sort": ""
  }],
  "version": "1.3" }
```

| Param | Type | Required | Description |
|-------|------|----------|-------------|
| `uri` | string | ✅ | 目标 URI（同 getContentCount） |
| `stIdx` | integer | ✅ | 起始索引，用于分页 |
| `cnt` | integer | ✅ | 最大返回条数，上限 100 |
| `view` | string | — | `"date"` / `"flat"` |
| `sort` | string | — | `"ascending"` / `"descending"` / `""`（不指定） |
| `type` | string-array | — | 仅 `"date"` 视图 |

**Response — 日期文件夹条目** (`contentKind: "directory"`)
```json
{ "result": [[{
    "uri": "storage:memoryCard1?path=2014-08-18",
    "title": "20140818",
    "content": null,
    "createdTime": "",
    "contentKind": "directory",
    "folderNo": "",
    "fileNo": "",
    "isPlayable": "false",
    "isBrowsable": "true",
    "isProtected": "",
    "remotePlayType": null
}]], "id": 4 }
```

**Response — 静态图片条目** (`contentKind: "still"`)
```json
{ "result": [[{
    "uri": "image:content?contentId=XXXXXXXXXX",
    "title": "",
    "content": {
      "original": [{
        "fileName": "DSC00001.JPG",
        "stillObject": "jpeg",
        "url": "http://ip:port/contentstransfer/orgjpeg/xxxxxxxx-xxxxxxxx"
      }],
      "smallUrl": "http://ip:port/contentstransfer/vga/xxxxxxxx-xxxxxxxx",
      "largeUrl": "http://ip:port/contentstransfer/scn/xxxxxxxx-xxxxxxxx",
      "thumbnailUrl": "http://ip:port/contentstransfer/thumb/xxxxxxxx-xxxxxxxx"
    },
    "createdTime": "2014-08-18T12:34:56+09:00",
    "contentKind": "still",
    "folderNo": "100",
    "fileNo": "0001",
    "isPlayable": "false",
    "isBrowsable": "false",
    "isProtected": "",
    "remotePlayType": null
}]], "id": 4 }
```

**Response — 视频条目** (`contentKind: "movie_mp4"` / `"movie_xavcs"`)
```json
{ "result": [[{
    "uri": "video:content?contentId=XXXXXXXXXX",
    "title": "",
    "content": {
      "original": [{
        "fileName": "MAH00002.MP4",
        "stillObject": "",
        "url": "http://ip:port/contentstransfer/organization/..."
      }],
      "thumbnailUrl": "http://ip:port/contentstransfer/thumb/..."
    },
    "createdTime": "2014-08-18T12:34:56+09:00",
    "contentKind": "movie_mp4",
    "folderNo": "100",
    "fileNo": "0002",
    "isPlayable": "false",
    "isBrowsable": "false",
    "isProtected": "",
    "remotePlayType": ["simpleStreaming"]
}]], "id": 4 }
```

#### Response 字段定义汇总

| Field | Type | 说明 |
|-------|------|------|
| `uri` | string | 资源标识符。日期文件夹：`storage:memoryCard1?path=YYYY-MM-DD`；图片：`image:content?contentId=xxx`；视频：`video:content?contentId=xxx` |
| `title` | string | 日期文件夹显示名（YYYYMMDD）。文件条目不使用 |
| `content` | object / null | 下载信息容器。日期文件夹为 `null` |
| `content.original[]` | object-array | 原始文件下载信息。包含 `fileName`、`stillObject`（`"jpeg"` / `"raw"` / `"mpo"` / `""`）、`url` |
| `content.largeUrl` | string | 2M 像素缩放版下载 URL |
| `content.smallUrl` | string | VGA 缩放版下载 URL |
| `content.thumbnailUrl` | string | 缩略图下载 URL |
| `createdTime` | string | ISO 8601 创建时间（日期文件夹为空） |
| `contentKind` | string | `"still"` / `"movie_mp4"` / `"movie_xavcs"` / `"directory"` / `""` |
| `folderNo` | string | 文件夹编号（如 `"100"` 表示 100XXXDCF / 100ANV01） |
| `fileNo` | string | 文件编号（如 `"0001"` 表示 DSC00001 / MAH00002） |
| `isPlayable` | string | `"true"` / `"false"` |
| `isBrowsable` | string | `"true"` / `"false"` — 日期文件夹为 `"true"`，文件为 `"false"` |
| `isProtected` | string | `"true"` / `"false"` / `""` |
| `remotePlayType` | string-array / null | 视频可能包含 `["simpleStreaming"]` 表示支持远程流式播放 |

#### ⚠️ URL 是设备动态分配的端口

`content[].url`、`largeUrl`、`smallUrl`、`thumbnailUrl` 里的端口号**通常不是 10000**。设备会动态分配一个下载端口（例如 56001），客户端必须**直接跟随完整 URL**，不要假设端口号。

#### ⚠️ 字段可能为 null 或空字符串

- `content`：日期文件夹为 `null`
- `content.original[]`：可能不返回某些格式（如只有 `jpeg` 没有 `raw`）
- `largeUrl` / `smallUrl` / `thumbnailUrl`：如果设备不支持该尺寸，字段可能为空字符串 `""` 或字段缺失
- `title`：文件条目为空字符串

### 3.5 `deleteContent (v1.1)` — 删除文件（已定义但暂未实现）

| | |
|---|---|
| **Endpoint** | `POST <ActionList_URL>/avContent` |
| **Version** | `1.1` |
| **Purpose** | 批量删除文件。每次最多 100 个 URI。 |

**Request**
```json
{ "id": 5, "method": "deleteContent",
  "params": [{ "uri": [
      "image:content?contentId=XXXXXX",
      "video:content?contentId=XXXXXX"
  ]}],
  "version": "1.1" }
```

**Response**
```json
{ "id": 5, "result": [] }
```

**前置条件**：`getEvent` 返回的 `cameraStatus` 必须为 `"ContentsTransfer"`。删除后相机状态变为 `"Deleting"`，完成后自动回到 `"ContentsTransfer"`。受保护文件会跳过并返回错误码 `41003`（部分删除成功）。

### 3.6 `getApplicationInfo` — 握手第一步

| | |
|---|---|
| **Endpoint** | `POST <ActionList_URL>/camera` |
| **Version** | `1.0` |
| **Purpose** | 获取服务器应用名和 API 版本。**官方规定客户端初始化时必须调用**。我们在 `SonyHttpSession.open()` 里作为第二个调用（紧跟 `getSchemeList`）来验证 JSON-RPC 链路是否可用。 |

**Request**
```json
{ "id": 1, "method": "getApplicationInfo", "params": [], "version": "1.0" }
```

**Response**
```json
{ "result": ["Smart Remote Control", "2.0.0"], "id": 1 }
```

| Index | Type | Description |
|-------|------|-------------|
| 0 | string | 应用名（如 `"Smart Remote Control"`、`"PlayMemories Mobile"`） |
| 1 | string | API 版本号（如 `"2.0.0"`）。客户端应检查 Major number ≥ 2 |

### 3.7 `getVersions` — 获取服务支持的 API 版本列表

| | |
|---|---|
| **Endpoint** | `POST <ActionList_URL>/camera` 或 `/system` 或 `/avContent` |
| **Version** | `1.0` |
| **Purpose** | 查询某个 API Service 支持的所有版本号。用于版本协商。 |

**Request**
```json
{ "id": 2, "method": "getVersions", "params": [], "version": "1.0" }
```

**Response**
```json
{ "result": [["1.0"]], "id": 2 }
```

### 3.8 `getMethodTypes` — 获取服务支持的 API 方法列表

| | |
|---|---|
| **Endpoint** | `POST <ActionList_URL>/camera` 或 `/system` 或 `/avContent` |
| **Version** | `1.0` |
| **Purpose** | 查询指定版本下支持的所有 API 方法名。用于动态探测设备能力。 |

**Request**
```json
{ "id": 3, "method": "getMethodTypes",
  "params": ["1.0"], "version": "1.0" }
```

**Response**
```json
{ "result": [["getSchemeList", "getSourceList", "getContentList", "getContentCount"]],
  "id": 3 }
```

## 4. Error Codes

Sony Camera Remote API beta 返回的 JSON-RPC `error` 成员格式为：
```json
{ "error": { "code": 3, "message": "Illegal Argument" } }
```

或 v2.40 修订版的：
```json
{ "error": [3, "Illegal Argument"] }
```

### 4.1 通用错误码（Sony Camera Remote API beta 定义）

| Code | Message | 含义 |
|------|---------|------|
| 0 | OK | 成功（正常不出现在 error 里） |
| 1 | Any | 通用错误兜底 |
| 2 | Timeout | 操作超时 |
| 3 | Illegal Argument | params 参数不合法（值越界、类型错误等） |
| 4 | Illegal Data Format | 数据格式错误 |
| 5 | Illegal Request | 请求体为空 / 缺 id / 缺 method / params 不是 array |
| 6 | Illegal Response | 响应格式错误 |
| 7 | Illegal State | 相机状态不允许此操作 |
| 8 | Illegal Type | 类型不匹配 |
| 9 | Index Out Of Bounds | 索引越界 |
| 10 | No Such Element | 找不到元素 |
| 11 | No Such Field | 找不到字段 |
| 12 | No Such Method | method 名称不匹配 |
| 13 | Null Pointer | 空指针 |
| 14 | Unsupported Version | 不支持的 API 版本 |
| 15 | Unsupported Operation | 不支持的操作 |

### 4.2 拍照专用错误码

| Code | Message |
|------|---------|
| 40400 | Shooting fail |
| 40401 | Camera Not Ready |
| 40402 | Already Running Polling Api |
| 40403 | Still Capturing Not Finished |

### 4.3 文件传输专用错误码

| Code | Message | 含义 |
|------|---------|------|
| **41003** | Some content could not be deleted | `deleteContent` 调用时部分文件删除失败（通常是受保护文件），其余已删除 |

### 4.4 HTTP 层错误码（透传）

当 HTTP 状态码非 200 时，error_code 直接等于 HTTP status code：

| Code | Meaning |
|------|---------|
| 401 | Unauthorized |
| 403 | Forbidden |
| 404 | Not Found |
| 406 | Not Acceptable |
| 413 | Request Entity Too Large |
| 414 | Request-URI Too Long |
| 501 | Not Implemented |
| 503 | Service Unavailable |

## 5. View & URI Model

### 5.1 两种视图

Sony HTTP 文件系统有两种视图模式：

| View | 结构 | URI 示例 |
|------|------|----------|
| `"date"` | 日期文件夹 → 文件 | `"storage:memoryCard1?path=2014-08-18"` → 内部文件 |
| `"flat"` | 文件直接在根目录下 | `"storage:memoryCard1"` → 全部文件平铺 |

**建议用 `"date"`**——这是 Sony 官方推荐的视图，也是 `PlayMemories Mobile` 和 `Imaging Edge Desktop` 使用的模式。

### 5.2 URI 类型

| 类型 | URI 格式 | 用途 |
|------|----------|------|
| Storage | `"storage:memoryCard1"` | 存储卡根目录 |
| Date folder | `"storage:memoryCard1?path=2014-08-18"` | 日期分组文件夹 |
| Still image | `"image:content?contentId=XXXXXXXXXX"` | 静态图片（用于 deleteContent） |
| Movie | `"video:content?contentId=XXXXXXXXXX"` | 视频（用于 deleteContent） |

**⚠️ 删除用 URI ≠ 下载用 URL**：`deleteContent` 要求用 `contentId` 格式的 URI，而 `content[].url` 是完整的 HTTP 下载 URL。两者不要混用。

## 6. Handshake & Failure Modes

Sony HTTP is stateless — there is no `openSession` / `closeSession` JSON-RPC call. "Connecting" means validating the base URL with real API calls:

```kotlin
// TransportConnector.connectHttpSony — the actual handshake:
SonyHttpSession(transport).open()
  // → getSchemeList + getApplicationInfo
```

Every layer can fail and must surface its specific error:

| Layer | Failure example | Surface error |
|-------|----------------|---------------|
| TCP | `Socket.connect(host, 10000, 3000)` → refused | `Sony HTTP open failed: ...ECONNREFUSED` |
| HTTP status | `POST /sony/camera` → 404 | `Sony HTTP open failed: HTTP 404 Not Found` |
| JSON-RPC transport | Malformed response body | `SonyHttpException: malformed JSON` |
| JSON-RPC error | `{ error: { code: 1, message: "InvalidMethod" } }` | `SonyHttpException: InvalidMethod` |
| API version | `getContentList(v99.99)` → not supported | `SonyHttpException: NotSupported` |

**Why we MUST test with real JSON-RPC, not bare TCP:**
- TCP connect succeeds on ports that are not HTTP at all (e.g. a reverse proxy)
- TCP connect succeeds on an HTTP endpoint that returns 404 for every `/sony/*` path
- Only a real `getSchemeList` call proves this is a live Sony Camera Remote API beta endpoint

## 7. Camera Compatibility Matrix (confirmed)

| Model | PTP/IP (USB PC Remote over Wi-Fi) | Sony Camera Remote API beta (HTTP JSON-RPC) | Discovery ST | File Transfer Method |
|-------|-----------------------------------|--------------------------------------------|--------------|---------------------|
| **ILCE-7R** | ❌ No | ✅ Yes (Smart Remote Control app) | XPushList (SonyImagingDevice) | HTTP only |
| **ILCE-7M2** | ✅ Yes (CIPA type-12) | ✅ Yes | ScalarWebAPI + DigitalImaging | PTP/IP preferred |
| **ILCE-7M3** | ✅ Yes | ✅ Yes | ScalarWebAPI + DigitalImaging | PTP/IP preferred |
| **ILCE-6000** | ❌ No | ✅ Yes | SonyImagingDevice | HTTP only |
| **Canon EOS R6** | ✅ Yes (CIPA type-12) | ❌ No | DigitalImaging | PTP/IP only |
| **Fuji X-T4** | ✅ Yes (CIPA type-11 extended init) | ❌ No | PTP mDNS `_ptp._tcp.local.` | PTP/IP (port 55740) |

## 8. Our Implementation vs Sony Spec

| Spec Item | Implementation Status | Code Location |
|-----------|----------------------|---------------|
| Discovery — SSDP M-SEARCH with Sony STs | ✅ Done | `feature/camera/discovery/SsdpProbe.kt` |
| Discovery — Description XML namespace-aware parse | ✅ Done | `SsdpProbe.fetchDescription()` |
| Discovery — API base URL 3-tier fallback | ✅ Done | `TransportConnector.connectIpWithFallback()` |
| Discovery — UPnP desc port ≠ API port | ✅ Correct (never mixed) | `SsdpProbe` does not copy Location port |
| Connect — Real JSON-RPC handshake (not bare TCP) | ✅ Done | `TransportConnector.connectHttpSony()` → `SonyHttpSession.open()` |
| Connect — PTP std → PTP Fuji → HTTP fallback order | ✅ Done | `TransportConnector.connectIpWithFallback()` |
| API — camera control (takePicture, zoom) | ⏸ Not in scope | — |
| API — avContent getSchemeList / getSourceList | ✅ Done | `StoragesAction.executeHttp()` |
| API — avContent getContentList v1.3 | ✅ Done | `ListObjectsAction.executeHttp()` |
| API — avContent getContentCount v1.2 | ✅ Done | `SonyHttpSession.contentCount()` |
| API — File download via content[].url GET | ✅ Done | `DownloadAction.executeHttp()` |
| API — ObjectInfo (per-file metadata) | ❌ Throw UnsupportedOperationException | Not needed — `getContentList` returns full metadata per object |
| API — Delete / Upload / CreateFolder | ❌ Throw UnsupportedOperationException | Low priority |
| Events — getEvent polling | ⚠️ Placeholder stub | `SonyHttpSession.events()` — no poll loop yet |
| Keepalive | ❌ HTTP is stateless | PTP keepalive logic does not apply; HTTP needs `postview` refresh only during live-view / shoot |

## 9. Open Questions

1. **postview URL lifecycle**: `actTakePicture` returns a `postview` URL on a separate port (e.g. `http://10.0.0.1:60152/pict130107_1832180000.JPG?...`). This URL expires after ~30 seconds. We don't have a shoot→download pipeline yet, so this is untested.
2. **Concurrent downloads**: Can we hold multiple `content[].url` GET streams simultaneously? PTP serializes — HTTP may allow parallel. Not verified.
3. **Large-file resume**: `content[].url` URLs support HTTP Range requests? If so we can resume interrupted downloads. Not verified.
4. **Fuji port 55740**: Fuji "extended PTP init" on port 55740 uses CIPA type-11 header (82 bytes vs 46 bytes type-12). Our `resolvePtpPath()` branches on vendor=FUJI, but we don't yet know if any Sony camera also speaks type-11 on 55740. Current hard-coded Fuji-specific fallback may be too narrow.

## 10. Constraints

- This protocol is **camera-firmware-dependent**. Users must install Smart Remote Control on ILCE-7R-series cameras for HTTP to work at all.
- The `content[].url` download URLs are **device-assigned** — do not assume port 10000 for downloads. Follow the URL literally.
- Sony HTTP does **not** use `X_ScalarWebAPI_ActionList_URL` in SSDP headers for SonyImagingDevice-family cameras; the Description XML fallback is **required**, not optional.
- PTP is still preferred when available — HTTP works but gives slightly less precise error messages for protocol-level failures (PTP returns numeric response codes, HTTP returns JSON-RPC string codes).

## 11. Change History

| Date | Change |
|------|--------|
| 2026-11-29 | Initial draft — protocol research from Sony Camera Remote API beta reference (v2.40), tony tony jan's `sonycam` Ruby gem, and our implementation code |
| 2026-11-29 | Expanded §3 with complete API reference (getSchemeList / getSourceList / getContentCount / getContentList v1.3 / deleteContent / getApplicationInfo / getVersions / getMethodTypes), §4 error codes (generic + camera-specific + HTTP passthrough), §5 view & URI model; all specs from Sony Camera Remote API beta v2.40 reference |
