# Camera transfer queue state is untyped — magic-string rows, a dead progress flow, and cancel/resume granularity gaps

- ID: CAMERA-QUEUED-000004
- Status: Observation
- Priority: P2
- Created: 2026-12-07
- Owner: —
- Related: `CAMERA-QUEUED-000001`, `CAMERA-QUEUED-000003`, `CAMERA-CONNCT-000002`

## Background & Goal

Companion finding to `CAMERA-CONNCT-000002` (state-machine audit of the camera feature): the transfer/queue side was benchmarked against mtp-rs stream-based download semantics (explicit mid-stream cancel, resume windows, progress as first-class stream items). Scope is transfer state typing, progress plumbing and cancel/resume granularity in `CameraQueueManager` / `CameraTransferService` / `CameraFileRepository` / `CameraRoutine`. Main-program optimization is deferred (user decision 2026-12-07); this item records findings only.

## Finding

1. **Queue row state is not a type.** `CameraQueueStates` constants (`PAUSED/CANCELED/FAILED`) and millisecond finish timestamps share one text column `itemFinish`; "successful" is detected by `stamp.all { it.isDigit() }` (`CameraQueueModels.kt:57,83-95`). Adding any new state word means adding a magic string, and every consumer re-parses the column to reconstruct state.
2. **Dead progress flow.** `CameraRoutine._progress` (`CameraRoutine.kt:35`) has zero observers; it duplicates `CameraFileRepository._progress` (`CameraFileRepository.kt:41-42`). Upload mid-chunk progress is written only to the dead flow (`CameraRoutine.kt:117-124`), so the UI sees uploads jump 0%→100% (`CameraFileRepository.kt:213-225` writes start and COMPLETED only).
3. **Subscription rebuild can lose progress frames.** The repository (and its flow) is recreated per connection; the UI re-subscribes on `LaunchedEffect(connection is CameraConnectionState.Connected)` — a *Boolean* key (`CameraScreen.kt:444-452`). The subscription is rebuilt after the state flips, so the first progress frames of a transfer that starts immediately can be dropped.
4. **Cancel granularity is service-level only.** `ACTION_CANCEL` cancels the running service job (`CameraTransferService.kt:219-236`); a per-file cancel cannot be expressed. Half-written sinks are discarded (`sink.discard()`); no byte offset is persisted, so there is no resume — a restart retransfers from zero (known gap also in `CAMERA-QUEUED-000001`).
5. **Restart stomps in-flight work.** `onStartCommand` cancels `transferJob` and reruns `runQueue` — a duplicate start restarts the current item from scratch.
6. **TOCTOU on duplicates.** `findDuplicates` check and `enqueue` are not atomic; two enqueue paths can interleave.

## Impact / Conflict

Against the mtp-rs reference: transfer state is a first-class machine (`Queued→Running(bytes)→Completed/Failed/Cancelled`), progress is a stream of typed items, cancel is explicit per transfer and *drains* the transport so the session stays healthy, and resume windows persist offsets. Our design cannot express any of these without first making queue state a real type — the text column forces stringly-typed extension and the split progress flows make "exactly one progress truth" impossible.

## Recommendation

For the deferred main-program refactor (do not execute now):

1. Type the queue row: dedicated state column (enum-backed) + separate `finishedAt` timestamp + persisted `resumeOffsetBytes` (Room migration required).
2. Delete `CameraRoutine._progress`; make `CameraFileRepository` (or the future store) the single progress source with replay so late subscribers get the current frame.
3. Per-item cancellation token instead of service-job cancel; duplicate `onStartCommand` becomes idempotent enqueue, not a restart.
4. Persist the last received byte offset per chunk on failure; resume from offset via `GetPartialObject` on retry.

## Change History

- 2026-12-07: Initial version. Static audit only; benchmarked against mtp-rs stream/cancel semantics. Findings 1–6 recorded with a four-point recommendation; execution deferred with `CAMERA-CONNCT-000002`.
