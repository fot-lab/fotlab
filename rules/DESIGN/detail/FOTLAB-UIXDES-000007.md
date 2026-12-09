# Shared file listing surface — one `filebrowser` package behind camera, library and gallery

- ID: FOTLAB-UIXDES-000007
- Status: Draft
- Priority: P1
- Created: 2026-12-09
- Owner: —
- Related: `FOTLAB-UIXDES-000004` (library top bar and selection model — its R2 and R9 now defer to this item), `FOTLAB-UIXDES-000005` (icon vocabulary), `FOTLAB-UIXDES-000006` (selection interaction, generalised here to three surfaces), `FOTLAB-FEATUR-000001` (camera tap semantics), `FOTLAB-STRUCT-000001` (`filebrowser/` in the source tree), `FOTLAB-STRUCT-000002` (dependency edges and the cross-feature behaviour register)

## Background & Goal

Three surfaces list files: the camera (PTP/IP over Wi-Fi or USB, DLNA as a fallback transport), the library (the local virtual tree in Room) and the gallery (the same tree, filtered to media). Each of them had grown its own grid, its own row, its own fun bar, its own selection handling and its own viewer. The camera's screen alone was ~1580 lines; the gallery had copied the library's list cell and thumbnail policy outright; the recycle bin had two byte-identical fun bars, and the selection count box existed in three copies. Every one of those copies had already drifted at least once.

The surfaces also duplicate four behaviours that have nothing to do with *where* the files come from: which display modes exist and in what order, what a tap and a long press mean in each mode, where the position is remembered, and how a viewer is paged.

Goals:

- G1 — One implementation of the listing surface: display modes, rows and tiles, selection, pane, fun bar, back chain, streaming controller, viewer paging.
- G2 — Each surface keeps its own data source, its own state instance and its own thumbnail backend. Sharing the surface never means sharing a position.
- G3 — Position is expressed by identity everywhere: no surviving index anywhere in state, navigation arguments or the viewer hand-off.
- G4 — Isolation is enforced by package boundaries and review, not by a new Gradle module (`FOTLAB-STRUCT-000001`).

## Requirement

### R1 — One shared package, at the top level

- The shared surface lives in `filebrowser/`, a sibling of `ui/`, `data/` and `media/` — **not** inside `ui/`.
- Reason: `feature → ui` already exists and `ui` never imports a feature; putting the shared surface inside `ui/` would create `feature → filebrowser → ui → …` and put the shared layer downstream of the thing that must not depend on it. At the top level the graph only points down: `feature → filebrowser → data / media / ui` (`FOTLAB-STRUCT-000002` R2).
- The package never imports `navigation` or any `feature` (`FOTLAB-STRUCT-000001` R2/R3).

### R2 — The shared layer provides types and stateless components, never instances

- No `object` holding mutable browsing state, no top-level `var`, no `companion object` caching a "last position", no static index.
- A `remember` inside a shared composable may cache pure UI detail only — scroll bar, animation progress. Never a browsing position, never a page number.
- Each surface's core creates its own instance of the inheritable state class (R3), its own window (R7) and its own order layer (R8).

### R3 — Two shared phases, and a surface may add its own beside them

- The shared vocabulary has exactly two phases: `Browse` and `Select`. A surface with more states defines them itself, as siblings — not as "another view" and not as a sub-state. The camera has `Offline` (not connected) and `Queue` (transfer queue).
- `ListingState` holds phase, layout and selection. It has no `when` over phases: a new phase is `enter(phase)` at the call site plus a new fun bar assembly, and no shared file changes.
- Selection rules: a long press enters `Select` and picks the row; a tap in `Select` toggles; leaving `Select` clears the selection; **clearing the last selection does not leave** the state (`FOTLAB-UIXDES-000006` R1/R4). Switching directory or storage exits to `Browse`, because a selection across directories has no meaning.
- A row that cannot be selected (a camera folder) is **inert** in `Select`: a tap neither toggles nor opens. It never joins the selection set silently.

### R4 — Display mode: list plus one to four columns, one cycle, persisted per surface

