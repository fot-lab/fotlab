# Source Hygiene — No Build Artifacts in Source, No Circular Dependencies

- ID: FOTLAB-STRUCT-000002
- Status: Draft
- Priority: P1
- Created: 2026-09-08
- Owner: —
- Related: `FOTLAB-STRUCT-000001` (single-module layout; dependency isolation is now a review convention, not build-enforced), `FOTLAB-DATABS-000001` (Room persistence discipline; `exportSchema = false` — schema JSON is a build artifact and is not committed), `FOTLAB-DATABS-000002` (the library's `fs_node` schema, realised without committed schema files), `FOTLAB-STRUCT-000003` (naming — avoid product-specific tokens; no duplicate components)

## Background & Goal

`FOTLAB-STRUCT-000001` made the project a **single Gradle module** and expressed layering as
packages (`ui` / `navigation` / `navigation.<feature>` / `feature.<name>` / `data`) instead of Gradle
modules. The benefit is simpler builds; the cost is that the **compiler no longer rejects a bad
dependency** — a package can import another that imports it back, and a generated file can be edited or
committed without error.

Two hygiene hazards follow, and both must be held by convention because the build will not stop them:

1. **Build artifacts in source** — compiled output, generated source, or exported schemas slipped into
   the tree and committed. They are non-source, drift silently from their generator, and create noisy
   diffs and false conflicts. (Precedent: `FOTLAB-DATABS-000001` R5 already set `exportSchema = false`
   so the Room schema JSON — a pure build artifact — is never committed.)
2. **Circular package dependencies (回环)** — A depends on B which depends back on A, directly or
   transitively, so neither can be understood or changed alone.

Goal: state both rules once, with the allowed dependency direction and the checks that keep them true.

## Requirement

### R1 — No build artifact is committed or edited in source

- Never commit files produced by the build. This covers, at minimum: anything under `build/`,
  `.gradle/`, `.kotlin/`, `bin/`, `gen/`, `out/`, `captures/`, `.externalNativeBuild/`, `.cxx/`;
  compiled outputs `*.class`, `*.dex`; packaged outputs `*.apk`, `*.aab`; IDE files `.idea/`, `*.iml`,
  `*.ipr`, `*.iws`; `local.properties`; and any generated *source* (Room `*_Impl`, Hilt/Dagger
  components, KSP/KAPT output, view bindings, `BuildConfig`).
- Generated source is consumed **only** from the build's generated-source directories. It is never
  hand-edited and never copied into `src/`.
- Room databases set `exportSchema = false` (`FOTLAB-DATABS-000001` R5): the schema JSON is a build
  artifact and must not be committed. Migration safety rests on Room's runtime schema validation, which
  derives the expected schema from the entities — no committed file required.
- `.gitignore` already excludes the standard outputs. Do not relax it to allow a generated file in.

### R2 — No circular package dependencies

The intended dependency direction is a directed acyclic graph (downward only):

```
root (MainApplication, MainActivity)
  ├─▶ ui            (shell: MainWindowFrame, MainWindowNavBar, theme)
  │     └─▶ navigation                 (RootNavHost, TopLevelDestination)
  │           └─▶ navigation.<feature> (library: LibraryGraph, LibraryDestination)
  │                 └─▶ feature.<name> (LibraryScreen → LibraryCore → LibraryRepository → LibraryDatabase → entities/DAOs)
  └─▶ feature.<name>  (root may prepare/own a feature's lower layer, e.g. MainApplication → LibraryCore)

data         (shared converters, in-memory test rule) — depended on by features, depends on nothing first-party.
filebrowser  (shared file-listing surface: pane, layout, selection, cursor, thumbnails, prefetch,
              recycle bin) — depended on by feature.camera / feature.library / feature.gallery;
              itself depends only on data, media and ui.
```

- A package that is depended on must not depend back, directly or transitively — except where the
  cross-feature register below declares the pair **mutual**. A registered mutual pair is a deliberate
  exception, not a licence: it is entered by editing this item, with the reason written down.
- `feature.<name>` must **never** import `navigation`. It may expose a screen composable and a
  `Core` entry; the shell reaches it through `navigation.<feature>`, never the other way.
- `feature.<name>` **may** import `ui`, but only for stateless shared widgets (theme, `SpinningSyncIcon`,
  `ZoomableAsyncImage` / `rememberZoomState`, `ui.icons`, `ui.operation`, image-cache scoping). `ui`
  never imports a `feature.*`, so the edge stays one-way; anything stateful or feature-specific belongs
  in the feature.
- `filebrowser` is the one shared surface the listing features import: it holds what camera, library and
  gallery must render identically (layout cycle, selection phase, row model, cursor / scroll restore,
  thumbnail + MIME glyph, neighbour prefetch, recycle bin). It sits **beside** the features, not above
  them: `filebrowser` never imports `navigation` or any `feature.*`, and when a screen needs something
  feature-specific (which core supplies the data, which strings, which viewer) it takes it as a
  parameter instead of reaching back.
- `navigation.<feature>` may import the feature's screen as its single assembly boundary; `navigation`
  (shell level) reaches features only through `navigation.<feature>`, never importing a feature type
  directly.

**Behaviour may cross a feature boundary; presentation and row models may not.**

- When the *behaviour* itself spans two features — the camera handing a download into the library
  tree, the library handing a node to Studio, Studio writing a developed result back into
  library/gallery — the caller imports the other feature's `Core` / `Engine` (or its screen, when it
  is genuinely hosting it) and calls it. That edge is allowed and needs no indirection layer: the
  behaviour is not "in the wrong package", it is shared the way an action is shared.
