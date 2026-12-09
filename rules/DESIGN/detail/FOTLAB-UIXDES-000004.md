# Library Screen — Top Bar Layout and Selection Model

- ID: FOTLAB-UIXDES-000004
- Status: Draft
- Priority: P1
- Created: 2026-09-08
- Owner: —
- Related: `FOTLAB-UIXDES-000002` (the fixed top bar skeleton this screen implements), `FOTLAB-UIXDES-000001` (the library owns its content region), `FOTLAB-UIXDES-000003` (copy and key naming for the new strings), `FOTLAB-UIXDES-000006` (selection mode — how the selection defined here is entered, shown and left), `FOTLAB-IMGMGR-000001` (virtual tree: collections and file entries are nodes), `FOTLAB-DATABS-000002` (`fs_node_object` / `fs_node_relation` — what a node is), `FOTLAB-STRUCT-000001` (`feature/library` holds `LibraryScreen` + `LibraryCore`), `FOTLAB-STRUCT-000003` (role-based naming, no duplicate components)

## Background & Goal

`FOTLAB-UIXDES-000002` fixes the skeleton every screen repeats: a three-line icon at the far left
opening an 80%-wide drawer, a vertical three-dot menu at the far right, and a middle region the
screen fills in itself. It deliberately says nothing about what a screen puts in that middle region
or directly left of the overflow menu — that is the screen's own business, and that is where
screens would otherwise drift apart.

The Library is the first destination to fill that space. Its content is a virtual tree of nodes
(`FOTLAB-IMGMGR-000001`, `FOTLAB-DATABS-000002`), and what the user can do with that tree depends
entirely on **what is selected right now**. So the whole top bar is driven by one piece of state:
the current selection.

Goals:

- G1 — Define what the Library puts in the middle region and in the two action slots left of the
  overflow menu, and how those change with the selection.
- G2 — Define `filebrowser.ListingSelection`: what it holds, and precisely how long it lives.
- G3 — Keep the screen inside the skeleton of `FOTLAB-UIXDES-000002` — the two end icons never
  move, never disappear, and the drawer stays at 80%.
- G4 — Express every action in terms of virtual nodes, so the UI never reasons about physical
  files directly.

## Requirement

### R1 — The skeleton is inherited, not reinvented

The Library top bar is laid out as follows, and this order never changes:

```
┌──────────────────────────────────────────────────────────────────┐
│ ☰  ▦  ⟳   middle region (custom)               [A]  [B]   ⋮       │
└──────────────────────────────────────────────────────────────────┘
  │   │   │    │                                 │    │     │
  │   │   │    │                                 │    │     └─ three-dot overflow (always last)
  │   │   │    │                                 │    └─────── slot B: create / delete
  │   │   │    │                                 └──────────── slot A: import / export
  │   │   │    └─────────────────────────────────────────────── screen-defined
  │   │   └──────────────────────────────────────────────────── refresh (⟳)
  │   └───────────────────────────────────────────────────────── layout toggle (▦ grid)
  └────────────────────────────────────────────────────────────── three-line drawer icon
```

- The three-line icon (`Icons.Default.Menu`) is the leftmost element and opens the drawer at 80%
  of the module region (`FOTLAB-UIXDES-000002` R2/R3).
- Immediately to its right sits the **layout-toggle icon** (`▦`, the grid / 田字 glyph) of R9. It is
  part of the inherited skeleton's leading cluster, not an action slot: slots A and B and the overflow
  menu are still the three rightmost elements in that order. In the Library it is shown **only in browse
  mode**; in selection mode the leading cluster becomes the selection cluster of R6 and the layout toggle
  is hidden (the slot is never left empty — it carries the close (X) then the count / rename pencil).
- Immediately to the **right of the layout-toggle icon** sits the **refresh icon** (`⟳`) of R10. It
  is not an action slot: slots A and B and the overflow menu remain the three rightmost elements. In
  the current Library implementation the glyph is `Icons.Filled.Sync` (content description
  `library_cd_sync`) rather than the `Refresh` constant, and it is shown **only in browse mode** — in
  selection mode the leading cluster is replaced by the selection cluster of R6. The two glyphs are
  interchangeable for this function per `FOTLAB-UIXDES-000005` R4; see Q10.
- The three-dot icon (`Icons.Default.MoreVert`) is the rightmost element and opens the dropdown of
  R5 (`FOTLAB-UIXDES-000002` R4). Nothing is placed to its right and it is never hidden.
- Slots A and B sit between the middle region and the three-dot icon, in that order: **A, then B,
  then the three dots**.
- Everything in the top bar is **icon-only** — no text labels in the bar itself. Text appears only
  in the dropdown (`FOTLAB-UIXDES-000002` R4) and, as copy, in the middle region.
- Drawer behaviour, back handling and the rule that the drawer never covers the bottom navigation
  region are inherited unchanged from `FOTLAB-UIXDES-000002` R5. The drawer may cover this top bar
  (it is the native modal drawer around the whole module region) and owns the close affordance in
  its own top-left corner (`FOTLAB-UIXDES-000002` R3/R6).

### R2 — `filebrowser.ListingSelection` is the single driver

- `ListingSelection` is the ordered collection of currently selected **nodes** of the virtual
  tree. A node is a row of `fs_node_object` (`FOTLAB-DATABS-000002` R1): either a collection
  (`type_mime = application/folder`) or a file entry.
