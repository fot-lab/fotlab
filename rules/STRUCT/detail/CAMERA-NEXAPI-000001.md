# External Study — Sony Camera Remote API: complete API inventory across `external/libsonyapi` and `external/sony_camera_api`

- ID: CAMERA-NEXAPI-000001
- Status: Draft
- Priority: P2
- Created: 2026-11-30
- Owner: —
- Related: [FOTLAB-SURVEY-000005](FOTLAB-SURVEY-000005.md) (protocol/discovery study), [CAMERA-DISCOV-000001](../../REVIEW/detail/CAMERA-DISCOV-000001.md), [CAMERA-CONNCT-000001](../../REVIEW/detail/CAMERA-CONNCT-000001.md)

## Background & Goal

`external/` ships **two** independent Python implementations of Sony's *Camera Remote API beta* (ScalarWebAPI, HTTP JSON-RPC):

| Module | Upstream | Shape |
| --- | --- | --- |
| `external/libsonyapi` | `petabite/libsonyapi` v1.0 (2020-08-22) | Minimal binding: discovery + one `do()` method + a table of method-name literals |
| `external/sony_camera_api` | `Bloodevil/sony_camera_api` (`pysony`) | Full client: 185 typed wrappers, 4 JSON-RPC services, liveview binary parser, device-side auth, per-model capability dumps |

`FOTLAB-SURVEY-000005` already records the **protocol** (SSDP discovery, ActionList_URL resolution, avContent file-transfer chain). This document answers the complementary question: **what API surface actually exists** — every method name, which service owns it, which wrapper exposes it, which of them either library *cannot* reach, and which ones are worth caring about for `feature/camera`.

All counts below were extracted from the code, not from memory: `pysony.py` has **189 public `def`s = 185 API wrappers + 4 connection helpers** (`discover` / `close` / `liveview` / `actEnableMethods`), and `libsonyapi/libsonyapi/actions.py` declares **149** method-name constants.

## 1. Endpoint model — four JSON-RPC services + one binary stream

`pysony._cmd()` takes a `target` and builds `QX_ADDR + "/sony/" + target`; the default target is `camera`. Verified routes in the source: `avContent`, `system`, plus the default `camera`; `accessControl` is a separate hard-coded path used only by `_access()`.

| Service | Path | Owner of | Methods |
| --- | --- | --- | --- |
| `camera` | `/sony/camera` | shooting + settings (the bulk) | 169 wrappers |
| `avContent` | `/sony/avContent` | storage browsing / transfer / playback | 11 wrappers |
| `system` | `/sony/system` | device clock | 1 wrapper (`setCurrentTime`) |
| `accessControl` | `/sony/accessControl` | developer-method unlock (auth) | 1 (`actEnableMethods`) |
| *common* | any of `camera` / `system` / `avContent` | introspection | 4 (`getAvailableApiList`, `getVersions`, `getMethodTypes`, `getApplicationInfo`) |
| *binary* | URL returned by `startLiveview` | liveview frames | not JSON-RPC (see §5) |

The 185 wrappers decompose exactly as **169 (`camera`, `getEvent` included) + 11 (`avContent`) + 1 (`system`) + 4 (common)**. The common four are addressable on *any* service — `pysony` merely defaults them to `camera`; `getEvent` is specified under `camera` and is always posted there. `actEnableMethods` sits outside that sum because it is the one `accessControl` call, made through `_access()` rather than `_cmd()`.

## 2. Full method inventory

Every name below exists in `pysony.py` as a wrapper. `libsonyapi` covers only the subset marked ✅ (its `Actions` literals, 149 names) and can only ever *call* that subset, because `Camera.do()` hard-codes `services["camera"] + "/camera"` — so **every `avContent` and `system` method in this table is structurally unreachable from libsonyapi**.

### 2.1 Introspection & common (4)

| Method | libsonyapi | Meaning |
| --- | --- | --- |
| `getAvailableApiList` | ✅ | Methods callable *right now*, given current camera mode/state. The only reliable capability probe |
| `getVersions` | ❌ | Supported API version list for the addressed service, e.g. `["1.0"…"1.4"]` |
| `getMethodTypes` | ❌ | For a given version: `[name, inParams[], outParams[], version]` rows — the machine-readable signature table |
| `getApplicationInfo` | ❌ | `[appName, apiVersion]`, e.g. `["Smart Remote Control","2.0.0"]` |

