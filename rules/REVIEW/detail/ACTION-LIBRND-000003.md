# Library viewer ignores EXIF orientation for RAW-class files — no rotation parameter reaches Coil or the renderer; JPEG is unaffected

- ID: ACTION-LIBRND-000003
- Status: Implemented
- Priority: P2
- Created: 2026-12-05
- Owner: —
- Related: `rules/REVIEW/detail/OPTIMZ-PERFRM-000006.md` (RAW has no real thumbnail in Library — Coil cannot decode it), `rules/REVIEW/detail/ACTION-LIBRND-000001.md` (one-level rendering invariant), `rules/REVIEW/detail/ACTION-KOTLIN-000006.md` (viewer detail panel is English hard-coded), `rules/REVIEW/detail/FOTLAB-RAWLER-000004.md` (decode-once / develop-reuse pipeline), `app/src/main/kotlin/io/github/fotlab/fotlab/feature/library/LibraryThumbnail.kt`, `app/src/main/kotlin/io/github/fotlab/fotlab/feature/library/LibraryViewerScreen.kt`, `app/src/main/kotlin/io/github/fotlab/fotlab/feature/library/LibraryCore.kt`, `app/src/main/kotlin/io/github/fotlab/fotlab/ui/ZoomableImage.kt`, `app/src/main/kotlin/io/github/fotlab/fotlab/navigation/library/LibraryGraph.kt`, `app/src/main/kotlin/io/github/fotlab/fotlab/feature/studio/StudioEngine.kt`, `app/src/main/kotlin/io/github/fotlab/fotlab/feature/studio/StudioScreen.kt`, `app/src/main/kotlin/io/github/fotlab/fotlab/feature/camera/model/CameraModels.kt`, `app/src/binding/rust/rawler_fotlab/src/intermediate.rs`

## Background & Goal

User report: every RAW-class image the app "receives" shows up **landscape** in the Library, although the original file carries an EXIF orientation tag and should therefore be laid out **portrait**. The user explicitly narrowed the scope: **JPEG is fine; the problem is confined to RAW-class formats**, and the Library's view path uses the Android-native image stack (Coil / `BitmapFactory`), not our Rust renderer. The task was **investigation only — no code change**.

Goal of this item: record where the orientation parameter is dropped in the Library render calls, whether the same parameter is carried into Studio, and the design choice that has to be made before any fix. This is a **reading-side** problem: `uriStorage` points at the original file and the EXIF tag is still on disk.

## Finding

### 1. JPEG is unaffected; the failure is specific to RAW-class formats (user-confirmed)

The user confirmed that JPEG files display with the correct orientation. EXIF orientation for JPEG is handled by Coil before our code ever sees the bitmap (see §3), so the two formats take genuinely different paths inside the same composable. Any fix must therefore be scoped to the RAW-class branch and must not perturb the JPEG path.

### 2. The Library render calls pass no rotation parameter at all

Five separate render call sites were inspected. Not one of them supplies an orientation / rotation argument:

| Site | Code | Rotation argument |
| --- | --- | --- |
| Grid/list thumbnail | `LibraryThumbnail.kt:64-71` `AsyncImage(model = uri, contentScale = Fit, ...)` | none — a bare `Uri` is the whole model |
| Viewer page | `LibraryViewerScreen.kt:166-173` `ZoomableAsyncImage(model = ImageRequest.Builder(ctx).data(uri).build(), ...)` | none — only `data(uri)` is set |
| Shared renderer | `ZoomableImage.kt:199-210` `ZoomableAsyncImage(...)` | **does** declare `rotationDegrees` / `flipHorizontal` / `flipVertical`, but the viewer above passes none, so they stay at `0f / false / false` |
| ImageLoader | `MainApplication.kt:17-25` | no `SingletonImageLoaderFactory` / `ImageLoader` override anywhere in `app/src/main` |
| Detail panel dimensions | `LibraryViewerScreen.kt:377-383` `BitmapFactory.decodeStream(..., inJustDecodeBounds = true)` | none — `BitmapFactory` does not apply EXIF orientation |

