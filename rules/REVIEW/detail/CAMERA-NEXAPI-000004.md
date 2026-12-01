# 外部 Sony Camera API 库交叉核对 — a7r 能力转储、avContent 路由与 PTP 参考实现

- ID: CAMERA-NEXAPI-000004
- Category: NEXAPI
- Status: Observation
- Priority: P2
- Created: 2026-12-01
- Owner: —
- Related: [CAMERA-NEXAPI-000001](CAMERA-NEXAPI-000001.md) (ContentDirectory 路由模型), [CAMERA-NEXAPI-000002](CAMERA-NEXAPI-000002.md) (双 Description XML 入口), [CAMERA-NEXAPI-000003](CAMERA-NEXAPI-000003.md) (SCPD 接口规格), [CAMERA-OPCODE-000001](CAMERA-OPCODE-000001.md) (PTP opcode 传输亲和性), [CAMERA-DISCOV-000001](CAMERA-DISCOV-000001.md) (SSDP/XPushList 发现链)

## 概述

本地分析文档 `ilce7r-arw-transfer-paths.md`（位于本地非跟踪分析目录）对 ILCE-7R 的 ARW 传输路径给出八条评估和五项验证实验，其中多条判断依赖「官方矩阵脚注 + 真机能力转储 + 参照客户端行为」。本次用 `external/` 下与 Sony 相机接口相关的四个外部工程做旁证核对，回答三个问题：

1. 哪些判断被外部证据**强化**（可复现、口径一致）；
2. 哪些判断的**归因口径需要收紧**（外部证据揭示未考虑的变量）；
3. 哪些判断外部库**根本无法回答**（不能误当旁证）。

本次只取证与记录，不改任何代码，也不改既有分析文档。

### 四个外部工程的定位

| 工程 | 语言 | 接口层 | 对本议题的可用性 |
| --- | --- | --- | --- |
| `external/libsonyapi` | Python | ScalarWebAPI（SSDP 发现 + JSON-RPC POST） | 只能证明「该库自身只走 camera 端点」，不能证明设备能力 |
| `external/sony_camera_api`（pysony） | Python | ScalarWebAPI + `accessControl` 授权 | 提供 ILCE-7R 能力转储、avContent 方法路由与授权链，信息量最大 |
| `external/libpict` | C | PTP（libusb / WPD）+ PTP/IP | USB 与 PTP/IP 的标准参考实现；无 Sony 厂商扩展 |
| `external/dnglab`（rawler） | Rust | ARW 解码 | 证明 ARW 容器形态与 ILCE-7R 的相机库条目 |

---

## 1. a7r 能力转储：数字吻合，但取证口径有边界

`external/sony_camera_api/doc/a7r_manual.txt` 的 `Available calls` 共 **66** 条，从 `getVersions` 一直到 `getLiveviewFrameInfo`：

- 含 `getStorageInformation`、`getPostviewImageSize`、`setPostviewImageSize`、`actTakePicture`、`awaitTakePicture`；
- **不含**任何 avContent 方法（`getContentList` / `getSourceList` / `getContentCount` / `deleteContent` / `getSchemeList`）；
- **不含** `setCameraFunction` / `getCameraFunction` / `getSupportedCameraFunction` / `getAvailableCameraFunction`。

这组 66 条与本地分析记录的 61 / 65 / 66 三个快照吻合，说明那组数字来自同一工具族的 camera 端点转储，可互相印证。

**但取数链路决定了它只回答一个端点**：

```
examples/dump_camera_capabilities.py
→ pysony.ControlPoint.discover()            # SSDP M-SEARCH，ST=ScalarWebAPI:1
→ _read_device_definition() 只取 services['camera']   (pysony.py:113-115)
→ _cmd(target=None) → POST base + "/sony/camera"       (pysony.py:304-307)
→ 只做 startRecMode（若可用），没有 actEnableMethods 授权步骤
```

因此这条外部证据支持的是：**a7r 在 camera 服务端点上没有 avContent 方法、也没有相机功能切换方法**；它**不**支持「固件层不存在 avContent」。这一结论与 `CAMERA-NEXAPI-000002` 的「端点范围限制，不是 body 级否定」完全同向。

---

## 2. 同族对照样本：宣告 Contents Transfer 的设备，camera 端点也不列 getContentList

`doc/as100_transfer.txt`、`as100_movie.txt`、`as100_intervalstill.txt` 三个转储里：

