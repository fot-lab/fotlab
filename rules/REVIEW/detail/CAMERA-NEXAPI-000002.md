# Sony Share 模式双 Description XML 入口并存 — `/DmsDescPush.xml` vs `/DmsDesc.xml`

- ID: CAMERA-NEXAPI-000002
- Status: Observation
- Priority: P2
- Created: 2026-12-01
- Owner: —
- Related: [CAMERA-DISCOV-000001](CAMERA-DISCOV-000001.md) (SSDP Discovery), [CAMERA-NEXAPI-000001](CAMERA-NEXAPI-000001.md) (DLNA ContentDirectory RAW 路由), `rules/STRUCT/detail/CAMERA-NEXAPI-000002.md` (DLNA/HTTP 双栈能力边界)

## 观察起因

在排查 ILCE-7R Share 模式的 SOAP Browse 为什么连续返回 HTTP 500 时，我们枚举了 Sony DLNA MediaServer 可能存在的所有 Description XML 路径（仓内 `SsdpProbe.kt` 的 `descriptionVariants()` 链），意外发现 **两个不同的 Description XML 同时存活**，HTTP 200，URL 分别是 `/DmsDescPush.xml` 和 `/DmsDesc.xml`。

这不是 fallback 关系——它们在同一时刻都返回 200。这在标准 UPnP 设备上不常见（一个 deviceType 通常只对应一个描述入口），值得单独记录。

## 真机样本（ILCE-7R，Share 模式，2026-12-01）

两个入口都在 `http://10.0.0.1:64321/` 下，同一 MediaServer 实例：

| 字段 | `/DmsDescPush.xml`（2827 B） | `/DmsDesc.xml`（2477 B） |
|---|---|---|
| `friendlyName` | **SonyDigitalMediaServer** | **ILCE-7R** ← 机型名 |
| `deviceType` | urn:schemas-upnp-org:device:MediaServer:1 | 同左 |
| `UDN` | `uuid:00000000-0000-0000-0000-000000000000` | `uuid:00000000-0000-0010-8000-10a5d0a20253` ← 不同 |
| `serviceList` | **3 项**：ContentDirectory, ConnectionManager, **XPushList** | **2 项**：ContentDirectory, ConnectionManager ← 少了 XPushList |
| `ContentDirectory/controlURL` | `/upnp/control/ContentDirectory` | 相同 |
| `ConnectionManager/controlURL` | `/upnp/control/ConnectionManager` | 相同 |
| `XPushList/controlURL` | `/upnp/control/XPushList` | **不存在** |
| `av:photoRoot` | PhotoRoot | PhotoRoot |
| `av:standardCDS` | 5.0 | 5.0 |
| `X_ScalarWebAPI_ActionList_URL` | 待确认（仓内 `CAMERA-DISCOV-000001.md` 说 Push 版里有） | 待确认 |

### 关键差异

| 差异 | 含义 |
|---|---|
| **serviceList 多一项 XPushList** | `DmsDescPush.xml` 是"推送角色"——Sony 把内容变更事件（新照片、删除）通过 XPushList SOAP 动作推给客户端。`DmsDesc.xml` 是"纯拉取角色"——只暴露 ContentDirectory + ConnectionManager，没有推送能力 |
| **friendlyName 不同** | Push 版用 generic `SonyDigitalMediaServer`（对外部客户端隐藏具体机型），纯拉版用 `ILCE-7R`（暴露机型） |
| **UDN 完全不同** | 说明 Sony 不是同一个 deviceType 的两种视图，而是注册了**两个独立的 UPnP device 实例**——各自的 UDN、friendlyName、serviceList 独立 |
| **ContentDirectory 的 controlURL 完全相同** | 两个入口指向的是**同一个 SOAP 端点**——`/upnp/control/ContentDirectory` 同时响应 Push 客户端和纯拉客户端的 Browse/Delete/... 请求，端点本身不区分来源 |

### 推测的设计意图

Sony Share 模式同时暴露两个 Description，可能对应两种客户端角色：

| 角色 | 入口 | 典型客户端 |
|---|---|---|
| **Push 角色**（带事件订阅） | `/DmsDescPush.xml` | Sony Imaging Edge Mobile（需要实时更新相册列表、接收拍摄事件） |
| **Pull-only 角色** | `/DmsDesc.xml` | 通用 DLNA 媒体播放器（只 Browse 不订阅）、我们这样的第三方下载器 |

这个推断和仓内 `FOTLAB-SURVEY-000005` 里的发现吻合：
- ILCE-7M2（较新型号）直接用 `/desc.xml` 作为 Location，没有 Push 变体
- ILCE-7R 作为老机型，Sony 可能出于向后兼容同时暴露两种