### 2.2 Mode / function gating (10)

`setShootMode` ✅ · `getShootMode` ✅ · `getSupportedShootMode` ✅ · `getAvailableShootMode` ✅ · `startRecMode` ✅ · `stopRecMode` (⚠ libsonyapi constant is the truncated `stopRecMo`) · `setCameraFunction` · `getCameraFunction` · `getSupportedCameraFunction` · `getAvailableCameraFunction`

`startRecMode` / `stopRecMode` are the legacy gate: cameras that require it must be put into "remote shooting" before any other call works; `pysony._cmd` and `libsonyapi.Camera.__init__` both probe and call it automatically. Newer bodies use `setCameraFunction("Remote Shooting")` instead.

### 2.3 Capture & shutter flow (18)

`actTakePicture` ✅ · `awaitTakePicture` ✅ · `actHalfPressShutter` ✅ · `cancelHalfPressShutter` ✅ · `startContShooting` ✅ · `stopContShooting` ✅ · `setContShootingMode` ✅ · `getContShootingMode` ✅ · `getSupportedContShootingMode` ✅ · `getAvailableContShootingMode` ✅ · `setContShootingSpeed` ✅ · `getContShootingSpeed` ✅ · `getSupportedContShootingSpeed` ✅ · `getAvailableContShootingSpeed` ✅ · `setSelfTimer` ✅ · `getSelfTimer` ✅ · `getSupportedSelfTimer` ✅ · `getAvailableSelfTimer` ✅

Also present **only** in the A5000 signature dump (never wrapped): `startBulbShooting`, `stopBulbShooting`, `setSilentShootingSetting`, `getSilentShootingSetting`, `getSupportedSilentShootingSetting`, `getAvailableSilentShootingSetting`.

`actTakePicture` returns an array of **postview URLs** (`result[0][0] = http://ip:port/postview/...`); `awaitTakePicture` is the polling variant for slow shutters.

### 2.4 Movie / audio / interval / loop recording (24)

`startMovieRec` ✅ · `stopMovieRec` ✅ · `startAudioRec` ✅ · `stopAudioRec` ✅ · `startIntervalStillRec` ✅ · `stopIntervalStillRec` ✅ · `startLoopRec` ✅ · `stopLoopRec` ✅ · `setIntervalTime` ✅ · `getIntervalTime` ✅ · `getSupportedIntervalTime` ✅ · `getAvailableIntervalTime` ✅ · `setLoopRecTime` ✅ · `getLoopRecTime` ✅ · `getSupportedLoopRecTime` ✅ · `getAvailableLoopRecTime` ✅ · `setAudioRecording` ✅ · `getAudioRecording` · `getSupportedAudioRecording` ✅ · `getAvailableAudioRecording` ✅ · `setWindNoiseReduction` ✅ · `getWindNoiseReduction` ✅ · `getSupportedWindNoiseReduction` ✅ · `getAvailableWindNoiseReduction` ✅

`stopMovieRec` is the one capture call that returns a **file URL** in its result rather than an integer status.

### 2.5 Liveview (9 JSON-RPC + 1 binary)

`startLiveview` ✅ · `startLiveviewWithSize` ✅ · `stopLiveview` ✅ · `setLiveviewSize` (✅ in Actions; not in the 2.20 spec, flagged in `api_list.py`) · `getLiveviewSize` ✅ · `getSupportedLiveviewSize` ✅ · `getAvailableLiveviewSize` ✅ · `setLiveviewFrameInfo` ✅ · `getLiveviewFrameInfo` ✅

`startLiveview` returns a **plain URL string** (not an object), which the client must open as a long-lived HTTP GET — §5.

### 2.6 Zoom, focus, AF (18)