- `getAvailableCameraFunction` 返回 `['Remote Shooting', 'Contents Transfer']`（as100_transfer.txt:45-46）；
- 但同一台设备的 `getAvailableApiList` 在 camera 端点只有 27～29 条，**其中没有 `getContentList`**（as100_transfer.txt:33-34）。

这说明 avContent 方法的可见性与「相机是否具备内容传输能力」不在同一层：传输能力经 camera 端点的 `get*/setCameraFunction` 暴露，实际文件枚举走独立的 `/sony/avContent`。因此「camera 端点方法表里没有 `getContentList`」不能推出「没有传输能力」——与本地分析 E4 的分端点探测口径一致，且这里给出了它没引用的同族对照样本。

---

## 3. avContent 的调用形态：端点、版本与路由

pysony 把服务路由写死在 `_cmd` 的 `target` 参数上：

| 事实 | 位置 | 取值 |
| --- | --- | --- |
| avContent 端点 | `pysony.py:304-305` | `QX_ADDR + "/sony/avContent"` |
| 默认（camera）端点 | `pysony.py:306-307` | `QX_ADDR + "/sony/camera"` |
| `getContentList` 最低版本 | `pysony.py:642-645` | `minversion='1.3'`，默认 `version='1.3'` |
| `getContentCount` 最低版本 | `pysony.py:637-640` | `minversion='1.2'` |
| 版本上限 | `pysony.py:238-241` | `maxversion='1.4'` |
| `QX_ADDR` 的来源 | `pysony.py:60`、`221` | device XML 的 `ActionList_URL` 去掉尾部 `/sony`；默认 `http://10.0.0.1:10000` |
| 授权走 `accessControl` | `pysony.py:272-273`、`278-281` | `QX_ADDR + "/sony/accessControl"` |

由此两点直接对应本地分析的实验设计：

- E4 里「version 1.3 + POST `:64321/sony/avContent`」的写法与外部实现的既有做法一致，版本号不必再试别的；
- `accessControl` 是**第三个**端点，与 camera / avContent 并列，本地分析没有把它列入探测矩阵——见第 4 节。

**对照实现**：`libsonyapi` 的做法恰好是硬编码单一端点：

```python
self.camera_endpoint_url = self.services["camera"] + "/camera"   # camera.py:14
def do(self, method, param=[]):
    return self.post_request(self.camera_endpoint_url, method, param)   # camera.py:105-111
```

`Actions` 类里也没有任何 avContent 条目。也就是说，**这个库不具备 avContent 能力**——这是库的实现范围，不是相机的能力边界，不能拿来当「设备不支持」的论据。

---

## 4. 授权门槛：独立于相机模式的第二道门（本次新增变量）

`doc/README.txt` 记录了一个关键现象：QX10 未认证时 `getAvailableCameraFunction()` 直接报 `HTTP Error 403: Forbidden`，认证后返回 `['Remote Shooting', 'Contents Transfer']`（README.txt:44-62）。

`examples/authenticate.py` 把这条链完整写了出来：

1. 第一次 `actEnableMethods`，提交空的 `methods/developerName/developerID/sg`，只为拿回随机 nonce `dg`（authenticate.py:216-220）；
2. 用预置 64 字符常量 + `dg` 做 SHA-256，base64 后作为 `sg`（authenticate.py:23-24、222-225）；
3. 第二次 `actEnableMethods` 提交方法清单（authenticate.py:28-214、228-230）。清单里包含：
   - `avContent/getContentList`、`avContent/getSchemeList`、`avContent/getSourceList`、`avContent/getContentCount`、`avContent/deleteContent`、`avContent/startStreaming` 等；
   - `camera/setCameraFunction`、`camera/getCameraFunction`、`camera/getSupportedCameraFunction`、`camera/getAvailableCameraFunction`。

**对本地分析的影响**：

- a7r 的 66 条转储是**未授权取样**，其中缺失 avContent 与 camera-function 方法，至少有一部分可能来自授权态，而不是固件能力；第三方的固定常量清单本身也不构成 a7r 的证据。
- 本地分析把 E4 的 `403` 归入「权限/状态」混合口径；外部证据显示 403 可以由「未授权」单独引起，且授权是**按方法粒度**生效的。因此 403 不能直接记为 closed。
- 建议 E4 增补一个前置步骤：先跑 `actEnableMethods` 授权，再取一次 `getAvailableApiList`，与未授权结果做 A/B 对照。这是本次核对产出的**唯一新增验证点**，属于实验步骤补充，不涉及代码改动。

边界：该授权链证明「存在可按方法粒度解锁的授权通道」，不证明 a7r 会回应 `actEnableMethods`，也不证明清单中方法在 a7r 上存在——仍需真机。

