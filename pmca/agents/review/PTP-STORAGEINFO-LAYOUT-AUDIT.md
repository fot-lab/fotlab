# PTP StorageInfo dataset 布局审计 — pmca 多写了 8 bytes，客户端解码正确

> 审计时间：2026-12-09
> 背景：pmca-iptp GetStorageInfo (0x1005) 返回的 StorageInfo dataset 中，StorageDescription 和 VolumeLabel 两个 PTPStrings 在 fotlab 主程序客户端始终解码为空串，UI 上存储名称回退为数字 `65537` (= 0x00010001，pmca 唯一 StorageID)。

---

## 一、标准定义（PIMA 15740:2000 §5.5.3 Table 10）

StorageInfo dataset 固定部分 **26 bytes**，6 个字段，**以 StorageType 开头，没有 StorageID 字段**：

| Offset | Size | 字段 | 类型 | 典型值 |
|--------|------|------|------|--------|
| 0 | 2 | StorageType | UINT16 | 0x0002 (Removable RAM) |
| 2 | 2 | FilesystemType | UINT16 | 0x0002 (Generic hierarchical) |
| 4 | 2 | AccessCapability | UINT16 | 0x0001 (Read-Only) |
| 6 | 8 | MaxCapacity | UINT64 | 卡容量 (bytes) |
| 14 | 8 | FreeSpaceInBytes | UINT64 | 剩余 (bytes) |
| 22 | **4** | **FreeSpaceInImages** | **UINT32** | 0xFFFFFFFF (unknown) |
| **26** | … | StorageDescription | PTPStr | 用户可读描述 |
| … | … | VolumeLabel | PTPStr | 卷标或 SD/CF |

### 铁证交叉

- `external/libpict/src/data.c:429-446`（ptp_parse_storage_info）—— 外部 ISO 15740 完整实现，`if (ptp_get_payload_length(r) < 26)` 即报错，字段按序 offset 0-25，第 6 个字段 `ptp_read_u32` 读 free_objects
- `external/libpict/src/data.c:448-469`（ptp_pack_object_info）—— **ObjectInfo dataset** **有** StorageID（UINT32 offset 0），但 StorageInfo dataset **没有**。两 dataset 字段列表不同，不能互相套
- `rules/STRUCT/detail/FOTLAB-SURVEY-000003.md` 第 176 行字段列表与之完全一致

### ISO 15740:2013 版本无变化

ISO 15740:2013 是 v1.1→v1.11 的小修订，向后兼容，主要增加新 ObjectFormat 和 DeviceProperty。没有证据表明 StorageInfo dataset 在 2008/2013 版本中增加了 StorageID 前缀或把 FreeSpace 字段从 UINT32 改为 UINT64。

---

## 二、pmca 的错误发送

`ObjectInfoBuilder.buildStorageInfo` 写了 34 bytes 固定段，多了 8 bytes：

| Offset | Size | pmca 字段 | 标准定义？ |
|--------|------|-----------|-----------|
| 0 | **4** | **StorageID 0x00010001** | ❌ StorageInfo dataset 没有 StorageID 字段 |
| 4 | 2 | StorageType | ✅ |
| 6 | 2 | FilesystemType | ✅ |
| 8 | 2 | AccessCapability | ✅ |
| 10 | 8 | MaxCapacity | ✅ |
| 18 | 8 | FreeSpaceInBytes | ✅ |
| 26 | **8** | **FreeSpaceInObjects (UINT64)** | ❌ 标准是 **UINT32 FreeSpaceInImages**，字段名和类型都错 |
| **34** | … | StorageDescription | 起始位置错位 8 bytes |

pmca 的 design 文档中也同步写错了：
- `pmca/agents/design/ptp-ip-server.md §7.5` 描述含 StorageID + "固定段 34 字节"
- `pmca/agents/design/transfer-layer.md` 写 "FreeSpaceInObjects UINT64 + 固定段 34"

### 错位效果