- It holds **node identities** (`fs_node_id`), not node snapshots, so a node whose properties change
  while selected stays the same selection.
- **The type lives in `filebrowser`, and every listing screen names it that way.** The selection is
  the same concept on all three listing screens, and the gallery needs the identical store, so the
  definition is shared (`FOTLAB-STRUCT-000002` R2). Keeping it in `feature.library` under a
  library-specific name (`ListSelectionOfLibrary`, the old name — it still appears in this document's
  history below) meant the gallery imported a library type to hold its own selection, which is the
  duplication this package exists to remove.
- **One instance per screen, not one per process-wide type.** "Shared" is about the definition, not
  about the instance: `LibraryCore` and `GalleryCore` each own their own `ListingSelection`, so the
  library's selection and the gallery's selection stay independent (R3). The constructor stays
  `internal` to the module, so no screen can invent a second instance of someone else's selection.
- It drives exactly one thing: the state of the top bar (slots A/B and the middle region). It is not
  a navigation state and not a filter.
- The empty list and a non-empty list are the two states of the screen; every visual difference
  between them is defined in R4.

### R3 — Lifetime: process-scoped, starts empty

- **Cold start** — the list is empty every time the application process starts.
- **Switching destination** — does **not** change the list. Leaving Library through the bottom
  navigation bar and coming back restores the same selection.
- **Process end** — the list is gone. It is cleared when the application process terminates, i.e.
  when the user fully exits and shuts the app down.
- The list is **never persisted**. Because its lifetime is the process, there is nothing to store:
  a new process starts empty by definition. Consequence, stated honestly: if the system kills the
  process in the background, the selection is lost on the next start — the same outcome as a user
  exit, and acceptable for selection state.
- **Holder: a process-scoped object owned by the feature's lower layer, not by the composition.** The
  library's lower layer (`feature/library/LibraryCore`, `FOTLAB-STRUCT-000001` R2/R3) owns its
  `filebrowser.ListingSelection` instance and exposes it as an observable state (a `StateFlow`, read
  as Compose `State`); the gallery's lower layer does the same for its own instance. Selection changes
  are made through that holder, never by the screen mutating a local copy.
- **The composition only reads it.** `LibraryScreen` obtains the holder with `remember` (plain, not
  `rememberSaveable`) and subscribes to the exposed state. The screen owns no selection state of
  its own.
- **`rememberSaveable` must not carry the selection.** Two reasons: (1) leaving the Library
  destination removes the composable from the tree, so a composition-held value is lost on
  destination switch, which contradicts "switching destination does not change the list";
  (2) `rememberSaveable` writes into saved instance state, which the system can restore after it
  has killed the process in the background — that would resurrect a selection the user's process
  had already lost, contradicting "process end clears the list". The same reasoning rules out
  `SavedStateHandle` and any persistence.
- Consequences that follow from the holder choice: rotation and other configuration changes keep
  the selection (the holder is not recreated), switching destination keeps it, a new process starts
  empty, and nothing is ever restored behind the app's back.

### R4 — Slot A and slot B swap with the selection

| State | Slot A (left) | Slot B (right, next to the dots) |
| --- | --- | --- |
| **Empty selection** | Import — bring files into the current virtual directory | New collection — create a folder in the current virtual directory |
| **Non-empty selection** | Export — write the selected nodes out | Delete — remove the selected nodes |

- The two slots are **mutually exclusive per state**: import and export never appear together, and
  neither do new-collection and delete. One position, one meaning per state.
- When the selection becomes empty again — the last node deselected, or the overflow menu's
  "Select none" used — the bar returns to import + new collection.
- Every icon carries a non-null `contentDescription` from resources (`FOTLAB-UIXDES-000003`).
- Icons (Material, first-party; `material-icons-core`, `material-icons-extended` when needed):

  | Slot | Empty selection | Non-empty selection |
  | --- | --- | --- |
  | A | `Icons.Default.SaveAlt` (import, 入盘) | `Icons.Default.IosShare` (export, 出盘) |
  | B | `Icons.Default.CreateNewFolder` (new collection) | `Icons.Default.Delete` (delete) |

- The two slot-A icons were verified on a device and are recorded with their Chinese and English
  names in `FOTLAB-UIXDES-000005` R2: `Upload` / `Download` are **not** used here, they keep the
  network upload / download meaning. This screen follows the standing rule of that item without
  re-deciding it: **导入 / Import = `SaveAlt`, 导出 / Export = `IosShare`.**

### R5 — The three-dot dropdown: selection operations only

Activating the three-dot icon opens a Material3 `DropdownMenu` with exactly three entries. Each
entry is **icon + text** (no brackets, no decorative punctuation in the copy):

| Entry | Icon | Effect |
| --- | --- | --- |
| Select all | `Icons.Default.SelectAll` | Every node of the currently shown virtual directory becomes selected |
| Invert selection | `Icons.Default.FlipToBack` | Selected nodes become unselected and vice versa, within the currently shown directory |
| Select none | `Icons.Default.Deselect` | The list becomes empty, returning the bar to its empty state |

- The three entries are always present, in this order — **select all → invert → deselect all** —
  whatever the current selection is; entries are not hidden, reordered or disabled based on state.
- The three icons are fixed and are recorded with their Chinese and English names in
  `FOTLAB-UIXDES-000005` R3; they are never replaced by `CheckCircle` / `CheckCircleOutline`, which
  stand for a single item's checked state and for "finished / downloaded", not for a bulk operation.
