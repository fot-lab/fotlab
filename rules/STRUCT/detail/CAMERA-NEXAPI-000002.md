# External Study — ILCE-7 / ILCE-7R: what the `camera`-endpoint snapshots actually prove (61/65/66), and why they cannot speak for `avContent`

- ID: CAMERA-NEXAPI-000002
- Status: Draft
- Priority: P2
- Created: 2026-11-30
- Owner: —
- Related: [CAMERA-NEXAPI-000001](CAMERA-NEXAPI-000001.md) (method inventory — this file narrows it to one body and qualifies it), [FOTLAB-SURVEY-000005](FOTLAB-SURVEY-000005.md) (Sony HTTP protocol), [CAMERA-DISCOV-000001](../../REVIEW/detail/CAMERA-DISCOV-000001.md) (ILCE-7R discovery + transfer capability on real hardware), [CAMERA-CONNCT-000001](../../REVIEW/detail/CAMERA-CONNCT-000001.md)

## Background & Goal

`CAMERA-NEXAPI-000001` records ILCE-7R as a single line — 61 methods — and this file's first revision repeated that as "ILCE-7R has 61 base methods, 66 in Manual, `avContent` absent (0/11), therefore HTTP file transfer cannot exist on this body".

That was wrong in its scope, not in its arithmetic. The three `a7r_*` files are produced by `examples/dump_camera_capabilities.py`, which calls `getAvailableApiList()` with **no target**, and `pysony._cmd` posts an untargeted call to `/sony/camera` — so those files enumerate the **`camera` endpoint only**. `avContent` methods are structurally unable to appear in them whether the camera supports them or not.

This document now separates three things that were previously conflated:

1. what the snapshots *do* prove — the `camera`-endpoint surface per dial position, and its exact `*Supported*` value payloads;
2. what they *cannot* prove — anything about `avContent`, transfer state, or a body-level "unsupported" verdict;
3. what the real hardware shows instead — a DLNA MediaServer ContentDirectory SOAP endpoint on port `64321`, and `avContent` as a service the camera *advertises* in its Description XML.

## Evidence Base

| Artifact | Produced by | Endpoint actually queried | Scope |
| --- | --- | --- | --- |
| `external/sony_camera_api/doc/a7r_intellegent.txt` | volunteer contribution, `dump_camera_capabilities.py -a` | `/sony/camera` only | ILCE-7R, Intelligent Auto — **61** camera methods |
| `external/sony_camera_api/doc/a7r_aperture.txt` | same | `/sony/camera` only | ILCE-7R, Aperture priority — **65** |
| `external/sony_camera_api/doc/a7r_manual.txt` | same | `/sony/camera` only | ILCE-7R, Manual — **66** |

Method universe for the scope comparison: `external/sony_camera_api/src/pysony.py` = **185** API wrappers (198 `def`s minus 13 connection/helper functions).

Coverage caveat, stated by the dump directory itself: `external/sony_camera_api/doc/README.txt` calls these files "the capabilities of different cameras" and asks users to "contribute" one record per dial position. They are a **volunteer sample**, not a device matrix, and there is **no** `a7_*` dump anywhere in the repository.

## Why the snapshots cannot answer the `avContent` question

Four properties of the dump pipeline, each verified in source, make the `camera`-endpoint list a poor proxy for "what this body supports":

| # | Property | Source | Effect on the record |
| --- | --- | --- | --- |
| 1 | `getAvailableApiList()` is called with no `target` | `examples/dump_camera_capabilities.py:106,130`; `src/pysony.py:1056-1057` | Only the `camera` service is enumerated |
| 2 | `_cmd` with no `target` hard-posts to `/sony/camera` | `src/pysony.py:304-307` (`else: url = QX_ADDR + "/sony/camera"`) | An `avContent` method can never appear, even when fully supported |
| 3 | Entering another camera function is gated on the list itself | `examples/dump_camera_capabilities.py:119-121` — `if options.func and 'setCameraFunction' in mode` | Chicken-and-egg: if the body does not already advertise `setCameraFunction`, the script can never switch to Contents Transfer / Share, so transfer state is never sampled |
| 4 | `-b/--brute` replaces the answer with a hard-coded name set | `examples/dump_camera_capabilities.py:132-133` — `mode["result"][0] = everything` | Any brute-mode dump is the author's list, not the camera's reply |