对我们的代码来说，**哪个入口生效取决于 SSDP M-SEARCH 返回的 Location header**。如果 Discovery 收到的 Location 是 Push 版，我们走 Push（能看到 XPushList）；如果是纯拉版，我们 fallback 到 Push（SsdpProbe.kt 当前的 `descriptionVariants()` 链就是干这个的）。只要 fallback 链里有 `/DmsDescPush.xml`，我们就能完整拿到三个服务。

## SOAP Browse 在两个入口下的表现

两个 Description XML 里 ContentDirectory 的 controlURL 都是 `/upnp/control/ContentDirectory`，但我们的 SOAP Browse 格式**必须严格**才能跑通——Sony 的 SOAP 解析器对 envelope 结构做了严格校验：

```
HTTP 500 Internal Server Error
  ↳ SOAP 缺 s:encodingStyle 属性（SONY 非标准，但强制校验）
  ↳ SOAP 缺 <SortCriteria></SortCriteria> 空标签（不能省略）
  ↳ SOAP envelope 用简写格式（必须完整缩进）
```

仓内 `DlnaContentDirectoryTransport.kt` 的 SOAP 模板同时满足这三条，这就是为什么 Kotlin 层能跑通但我们 bash 脚本前几次连续返回 500。

另一个坑：SOAP `<Result>` 元素里的 DIDL-Lite 被 Sony 做了 HTML 实体转义（`&lt;` `&quot;`），且 DIDL-Lite 内部保留了原始换行。解析时要么用 XML 解析器，要么拍扁成一行后在 `&lt;container` 里直接匹配转义后的标签——不能先找原生 XML 再匹配（永远取不到）。

## 对现有代码的启示

| 模块 | 当前做法 | 建议 |
|---|---|---|
| `SsdpProbe.DLNA_DESC_PATHS` | `/DmsDescPush.xml` first → `/Desc.xml` → `/DmsDesc.xml` | 顺序不变，但 `/DmsDesc.xml` 要保留——某些机型的 SSDP Location 可能直接给它，我们需要它来暴露机型名 `friendlyName=ILCE-7R` |
| `descriptionVariants()` | 从 Location 出发推 sibling 变体 | 已覆盖 Push→Rmt/Push→Remote 变体 + generic fallback，无需改动 |
| `DlnaContentDirectoryTransport.SOAP_ENVELOPE` | 1:1 照搬 Sony 严格格式 | 保持不动 |
| ContentDirectory controlURL 提取 | 从 Description XML 里读 `<controlURL>` | 保持——两个入口的 controlURL 完全相同 |

## Open Questions

| # | 问题 | 状态 | 说明 |
|---|---|---|---|
| 1 | **Push 入口是否额外宣告 ScalarWebAPI 端点** | ❓待确认 | `CAMERA-DISCOV-000001.md` 说 Push 版里有 `<av:X_ScalarWebAPI_ActionList_URL>`，但 DmsDesc.xml 里是否也有？两个入口如果都宣告同一个 HTTP JSON-RPC base URL，那 Share 模式下 avContent 是否可达就是两个入口共享的属性 |
| 2 | **XPushList 是否是 Share 模式独有的** | ❓待确认 | Smart Remote Control 模式下的 Description XML（如果存在的话）是否也暴露 XPushList？ |
| 3 | **Location header 什么时候指向哪个入口** | ❓待确认 | 当前仓里只有 ILCE-7R 的一个 SSDP 样本（Location → Push 版）。通用客户端（比如 VLC）搜过来时 Sony 给什么？ |
| 4 | **其他 Sony 机型是否也有双入口** | ❓待确认 | ILCE-6000、HX 系列、ILCE-7M2（已只有 `/desc.xml`）是否也暴露 Push 变体 |

## Acceptance Criteria

- [x] 在 ILCE-7R Share 模式下，`curl -sD - http://<ip>:64321/DmsDescPush.xml` 返回 HTTP 200 + serviceList 含 XPushList
- [x] 在 ILCE-7R Share 模式下，`curl -sD - http://<ip>:64321/DmsDesc.xml` 返回 HTTP 200 + serviceList 不含 XPushList
- [x] 两个入口的 ContentDirectory controlURL 相同，SOAP Browse 同时可用
- [x] 仓内 `SsdpProbe.kt` 的 fallback 链顺序正确（Push 在第一位）

## Change History

| Date | Change |
|---|---|
| 2026-12-01 | Initial — 真机实测发现 `/DmsDescPush.xml` 和 `/DmsDesc.xml` 同时存活，serviceList/friendlyName/UDN 三处差异，推测对应 Push-role / Pull-only 两种客户端角色。 |