客户端从 pmca 返回的数据里读字符串时，position 停在 offset 26。pmca 的 FreeSpaceInObjects 是 `0xFFFFFFFFFFFFFFFF`（8 bytes），第一个 byte = 0xFF：

```
pmca offset 26: FF FF FF FF FF FF FF FF  "DCIM"  "DCIM"
                 ↑
                 客户端 readString 读到的第一个 byte = 0xFF
```

- `count = 0xFF = 255`
- 剩余 bytes < 510 → `readString` 直接返回空串

两个 PTPStrings 全部读空，UI 回退到 `id.toString()` → `"65537"`。

---

## 三、客户端解码是正确的

两套客户端实现均从 buffer position 0 开始读 StorageType（`u16`），按 2+2+2+8+8+4=26 bytes 固定段读完，最后读两个 PTPStrings：

- `StoragesAction.decodeStorageInfo` (action 层)
- `PtpFileOperations.storageInfo` (operation 层)

注释 `"PIMA 15740 §5.5.3: two PTPStrings follow the 26-byte fixed part"` 正确。commit `a302332` 加的 `description.ifBlank { volumeLabel }` 双字段兜底也正确——Nikon/Canon PTP/IP 把卡名写在 VolumeLabel 而非 StorageDescription。

**客户端解码逻辑没有 bug，pmca 发送多写了 8 bytes。**

### 为何真实相机（Nikon/Canon）不受影响

Nikon Z 系列和 Canon PTP/IP 的 GetStorageInfo data phase 严格遵循 PIMA 15740:2000 Table 10。客户端的 26-byte 固定段解码在这些相机上完全对齐，`a302332` 的 VolumeLabel fallback 能读到正确的 `"SD1"` / `"CF"`。

### 传输层无差异

PTP/IP 和 PTP/USB 对 StorageInfo dataset 的编码要求相同。CIPA DC-X005 (PTP/IP 传输规范) 仅规定 transport framing，dataset 布局完全继承 ISO/PIMA 15740 Core。

---

## 四、根因

pmca 在写完 ObjectInfo dataset（offset 0 确实有 StorageID，UINT32 类型）之后，直接把 ObjectInfo 的字段列表套到了 StorageInfo 上，导致：

1. 多加了 StorageID —— StorageInfo 的 StorageID 不内嵌在 dataset 中，由 GetStorageIDs (0x1004) 单独返回，GetStorageInfo (0x1005) 的请求参数就是 StorageID
2. FreeSpace 字段写错 —— 把 FreeSpaceInImages (UINT32 4 bytes) 写成了 FreeSpaceInObjects (UINT64 8 bytes)，字段名和类型都不对

---

## 五、修复范围 — 仅 pmca 端

| 位置 | 当前 | 正确动作 |
|------|------|---------|
| `pmca/.../ObjectInfoBuilder.buildStorageInfo` | 34 bytes 固定段（含 StorageID + UINT64 FreeSpace） | 26 bytes 固定段：去掉 StorageID 前缀；FreeSpace 字段改为 `writeLEInt(0xFFFFFFFF)` |
| `pmca/.../ObjectInfoBuilder.STORAGE_INFO_FIXED_SIZE` | 34 | 26 |
| `pmca/agents/design/ptp-ip-server.md §7.5` | 描述含 StorageID + 34 bytes | 对齐 PIMA 15740:2000 Table 10 |
| `pmca/agents/design/transfer-layer.md` | FreeSpaceInObjects UINT64 + 固定段 34 | 同上 |
| `app/.../StoragesAction.decodeStorageInfo` | 从 offset 0 读，26 bytes 固定段 | **无需修改，正确** |
| `app/.../PtpFileOperations.storageInfo` | 同上 | **无需修改，正确** |

---

## Change History

- 2026-12-09 — Created. Root cause analysis for pmca-iptp GetStorageInfo dataset layout mismatch: pmca writes 34-byte fixed part with spurious StorageID (4B) and over-sized FreeSpace (8B vs 4B); client correctly reads 26-byte fixed part per PIMA 15740:2000 Table 10. Fix scoped to pmca-side only; client decoding unchanged.