- They operate on the **currently shown virtual directory** — the directory whose children the
  content region is displaying. Nodes outside it are untouched (see Q5 for recursion).
- "Select none" is the only way, other than deselecting every node, to return to the empty state.
- Because the dropdown holds selection operations and the destructive action lives in slot B, the
  dropdown itself contains no destructive entry (`FOTLAB-UIXDES-000002` R4).

### R6 — Middle region

- The Library renders **no text in the title slot** — `TopAppBar`'s `title` is an empty composable.
  Material3 makes `title` a required parameter, so it cannot be dropped; the bar simply shows nothing
  there. The directory name is therefore not surfaced in the bar (`FOTLAB-UIXDES-000002` R1 leaves the
  title content to the module). Whether the directory name should later be shown is open as Q9.
- **Empty selection** — the leading cluster is the browse cluster (drawer / layout toggle / refresh) of
  R1; the middle region stays empty.
- **Non-empty selection** — the selection count is shown in the **leading cluster**, not the title:
  - a single selection shows a **rename pencil** (`Icons.Filled.Edit`, `library_cd_rename`) in the
    leading cluster (the layout-toggle slot is repurposed); the count is implicit (one item);
  - several selections show the bare count as a `Text` (`selectionSize.toString()`, `titleLarge`) in
    that same slot.
  This surfaces the count in the leading cluster instead of the title; the bar stays icon-only except
  for that count text (`FOTLAB-UIXDES-000006` R3).
- The middle region never holds actions; it is display only.

### R7 — Actions operate on virtual nodes, never on physical files directly

- **New collection** — creates one collection node under the currently shown directory
  (`FOTLAB-IMGMGR-000001` R6: one node row plus one relation row). Its display name is the
  localised default (`library_new_collection_name`, "New Folder" / "新文件夹"). No file is created.
- **Import** — opens the platform file picker, and each picked file becomes one file-entry node
  referenced by `uri_storage`, related to the currently shown directory. The physical file is
  **never moved or copied** (`FOTLAB-IMGMGR-000001` R1/R3).
- **Export** — writes the selected nodes out to a location chosen through the platform. A selected
  collection means its contents (see Q6).
- **Delete** — archives the selected nodes instead of dropping them, and never touches a physical
  file. Node rows move to `fs_node_object_recycle`, removed relations to
  `fs_node_relation_recycle`, all stamped with one batch id per operation. Deleting a collection
  removes every relation where it is the parent; a child that still has another parent keeps that
  membership and its own subtree, while a child left with no parent is archived as an orphan and
  the rule is applied to it recursively. The recycle schema and the algorithm are specified in
  `FOTLAB-DATABS-000002` R9–R13. Confirmation is still required before the operation runs
  (`FOTLAB-UIXDES-000002` R4).
- **Collections are selectable** — a collection can be selected (long press) and deleted like any
  other node; its contents are walked by the rule above.
- All four go through the library's lower layer (`LibraryCore`); the screen does not touch the
  database.

### R8 — Copy lives in resources

Every label, content description and the default collection name comes from the single strings file
(`FOTLAB-UIXDES-000003` R2/R4). Keys used by this screen:

- `feature: library` block — `library_new_collection_name`, `library_delete_title`,
  `library_delete_message`, `library_empty_directory` and the content descriptions
  `library_cd_more_options`, `library_cd_new_collection`, `library_cd_delete`,
  `library_cd_layout_mode`, `library_cd_sync`, `library_cd_rename`. (`library_title` is not used:
  the Library renders an empty title slot, `FOTLAB-UIXDES-000004` R6.)
- `common` block — the selection trio and the count: `common_selection_select_all`,
  `common_selection_invert`, `common_selection_select_none`, `common_selection_count` (plural);
  the two slot actions: `common_action_import`, `common_action_export`; the drawer:
  `common_drawer_empty`, `common_drawer_open`, `common_drawer_close`; and the dialog actions
  `common_action_delete`, `common_action_cancel`.

### R9 — Layout toggle (grid / 田字) leads the middle region

A layout-toggle icon sits immediately to the **right of the three-line drawer icon**, before the
middle region (R1). It is always present and never moves.

- **Glyph reflects the current mode.** The bar is icon-only (C4), so the button shows the mode it
  is in: the list glyph (`Icons.Filled.ViewList`) in list mode, and the grid / 田字 glyph
  (`Icons.Filled.GridView`) in any grid mode. Its meaning is also carried by a `contentDescription`
  from resources (`library_cd_layout_mode`), never by a text label in the bar.
- **Tapping cycles through five modes**, in this fixed order, wrapping around to the first:
  1. List — a single-column list showing the node name (and, where known, its type/mime);
  2. Grid 1 column;
  3. Grid 2 columns;
  4. Grid 3 columns;
  5. Grid 4 columns;
  then back to List. The cycle is the only interaction; there is no long-press or menu.
- **List mode is image-free.** The list is a list: rows carry no thumbnail at all — not at the
  row's leading edge, not anywhere else. This is the same behaviour the camera's list mode already
  had, adopted for all three surfaces, and it is what makes a long directory cheap to scroll. Grids
  are where images live.
- **Default = Grid 3 columns.** On first run, or whenever no mode has been stored, the content
  shows as a 3-column grid. This default is deliberately independent of `ListingSelection`:
  "empty selection" in R3/R4 is about node selection, not about how the content is displayed, and
  the two never influence each other. A stored column count outside the supported set also falls
  back to this default, so a preference written by an older build keeps its meaning.
