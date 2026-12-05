# Queue list loses scroll position and expanded cards on long-press selection — `collectAsState` keys on a freshly built Flow instance

- ID: CAMERA-QUEUED-000002
- Status: Implemented
- Priority: P2
- Created: 2026-12-05
- Owner: —
- Related: `rules/REVIEW/detail/CAMERA-QUEUED-000001.md` (the queue view is the user-facing management layer this finding belongs to); `rules/REVIEW/detail/ACTION-KOTLIN-000003.md` (Compose state / lifecycle observations)

## Background & Goal

The queue tab (`app/src/main/kotlin/io/github/fotlab/fotlab/feature/camera/CameraScreen.kt`, `CameraViewMode.QUEUE`) renders one card per batch, each card expandable into its individual files. A long press on a file or a card enters the multi-selection; the fun bar then offers cancel / retry / delete / pause / resume on that selection.

The user reported that long-pressing an individual file **inside** an expanded batch makes the list "refresh": the card collapses and the viewport returns to the top, so the user has to find the item again before continuing the selection. The goal of this review was to identify the mechanism precisely and fix it without changing the layout, the selection model, or the queue semantics.

## Finding

### F1. The batches Flow is a different object on every call

`app/src/main/kotlin/io/github/fotlab/fotlab/feature/camera/CameraQueueRepository.kt` originally defined the query as an expression-bodied function:

```kotlin
fun observeBatches(): Flow<List<CameraQueueBatch>> =
    dao().observeAll().map { rows -> /* group by timestamp_batchadd, sort desc */ }
```

`map` is a cold Flow operator that returns a **new Flow instance on each invocation**. The call chain `CameraScreen` → `CameraCore.queueBatches()` (`CameraCore.kt:524-525`) → `CameraQueueManager.observeBatches()` (`CameraQueueManager.kt:56`) → `CameraQueueRepository.observeBatches()` preserved no instance identity.

### F2. `collectAsState` treats a new Flow instance as a new subscription

`app/src/main/kotlin/io/github/fotlab/fotlab/feature/camera/CameraScreen.kt:183` collects it as:

```kotlin
val queueBatches by CameraCore.queueBatches().collectAsState(initial = emptyList())
```

`collectAsState` remembers both its `State` and its collection coroutine with the Flow instance as the key. When the key changes, the state is reconstructed from `initial` — here `emptyList()` — before the new collector receives the first Room emission. The stale state is observable for one composition frame.

### F3. The empty frame unmounts the `LazyColumn`, destroying its state

`app/src/main/kotlin/io/github/fotlab/fotlab/feature/camera/CameraQueueList.kt:68-79` returns early when the list is empty:

```kotlin
if (batches.isEmpty()) {
    Text(/* queue empty */)
    return
}
LazyColumn(/* no explicit state parameter */) { ... }
```

So the transient `emptyList()` removes the `LazyColumn` from the composition entirely, discarding its remembered scroll state. Each batch card also holds `var expanded by remember(batch.batchAdd) { mutableStateOf(false) }` (`CameraQueueList.kt:107`), so all expansions collapse at the same time. When Room re-emits the real rows the next frame, a fresh `LazyColumn` is inserted at scroll offset zero with every card folded. That is exactly the "find the item again" symptom.

### F4. The adjacent explanations were checked and excluded

- `queueSelection` lives at `CameraScreen.kt:177` as a `remember`ed `Set<Long>`; `selectionActive` is derived from `isNotEmpty()` at `CameraScreen.kt:475` and `:971`. Neither is part of the `when (viewMode)` branch condition at `CameraScreen.kt:941`, so entering selection mode does not swap the screen subtree.
- The fun bar has a fixed 64.dp height (`app/src/main/kotlin/io/github/fotlab/fotlab/feature/camera/CameraChrome.kt:60-61`, `:119-129`) and only swaps its buttons; there is no `AnimatedVisibility` or top bar in `CameraScreen` that could resize the list.
- `items(batches, key = { batch.batchAdd })` (`CameraQueueList.kt:80`) uses the stable text timestamp key; the item keys themselves are not the problem.
- No `LaunchedEffect` in `CameraScreen` depends on selection state and none issues `scrollToItem` / `animateScrollToItem`.
- `CameraCore.prepare()` runs once from `MainApplication` and creates one `CameraQueueManager` / `CameraQueueRepository`, so there is no ViewModel or repository recreation involved.

The trigger chain is therefore: long press → `queueSelection` changes → `CameraScreen` recomposes → `CameraCore.queueBatches()` builds a new `.map` Flow → `collectAsState` resets to `emptyList()` → `CameraQueueList` early return → `LazyColumn` and card expansions unmount → Room re-emits and a fresh, top-scrolled list mounts.

## Impact / Conflict

- **Observable behaviour**: a selection gesture destroys the user's place in the list. The effect grows with list length and with the number of expanded batches; on a long queue the user must scroll and re-expand before the next tap.
- **No data loss and no wrong transfer**: the batch rows, their grouping key and the fun-bar actions are unaffected; only UI state is lost.
- **Not an architecture rollback**: the fix keeps the existing UI structure, selection model and data layer; it only makes an existing Flow identity stable.
- **Same latent pattern elsewhere**: `CameraQueueRepository.observeAll()` and the recycle-bin batch Flow (`app/src/main/kotlin/io/github/fotlab/fotlab/feature/library/LibraryScreenRecycle.kt:438`) also build a fresh `.map` Flow per call. They are not on this crash path, but any `collectAsState` caller of such a function carries the same reset risk.

## Recommendation

1. **Give the Flow a stable identity at its source.** Done: `CameraQueueRepository` now builds the grouped Flow once as `private val batchesFlow` and `observeBatches()` returns that same instance. The grouping and descending timestamp sort are unchanged. Because `CameraQueueManager` and its repository are created once by `CameraCore.prepare()`, the cached instance lives as long as the process.
2. **Do not "fix" this with `remember { CameraCore.queueBatches() }` in the composable.** That would freeze the pre-`prepare()` `emptyFlow()` if the screen ever composes before `CameraCore.prepare()`, and it would hide the duty of the data layer. Source-level stability is the correct owner.
3. **Keep the list mounted across transient empty data (optional follow-up).** Rendering the empty message as an `item` inside `LazyColumn` instead of returning early (`CameraQueueList.kt:68-75`) would preserve scroll and expansion even if some future change emits an empty list. Not done here: the root cause is fixed and this would alter the empty-state layout.
4. **Audit future `collectAsState(initial = …)` callers** whose Flow comes from a function returning a freshly built operator chain. A quick check is to call the producer twice and compare instance identity; a cached Flow, a `StateFlow` or a `remember`ed producer at a stable owner are the valid shapes.
5. **Verification boundary**: reviewed statically only, in line with the repository's no-local-build rule. The change was checked with a source diff and a repository-wide grep of `observeBatches()` callers; cloud CI remains the build gate. A JVM unit test for Flow identity is impractical because the repository needs a Room database; an instrumented test would be the place to add one if this finding resurfaces.

## Change History

- 2026-12-05 — Created and implemented. Recorded that a long press on a queue item rebuilt the batches Flow through `CameraQueueRepository.observeBatches()`, that `collectAsState` keyed on that instance reset the list to empty for one frame, and that the early return in `CameraQueueList` unmounted the `LazyColumn` and all expanded cards. Fixed by caching a single `batchesFlow` in the repository; committed with the message "fix(camera): keep queue batches flow stable during selection". No layout, selection or queue-semantics change. No local build was run; cloud CI is the build gate.