- `ListingLayout` is `List, Columns1, Columns2, Columns3, Columns4`, and its ordinal order is the cycle order: `List → Columns1 → Columns2 → Columns3 → Columns4 → List`.
- Only the column count is persisted; the mode is recovered from it. Values stored by the three-column era keep their meaning; an unknown value falls back to the three-column grid (`FOTLAB-UIXDES-000004` R9).
- Each surface persists its own mode under its own key (`<screen>_layout_columns`) in its own DataStore file (`FOTLAB-UIXDES-000004` R9). The camera persists too — being a device browser is not a reason to reset on every launch.
- **`List` carries no image at all** (R9), which is what makes switching to list instant on every surface.

### R5 — A row carries a real identity

- `ListingItem.id` is the entity's identity: the PTP object handle for the camera (DLNA object ids are normalised to the same `Long` space upstream), the `fs_node` primary key for the library and gallery.
- **It is never synthesised** — not from a batch timestamp, not from a counter, not from a hash placeholder. A `Pending` row already carries the id the enumeration returned; `Pending` means "metadata and picture have not arrived", never "no identity yet".
- `key` is derived from the id and exists only for `LazyGrid`/`LazyColumn` reuse. It is never stored in position state.
- One identity serves the row, the cursor, the viewer page and the selection set.

### R6 — Position is `(id, offsetPx)`, never an index

- `Cursor(id, offsetPx = 0)` is the whole of a position. There is no index field, so no caller can choose which one to trust.
- `resolveCursor` is the only place a sequence index is produced, and its result does not leave the pane. Resolution is three steps, all by identity: the cursor's own id → the neighbour ids (nearest first, offset dropped) → the first row; an empty sequence yields `null`, i.e. "do not scroll", not "index 0".
- Back/forward never wraps at either end of the sequence.
- A change of sort order does not need a revision counter: the id is valid in both sequences, so the same cursor maps to the new index.

### R7 — Window and focus belong to the surface

- Each surface holds one `ListingWindow` on its own core: the anchor (`Cursor`), the id of the page the viewer is on, and a one-shot pending scroll target. The camera's window is not the library's window.
- The shared viewer remembers nothing: the start id is always supplied by the caller, and the viewer never stores "the page I was on last time".

### R8 — Enumeration, order, metadata and thumbnail are four separable roles

| Role | Responsibility | Camera | Library / gallery |
| --- | --- | --- | --- |
| Enumeration | Produce the id set | Batching device query, appended incrementally | DAO once, replaced wholesale |
| Order | Turn ids into one ordered sequence, in memory only | Device order / name / time / size | The same, or the DAO order |
| Metadata | id → name, size, format, subtitle | One round trip per object, by window | Arrives with the enumeration |
| Thumbnail | id → one picture | Camera's own serialised fetch | Coil over `content://` |

- `ListingOrder` holds a `LongArray` of ids, `replace` for a wholesale change and `append` for a batch arriving. `append` coalesces a batch into one emission so the window does not recompute per handle — that is the source of enumeration-time scroll jitter.
- Sorting replaces the sequence and nothing else. The window is always a slice of the current sequence; the screen never learns why the order is what it is.
- Library and gallery are allowed to merge metadata and thumbnail into one step (Coil opens the file once and has both). That is a customisation, not a degradation.

### R9 — The pane is lazy and takes `ids` plus `itemAt`

- `ListingPane(ids, itemAt(index, id), layout, selected, selecting, onActivate, onToggle, onLongPress, thumbSlot, window, …)`. It never accepts a materialised `List<ListingItem>`: building a 100k-item list per recomposition costs a large allocation *and* composes every row once, which cancels both "fetch images on demand" and "cancel on scroll out".
- `itemAt` returns `null` when no row is available for that index yet; the pane draws nothing for it. Lazy keys come from `ids`, never from the row builder, so a transient miss cannot desynchronise the layout.
- `thumbSlot` is a slot, not a data field: the pane decides *when* a picture is needed, the surface decides *how* to get it. Composition of a tile is the request; leaving the viewport ends that request — Coil cancels it, while the camera's shared cache keeps the fetch running so a tile scrolled back into view paints from the cache instead of starting over (R10).
- `layout == List` calls `thumbSlot` **zero times**: a row is name + subtitle (+ checkbox). This is a hard contract, not a visual preference — it is why list mode issues no image requests at all.