- **The chosen mode is persisted, per surface.** The app remembers the user's last display mode
  across process restarts. The mode is a user preference, stored separately from the `fs_node` data:
  an `androidx.datastore:datastore-preferences` `DataStore` owned by each screen's core
  (`LibraryCore` for the library, `GalleryCore` for the gallery, `CameraCore` for the camera), keyed
  `<screen>_layout_columns`. Three surfaces, three preferences — changing the gallery's layout does
  not relayout the library. This is distinct from R3's rule that `ListingSelection` is never
  persisted — selection is transient process state, the display mode is a durable preference.
- **Scope of effect.** The toggle changes only the **content region** — how the nodes of the
  currently shown directory are laid out. It does not change the selection, the current directory,
  or any top-bar action (slots A/B, overflow, drawer).
- **One model, shared.** The five modes are a single enum `ListingLayout` in the shared
  `filebrowser` package — `List` (column count 0) plus `Columns1`…`Columns4` carrying their column
  count — with a `next()` that maps the order above and a `fromColumns()` that resolves the stored
  integer back to a mode. The camera, library and gallery all cycle this same type, so the order, the
  default and the persistence mapping cannot drift between them (`FOTLAB-STRUCT-000002` R2). Only the
  column count is ever written to storage; `List` is stored as `0`.

### R10 — Refresh: reconcile virtual nodes with real objects

A refresh icon (`⟳`, `Icons.Filled.Refresh`) sits immediately right of the layout toggle (R1). Tapping
it reconciles the virtual tree with the real world, without confirmation and without touching the
selection or the current directory.

- **Missing real objects are recycled.** Every node that is **not a virtual folder** (its
  `type_mime` is not `application/folder`) and that references a physical object via `uri_storage`
  is checked: if the referenced object no longer exists (the `content://` URI is unresolvable — the
  file was deleted, moved, or its permission was revoked), the node is archived into the recycle
  tables exactly like a deletion (`FOTLAB-DATABS-000002` R9–R13). Virtual folders are never checked
  and never removed by refresh: a folder is a pure virtual construct with no real object to lose.
- **Orphans are recycled.** Any node that has no parent relation at all — it appears in
  `fs_node_object` but in no `fs_node_relation` row as a child, and is therefore neither a root
  member nor nested under any collection — is an orphan and is archived into the recycle tables too.
  A collection orphan drags its own subtree with it, by the same recursion as a deletion.
- **One batch id per refresh.** All nodes archived by a single refresh share **one** `recycle_id`
  (a single `batchId`), exactly as all nodes archived by one user delete action share one
  `recycle_id` (`FOTLAB-DATABS-000002` R10/R13). The meaning is identical: a batch id groups the rows
  that left the tree in the same operation, whether that operation was a delete or a refresh.
- **Vacuum.** After archiving, an explicit `VACUUM` is run on the Room database so the space freed
  by the archived rows is reclaimed (`FOTLAB-DATABS-000002` R14). Vacuum runs once per refresh, after
  the archive transaction has committed.
- Refresh is implemented by `LibraryCore.refresh()` over `LibraryRepository`; it reuses the existing
  `deleteNodes` archive path (so missing files and orphans land in the recycle tables under one
  batch id) and then calls `vacuum()`. The screen only fires it; it performs no logic of its own.

### R11 — The refresh icon spins for the length of its sweep, up to a one-minute ceiling

The refresh icon rotates while the reconcile it started is running, and stops when that reconcile
returns. The rotation is the one piece of feedback the action has — the reconcile is silent and
usually finishes in well under a second — so it is what tells the user the press registered.

- **The spin stops on the sweep's completion, not on a timer.** The icon resumes its rest
  orientation as soon as `refresh()` returns. A sweep that takes 200 ms spins for 200 ms.
- **The one-minute ceiling bounds the animation, never the reconcile.** A sweep that has not
  returned after one minute stops the icon, but the sweep itself keeps running to its natural end.
  This is why the ceiling is a separate timer that only clears the icon's state and *not* a
  `withTimeout` wrapped around `refresh()`: cancelling the reconcile at the ceiling would end it
  half-applied, with some nodes archived under the batch id and the rest not, which is exactly the
  incoherent state the single-batch-id rule of R10 exists to prevent. A hung sweep must cost the
  user a stale icon at worst, never a half-archived library.
- **The icon is a re-entrancy guard, so a press during a spin is ignored** rather than queued. The
  reconcile is idempotent — a second run finds nothing left to archive — but stacking one would
  race the first for the same rows and make the icon's stop time meaningless.
- **Rest orientation is upright.** A spin stopped mid-turn eases forward to the next whole turn
  rather than freezing at a random tilt, which would read as a rendering glitch.
- **All listing fun bars share one implementation.** The Library bar, the Gallery bar and the Recycle
  Bin bar each carry this icon and each fire their own `refresh()`; they render the shared
  `filebrowser.ListingSyncIcon` composable (a naming layer over `ui.SpinningSyncIcon`, also used
  directly by the camera), so the ceiling and the early stop cannot drift apart between them. The
  state is per-composable, and since only one bar is ever on screen, each bar owns its own sweep.

## Constraints

- C1 — The skeleton of `FOTLAB-UIXDES-000002` is binding: three-line icon leftmost, three-dot icon
  rightmost, both always present, drawer at 80% of the content region, drawer never covering the
  bottom navigation region.