---

## 5. DLNA / PushRoot：外部库完全未覆盖

对 `external/` 全量检索 `PushRoot` / `ContentDirectory` / `X_TransferStart` / `X_GetPushRoot` / `DIDL`：**0 命中**。

`libsonyapi` 与 pysony 都只做 ScalarWebAPI（SSDP 发现 + JSON-RPC POST），不实现 UPnP ContentDirectory、ConnectionManager 或 XPushList。由此：

- 本地分析的 P1（标准树 ORG_ 资源）、P2（MIME 字典）、P3（PushRoot 触发态）在仓库内**没有外部实现可作旁证**，这三条只能继续依赖真机抓包与参照客户端的静态对照；
- 外部库唯一能贡献的，是「SSDP 与 `ActionList_URL` 的解析方式」——这正是 `CAMERA-DISCOV-000001` / `CAMERA-NEXAPI-000002` 已记录的入口问题；
- 附带证据：两库的 fixture（`libsonyapi/dev/sample.xml`、`sony_camera_api/tests/data/DSC-HX400V_dd.xml`）的 `X_ScalarWebAPI_ServiceList` 只有 `guide` / `accessControl` / `camera` 三类，没有 avContent 服务项。这支持本地分析 1.1 第 3 条的处置口径：**设备 XML 是否列出 avContent 必须每次真机重抓，不能引用任何旧样本当事实。**

---

## 6. USB PTP 与 PTP/IP：标准路径有成熟参考，Sony 扩展没有

`external/libpict` 是一份完整的 ISO 15740 实现（README.md:9-16）：

| 能力 | 证据 | 对本地分析的意义 |
| --- | --- | --- |
| 标准对象操作齐全 | `GetObjectHandles 0x1007` / `GetObjectInfo 0x1008` / `GetObject 0x1009` / `GetPartialObject 0x101B`（`ptp.h:94-114`，`operations.c:190-354`） | P7/E5 的 `GetStorageIDs → GetObjectHandles(format) → GetObjectInfo → GetObject` 标准链有成熟参考 |
| USB 后端 | `libusb.c`、`wpd.cpp`，示例 `examples/usb.c` / `storage.c` | 标准路径可先跑通，不必依赖厂商扩展 |
| PTP/IP | `ptpip_connect`、`PTP_IP_PORT 15740`（`ptp.h:701`），示例 `examples/wifi.c` | 与真机「15740 拒绝连接」是同一端口；外部实现可用不改变 Sony 侧不监听的事实 |
| Sony 识别 | `lib.c:308-309` 按 manufacturer `"Sony Corporation"` 归为 `PTP_DEV_SONY`，仅作设备枚举 | 说明 Sony 走标准 PTP 容器没有问题 |
| **无 Sony 厂商扩展** | 全库无 `0x92xx`（无 `0x923C` / `0x923D`），vendor opcode 处理只有 Canon EOS / Nikon / Fuji | 我方 Sony 0x92xx 路径没有外部参考，必须自证 |
| **无 ARW 对象格式码** | `PTP_OF_*` 枚举（`ptp.h:281-319`）中没有 `0xB100`，最接近的是 `0x380D TIFF` | E5 步骤 3 保留「预期 `0xB100`，也可能是 `0x3000` 或 vendor 码」的开放口径是必要的 |

结论：本地分析「先确认标准路径是否已足够、不要一上来就关掉 `ptpStdOnly`」的判断被这条旁证加强；而 Sony 厂商扩展与 ARW 对象格式码仍需真机回答。

---

## 7. ARW 容器形态：TIFF 家族判据成立

- `external/dnglab/rawler/data/cameras/sony/a7r.toml`：`make = "SONY"`、`model = "ILCE-7R"`、`color_pattern = "RGGB"`、`active_area` / `crop_area`、`color_matrix` 的 A 与 D65 两组 → ILCE-7R 在 rawler 相机库里有明确条目；
- `external/dnglab/rawler/src/decoders/arw.rs`：ARW 解码走 `GenericTiffReader` / TIFF `IFD` / `OffsetMode::Absolute` 的 makernote 解析 → ARW 是 TIFF 容器。

因此本地分析里「ARW 魔数按 `II 2A 00` / `MM 00 2A` 校验」「HTTP 200 但前 4 字节是 `FF D8 FF` 说明仍是 JPEG」的判据成立；「名为 `.ARW` 的 JPEG 预览落盘成 ARW」这一错配风险必须靠 payload 魔数拦截，不能只看文件名或 Content-Type。