### R10 — Neighbour prefetch: one policy, injected backend

- `NeighbourPrefetchEffect(currentIndex, count, isReady, prefetch)` warms the current page first, then the next page, then the previous one, skipping anything already in hand and anything out of range. Radius is one page; there is no window filling.
- Prefetch is not pre-composition. Both viewers keep `beyondViewportPageCount = 0`: an adjacent page would carry its own full-screen image and gesture scope, tripling composition cost and blurring which page is current.
- The backend is the only difference, and it is injected:
  - camera: the camera's own thumbnail command (160×120, ~19 KB) through `feature.camera.CameraThumbnails` — one byte-bounded cache that the tiles and the viewer share, keyed by handle, with in-flight requests coalesced and the fetch outliving the composable that asked for it; a handle the device cannot answer is remembered as failed for the rest of the session, and the cache is dropped with the session;
  - library/gallery: a Coil request for the node's `content://` URI through the same scoped `ImageLoader` the viewer reads, so the neighbour lands already decoded; the current page counts as "ready" because its `AsyncImage` is fetching it anyway.
- An evicted page is not re-fetched on the way back. Only the page being looked at is fetched on demand, because a missing current page is unacceptable while a missing history page is not.
- Exiting the viewer re-warms only the landing item and its neighbours, driven by the listing's own window, not by the viewer.

### R11 — One fun bar, assembled per phase

- `ListingFunBar` is the only bottom bar: leading cluster supplied by the surface, action slots, overflow menu, navigation-bar inset consumed, height `ListingFunBarHeight` (64.dp, the metric the library already used).
- It renders a `ListingFunBarModel` (actions, overflow entries, overflow content description). Enablement is a property of the assembled actions, not a branch inside the bar.
- The surface assembles one model per phase. The camera assembles four (Offline / Browse / Select / Queue); library, gallery and the recycle bin assemble their own. The shared bar knows nothing about cameras, transfers or directories.
- Selection count and its leading cluster exist once (`ListingSelectionCount`, `ListingSelectionLeading`). A sync affordance is one shared icon (`ListingSyncIcon`), passed by the surface in the leading cluster.
- The layout key's glyph is one property of the shared layout (`ListingLayout.layoutKeyIcon`): the list glyph in list mode, the grid glyph in any column count — it names the mode the surface is in, not the one a tap would switch to (`FOTLAB-UIXDES-000004` R9). Four bars draw it; none computes it. A per-bar `if` is what let the camera invert its branches and look unresponsive across 1–4 columns.
- The overflow menu keeps 全选 / 反选 / 全不选 in that order (`FOTLAB-UIXDES-000004` R5, `FOTLAB-UIXDES-000006` R5).
- The one back press does one thing: the shared `ListingBackChain` takes ordered steps (drawer → selection → a surface step such as leaving the queue or the current directory) and registers a single handler for the first enabled step.

### R12 — Selection interaction is one interaction on all three surfaces

- Long press enters selection mode and selects the row in one gesture; the top bar switches to close (X) plus count; close or back leaves and clears; emptying the selection stays in the mode (`FOTLAB-UIXDES-000006` R1–R4).
- In `Browse` a tap opens: a directory is entered, a media item opens the viewer. In `Select` a tap toggles. The same gesture never does both (`FOTLAB-FEATUR-000001` R2).
- The mode and the set live in the surface's core, never in the composition, and are never persisted (`FOTLAB-UIXDES-000004` R3/C5/C6).

### R13 — The recycle bin is shared too, but not through the pane