- C2 — Slots A and B each carry exactly one action per state; import/export and create/delete never
  coexist in the bar.
- C3 — The three-dot dropdown holds exactly the three selection entries of R5, always in that
  order, each icon + text.
- C4 — The top bar is icon-only; only the dropdown and the middle region carry text.
- C5 — `filebrowser.ListingSelection` is process-scoped, starts empty, survives destination switching
  and is never persisted.
- C6 — Each screen's selection instance is owned by that screen's core (`LibraryCore` for the
  library, `GalleryCore` for the gallery) and exposed as observable state; the screen reads it
  through `remember`. `rememberSaveable`, `SavedStateHandle` and any persistence are forbidden for
  this state (R3).
- C7 — Selection holds node identities, not node copies.
- C8 — No action moves, copies or implicitly deletes a physical file; import and export work
  through platform pickers and the virtual tree (`FOTLAB-IMGMGR-000001` R1/R3/R7).
- C9 — First-party APIs only, per `FOTLAB-UIXDES-000001` R1.
- C10 — The layout toggle is a fixed icon immediately right of the drawer icon and left of the
  middle region (R1/R9); it shows the current mode's glyph, cycles the five modes in the fixed
  order of R9 with Grid 3 as the default, and persists the choice to a `DataStore` preference owned
  by the screen's core (`LibraryCore` here). The display mode is independent of
  `ListingSelection` (R3): changing the selection never changes the mode, and changing the
  mode never changes the selection. The mode itself is the shared `filebrowser.ListingLayout`, the
  same type the gallery and camera cycle.
- C11 — The refresh icon is a fixed icon immediately right of the layout toggle and left of the
  middle region (R1/R10); tapping it archives missing real objects and orphans into the recycle
  tables under one batch id reused by `deleteNodes`, then vacuums the database (R10). It is
  icon-only and carries a `contentDescription` from resources (`library_cd_refresh`). Refresh never
  changes the selection or the current directory.
- C12 — The refresh icon's rotation is a bounded busy indicator, not a progress report: it spans
  the sweep it started and is capped at one minute (R11). The cap applies to the animation alone —
  it never cancels or truncates a reconcile, because a half-applied sweep would break R10's
  single-batch-id guarantee. A press while the icon is spinning is ignored, not queued.

## Acceptance Criteria

- AC1 — On a cold start of the app, the Library top bar reads left to right: three-line icon,
  directory name, import icon, add icon, three-dot icon.
- AC2 — Selecting one node changes the bar to: three-line icon, "1 selected", export icon, delete
  icon, three-dot icon; neither import nor add is present.
- AC3 — Deselecting back to zero nodes restores the bar of AC1.
- AC4 — Activating the three-dot icon shows exactly three entries — Select all, Invert selection,
  Select none — in that order, each with an icon and a text label and no other decoration, the
  icons being `SelectAll`, `FlipToBack` and `Deselect`.
- AC5 — "Select all" selects every node of the currently shown directory; "Select none" empties
  the list and restores the empty-state bar; "Invert selection" exchanges the selected and
  unselected nodes of that directory.
- AC6 — Switching to another bottom-navigation destination and returning to Library shows the same
  selection as before the switch.
- AC7 — Fully exiting the app and starting it again shows an empty selection and the empty-state
  bar.
- AC13 — Rotating the device (or any other configuration change) keeps the selection and the state
  of the top bar unchanged.
- AC14 — After the system kills the process in the background and the user returns, the selection is
  **not** restored: the app shows an empty selection and the empty-state bar. No saved-state
  mechanism carries the selection across process death.
- AC8 — Creating a collection adds one node under the currently shown directory whose display name
  equals the localised default name, and no physical file or directory is created.
- AC9 — Importing a picked file creates one file-entry node related to the currently shown
  directory while the file itself stays at its original location.
- AC10 — Deleting a selection asks for confirmation before it runs, then archives the nodes and
  the removed relations under one batch id, and leaves the referenced physical files in place.
- AC15 — Deleting a collection that contains a file which also lives in another collection keeps
  that file in the other collection: only the relation to the deleted parent is archived.
- AC16 — Deleting a collection archives a child that has no other parent, and the same rule is
  applied to that child's own children in the same batch.
- AC17 — On a first run with no stored preference, the Library content shows as a 3-column grid and
  the layout-toggle icon reads as the grid / 田字 glyph.
- AC18 — Tapping the layout-toggle icon cycles the five modes in the order of R9 (list →
  1 → 2 → 3 → 4 → list); the icon glyph updates to reflect the current mode (list glyph in list mode,
  田字 in any grid mode) and the content region relayouts accordingly. In list mode no row requests an
  image at all.
- AC19 — After the user changes the mode, fully exiting the app and starting it again restores the
  last chosen mode (not the Grid 3 default); the preference is stored in a `DataStore` owned by
  `LibraryCore` and is independent of the selection state.
- AC20 — Tapping refresh archives every non-folder node whose `uri_storage` object no longer exists
  into the recycle tables, leaves virtual folders untouched, and does not change the selection or
  the current directory.
- AC21 — Tapping refresh archives every orphan node (no parent relation at all) into the recycle
  tables, dragging its subtree with it for collection orphans.
- AC22 — All nodes archived by one refresh share a single `recycle_id`, identical in meaning to the
  `recycle_id` of one delete action (`FOTLAB-DATABS-000002` R10/R13); after archiving, the database
  is vacuumed.