Consequence: the Library delegates 100% of orientation handling to Coil's default behaviour. The one place that *does* read the tag — `LibraryViewerScreen.kt:390-395` via `ExifInterface`, mapped to strings by `exifOrientationText()` at `:472-482` — uses it **only for the info panel text**; the value never reaches the painter.

### 3. Coil 3.0.4 defaults to `RESPECT_PERFORMANCE` — a four-MIME whitelist

Verified against the exact 3.0.4 sources (`BitmapFactoryDecoder.Facto` / `Factory` and `ExifOrientationStrategy`, `coil-core` 3.0.4 in the local Gradle cache):

```kotlin
// coil3/decode/BitmapFactoryDecoder.kt (3.0.4)
private val exifOrientationStrategy: ExifOrientationStrategy = RESPECT_PERFORMANCE

// coil3/decode/ExifOrientationStrategy.kt (3.0.4)
val RESPECT_PERFORMANCE = ExifOrientationStrategy { mimeType, _ ->
    mimeType != null && (mimeType == MIME_TYPE_JPEG || mimeType == MIME_TYPE_WEBP ||
        mimeType == MIME_TYPE_HEIC || mimeType == MIME_TYPE_HEIF)
}
```

Only `image/jpeg`, `image/webp`, `image/heic`, `image/heif` are normalized from EXIF. **PNG, TIFF and `application/octet-stream` are silently left in sensor order.** This single default explains both halves of the user's observation: JPEG looks right; RAW-class formats do not.

Note that `ExifUtils.getExifData()` keys off the MIME reported by `BitmapFactory.decodeStream` with `inJustDecodeBounds`, so the whitelist is applied to the decoded `outMimeType`, not to the node's `typeMime`.

### 4. Camera-downloaded RAW lands as `application/octet-stream` — outside the whitelist and outside `isMedia()`

`PtpFormats.mimeType()` (`CameraModels.kt:123-139`) maps RAW containers to an opaque MIME:

```kotlin
format == ARW -> "application/octet-stream"
```

`CameraFileRepository.kt:338` writes that MIME into the SAF document, and `LibraryCore.importUris()` (`:307-333`) only records `uriStorage` + `contentResolver.getType(uri)` — it neither copies nor transcodes the file. Two follow-ons:

- Coil's EXIF strategy sees `application/octet-stream`, so orientation is ignored;
- `isMedia()` (`LibraryThumbnail.kt:95`) accepts only `image/*` / `video/*`, so such a node does not even take the `AsyncImage` branch — it falls to the MIME icon. The viewer's `node.typeMime.startsWith("image/")` gate (`LibraryViewerScreen.kt:165`) has the same effect.

This is consistent with the earlier finding in `OPTIMZ-PERFRM-000006.md` that RAW has no real thumbnail in Library. It also means a user reporting a *visibly landscape RAW* is most likely looking at a RAW-class file whose MIME was reported as `image/*` by the provider (or at its paired JPEG), not at an `application/octet-stream` ARW — see the open question in §6.

### 5. Studio receives no rotation either — three independent gaps

Opening a Library item in Studio (`LibraryGraph.kt:51-62`) passes exactly one thing: `node.uriStorage` as a string to `StudioEngine.setCurrentNode()`. There is no orientation in `FsNodeObject`, and no channel for it.

| Gap | Evidence |
| --- | --- |
| Engine drops orientation | `StudioEngine.kt:187-237` `setCurrentNode(uri)` sniffs and re-renders; `runPipeline()` (`:239-333`) never reads an orientation tag. |
| Rust writes orientation as metadata only | `intermediate.rs:332-337` copies `image.orientation` into the DNG-ISO tag map. Decode → demosaic → calibrate → crop → PNG performs **no** geometric transform; upstream `Orientation::to_flips()` has zero call sites in our crate. The PNG is emitted at the sensor's original `width × height` (`bound.rs:56-60`). |
| Studio rotation starts from identity | `StudioScreen.kt:269-270` `committedCropRotateParams` / `draftCropRotateParams` start at `CropRotateParams.Identity` and are only changed by the user's rotate/flip buttons (`:509-538`); switching nodes does not seed them from EXIF. |