- `RecycleBinScreen` owns both navigation levels, the isolated selection, the batch ⇄ node expansion, both confirmation dialogs and the back handling. A feature supplies only a `RecycleBinSource` — batch list, batch node ids, batch nodes, batch relations, layout, restore, purge, open-media — plus two empty-state strings (`RecycleBinText`) and the drawer/layout/refresh callbacks.
- The bin does **not** use `ListingPane`: its root rows are virtual batch folders with no `fs_node` id, which violates the pane's "every row has a real id" contract (R5/R6). It keeps its own list — but with the same layout set, the same no-image list mode, the same long-press selection and the same middle-truncation rule.
- Its selection is deliberately isolated from the surface's `ListingSelection`, because the bin's rows are not the listing's rows.
- File-name truncation has exactly one implementation (`MiddleEllipsisText`), used by the pane and by the bin.

### R14 — One viewer for all three, opened by id

- `FileViewerScreen` lives in `filebrowser` and serves library and gallery as one destination each: same pager, same zoom, same prefetch policy, same detail panel.
- The session is `ViewerSession(items, startId)`: the media list in the folder's current order plus the id of the tapped node. The viewer resolves the page by id and falls back to the first item when that node is gone — never to whatever now sits at an old index.
- The three session parameters (`viewerSession`, `viewerShowInfo`, `onSetViewerShowInfo`) are **required**. They used to default to the library's core; removing the defaults is what lets no feature read another feature's session, and what keeps `filebrowser` free of any feature dependency.
- The camera's viewer shows the **listing thumbnail** enlarged, not a full image: the same bytes the tile already has, `ContentScale.Fit`, one page per swipe, no zoom and no detail panel. Consequence, accepted: composition can be judged, focus cannot. The full-image path stays in the download action.
- The camera's viewer and its tiles read **one cache** (R10's camera backend), keyed by handle and owned by neither: opening a tile that has already loaded paints in the same frame and issues no command. Only a page whose thumbnail is not in hand costs a round trip.
- A page has three honest states — the picture, *loading* (spinner plus file name), or *unavailable* (file name plus "the camera has no thumbnail for this file"). A missing picture is never rendered as the file name alone, which reads as "this is the photo".
- `startId` is not in the sequence → open at the first item. This is a deliberate choice over refusing to open: the destination is already pushed, and showing the first item of the folder the user tapped in is less surprising than an empty screen.

### R15 — Behaviour may cross features; duplicated presentation may not

- A feature may call another feature's `Core`/`Engine` along a **registered** edge (`FOTLAB-STRUCT-000002` R2). The edges in use: camera → library (transfer lands in the library tree), library → studio (hand over a node), studio → library and studio → gallery (write back).
- `feature.library ↔ feature.studio` is the one deliberately bidirectional pair, registered as such; both directions touch only cores and engines, never rendering types.
- Presentation and row models that two features would otherwise copy must move into `filebrowser` (or `ui`). This is why the viewer, the rename dialog, the sync icon, the selection store and the thumbnail renderer are all shared rather than borrowed across features.
- An unregistered edge is a violation; adding an edge means editing the register in the same change.

## Constraints

- C1 — No new Gradle module: still the single `:app` module (`FOTLAB-STRUCT-000001`). Isolation comes from package placement and review.
- C2 — The DAO is untouched. Streaming is a rendering-layer property (what Coil is asked for, and when), not a paginated query. Pagination is a separate decision, only if measurement shows the one-shot read is the wait.
- C3 — Thumbnail acquisition is a slot. The camera's `handle → local picture` path belongs to `feature.camera`; the shared layer has no enum of "local / remote / device".
- C4 — `List` mode makes zero image requests, on all three surfaces and in the recycle bin.
- C5 — No index in any state that survives recomposition, navigation, rotation or process death. Forbidden outright: an index in a navigation argument; an index used to recover from a vanished id; a subsequence index handed to a full-sequence list; a `key` stored in position state; a remembered page number in a shared component.
- C6 — No synthesised ids, including for placeholder rows.
- C7 — One DataStore instance per file. A surface that already owns a preferences file must give the layout its own store name; the camera's layout lives in `camera_layout_prefs` because `camera_prefs` belongs to its connection settings. Two live instances on one file throw at start-up.
- C8 — Layout persistence writes only after a cycle and reads once at start; the state class never touches storage itself.
- C9 — First-party Material3 only (`FOTLAB-UIXDES-000001` R1); icons from the vocabulary (`FOTLAB-UIXDES-000005`).
- C10 — There is no local build. Verification is CI plus a device pass (`rules/ACTION.md`); Kotlin errors are read from CI's `build-gradle.log`.