- AC23 — Tapping refresh rotates the refresh icon, and the icon resumes its rest orientation as
  soon as the reconcile returns — a sweep that completes quickly spins only for its own duration
  (R11).
- AC24 — A sweep still running after one minute stops the icon's rotation while the sweep itself
  continues to completion, archiving its nodes under the single batch id of AC22; the icon never
  keeps rotating past the ceiling (R11/C12).
- AC25 — Pressing refresh again while the icon is spinning starts no second sweep and leaves the
  first one's outcome and the icon's single start/stop unchanged (R11).
- AC11 — Every icon in the top bar and every dropdown entry exposes a non-null content description
  or text resolved from resources.
- AC12 — With the drawer expanded, the bottom navigation region stays visible and interactive, and
  the drawer measures 80% of the content region (`FOTLAB-UIXDES-000002` AC2/AC3/AC9).

## Impacted Modules

- `feature/library/LibraryScreen.kt` — renders the top bar (including the layout-toggle icon of
  R9), the two slots, the dropdown and the drawer; lays the content out through the shared
  `filebrowser.ListingPane`; holds no data logic
- `feature/library/LibraryCore.kt` — the lower layer implementing new-collection, import, export,
  delete and **refresh** over the virtual tree; refresh archives missing real objects and orphans
  through the existing `deleteNodes` path under one batch id and then vacuums the database (R10)
- `feature/library/LibraryCore` — owns this screen's `filebrowser.ListingSelection` instance
  and exposes it as observable state (R3); also owns the current `ListingLayout` as an
  observable state and persists it through `LibraryLayoutPreference` (R9); also implements the four
  node operations
- `filebrowser/ListingLayout.kt` — the shared enum of the five display modes (`List` plus
  `Columns1`…`Columns4`), with `next()` and `fromColumns()`, cycled identically by library, gallery
  and camera
- `filebrowser/ListingSelection.kt` — the shared selection store (`selected: StateFlow<Set<Long>>`,
  `toggle`/`select`/`selectAll`/`invert`/`clear`); each screen's core owns one instance (R2/R3)
- `filebrowser/ListingSyncIcon.kt` — the fun bar's sync button, the naming layer over
  `ui.SpinningSyncIcon` that carries the shared content description (R11)
- `feature/library/LibraryLayoutPreference.kt` — the `androidx.datastore:datastore-preferences`
  `DataStore` holding the persisted mode, owned by `LibraryCore`
- `navigation/library/` — unchanged; the graph still only composes the screen
- `res/values/strings.xml` — new keys in the `feature: library` block: `library_cd_layout_mode`,
  `library_cd_refresh`
- `feature/library/LibraryRepository.kt` — new queries for the refresh (`fileEntryNodes` excluding
  folders, `orphanNodeIds`) and `vacuum()`
- `FOTLAB-UIXDES-000002` — the skeleton this screen implements
- `FOTLAB-IMGMGR-000001` / `FOTLAB-DATABS-000002` — what a node is and how structure is stored

## Open Questions

- Q5 — Do "Select all" and "Invert selection" apply only to the children of the currently shown
  directory, or recursively to the whole subtree beneath it? R5 currently says direct children
  only. **TBD.**
- Q6 — Exporting a selected collection: export its contents flattened, recreate the folder
  structure, or refuse? **TBD.**
- Q7 — Does importing take a persistable URI permission for each picked file, and what happens when
  a permission is later revoked or the file disappears (dangling `uri_storage`)? **TBD.**
- Q8 — New collection naming: if a collection with the default name already exists, is a numeric
  suffix appended, and is the user offered immediate renaming? **TBD.**
- Q9 — Does the middle region show the current directory name (or a breadcrumb for nested
  directories), or stay empty? The current Library implementation shows nothing in the title slot
  (R6) and surfaces the selection count in the leading cluster instead. **TBD.**
- Q10 — Does the layout-toggle glyph follow the current mode (`ViewList` in detail-list mode,
  `GridView` in any grid mode per R9/AC18), or stay the grid / 田字 glyph in every mode?
  **Resolved 2026-12-09: it follows the current mode.** The mapping is one property of the shared
  layout type (`filebrowser.layoutKeyIcon`), applied by library, gallery, camera and the recycle bin,
  so a surface cannot answer differently — the camera had it inverted (grid drew the list glyph)
  while the library drew `GridView` in every mode. Realized in `FOTLAB-UIXDES-000007` R11. The
  second half of this question is still open: the refresh glyph is `Sync`, not `Refresh`
  (R1/R10) — interchangeable for this function per `FOTLAB-UIXDES-000005` R4. **TBD.**

Resolved and retired on 2026-09-08: Q1 (the state holder — a process-scoped object owned by
`LibraryCore`, read by the screen with plain `remember`; now R3 and C6), Q2 (the type keeps its
full `ListSelectionOfLibrary` name — now a clause in R2) and Q4 (collections are selectable and
deletable; their deletion semantics are owned by `FOTLAB-DATABS-000002` R9–R13 — now a clause in
R7). The retired numbers are intentionally not reused.

Resolved and retired on 2026-09-10: Q3 (the invert icon — invert now uses `Icons.Default.FlipToBack`
and "clear selection" became "Select none" with `Icons.Default.Deselect`; the three entries and
their icons are fixed in R5 and recorded with their Chinese and English names in
`FOTLAB-UIXDES-000005` R3). The retired number is intentionally not reused.