`actZoom` ✅ · `setZoomSetting` ✅ · `getZoomSetting` ✅ · `getSupportedZoomSetting` ✅ · `getAvailableZoomSetting` ✅ · `setTouchAFPosition` ✅ · `getTouchAFPosition` ✅ · `cancelTouchAFPosition` ✅ · `actTrackingFocus` ✅ · `setTrackingFocus` ✅ · `cancelTrackingFocus` ✅ · `getTrackingFocus` ✅ · `getSupportedTrackingFocus` ✅ · `getAvailableTrackingFocus` ✅ · `setFocusMode` ✅ · `getFocusMode` ✅ · `getSupportedFocusMode` ✅ · `getAvailableFocusMode` ✅

`actZoom` is a **hold-and-release** primitive: `["in","start"]` … `["in","stop"]`, or `["in","1shot"]`; positional control happens through `setTouchAFPosition` (normalised `double`, e.g. `23.2`, `45.2` — not pixels).

### 2.7 Exposure triangle & compensation (26)

`setExposureMode` ✅ · `getExposureMode` ✅ · `getSupportedExposureMode` ✅ · `getAvailableExposureMode` ✅ · `setExposureCompensation` ✅ · `getExposureCompensation` ✅ · `getSupportedExposureCompensation` ✅ · `getAvailableExposureCompensation` ✅ · `setFNumber` ✅ · `getFNumber` ✅ · `getSupportedFNumber` ✅ · `getAvailableFNumber` ✅ · `setShutterSpeed` ✅ · `getShutterSpeed` ✅ · `getSupportedShutterSpeed` ✅ · `getAvailableShutterSpeed` ✅ · `setIsoSpeedRate` ✅ · `getIsoSpeedRate` ✅ · `getSupportedIsoSpeedRate` ✅ · `getAvailableIsoSpeedRate` ✅ · `setProgramShift` ✅ · `getSupportedProgramShift` ✅ · `setFlashMode` ✅ · `getFlashMode` ✅ · `getSupportedFlashMode` ✅ · `getAvailableFlashMode` ✅

Values are **strings**, not numbers: `"1/30"`, `"30\""`, `"BULB"`, `"f/5.6"`, `"AUTO"`. `setExposureCompensation` takes an **integer step index** with `getSupportedExposureCompensation` returning `[min, max, step]` — as observed: `{'result': [0, 9, -9, 1]}` for A5000, i.e. −9…+9 EV-tenths steps.

### 2.8 White balance & colour (13)

`setWhiteBalance` ✅ · `getWhiteBalance` ✅ · `getSupportedWhiteBalance` ✅ · `getAvailableWhiteBalance` ✅ · `actWhiteBalanceOnePushCustom` ✅ · `setColorSetting` ✅ · `getColorSetting` ✅ · `getSupportedColorSetting` ✅ · `getAvailableColorSetting` ✅ · `setSceneSelection` ✅ · `getSceneSelection` ✅ · `getSupportedSceneSelection` ✅ · `getAvailableSceneSelection` ✅

`setWhiteBalance` has **three** parameters: `[mode, isShifted(bool), colorTemperature(int)]`; `colorTemperatureRange` is only non-empty for the `"Color Temperature"` mode (A5000: `[9900, 2500, 100]`).

### 2.9 Image size / quality / framing (20)

`setStillSize` ✅ · `getStillSize` ✅ · `getSupportedStillSize` ✅ · `getAvailableStillSize` ✅ · `setStillQuality` ✅ · `getStillQuality` ✅ · `getSupportedStillQuality` ✅ · `getAvailableStillQuality` ✅ · `setPostviewImageSize` ✅ · `getPostviewImageSize` ✅ · `getSupportedPostviewImageSize` ✅ · `getAvailablePostviewImageSize` ✅ · `setMovieFileFormat` ✅ · `getMovieFileFormat` ✅ · `getSupportedMovieFileFormat` ✅ · `getAvailableMovieFileFormat` ✅ · `setMovieQuality` ✅ · `getMovieQuality` ✅ · `getSupportedMovieQuality` ✅ · `getAvailableMovieQuality` ✅

### 2.10 Stabilisation, angle, flip, TV system (16)

`setSteadyMode` ✅ · `getSteadyMode` ✅ · `getSupportedSteadyMode` ✅ · `getAvailableSteadyMode` ✅ · `setViewAngle` ✅ · `getViewAngle` ✅ · `getSupportedViewAngle` ✅ · `getAvailableViewAngle` ✅ · `setFlipSetting` ✅ · `getFlipSetting` ✅ · `getSupportedFlipSetting` ✅ · `getAvailableFlipSetting` ✅ · `setTvColorSystem` ✅ · `getTvColorSystem` ✅ · `getSupportedTvColorSystem` ✅ · `getAvailableTvColorSystem` ✅