Net effect: a photo that the Library viewer might show as portrait (if Coil normalizes it) opens landscape in Studio, and the user has to rotate it manually. The two views disagree because they use two different — and independently incomplete — orientation mechanisms. The export path compounds this: `StudioExport.kt:62-77` applies only `committedCropRotateParams`, so an un-seeded EXIF rotation is also absent from the exported file.

### 6. Open question — what exactly is the "landscape RAW" the user sees?

There is a tension between the user's report and the code facts above: an `application/octet-stream` ARW cannot be decoded by Coil and should render as a generic glyph, not as a landscape image. Before a fix is scoped, one real sample must be inspected with `exiftool` for (a) the MIME the provider reports and (b) the `Orientation` value and its location in the file. Two plausible readings:

- the file is a RAW-class container whose provider MIME happens to be `image/*` (Coil attempts a decode, possibly via an embedded preview, and shows the unrotated sensor image); or
- the user is looking at a RAW+JPEG pair and seeing the JPEG companion, in which case the earlier "JPEG is fine" statement needs re-checking against that specific pair.

This is deliberately recorded as unresolved — the code facts in §2–§5 are verifiable; this identification is not.

## Impact / Conflict

- **User-visible inconsistency**: Library thumbnail, Library viewer, Studio preview and Studio export can each use a different orientation for the same file. Portrait photos in RAW-class formats appear rotated in the viewer and stay rotated after export.
- **Duplicate mechanisms**: `ZoomableAsyncImage.rotationDegrees` (a UI-layer transform) and pixel-level EXIF normalization in Coil are two ways to express the same thing. Choosing one without deciding the other leaves the viewer and Studio out of sync.
- **Cross-feature boundary**: making orientation a first-class value touches `FsNodeObject` (data layer), `LibraryGraph` (navigation hand-off), `StudioEngine` / `StudioScreen` (state) and the export path. This is a design decision, not a mechanical patch — per `ACTION-ROLLBK-000001`, no architecture change is to be made without explicit human confirmation.
- **Relation to `OPTIMZ-PERFRM-000006`**: that item covers "RAW has no thumbnail"; this item covers "RAW has the wrong orientation". They share the same `NodeThumbnail` / viewer call sites but must not be conflated: adding a native thumbnail path there does not by itself fix orientation.

## Recommendation

No code change is made by this item. Two routes were identified and need a human decision before implementation:

1. **Display-layer only (route A).** Configure an explicit `ImageLoader` with `ExifOrientationStrategy.RESPECT_ALL`, or pass the EXIF angle into `ZoomableAsyncImage.rotationDegrees` at the viewer call site. Smallest change, but it does not help `application/octet-stream` files Coil cannot decode, and it leaves Studio preview/export unrotated — it fixes the symptom in one view only.
2. **Orientation as metadata (route B, preferred).** Read `ExifInterface` orientation once at ingestion/load time and carry it as a first-class field (a `FsNodeObject` field or a shared display-state value): drive the viewer's `rotationDegrees` from it in Library, seed `CropRotateParams` from it in Studio, and let `applyCropRotate` apply it on export. The 90°/270° width/height swap is already handled by `ZoomableImage.kt:238-240` and `applyCropRotate` (`CropRotate.kt:71-87`), so this route reuses the existing transform machinery and makes all three views agree. It must preserve the JPEG path unchanged and keep RAW-class files opaque to Coil where they already are.

Regardless of route: resolve the §6 sample identification first, and keep `OPTIMZ-PERFRM-000006` (RAW thumbnails) as a separate item with its own decision.

## Implementation (route B, adopted)

The user chose route B with a refinement that removes the §6 ambiguity: **reuse the existing raw/non-raw engine split as the decision gate**. Studio already routes a node to either the rawler/PNG engine (`Route.RawToRaster`) or Coil (`Route.ToCoil`). The same predicate — is this format one Coil auto-orients? — decides whether the EXIF transform is applied, so no new metadata field is stored on `FsNodeObject` and the JPEG path is provably untouched.

Concretely:

1. **`media/ExifOrientation.kt` (new)** — a pure, layer-neutral helper. `ExifTransform(rotationDegrees, flipHorizontal, flipVertical)` matches the three parameters `ZoomableAsyncImage` already accepts. `ExifOrientation.read(context, uri)` reads `TAG_ORIENTATION` off the main thread and maps the 8 values with the same mapping AndroidX `ExifInterface.getRotationDegrees()` / `isFlipped()` use (the source Coil's `ExifUtils` reads), so a manual transform produces the same pixels Coil would have. `needsManualRotation(mime)` returns true only for image-like MIMEs outside Coil's four-MIME whitelist — i.e. exactly the formats Studio sends down the raw path — and false for JPEG/WebP/HEIC/HEIF.
2. **Library viewer & thumbnail** (`LibraryViewerScreen.kt`, `LibraryThumbnail.kt`) — for `needsManualRotation` nodes, read the EXIF transform via `produceState` and feed it into `ZoomableAsyncImage` / `AsyncImage`'s draw-time transform. Coil-oriented formats stay at identity, so they are never double-rotated. The 90°/270° width/height swap is handled by the existing `ZoomableImage.kt` node-sizing logic.
3. **Viewer → Studio hand-off** (`LibraryGraph.kt`, and `GalleryGraph.kt` which reuses the same viewer) — `onOpenInStudio` now carries the computed `ExifTransform` into `StudioEngine.setCurrentNode(uri, exifTransform)`; the extra parameter defaults to identity so gallery/import/smoke-test callers keep their previous behaviour.
4. **Studio preview & export** (`StudioEngine.kt`, `StudioScreen.kt`) — the engine publishes `initialExifTransform`; the screen seeds `committedCropRotateParams` / `draftCropRotateParams` from it on every node switch. Because `StudioExport.kt` applies `committedCropRotateParams` via `applyCropRotate`, the export inherits the same orientation with no separate wiring. "Cancel all rotation" restores the EXIF seed rather than a bare identity, so a portrait RAW never snaps back to landscape when the user clears their manual edits.

Scope note: this resolves orientation only. `OPTIMZ-PERFRM-000006` (RAW has no real thumbnail) stays a separate item — an `application/octet-stream` ARW still falls to the MIME icon in the grid; this change makes the orientation correct for the image paths that do render.

Verification: no local toolchain — compiled and smoke-tested by cloud CI only, per `rules/ACTION.md`. `androidTest` call sites of `LibraryViewerScreen` were adapted to the new two-parameter lambda signature (`RawRoutingTest.kt`); the Emulator Smoke Test job must be confirmed green for this change.

## Change History

- 2026-12-05 — Created as an Observation (investigation only, no code changed). Recorded that Library thumbnail/viewer/renderer pass no rotation parameter, that Coil 3.0.4 defaults to `RESPECT_PERFORMANCE` whose four-MIME whitelist excludes RAW-class formats, that camera-downloaded ARW is stored as `application/octet-stream` (outside both the whitelist and `isMedia()`), and that Studio receives no orientation — its `CropRotateParams` start at identity and the Rust pipeline writes orientation only as a DNG tag. JPEG is confirmed unaffected by the user. Marked the exact identity of the "landscape RAW" sample as an open question to settle with `exiftool`, and left two fix routes for a human decision.
- 2026-12-05 — Implemented route B using the existing raw/engine split as the gate. Added `media/ExifOrientation.kt` (EXIF→`ExifTransform`, 8-value mapping aligned with AndroidX/Coil, `needsManualRotation` MIME whitelist); Library viewer + thumbnail apply the transform for non-Coil formats; the viewer passes it to Studio via `setCurrentNode(uri, exifTransform)`; `StudioScreen` seeds `CropRotateParams` from `StudioEngine.initialExifTransform` on node switch, so Studio preview and `applyCropRotate` export agree, and "cancel rotation" restores the EXIF seed. Coil-oriented formats stay at identity (no double rotation). Adapted the `androidTest` viewer lambda to the new two-parameter signature. Status Observation → Implemented; no local build (cloud CI only).