## Change History

- 2026-09-08 — Initial draft. Fixed the Library top bar as the `FOTLAB-UIXDES-000002` skeleton plus
  two action slots that swap with the selection: import + new collection when nothing is selected,
  export + delete when something is. Defined `ListSelectionOfLibrary` as a process-scoped list of
  node identities that starts empty on every cold start, survives destination switching untouched
  and dies with the process without ever being persisted. Defined the three-entry overflow menu
  (select all, invert selection, clear selection) with icon + text, the icon-only rule for the bar
  itself, the middle region (directory name vs. selection count), and the rule that all four
  actions work on virtual nodes and never move, copy or implicitly delete a physical file. Left the
  state holder's placement, the identifier name, the invert icon, selection scope, export shape,
  URI permission handling, duplicate naming and breadcrumbs open as Q1–Q9.
- 2026-09-08 — Q2 retired: the type keeps its full name `ListSelectionOfLibrary`. More than one
  feature drives its top bar from its own selection list, so the destination name stays in the
  identifier to prevent collisions; `FOTLAB-STRUCT-000003` forbids brand tokens, not destination
  names, and a future second list (for example `ListSelectionOfRender`) follows the same pattern
  instead of shortening the name. Recorded as a clause in R2.
- 2026-09-08 — Deletion became **recycling**: nothing is dropped and no physical file is ever
  removed. R7 now states that delete archives node rows into `fs_node_object_recycle` and removed
  relations into `fs_node_relation_recycle` under one batch id, that a child with a surviving
  parent keeps its membership while a parentless child is archived as an orphan and recursed into,
  and that collections are selectable — answering Q4, which is retired. Added AC15 (multi-parent
  child survives deleting one of its parents) and AC16 (orphaned subtree archived in one batch).
  The schema and the algorithm live in `FOTLAB-DATABS-000002` R9–R13.
- 2026-09-08 — Q1 retired: the selection is held by a **process-scoped object owned by
  `LibraryCore`** — not by the composition. `LibraryScreen` obtains that holder with plain
  `remember` and subscribes to the state it exposes (`StateFlow` read as Compose `State`); the
  screen holds no selection of its own. `rememberSaveable` is explicitly forbidden for this state:
  a composition-held value dies on destination switch, and saved instance state would resurrect the
  selection after the system killed the process — both contradict R3. The same reasoning rules out
  `SavedStateHandle` and any persistence. Added as clauses in R3 and constraint C6 (later
  constraints renumbered to C7–C9), plus acceptance criteria AC13 (rotation keeps the selection)
  and AC14 (no restoration across process death).
- 2026-09-08 — Added R9, C10 and AC17–AC19: a layout-toggle icon (grid / 田字 glyph) sits
  immediately right of the drawer icon and cycles seven display modes — detail list, and 1–6 column
  grids — wrapping around, defaulting to a 3-column grid. The chosen mode is a durable user
  preference persisted to a `androidx.datastore:datastore-preferences` `DataStore` owned by
  `LibraryCore`, independent of `ListSelectionOfLibrary`. The seven modes are modelled by a new
  sealed `LibraryLayoutMode` with `cycle()`/`fromColumns()`; rendering of the content region follows
  the current mode. Impacted modules and the strings block gained `LibraryLayoutMode`,
  `LibraryLayoutPreference` and `library_cd_layout_mode`.
- 2026-09-08 — Added R10, C11 and AC20–AC22: a refresh icon (`⟳`) sits immediately right of the
  layout toggle. Tapping it archives every non-folder node whose `uri_storage` object no longer
  exists and every orphan node (no parent relation), both through the existing `deleteNodes` archive
  path so they share one `recycle_id` — identical in meaning to a delete action's `recycle_id`
  (`FOTLAB-DATABS-000002` R10/R13) — and then runs an explicit `VACUUM` to reclaim space (R14). The
  library's `LibraryRepository` gained `fileEntryNodes` (excluding folders), `orphanNodeIds` and
  `vacuum()`; `LibraryCore.refresh()` orchestrates them. `library_cd_refresh` joined the strings
  block.