### 2.11 Device behaviour & storage (15)

`setAutoPowerOff` · `getAutoPowerOff` · `getSupportedAutoPowerOff` · `getAvailableAutoPowerOff` · `setBeepMode` ✅ · `getBeepMode` ✅ · `getSupportedBeepMode` ✅ · `getAvailableBeepMode` ✅ · `setInfraredRemoteControl` · `getInfraredRemoteControl` · `getSupportedInfraredRemoteControl` · `getAvailableInfraredRemoteControl` · `getStorageInformation` ✅ · `actFormatStorage` · `getEvent` ✅

`actFormatStorage` is **not in the published spec** — `api_list.py` marks it "found in firmware reversing". `getStorageInformation` answers `{storageID, recordTarget, numberOfRecordableImages, recordableTime, storageDescription}*`.

### 2.12 `avContent` — 11 wrappers, 0 reachable from libsonyapi

| Method | Version | Purpose |
| --- | --- | --- |
| `getSchemeList` | 1.0 | `[{"scheme":"storage"}]` |
| `getSourceList` | 1.0 | `[{"source":"storage:memoryCard1"}]` |
| `getContentCount` | **1.2** | count under a URI; `view: date` / `flat` |
| `getContentList` | **1.3** | paged listing, ≤100/page, returns `content[].url` download links |
| `deleteContent` | **1.1** | ≤100 URIs/call; requires `cameraStatus == "ContentsTransfer"` |
| `setStreamingContent` | 1.0 | select content + `streamingTarget` for playback |
| `seekStreamingPosition` | 1.0 | seek within selected content |
| `requestToNotifyStreamingStatus` | 1.0 | subscribe to playback status events |
| `startStreaming` / `pauseStreaming` / `stopStreaming` | 1.0 | playback transport |

The full request/response schemas for the first five are already in `FOTLAB-SURVEY-000005` §3; they are not repeated here.

### 2.13 `system` — 1 wrapper

`setCurrentTime` — sets camera clock from device time; the only `system` method either library knows about.

## 3. `getEvent` — the only push channel, expanded across versions

`getEvent([bool])` — the bool is `longPolling`; the reply is a list of `{"type": ...}` objects. `getEvent` is the **only way** to observe `cameraStatus` (`IDLE` / `StillCapturing` / `ContentsTransfer` / `Deleting` / `MovieRecording`), which is why `deleteContent` depends on it.

Version growth, read from the A5000 dump:

| Version | Adds |
| --- | --- |
| 1.0 | cameraStatus, zoomPosition/NumberBox/Index, liveviewStatus, liveviewOrientation, takePictureUrl, continuousError/isContinued, triggeredError, scene/steady/motionRecognition, formatResult, storage block, beepMode, cameraFunction, movieQuality, aspect/size, cameraFunctionResult, steadyMode, viewAngle, exposureMode, postviewImageSize, selfTimer, shootMode, AELock, bracketShootMode, creativeStyle, exposureCompensation, flashMode, fNumber, focusMode, isoSpeedRate, pictureEffect, isShifted, shutterSpeed, whiteBalance, touchCoordinates |
| 1.1 | `focusStatus` |
| 1.2 | zoom, stillQuality, contShootingMode/Speed, contShootingUrl, flip, scene, intervalTimeSec, colorSetting, movieFileFormat, timeCodePreset/userBitPreset/timeCodeFormat/timeCodeRunMode/timeCodeMakeMode/userBitTimeRec, infraredRemoteControl, tvColorSystem, trackingFocusStatus/trackingFocus, batteryInfo, recordingTime, numberOfShots, autoPowerOff |
| 1.3 | loopRecTime, audioRecording, windNoiseReduction |
| 1.4 | silentShooting, bulbCapturingTime, bulbShootingUrl |

`pysony.getEvent` defaults to `version="1.3"` with **no `minversion` guard** — on a 1.0-only body this is a silent clamp to `maxversion` (1.4) rather than a rejection, i.e. the client asks for something the camera may not answer in that shape.