Consequence: the claim "`avContent` 0/11 on ILCE-7R" is **an artifact of scope**, not a camera refusal. The same reasoning invalidates the body-level reading of any other method that lives outside `camera` (`system`'s `setCurrentTime`) or that only opens in transfer state.

## Table 1 — `camera`-endpoint surface, 61 methods (Intelligent Auto)

Verbatim from `a7r_intellegent.txt`; a subset of both larger snapshots. All names are `camera`-service methods.

| Group | Methods |
| --- | --- |
| Introspection (4) | `getAvailableApiList` · `getVersions` · `getMethodTypes` · `getApplicationInfo` |
| Session / events (2) | `getEvent` · `stopRecMode` |
| Capture (3) | `actTakePicture` · `actHalfPressShutter` · `cancelHalfPressShutter` |
| Liveview (8) | `startLiveview` · `startLiveviewWithSize` · `stopLiveview` · `getLiveviewSize` · `getSupportedLiveviewSize` · `getAvailableLiveviewSize` · `setLiveviewFrameInfo` · `getLiveviewFrameInfo` |
| Self-timer & burst (6) | `setSelfTimer` · `getSelfTimer` · `getSupportedSelfTimer` · `getAvailableSelfTimer` · `getSupportedContShootingMode` · `getSupportedContShootingSpeed` |
| Shoot mode (4) | `setShootMode` · `getShootMode` · `getAvailableShootMode` · `getSupportedShootMode` |
| Exposure mode (2) | `getExposureMode` · `getSupportedExposureMode` |
| Exposure compensation (3) | `getExposureCompensation` · `getSupportedExposureCompensation` · `getAvailableExposureCompensation` |
| Aperture (3) | `getFNumber` · `getSupportedFNumber` · `getAvailableFNumber` |
| Shutter (3) | `getShutterSpeed` · `getSupportedShutterSpeed` · `getAvailableShutterSpeed` |
| ISO (3) | `getIsoSpeedRate` · `getSupportedIsoSpeedRate` · `getAvailableIsoSpeedRate` |
| White balance (3) | `getWhiteBalance` · `getSupportedWhiteBalance` · `getAvailableWhiteBalance` |
| Focus (6) | `setFocusMode` · `getFocusMode` · `getSupportedFocusMode` · `getAvailableFocusMode` · `setTouchAFPosition` · `getTouchAFPosition` |
| Zoom (4) | `setZoomSetting` · `getZoomSetting` · `getSupportedZoomSetting` · `getAvailableZoomSetting` |
| Flash (1) | `getSupportedFlashMode` |
| Postview size (4) | `setPostviewImageSize` · `getPostviewImageSize` · `getSupportedPostviewImageSize` · `getAvailablePostviewImageSize` |
| Program shift (1) | `getSupportedProgramShift` |
| Storage (1) | `getStorageInformation` |

"Absences" observed *within this snapshot* — read as state/app gating, never as body-level facts:

- `startRecMode` absent, `stopRecMode` present. Consistent with the body already sitting in remote-shooting state under the Smart Remote Control app; does not mean the method is unsupported.
- `getAvailableExposureMode`, `getAvailableFlashMode`, `getAvailableProgramShift`, `getAvailableContShootingMode`, `getAvailableContShootingSpeed` absent while their `*Supported*` forms answer. Sony's spec permits an app to publish only the `Supported` half.
- `getFlashMode` / `setFlashMode` absent; only `getSupportedFlashMode`.
- `setLiveviewSize` absent; size selection goes through `startLiveviewWithSize`.
- `actZoom` absent; zoom reaches the body only via `setZoomSetting` / `setTouchAFPosition`.

## Table 2 — the 5 mode-gated setters

| Method | Intelligent Auto | Aperture priority | Manual |
| --- | --- | --- | --- |
| `setExposureCompensation` | ❌ | ✅ | ✅ |
| `setFNumber` | ❌ | ✅ | ✅ |
| `setIsoSpeedRate` | ❌ | ✅ | ✅ |
| `setWhiteBalance` | ❌ | ✅ | ✅ |
| `setShutterSpeed` | ❌ | ❌ | ✅ |

Counts: 61 → **65** (A) → **66** (M). The deltas are exactly these five; nothing drops out going from the smaller to the larger snapshot. This part *is* solid evidence — the setters are not merely listed, their mode dependence is directly observed.

## Observed payloads — the part that is genuinely measured

Every row below comes from an actual `*Supported*` call made by the script (`dump_camera_capabilities.py:147-151`), so these values are device answers, not inference. All values are strings on the wire.

| Query | ILCE-7R answer | Note |
| --- | --- | --- |
| `getSupportedShootMode` | `['still']` | No movie/audio/interval mode advertised in these states |
| `getSupportedExposureMode` | `Program Auto`, `Aperture`, `Shutter`, `Manual`, `Intelligent Auto` | Four dial positions + IA |
| `getSupportedSelfTimer` | `[0, 2, 10]` | Seconds |
| `getSupportedLiveviewSize` | `['L', 'M']` | — |
| `getSupportedPostviewImageSize` | `['Original', '2M']` | — |
| `getSupportedExposureCompensation` | IA: `[[0],[0],[0]]`; A/M: `[[15],[-15],[1]]` | IA reports a **zero-width** range; A/M = −15…+15 in 1/10 EV steps |
| `getSupportedFNumber` | IA: `[[]]`; M/A: `1.8`…`22` (23 values) | Empty in IA means "not settable here" |
| `getSupportedShutterSpeed` | IA: `[[]]`; M: `BULB`, `30"`…`1/8000` (57 values); A: `[[]]` | A mode locks the shutter and reports nothing |
| `getSupportedIsoSpeedRate` | IA: `[[]]`; M/A: `AUTO`, `50`…`25600` (29 values) | — |
| `getSupportedWhiteBalance` | 14 modes, incl. `Color Temperature` with `[9900, 2500, 100]` | Advertised even in IA, where `setWhiteBalance` is not |
| `getSupportedFlashMode` | `off`, `auto`, `on`, `slowSync`, `rearSync`, `wireless` | Read-only |
| `getSupportedFocusMode` | `AF-S`, `AF-C`, `DMF`, `MF` | — |
| `getSupportedContShootingMode` | `['Single']` | No burst here |
| `getSupportedContShootingSpeed` | `[]` | — |
| `getSupportedZoomSetting` | `Optical Zoom Only`, `On:Clear Image Zoom`, `On:Digital Zoom` | — |
| `getSupportedProgramShift` | `[[]]` | No program shift in these states |

## The gap — 119 methods never measured

`185 − 66 = 119`. These 119 wrappers are **未经过实测 (never measured)** for ILCE-7R. No snapshot calls them, and most cannot even be reached from the state the snapshots were taken in. "Never measured" is the whole finding: it is not evidence of absence, and it must never be read as one.

Eleven of them are `avContent` and are unmeasured purely because the script never asked that endpoint; the rest are unmeasured because they sit behind camera function, shoot mode, or the app version in use — all states the dump pipeline cannot enter.

| Family | Untested — no snapshot calls these | Count |
| --- | --- | --- |
| `avContent` (endpoint never probed → untested) | `getSchemeList`, `getSourceList`, `getContentCount`, `getContentList`, `deleteContent`, `setStreamingContent`, `seekStreamingPosition`, `requestToNotifyStreamingStatus`, `startStreaming`, `pauseStreaming`, `stopStreaming` | 11 |
| `cameraFunction` | `setCameraFunction`, `getCameraFunction`, `getSupportedCameraFunction`, `getAvailableCameraFunction` | 4 |
| Session | `startRecMode`, `awaitTakePicture`, `setLiveviewSize` | 3 |
| Movie / audio / interval / loop | `startMovieRec`, `stopMovieRec`, `startAudioRec`, `stopAudioRec`, `startIntervalStillRec`, `stopIntervalStillRec`, `startLoopRec`, `stopLoopRec`, `setIntervalTime`, `getIntervalTime`, `getSupportedIntervalTime`, `getAvailableIntervalTime`, `setLoopRecTime`, `getLoopRecTime`, `getSupportedLoopRecTime`, `getAvailableLoopRecTime` | 16 |
| Burst control | `startContShooting`, `stopContShooting`, `setContShootingMode`, `setContShootingSpeed`, `getContShootingMode`, `getAvailableContShootingMode`, `getContShootingSpeed`, `getAvailableContShootingSpeed` | 8 |
| Tracking focus | `actTrackingFocus`, `setTrackingFocus`, `cancelTrackingFocus`, `getTrackingFocus`, `getSupportedTrackingFocus`, `getAvailableTrackingFocus` | 6 |
| Touch AF cancel / zoom | `cancelTouchAFPosition`, `actZoom` | 2 |
| Shot-mode / exposure-mode setters | `setExposureMode`, `getAvailableExposureMode`, `setProgramShift`, `setFlashMode`, `getFlashMode`, `getAvailableFlashMode` | 6 |
| White balance action | `actWhiteBalanceOnePushCustom` | 1 |
| Still size / quality | `setStillSize`, `getStillSize`, `getSupportedStillSize`, `getAvailableStillSize`, `setStillQuality`, `getStillQuality`, `getSupportedStillQuality`, `getAvailableStillQuality` | 8 |
| Movie format / quality | `setMovieFileFormat`, `getMovieFileFormat`, `getSupportedMovieFileFormat`, `getAvailableMovieFileFormat`, `setMovieQuality`, `getMovieQuality`, `getSupportedMovieQuality`, `getAvailableMovieQuality` | 8 |
| Image character | `setSteadyMode`, `getSteadyMode`, `getSupportedSteadyMode`, `getAvailableSteadyMode`, `setViewAngle`, `getViewAngle`, `getSupportedViewAngle`, `getAvailableViewAngle`, `setSceneSelection`, `getSceneSelection`, `getSupportedSceneSelection`, `getAvailableSceneSelection`, `setColorSetting`, `getColorSetting`, `getSupportedColorSetting`, `getAvailableColorSetting` | 16 |
| Audio / wind noise | `setAudioRecording`, `getAudioRecording`, `getSupportedAudioRecording`, `getAvailableAudioRecording`, `setWindNoiseReduction`, `getWindNoiseReduction`, `getSupportedWindNoiseReduction`, `getAvailableWindNoiseReduction` | 8 |
| Device behaviour | `setFlipSetting`, `getFlipSetting`, `getSupportedFlipSetting`, `getAvailableFlipSetting`, `setTvColorSystem`, `getTvColorSystem`, `getSupportedTvColorSystem`, `getAvailableTvColorSystem`, `setBeepMode`, `getBeepMode`, `getSupportedBeepMode`, `getAvailableBeepMode`, `setAutoPowerOff`, `getAutoPowerOff`, `getSupportedAutoPowerOff`, `getAvailableAutoPowerOff`, `setInfraredRemoteControl`, `getInfraredRemoteControl`, `getSupportedInfraredRemoteControl`, `getAvailableInfraredRemoteControl` | 20 |
| Clock / storage | `setCurrentTime`, `actFormatStorage` | 2 |

## What the real hardware shows instead

On a real ILCE-7R the file face is **not** a JSON-RPC `avContent` call — it is a DLNA MediaServer ContentDirectory SOAP endpoint served on port **64321**:

| Fact | Evidence |
| --- | --- |
| DLNA control endpoint is `http://<host>:64321/upnp/control/ContentDirectory` | `app/.../feature/camera/discovery/CameraDevice.kt:66` documents exactly this URL as `dlnaControlUrl` |
| Discovery derives it from the description XML's ContentDirectory `<controlURL>`, resolved against the description's own host **and port** | `app/.../feature/camera/discovery/SsdpProbe.kt:340-346, 367-375` |
| Discovery also records the *advertised* Scalar service names — including `avContent` when present | `SsdpProbe.kt:357-366` → `CameraDevice.Ip.scalarServices` (`CameraDevice.kt:74-75`) |
| The description itself lives at `http://10.0.0.1:64321/DmsDescPush.xml` on a real ILCE-7R | `CAMERA-DISCOV-000001.md:138` |
| `CAMERA-DISCOV-000001.md:154` states the ILCE-7R HTTP API supports the `avContent` endpoint | contradicts the snapshot claim, now the better-supported position |
| DLNA transport is reached last in a fixed order, only when discovery found a `controlURL` | `TransportConnector.kt:202-207, 266` |

So the correct hierarchy is: **Description XML decides which services exist; `getAvailableApiList` only narrows what is callable *right now, on that endpoint, in that state*.** The snapshots were taken through the `camera` endpoint in still modes and never entered transfer/share state, so they cannot see either `avContent` or the 64321 MediaServer.

Note also that `TransportConnector.kt:155-158` describes Share mode as a "pure DLNA MediaServer … with no ScalarWebAPI service". That contradicts `CAMERA-DISCOV-000001.md:140`, which reads `X_ScalarWebAPI_ActionList_URL = http://10.0.0.1:10000/sony` out of the *same* `DmsDescPush.xml`. One of the two comments is wrong on real hardware; the description XML — not either comment — is the authority.

## Constraint — API availability is state-gated, real device wins

Standing rule for this generation and for all Sony bodies:

1. A method missing from a `getAvailableApiList` answer is **not advertised in that state** and remains **未经过实测** — never proven unsupported.
2. An empty answer is **unknown**, not "unsupported". It must never gate off a transfer path or a whole service.
3. Transfer/openable services (`avContent`, ContentDirectory, `XPushList`) are gated on camera function and on user-visible operations such as sharing/transferring a photo. Verify them **in that state**, on that endpoint.
4. Prefer, in order: real-device observation > Description XML service advertisement > `*Supported*` value payloads > `getAvailableApiList` snapshot > the 185-wrapper spec.
5. Never derive a per-model capability table from a single-volunteer `camera`-endpoint dump and then treat it as the model's API surface.

## Acceptance Criteria

- `getAvailableApiList` is always issued **per endpoint** (`camera`, `avContent`, …), and the results are stored separately; no caller treats the `camera` set as a statement about `avContent`.
- An empty or failed probe leaves the previous capability snapshot intact and never disables the DLNA/ContentDirectory path.
- ILCE-7R transfer is exercised against `http://<host>:64321/upnp/control/ContentDirectory` (ContentDirectory Browse), independent of whether `/sony/avContent` answers.
- When `/sony/avContent` is to be used, it is first confirmed from `X_ScalarWebAPI_ServiceList` (`scalarServices`) and then probed in transfer state; a 403/Illegal State is retried after entering that state, not reported as unsupported.
- The snapshot counts 61/65/66 are captioned as `camera`-endpoint figures wherever they appear.

## Impacted Modules

| Path | Impact |
| --- | --- |
| `app/.../protocol/SonyHttpSession.kt` | Probe each endpoint separately; empty answer preserved as unknown, never as a gate |
| `app/.../transport/SonyHttpTransport.kt` | `SonyApiCapabilities` per endpoint; no "empty ⇒ unsupported" inference |
| `app/.../transport/DlnaContentDirectoryTransport.kt` | The real file face for A7/A7R: `64321` ContentDirectory; RAW `<res>` preference and URL-suffix naming |
| `app/.../discovery/SsdpProbe.kt` / `CameraDevice.kt` | `scalarServices` + `dlnaControlUrl` are the authority for service existence |
| `rules/STRUCT/detail/CAMERA-NEXAPI-000001.md` §6 | Still caps ILCE-7R at 61; needs the `camera`-endpoint qualifier |

## Open Questions

1. In transfer/share state on a real ILCE-7R, what does `POST /sony/avContent` `getAvailableApiList` return — the full 11, a subset, or a refusal? This is the one measurement that settles the `avContent` question, and no snapshot in this repository contains it.
2. Which port serves `/sony/avContent` on this body — `10000` (from `X_ScalarWebAPI_ActionList_URL`) or `64321` (the description host)? The description names both hosts; only a live read tells which answers.
3. Does the ILCE-7R Description XML actually list `avContent` under `X_ScalarWebAPI_ServiceList` (`scalarServices`), or only `camera`/`guide`/`accessControl`? Capture the XML from `64321` and compare.
4. Is `TransportConnector.kt:155-158` ("no ScalarWebAPI service" in Share mode) or `CAMERA-DISCOV-000001.md:140` (ScalarWebAPI URL present in `DmsDescPush.xml`) correct?
5. Was ILCE-7 ever dumped upstream? The local checkout has only A5000 / A7R / HX60 / QX10 / AS15 / AS100 / WX350 — an upstream file would replace inference with measurement for the non-R body.
6. Does ILCE-7R answer more than 66 `camera` methods in movie mode, given `getSupportedShootMode` advertises only `still`?

## Change History

| Date | Change |
| --- | --- |
| 2026-11-30 | Initial draft — counts and method lists extracted from `a7r_intellegent.txt` (61), `a7r_aperture.txt` (65), `a7r_manual.txt` (66) and diffed against the 185 `pysony` wrappers. |
| 2026-11-30 | **Correction.** The initial draft treated `avContent` 0/11 and the 119-method remainder as body-level refusal. Source review of `examples/dump_camera_capabilities.py` and `pysony._cmd` shows the dump enumerates `/sony/camera` only, cannot switch camera function when `setCameraFunction` is unadvertised, and can be overwritten wholesale by `-b`. Real hardware serves the file face as DLNA ContentDirectory on port `64321` and advertises `avContent` in the description XML. Reframed all counts as `camera`-endpoint snapshot figures; the 119 are now recorded as **未经过实测 / never measured**; retracted "empty probe = unsupported" as a rule; added the state-gating constraint and the transfer-state open questions. |