- What may **not** cross that way is the shared surface: row models, layout modes, selection, viewers,
  dialogs, icons. Those belong in `filebrowser` / `ui`, because one feature importing another
  feature's *widget* is duplication wearing a dependency as a disguise. The viewer and the rename
  dialog were exactly that before they moved: the gallery imported a library screen because the
  screen was in the wrong package, not because the behaviour crossed.
- **Every cross-feature edge is registered here.** The table *is* the design decision; an edge that is
  not listed is a violation, and adding one means editing this item in the same change.

| From | To | What crosses | Why the behaviour itself crosses the boundary |
|------|----|--------------|-----------------------------------------------|
| `feature.camera` | `feature.library` | `LibraryCore`, `LibraryRoot` | A camera download is landed as a node in the library's virtual tree, under the library's root config (`FOTLAB-IMGMGR-000001`). |
| `feature.library` | `feature.studio` | `StudioEngine` | "Open in Studio" hands the selected node (and its EXIF transform) to the editor. |
| `feature.studio` | `feature.library` | `LibraryCore` | The developed result is imported back into the library as a new node. **Mutual with the row above.** |
| `feature.studio` | `feature.gallery` | `GalleryCore`, `GalleryRoot` | The same result is imported into the gallery tree instead, when Studio was entered from the gallery. |

- The `feature.library ↔ feature.studio` pair is the one registered mutual edge. It is genuine in both
  directions — one feature hands work to the editor, the editor writes its output back — and it is
  confined to `Core`/`Engine` calls, never to rendering types. If a future change can pass the node or
  the import sink in from the graph instead, that is strictly better and should replace the pair; until
  then it stays declared rather than smuggled.
- Same-package references carry direction too, even though Kotlin needs no `import` for them: within
  `feature.<name>`, the order is `Screen → Core → Repository → Database → entities`. `Core` must never
  depend on `Screen`.
- `data` is a leaf: features may use it, but `data` must not import `ui`, `navigation`, `filebrowser`,
  or `feature.*`.

### R3 — Cycle analysis exempts generated/resource classes

- References to `R`, `BuildConfig`, and other generated/resource classes are **not** counted as
  dependency edges. Every package legitimately references `R`; treating it as an edge would report a
  false cycle with the root package. Only first-party Kotlin *source* dependencies count.
- Only `import` statements of first-party packages (`io.github.fotlab.fotlab.*`, excluding `...R` and
  `...BuildConfig`) are edges.

### R4 — Enforcement is by review and check, not the build

- Because the project is one module (GOTLAB-STRUCT-000001), the compiler does not reject a cycle or a
  stray artifact. These rules are kept by code review and the acceptance checks below; a future CI job
  may automate them (see Open Questions Q1).

## Constraints

- C1 — No build artifact is committed or edited under `src/`; generated code lives only in build output.
- C2 — `exportSchema = false` for every Room database; no schema JSON is committed.
- C3 — No undeclared package import cycle (direct or transitive). `feature.*` does not import
  `navigation`; `ui` and `filebrowser` do not import `feature.*`; every `feature.* → feature.*` edge is
  listed in R2's cross-feature register, and a pair pointing both ways is allowed only when registered
  as mutual. `navigation` does not depend back on a feature's UI beyond the single graph-assembly
  entry.
- C4 — `.gitignore` keeps build output out of the tree and is not loosened to admit generated files.

## Acceptance Criteria

- AC1 — A clean checkout tracks no `build/`, `*.class`, `*.dex`, `*.apk`, schema JSON, or generated
  `*_Impl` file. (Currently true; this AC guards regressions.)
- AC2 — A package-dependency review (manual or tool) finds no **undeclared** cycle among `ui`,
  `navigation`, `navigation.<feature>`, `feature.<name>`, and `data`. The one declared mutual pair
  (`feature.library ↔ feature.studio`) is expected and is not a finding.