## 4. Signatures: `getMethodTypes` is the source of truth

`getMethodTypes("1.0")` returns `[name, inParams[], outParams[], version]`. Sample rows from `doc/a5000_dump_methods.txt` (ILCE-5000, `1.0`..`1.4`):

| Method | inParams | outParams |
| --- | --- | --- |
| `actTakePicture` | `[]` | `["string*"]` |
| `actZoom` | `["string","string"]` | `["int"]` |
| `setWhiteBalance` | `["string","bool","int"]` | `["int"]` |
| `setTouchAFPosition` | `["double","double"]` | `["int", {"AFResult":"bool","AFType":"string"}]` |
| `getExposureCompensation` | `[]` | `["int"]` |
| `getStorageInformation` | `[]` | `[{"storageID":"string", …}*]` |
| `startLiveview` | `[]` | `["string"]` |
| `stopMovieRec` | `[]` | `["string"]` |

Two conventions worth copying into any Kotlin port: `*` on a type means **array**, and every `set*` call answers `["int"]` = `0` on success.

## 5. Liveview is not JSON-RPC — the binary framing

`startLiveview` / `startLiveviewWithSize(["L"])` return a URL; opening it yields an endless stream of packets that `pysony.LiveviewStreamThread` parses:

```
Common Header (8 B):  0xFF | payload_type (1B) | sequence_number (2B) | timestamp ms (4B)
Payload Header (128 B): start_code 0x24... | jpeg_data_size (3 B big-endian!) | padding (1 B)
Payload body:          JPEG bytes (payload_type 1) | frameInfo list (payload_type 2) | padding
```

`payload_type == 2` carries `frame_count` frames of `{left, top, right, bottom, category, status, additional}` — the AF-area overlay rectangles. Frames go into a `LifoQueue` so `get_latest_view()` always hands back the freshest JPEG and stale frames are discarded. Any coordinates that come out of `setTouchAFPosition` and go back into the overlay are **normalised doubles**, never pixels.

## 6. Gate conditions and real-device capability spread

The method table is the *superset*; what a camera actually answers is a small, **mode-dependent** subset. Per-model dumps in `doc/`:

| Dump | Body | Base URL | Methods available |
| --- | --- | --- | --- |
| `a5000_manual.txt` | ILCE-5000 | `192.168.122.1:8080` | 67 |
| `a5000_aperture.txt` | ILCE-5000 (A) | `…:8080` | 63 |
| `a7r_intellegent.txt` | ILCE-7R | `10.0.0.1:10000` | 61 |
| `hx60_manual.txt` | DSC-HX60 | `…:8080` | 66 |
| `qx10_intellegent.txt` | DSC-QX10 | `10.0.0.1:10000` | 50 |
| `as15_movie.txt` | HDR-AS15 | `10.0.0.1:10000` | 32 |
| `as100_multi_wifi.txt` | HDR-AS100V | `…:10000` | **25** |
| `wx350_still.txt` | DSC-WX350 | — | 23 |

Two conclusions that must survive into our code:

1. **Never assume a method exists.** Ask `getAvailableApiList` and branch on the answer — that is what both libraries do (`dump_camera_capabilities.py` prints it first and filters everything else by `*Available*` / `*Supported*`).
2. **The action-cam family (`AS15`/`AS100`) has almost nothing**: no exposure control at all, just `setShootMode`, `setSteadyMode`, `setMovieQuality`, `startLiveview`, `actTakePicture`, `startMovieRec`, `startIntervalStillRec`, `getStorageInformation`, `getEvent`, and introspection.

Also note the base-URL spread: **`8080` is real** (A5000, HX60) alongside the canonical `10000` (QX10/AS15/AS100). `FOTLAB-SURVEY-000005` §2.1 says never guess `:8080`; the correct rule is narrower and now evidenced — *never guess*, **do** use whatever the Description XML reports.