- 2026-09-10 — The top bar icons are now recorded, code / 中文名称 / 英文名称, in `FOTLAB-UIXDES-000005`; R4 here keeps the meaning of the slots, that item owns which glyph fills them. Import and export are confirmed as `Download` (箭头向下入盘) and `Upload` (箭头向上出盘).
- 2026-09-10 — The library drawer became the **native Material3 `ModalNavigationDrawer`** around the module's whole region, replacing the hand-written scrim and sheet, and the screen no longer nests a `Scaffold` inside the shell's: the top bar and the content region are now two sibling regions laid out by the screen itself. The sheet keeps the 80% width (C1) and carries the close (X) button of `FOTLAB-UIXDES-000002` R6 in its own top-left corner, with the new key `library_cd_close_drawer` added to the copy list of R8. The drawer may now cover the top bar — native behaviour — while the bottom navigation region stays outside the module region and untouched.
- 2026-09-10 — Slot A corrected after checking the glyphs on a device: import is `Icons.Default.SaveAlt` (入盘 — the arrow comes from outside into the tray) and export is `Icons.Default.IosShare` (出盘 — the arrow rises out of the box), replacing `Download` / `Upload`, which render as an arrow next to a plain line in this project's icon set and keep the network download / upload meaning (`FOTLAB-UIXDES-000005` R2/R4).
- 2026-09-10 — R5 fixed the three selection entries and their icons: **Select all → `Icons.Default.SelectAll`, Invert selection → `Icons.Default.FlipToBack`, Select none → `Icons.Default.Deselect`**, always in that order. "Clear selection" became **"Deselect all"** (`library_menu_deselect_all`, replacing `library_menu_clear`; the copy key was later renamed to `common_selection_select_none`), and `SwapHoriz` / `Clear` are no longer used for these entries; `CheckCircle` / `CheckCircleOutline` stay reserved for a single item's checked state. Q3 (the invert icon) is retired; AC4/AC5 and the copy list of R8 follow the new wording.
- 2026-09-10 — The interaction around this selection is no longer defined here alone: `FOTLAB-UIXDES-000006` now owns how selection mode is entered (long press), what the top bar shows in it (close (X) at the left, count in the middle), how it is left (close or back) and where the batch actions live. This item keeps what the selection **is** (R2/R3), what the slots mean (R4) and what the overflow menu holds (R5); whether the library adopts an explicit mode flag or keeps deriving it from a non-empty selection is `FOTLAB-UIXDES-000006` Q1.
- 2026-09-11 — Docs aligned with the shipped Library implementation: the title slot renders empty (R6) with the selection count surfaced in the leading cluster and a rename pencil for a single selection (R6); the layout-toggle and refresh icons are shown in browse mode only, hidden in selection mode (R1); refresh uses `Icons.Filled.Sync` / `library_cd_sync` and new collection uses `Icons.Filled.CreateNewFolder`, both recorded in `FOTLAB-UIXDES-000005` R3 (R1/R4). R8 copy keys follow the implementation (`library_cd_sync`, `library_cd_rename`; `library_title` unused). Q9 reworded to the empty-title choice; Q10 added for the per-mode glyph and the `Sync` / `Refresh` refresh glyph.
- 2026-10-05 — Added R11, C12 and AC23–AC25 (human request, same day): the refresh icon now rotates for as long as the reconcile it fires, and an added composable `SweepSyncIcon` carries the animation for both fun bars. The one minute is a **ceiling on the animation only** and is deliberately a separate timer that just clears the spinning flag, *not* a `withTimeout` around `refresh()` — cancelling the reconcile at the ceiling would archive part of the sweep under its batch id and abandon the rest, breaking R10's single-batch-id guarantee, so a hung sweep costs a stale icon at worst and never a half-archived library. Whichever arrives first stops the icon: the sweep returning, or the ceiling. A press during a spin is ignored (the reconcile is idempotent, and stacking one would make the stop time meaningless), and a spin stopped mid-turn eases forward to the next whole turn so the icon never rests at a random tilt. The two bars share the composable so the ceiling and the early stop cannot drift between them; the state is per-composable, and as only one bar is ever on screen each bar owns its own sweep. `onRefresh` became a `suspend` lambda on both fun bars, since the icon now owns the sweep's lifetime.
- 2026-11-26 — R5's third entry is renamed in copy: "Deselect all" becomes "Select none" (中文 不选) and the shared key becomes `common_selection_select_none`. The icon stays `Icons.Default.Deselect` and the order stays select all → invert → select none; only the wording and the key name change.
- 2026-12-09 — R9 rewritten to the settled layout decision (human request): the cycle is **list + 1/2/3/4 columns** — five modes, not seven — and **list mode carries no thumbnail at all**, matching what the camera's list already did and making a long directory cheap to scroll. The mode is now the shared enum `filebrowser.ListingLayout` (`List` = column count 0, `Columns1`…`Columns4`), cycled identically by library, gallery and camera so order, default and storage mapping cannot drift; each surface still owns its own persisted preference (`<screen>_layout_columns`, `LibraryCore` / `GalleryCore` / `CameraCore`), so a 3-column default and an out-of-range fallback keep older stored values meaningful. C10, AC18 and the Impacted Modules list follow; `feature/library/LibraryLayoutMode.kt` is gone (its sealed `DetailList` + `Grid1`…`Grid6` set is replaced by the shared enum), and the screen renders through `filebrowser.ListingPane`.
- 2026-12-09 — R2 rewritten to the shared selection (human request, same migration as the R9 change): the
  type is now `filebrowser.ListingSelection`, not `ListSelectionOfLibrary` in `feature.library`. The
  reason is the same one that produced `filebrowser` at all — the gallery was instantiating the
  library's selection class to hold its own selection, so the definition (not the instance) belongs in
  the shared package. "One instance per screen" is unchanged and now stated explicitly: `LibraryCore`
  and `GalleryCore` each own their own `ListingSelection`, the constructor stays module-internal, and
  the two selections never see each other. G2, R3's holder clause, C5, C6, C10 and the Impacted
  Modules list follow; R11's shared-icon clause is reworded because the icon is now
  `filebrowser.ListingSyncIcon` (all three listing bars, not just two). Earlier entries in this log
  keep the old name on purpose — they record what was decided then.
- 2026-12-09 — Q10's layout half is closed in favour of R9: the layout key's glyph names the mode
  the surface is in, through `filebrowser.layoutKeyIcon`, and all four bars (library, gallery,
  camera, recycle bin) use that one mapping. The camera had the branches swapped — grid mode drew
  `ViewList` — which is what made its key look unresponsive while cycling 1–4 columns. The refresh
  glyph half of Q10 stays open.