## Acceptance Criteria

- AC1 — On all three surfaces the layout key cycles `list → 1 → 2 → 3 → 4 → list`, and the chosen mode survives an app restart (including the camera).
- AC2 — In list mode no row shows a thumbnail and no image request is issued (Coil request count and the camera's thumbnail counter stay at zero); switching back to a grid fills thumbnails normally.
- AC3 — Long press enters selection mode on all three surfaces; X or back leaves it and clears; emptying the selection keeps the mode; a tap in the mode toggles and never opens.
- AC4 — On the camera, an unselectable folder is inert while selecting: tapping it neither toggles nor navigates, and it never appears in the selection set.
- AC5 — On the camera, tapping a media item opens the viewer and tapping a folder enters it; the viewer shows the listing thumbnail enlarged with `ContentScale.Fit` and advances one page per swipe.
- AC6 — In the camera viewer, stopping at the first page and swiping back does not wrap, and neither does the last page; exiting lands the list on the same item by id.
- AC7 — After viewing page N, page N+1's thumbnail is already cached (N−1 was warm and is not re-fetched); an evicted page is not re-fetched when the user returns to it; exiting the viewer re-warms only the landing item and its neighbours.
- AC8 — With 1000+ nodes, first frame shows the grid frames before the thumbnails, thumbnails arrive for visible tiles only, and fast scrolling does not repeat the orientation read per cell.
- AC9 — Independence: scrolling the camera to item 50 and viewing page 3, then scrolling the library to the top and viewing page 1, then returning to the camera, restores both surfaces to their own positions.
- AC10 — Position identity: after a viewer round trip, a sort change, a deletion, rotation and a relisted directory, the landing row is the same **item** and not merely the same index; reversing one surface's order and exiting the viewer still lands on that item.
- AC11 — An empty directory does not scroll and shows its empty state; deleting the last item inside it leaves the user in that directory.
- AC12 — A `Pending` row carries the id the enumeration produced: opening it later shows that same object, never a neighbour.
- AC13 — Restoring from the recycle bin returns the nodes to their directory; the bin's layout, list mode and long-press selection behave like the other three surfaces, and its selection never leaks into the listing's.
- AC14 — Tapping a tile writes a session whose `startId` is that node's id (not an index); deleting that node while the viewer is open and reopening lands on the first item of the folder's media list, never on an unrelated neighbour.
- AC15 — `filebrowser` compiles with no import of `navigation` or any `feature`; gallery imports only `filebrowser` among feature-adjacent packages (`FOTLAB-STRUCT-000002` AC3).
- AC16 — Camera thumbnails survive disposal: scroll a folder until early tiles are far out of view, then scroll back — those tiles paint from the cache with no new thumbnail command. The same holds across a viewer round trip.
- AC17 — Opening the camera viewer on a tile that is already loaded shows its picture without issuing a command; a page whose thumbnail cannot be produced shows the file name together with the "no thumbnail" line, never the file name alone.

## Impacted Modules

- `app/src/main/kotlin/io/github/fotlab/fotlab/filebrowser/` — the shared surface: layout, phase, row model, cursor, window, order, state, prefs, back chain, pane, fun bar, thumbnail, node-row mapping, prefetch, streaming controller, recycle bin, viewer, rename dialog, sync icon, selection store, middle truncation
- `app/src/main/kotlin/io/github/fotlab/fotlab/feature/library/` — library screen, recycle adapter, core, layout preference; `LibraryLayoutMode`, `LibraryThumbnail`, `LibraryViewerScreen`, `LibraryRenameDialog`, `LibrarySweepIcon` and `ListSelectionOfLibrary` removed
- `app/src/main/kotlin/io/github/fotlab/fotlab/feature/gallery/` — gallery screen, recycle adapter, core, layout preference
- `app/src/main/kotlin/io/github/fotlab/fotlab/feature/camera/` — camera screen, chrome (fun bar assembly), core, phase, listing state, listing item, layout preference, thumbnail viewer
- `app/src/main/kotlin/io/github/fotlab/fotlab/navigation/library/LibraryGraph.kt`, `navigation/gallery/GalleryGraph.kt` — inject each feature's viewer session sources into `FileViewerScreen`
- `app/src/main/kotlin/io/github/fotlab/fotlab/ui/SpinningSyncIcon.kt`, `ui/ScopedImageLoader.kt` — documentation comments only
- `app/src/androidTest/kotlin/io/github/fotlab/fotlab/smoke/` — viewer compiler call sites updated to the shared screen with explicit session sources
- `app/src/main/res/values/strings.xml` — empty-state copy of the two recycle hosts; shared labels keep their existing ids
- `FOTLAB-UIXDES-000004` — R2/R9 and the selection store reference follow this item
- `FOTLAB-FEATUR-000001` — camera tap and selection semantics
- `FOTLAB-STRUCT-000001`, `FOTLAB-STRUCT-000002` — package placement, dependency edges, cross-feature register

## Open Questions

- Q1 — The camera's transfer-queue selection is still a screen-local set, not part of its `ListingState`, because the queue is a second list rather than the listing in another phase. Should it be folded in, or kept separate on purpose? **TBD.**
- Q2 — The recycle bin's bar still reuses `library_*` string ids for shared labels. This is a string-resource cleanup, not a behaviour issue; it is deferred. **TBD.**
- Q3 — `FOTLAB-UIXDES-000005` (icon table) has not been re-checked since `ListingSyncIcon` became the single shared entry point. **TBD.**
- Q4 — The registered `library ↔ studio` pair could be reduced to a single direction by injecting the node/sink into the graph instead of importing the engine. Whether to do that is undecided; until then it stays a declared bidirectional edge. **TBD.**
- Q5 — Historical review records under `rules/REVIEW/detail/` still name files that moved (`LibraryThumbnail.kt`, `LibraryViewerScreen.kt`, `SweepSyncIcon`, `ListSelectionOfLibrary`). They are line-referenced review notes and were left as written; code is authoritative. **TBD** whether to annotate them.

## Change History

- 2026-12-09 — Initial draft, recording the unification as shipped. Creates the shared package with its placement rule (R1) and its "types, never instances" rule (R2); the two shared phases with surface-private states beside them (R3); list plus 1–4 columns as one persisted cycle per surface (R4); a real, never-synthesised row identity (R5); a position of `(id, offsetPx)` with one index conversion point and identity-based fallback (R6); per-surface window and focus (R7); the four separable roles of enumeration, order, metadata and thumbnail (R8); a purely lazy pane that never receives a materialised list and never asks for an image in list mode (R9); a single prefetch policy with an injected backend and no pre-composition (R10); one data-driven fun bar assembled per phase (R11); one selection interaction on all three surfaces (R12); a shared recycle bin that stays off the pane because its batch rows have no identity (R13). Library, gallery and camera adopt it; the library's row thumbnail and layout enum are removed.
- 2026-12-09 — Same-day second pass. The viewer joins the package as `FileViewerScreen` with required session parameters, so no feature can read another's session (R14); the session is `ViewerSession(items, startId)` rather than an index. Cross-feature edges change from "no edge" to a register: behaviour may cross along declared edges, while duplicated presentation must move into the package (R15) — which is what moved the rename dialog, the sync icon and the selection store out of `feature.library`.
- 2026-12-09 — Third pass, from a device report. The camera's thumbnail handling gained one cache for the surface (R10/R14): previously each tile kept its picture in its own composition, so scrolling one screen away and back re-ran a round trip per tile, and the viewer kept a second map filled on open, which is why it could show only a file name. The cache is byte-bounded, shares in-flight requests (a cell that scrolls away cancels the wait, not the fetch), remembers failures for the session and is cleared with the session, since handles are session identities. The viewer now reads the same cache and has explicit loading and unavailable states. The layout key's glyph became one shared mapping (R11) instead of a per-bar condition — the camera's was inverted, so grid mode drew the list glyph.