**Third port: `64321`.** The UPnP MediaServer that carries Sony's DLNA `ContentDirectory` (and its Description XML) is served on **64321** — a different port from the JSON-RPC base — and it stays up independently of the `camera`/`avContent` JSON-RPC endpoints. Observed on our own hardware: DLNA running on `:64321` answers `Browse` and serves the same media the JSON-RPC `avContent` would list. Two consequences for the client: (a) a body can be browseable while its JSON-RPC API is refusing (or absent), so the DLNA bearer must be attempted on its own; (b) the port is only knowable from the Description XML, which therefore must be fetched *from* `:64321` when SSDP did not hand us a location document. This is now implemented — `SsdpProbe.probeDlnaEndpoints()` reads `DmsDescPush.xml` / `Desc.xml` / `DmsDesc.xml` off that port and `TransportConnector` uses it as the last DLNA candidate.

## 7. Implementation characteristics (and traps) of the two libraries

| Aspect | `libsonyapi` | `pysony` (`sony_camera_api`) |
| --- | --- | --- |
| Discovery | SSDP `ST: …ScalarWebAPI:1`, reads `LOCATION`, parses `friendlyName` + `X_ScalarWebAPI_ServiceList` | `ControlPoint`: 1 s MX, parses description, **strips `/sony`** so `QX_ADDR` is a bare base |
| Service routing | `camera` only, hard-coded `services["camera"] + "/camera"` | `camera` (default) / `avContent` / `system`; `accessControl` via `_access()` |
| API surface | 149 name constants, **no parameter metadata** | 185 typed wrappers, per-method `version` + `minversion` |
| Version handling | hard-coded `"1.0"` in the request body → `getContentList` (1.3) can never be called even if a route existed | per-method default, clamped to `maxversion` (`1.4`) |
| Response handling | `json.loads`; on `error` just `print()`s, returns `None` → caller crashes on the next line | `eval(read)` on the response body (2 sites) — **arbitrary-code-execution risk**, must not be replicated |
| Errors | no exception type beyond `ConnectionError("you are not connected to the camera's wifi")` | `"[ERROR] camera doesn't work" + str(e)` string, i.e. errors are strings not exceptions |
| Liveview | none | full binary parser + threaded latest-frame queue |
| Auth | none | `actEnableMethods` two-step SHA-256 nonce handshake (`examples/authenticate.py`) |
| File transfer | none | `avContent` wrappers only — downloading is left to `urlopen(content[].url)` |
| Revealed bugs | `stopRecMo = "stopRecMo"` (truncated constant, mirrors README table) — the real method is `stopRecMode` | `getMethodTypes(target=…)` ignores its `target` argument and always posts to `camera` |

**Where the "auth" actually matters:** some bodies (`QX10`, `HDR-AS15` on fw 3.0) answer `403 Forbidden` / `"camera doesn't work"` until `actEnableMethods` succeeds. The shipped constant `AUTH_CONST_STRING` plus a developer GUID unlock the full `METHODS_TO_ENABLE` string; without it, `getAvailableCameraFunction` and friends fail while `actTakePicture` may still work. Anything we port must treat 403 as "needs auth", not "unsupported".

## 8. Mapping to `feature/camera`

Nothing in `app/` references either Python package — these are reference implementations, and our Kotlin path goes through PTP/PTP-IP first (`TransportConnector.connectIpWithFallback`), with the Sony HTTP path already wired for discovery + `avContent` (`FOTLAB-SURVEY-000005` §8).