- AC3 — No `feature.*` source file imports `io.github.fotlab.fotlab.navigation`, and no `ui`,
  `filebrowser` or `data` file imports `io.github.fotlab.fotlab.feature.*` (the `R` class and
  generated classes are exempt). `feature.*` may import `io.github.fotlab.fotlab.ui` for stateless
  shared widgets, `io.github.fotlab.fotlab.filebrowser` for the shared listing surface, and another
  `feature.*` only along an edge in R2's cross-feature register — all downward or declared edges.
  Currently true: `feature.camera` imports `ui`, `filebrowser` and `feature.library` (camera downloads
  land in the library tree); `feature.library` imports `ui`, `filebrowser` and `feature.studio` (open
  in Studio); `feature.gallery` imports `filebrowser` only; `feature.studio` imports `ui`,
  `feature.library` and `feature.gallery` (developed results import back); `filebrowser` imports
  `data`, `media` and `ui` only; no feature and no shared package imports `navigation`.
- AC4 — `.gitignore` excludes build output and has not been relaxed.

## Impacted Modules

- Every package under the app root: `ui`, `navigation`, `navigation.<feature>`, `feature.<name>`,
  `data`, and the root `MainApplication` / `MainActivity`.
- `app/build.gradle.kts` and `.gitignore` (artifact exclusion).

## Open Questions

- Q1 — Should cycle detection and artifact-checking be automated in CI (parse first-party `import`s
  into a graph; fail on a cycle or on a tracked generated file)? **TBD.** Until then the checks are
  review-based.
- Q2 — Should `app/schemas/` be added to `.gitignore` as a belt-and-suspenders, even though
  `exportSchema = false` means it is never generated? (Yes — added; keeps the rule robust if a database
  later flips the flag.)

## Change History

- 2026-09-08 — Initial draft. Prohibits committing build artifacts (incl. Room schema JSON — consistent
  with `FOTLAB-DATABS-000001` R5's `exportSchema = false` stance) and prohibits circular package
  dependencies. Sets the allowed DAG, carves generated/resource classes (`R`, `BuildConfig`) out of
  cycle analysis, and states that enforcement is review/check-based because the project is a single
  module. `app/schemas/` added to `.gitignore` as a safeguard.
- 2026-09-08 — Applied `FOTLAB-STRUCT-000003`: renamed `FotLabApplication` → `MainApplication`
  (class, file and manifest `android:name`), and removed the redundant non-compliant duplicates
  `FotLabApp` and `FotLabBottomBar` (unused shells duplicating `MainWindowFrame` / `MainNavigationBar`).
  Updated the DAG and every `FotLabApplication` reference accordingly.
- 2026-09-20 — DAG node renamed after the shell layout flip: the shell's persistent bar composable
  is now `MainWindowNavBar` (file `MainWindowNavBar.kt`, formerly `MainNavigationBar.kt`); it is
  pinned to the top of the window. Per-screen bars are module-private fun bars at the bottom and
  remain inside `feature.<name>` packages, so they do not appear in this shell-level DAG. The
  2026-09-08 entry above keeps the historical names verbatim.
- 2026-12-09 — Aligned with what the code actually does after the shared listing refactor. R2 gains
  the `filebrowser` node (shared by camera / library / gallery, depending only on `data`, `media`,
  `ui`), and the blanket "`feature.*` must never import `ui`" is narrowed to what is enforced and
  true: features may use `ui` for stateless shared widgets (`SpinningSyncIcon`,
  `ZoomableAsyncImage` / `rememberZoomState`, `ui.icons`, `ui.operation`, image-cache scoping), while
  `ui` still never imports a feature, and `navigation` stays off-limits in both directions. C3 and AC3
  rewritten to match; AC3's "`feature.library` imports only `R`" claim was already stale — library and
  studio have long imported `ui` widgets, and the three listing features now also import
  `filebrowser`. `data` gains the same no-`filebrowser` clause.
- 2026-12-09 — Cross-feature edges are now **declared instead of denied** (human request, same day as the
  viewer move). R2 previously read as if `feature.*` packages were isolated; they are not and should not
  be, because the behaviour itself spans features: the camera lands downloads in the library tree, the
  library hands a node to Studio, Studio imports its developed result back into library/gallery. R2 now
  splits the two kinds of sharing — behaviour may call another feature's `Core`/`Engine` along a
  registered edge, while presentation and row models still go to `filebrowser`/`ui` (a feature importing
  another feature's *widget* is duplication, not behaviour). Added the cross-feature register (four
  edges, what crosses, why), declared `feature.library ↔ feature.studio` as the one intentional mutual
  pair, and reworded the "must not depend back" clause to "except where registered". C3 became "no
  *undeclared* cycle, every edge registered", AC2/AC3 rewritten to the actual import set.
- 2026-12-09 — The library's media viewer moved to `filebrowser` as `FileViewerScreen`, which removes the
  last presentation edge `navigation.gallery → feature.library`: the viewer now takes its session,
  show-info flow and setter as **required** parameters (previously they defaulted to `LibraryCore`), so
  each graph injects its own feature's sources and no feature can silently read another's session. The
  viewer was the example that motivated the behaviour/presentation split above.