---

## 8. 结论汇总

| 本地分析判断 | 外部库交叉核对结果 | 强度变化 |
| --- | --- | --- |
| a7r camera 端点 61/65/66 方法、无 avContent、无 setCameraFunction | `a7r_manual.txt` 66 条与之吻合；取数链路只打 camera 端点 | **强化**（数字与口径可复现） |
| 「端点范围限制 ≠ body 级否定」 | AS100 宣告 Contents Transfer，camera 端点同样不列 `getContentList` | **强化**（新增同族对照样本） |
| avContent 探测按 `ActionList_URL` + `/sony/avContent`、version 1.3 | pysony 的 target 路由与 `minversion=1.3` 完全一致，上限 1.4 | **强化**（可直接照此口径实施） |
| 403 属于权限/状态混合问题 | README 与 `authenticate.py` 显示 403 可由未授权单独引起，且授权按方法粒度生效 | **修正口径**：403 不能直接记 closed |
| a7r 缺失 avContent / setCameraFunction 可归因固件 | 该转储未授权，缺失可能部分是授权态 | **归因收紧**：需 A/B 授权对照 |
| DLNA / PushRoot / MIME 字典仍未知 | 外部库零覆盖 | 不变（仍需真机） |
| USB 标准 PTP 可能已够用 | libpict 标准链齐全，且无 Sony 扩展 | **强化** |
| ARW 为 TIFF 家族 | rawler ILCE-7R 条目 + `arw.rs` 走 TIFF IFD | **强化** |
| PTP 对象格式码可能是 `0xB100` | 外部库无该枚举 | 不变（保持开放） |

---

## 建议（仅实验与文档层面）

1. **E4 增补授权前置**：先 `actEnableMethods`（走 `/sony/accessControl`），再取 `getAvailableApiList`，与未授权结果对照；记录口径把 403 拆成「权限拒绝」与「状态错误（7/12/15）」两类。
2. **E5 维持标准优先**：以 libpict 的 `GetObjectHandles → GetObjectInfo → GetObject/GetPartialObject` 序列作为对照实现，用来区分我方失败发生在传输层、句柄层还是格式层。
3. **不要以库论设备**：`libsonyapi` / pysony 的 camera-only 路由是库的实现范围；「库不支持 avContent」不能推断「相机不支持」。
4. **DLNA 三条路径继续真机取证**：外部库在这条线上没有可复用件，P2 的 MIME 字典与 P3 的 PushRoot 前后对照仍是唯一手段。

## 边界

- 未修改 `app/`、`rules/` 下任何既有代码或文档；未运行构建；未把上述外部库引入为运行时依赖。
- 外部工程按 `rules/REVIEW.md` 原则 5 视为固定约束，本条目不提议改动其源码。
- 所有外部证据均标注文件与行号，均为**离线仓库内证据**，不代表真机行为；真机结论以实测为准。

## Acceptance Criteria

- [x] ILCE-7R 的 camera 端点能力转储（66 条）与本地方案记录的数字吻合，并写明取数链路只覆盖 camera 端点
- [x] 找到「宣告 Contents Transfer 但 camera 端点无 `getContentList`」的同族对照样本
- [x] 外部实现给出 avContent 端点写法规格（`/sony/avContent`、`getContentList` minversion 1.3、maxversion 1.4）
- [x] 找到独立于相机模式的授权通道（`/sony/accessControl` + `actEnableMethods`）及其对 403 口径的影响
- [x] 确认 `external/` 对 DLNA / PushRoot / DIDL 零覆盖
- [x] 确认 libpict 标准 PTP 链完整但无 Sony 0x92xx 与 ARW 对象格式码
- [x] 确认 ARW 为 TIFF 容器、ILCE-7R 在 rawler 相机库中有条目
- [ ] a7r 的授权 A/B 对照与 avContent 探测（需真机，属 E4）

## Change History

| Date | Change |
|---|---|
| 2026-12-01 | Initial — 以 `external/libsonyapi`、`external/sony_camera_api`、`external/libpict`、`external/dnglab` 交叉核对本地 ARW 传输路径分析：确认 a7r 转储口径与其 66 条方法吻合、补入 AS100 同族对照样本、给出 avContent 端点与版本规格、新增 `accessControl` 授权变量并收紧 403 与固件归因口径、确认外部库对 DLNA 零覆盖、确认标准 PTP 参考与 Sony 扩展/ARW 格式码缺口、确认 ARW 为 TIFF 容器。仅取证记录，未改代码。 |