| Capability | Our Kotlin status | This inventory says |
| --- | --- | --- |
| Discovery + API base URL | ✅ `SsdpProbe` / 3-tier fallback | Agrees; add "8080 is a legitimate reported port" |
| DLNA `ContentDirectory` browse (the second `avContent` bearer) | ✅ `DlnaContentDirectoryTransport` + `ListObjectsAction.executeDlna` — standard root `"0"`, transparent `PushRoot` fallback, `GetSortCapabilities` with 604 retry | Agrees; this is the bearer that answers on `:64321` |
| Description XML read off `:64321` (manual IP / no SSDP location) | ✅ added per this study — `SsdpProbe.probeDlnaEndpoints()` | Only reachable by fetching the document from the DLNA port itself |
| `getSchemeList` / `getSourceList` / `getContentCount` / `getContentList` | ✅ | Agrees |
| Download via `content[].url` | ✅ | Agrees |
| `getAvailableApiList` capability probe | ✅ | **Adopted** per this study: `SonyHttpSession.open()` probes both endpoints (`camera` before the mode switch, `avContent` after) and `SonyHttpTransport.capabilities` gates `getContentList` / `deleteContent` |
| `getEvent` long-poll (`cameraStatus`) | ⚠ stub only | Needed before `deleteContent`; also the only source for `formatResult`, `batteryInfo`, `recordingTime` |
| `setCameraFunction` / `startRecMode` gating | — | Two mutually exclusive legacy paths; must probe both |
| Shooting/settings (exposure, WB, focus, zoom) | ⏸ out of scope | 100+ methods available if remote control ever becomes a goal |
| `deleteContent` | ❌ | Only after `cameraStatus == "ContentsTransfer"`; partial success returns `41003` |
| Playback streaming (`setStreamingContent` … `stopStreaming`) | ❌ | Exists for movie playback over HTTP; untested by us |
| Liveview binary stream | ❌ | Self-contained 8 B + 128 B framing; cheap to port if a viewfinder is wanted |
| `actFormatStorage` | ❌ | Undocumented; do not expose |

## 9. Constraints

- Both libraries are **Python 2/3-era reference code**, not dependencies. Nothing may be vendored into the app; only the *protocol facts* transfer.
- `pysony` parses responses with `eval()`. Treat both packages as untrusted input sources: read them for schema, never execute them against a camera we care about.
- Method availability is **state-dependent**, not model-dependent: the same body answers a different subset in `Intelligent Auto` vs `Manual` vs movie mode (that is why `doc/` holds one file per dial position).
- Values crossing the API are mostly **strings** (`"1/125"`, `"f/5.6"`, `"Auto WB"`), not numbers; any typed model must own the parse.
- `payload_header` parses a **3-byte big-endian** JPEG size and asserts `start_code == 607479929` / first byte `0xFF`; a wrong offset silently shifts frames rather than erroring.

## 10. Open Questions

1. `getAvailableApiList` vs `getMethodTypes` disagreement: the A5000 dump lists `setLiveviewSize` among available calls while `api_list.py` notes it is absent from the API 2.20 spec. Is it truly callable, or only advertised?
2. Six dump-visible methods (`startBulbShooting`, `stopBulbShooting`, `*SilentShooting*`) have signatures but no wrapper anywhere. Are they 1.4-only, or model-specific to ILCE-5000?
3. `getEvent` long-polling parameters: is there a bounded timeout/`maxEvents` form, or is the bool the whole contract?
4. `accessControl` durability: does the unlock survive a power cycle, or must every session re-run the SHA-256 nonce handshake?
5. Whether any body answers `startLiveviewWithSize(["L"])` with a larger stream than plain `startLiveview`, or only changes quality (the `api_list.py` comment suggests the latter on some models).
6. Which bodies keep the `:64321` MediaServer **and** the `:10000` JSON-RPC alive simultaneously, and whether `Browse` on 64321 is gated by the same "share/transfer" operation that unlocks `avContent` on 10000 — on our hardware the DLNA side answered while the JSON-RPC side did not, which suggests two separate mode gates.

## 11. Change History

| Date | Change |
| --- | --- |
| 2026-11-30 | Initial draft — inventory extracted from `external/sony_camera_api/src/pysony.py` (185 wrappers), `src/api_list.py`, `doc/a5000_dump_methods.txt` + seven per-model capability dumps, `examples/{authenticate,dump_camera_capabilities,pyLiveView}.py`, and `external/libsonyapi/{libsonyapi/camera.py,actions.py,README.md,dev/barebones.py}` |
| 2026-11-30 | §8 recommendation adopted: `getAvailableApiList` probing landed in `app/src/main/kotlin/io/github/fotlab/fotlab/feature/camera/protocol/SonyHttpSession.kt` (per-endpoint, mode-aware, unknown-tolerant), published through `SonyHttpTransport.capabilities` and gating `getContentList` / `deleteContent` |
| 2026-11-30 | §6 third-port note added from real-hardware evidence (DLNA `ContentDirectory` on `:64321`), plus `SsdpProbe.probeDlnaEndpoints()` and the `TransportConnector` DLNA fallback that uses it |
