# Retry re-transfers already-successful queue items — open question on whether the action should be failed-only

- ID: CAMERA-QUEUED-000003
- Status: Review
- Priority: P2
- Created: 2026-12-05
- Owner: —
- Related: `rules/REVIEW/detail/CAMERA-QUEUED-000001.md` (the original review recommended a retry action for failed items); `rules/DESIGN/detail/FOTLAB-DATABS-000004.md` (R9 defines retry as resume plus runner start)

## Background & Goal

The queue's fun bar offers a **retry** icon for the current multi-selection, labelled
"Run the selected transfers again" (`app/src/main/res/values/strings.xml:360`). The user asked
whether an item that the database already records as **successful** — a decimal millisecond
finish timestamp, shown as "Done" in the list — would be transferred again when retried.

This document records the traced answer and the resulting product question. **No code was
changed for this item.** The reasonableness of the behaviour is deliberately left open for
discussion.

## Finding

### F1. Retry is implemented as "resume + start the runner"

`app/src/main/kotlin/io/github/fotlab/fotlab/feature/camera/CameraScreen.kt:344-352` takes the
selected ids and calls `CameraCore.retryQueueItems(ids)`. In
`app/src/main/kotlin/io/github/fotlab/fotlab/feature/camera/CameraCore.kt:564-570` that call
does exactly two things:

```kotlin
queueManager().resume(ids)
if (isConnected()) CameraTransferService.start(context)
```

`CameraQueueManager.resume()` (`CameraQueueManager.kt:163-165`) delegates to
`CameraQueueRepository.clearFinished(ids)` (`CameraQueueRepository.kt:142-146`), whose SQL is
`app/src/main/kotlin/io/github/fotlab/fotlab/feature/camera/CameraFileQueueDao.kt:123-127`:

```sql
UPDATE camera_file_queue SET timestamp_itemfinish = NULL WHERE queue_id IN (:queueIds)
```

There is no status predicate: a numeric success timestamp, `failed`, `paused` and `canceled`
are all overwritten with `NULL` by the same statement.

### F2. A cleared success row necessarily enters the pending set

`CameraFileQueueDao.kt:43-47` selects work with only one condition:

```sql
SELECT * FROM camera_file_queue WHERE timestamp_itemfinish IS NULL ...
```

`CameraTransferService.kt:95-105` takes that set and executes every row in it; the download
branch at `CameraTransferService.kt:150-152` calls `CameraCore.download(...)` and then stamps a
**new** success timestamp. Therefore a successful row that is retried is transferred again,
from byte 0 (`PtpFileOperations.kt`, `offset = 0L`). It reuses the same `queue_id` and batch
key, so no new queue row appears; the UI simply shows it as Queued and then Done again.

### F3. Nothing in the UI restricts which states may be retried

- `CameraQueueList.kt:193-200` attaches `onLongClick` unconditionally to every item row, so
  a Done row can be selected.
- `CameraChrome.kt:183-188` renders the retry button with no `enabled` argument; it appears
  whenever a selection exists.
- `CameraQueueItem.stateLabel()` (`CameraQueueList.kt:229-236`) and `isFinished` /
  `stopState` (`model/CameraQueueModels.kt:48-52`) distinguish Done from Failed for display,
  but no code consults that distinction in the retry path.

### F4. Retry does not re-run the picker or duplicate check

The stored `uriCamera` / `uriPhone` are used directly. `CameraCore.findQueueDuplicates` is only
called on the picker-enqueue path (`CameraScreen.kt:226-241`), never on retry. Consequences of
a Done-row retry:

- SAF destination: `CameraFileRepository.kt:321-342` lists existing names and appends
  `(1)`, `(2)`, … — the old file stays, a second physical file is written.
- MediaStore destination: no explicit same-name dedupe in `CameraFileRepository.kt:277-295`.
- Pre-Q `File` destination: same path is opened and truncated, so the earlier file is
  silently replaced (`CameraFileRepository.kt:298-311`).
- `CameraCore.addToLibraryRoot()` (`CameraCore.kt:469-475`) dedupes by URI, so a new URI from
  the retry can create a second library node.

### F5. The written intent is broader than the original review advice

`rules/DESIGN/detail/FOTLAB-DATABS-000004.md:165` states plainly: "**retry** | as resume, and
the runner is started when a camera is connected" — no failed-only rule. The status-word
comment in `CameraQueueManager.kt:157-162` describes the typical use ("resuming a batch that a
dead link had failed") but does not enforce it. In contrast,
`rules/REVIEW/detail/CAMERA-QUEUED-000001.md:194-198` recommended "a retry action for failed
items"; that restriction was not carried into the implementation. `CAMERA-QUEUED-000001.md:218-220`
records the delivered action simply as "retry" over a selection.

### F6. No test covers this behaviour

The only JVM test in the feature is `app/src/test/kotlin/io/github/fotlab/fotlab/feature/camera/CameraQueueTimeLabelTest.kt`
(timestamp formatting). No instrumented case exercises `clearFinished`, `pending()`, the
fun-bar retry handler or a Done-row retry. The conclusion above is from static tracing.

## Impact / Conflict

- **User-facing**: a user trying to retry a failed item can accidentally include a successful
  neighbour in the same multi-selection and silently produce a second copy of an already
  downloaded file.
- **Data-facing**: one queue row, but potentially two files and two library nodes; on old API
  levels the original file is overwritten instead. No queue-row duplication occurs.
- **Cross-camera transfer is a legitimate counter-argument**: `CameraCore.kt:558-563` documents
  retry as "how a batch built on one camera carries over to another (file looked up by name,
  handles are device-local)". A failed-only rule would remove that use case unless a separate
  "run again elsewhere" action is added.
- **Conflict with a prior review, not with a rule**: `CAMERA-QUEUED-000001` asked for failed-only
  retry; `FOTLAB-DATABS-000004` defines the broader semantics. Both IDs are linked above rather
  than silently overriding either.
- **Not an architecture rollback**: the current implementation is intact; this item only asks
  whether the semantics are the right ones.

## Open Question

Should the retry button mean **"re-run whatever the user selected"** (current behaviour), or
**"re-run only transfers that did not succeed"**?

| Option | Effect | Trade-off |
| --- | --- | --- |
| **A. Keep current semantics** | Any selected row, including Done, is re-executed. | Preserves the cross-camera "run again" workflow; risks silent duplicate files and library nodes. The button label "Run the selected transfers again" arguably already warns, but the UI never says a copy will be created. |
| **B. Filter at the UI handler** | Drop Done rows from the selection passed to `CameraCore.retryQueueItems`, or disable the button when the selection contains no `failed`/`paused`/`canceled` row. | Smallest change; leaves `resume` and its other callers untouched. Needs a clear message explaining why a selected Done row was skipped. |
| **C. Filter in the DAO** | Add a state predicate to `clearFinished`, e.g. only `failed`/`paused`/`canceled`. | Enforces the rule centrally, but changes the meaning of `resume` too, and `resume` is also used by the overflow menu — must be weighed before choosing. |
| **D. Split the actions** | Keep retry as failed-only and add an explicit "download again" / "run on another camera" action for successful rows. | Clearest intent and preserves the cross-camera case; largest UI and copy change, needs new strings in all locales. |

A decision is needed from the product owner. Until then the behaviour stays as implemented and
no code should be changed on the basis of this document.

## Recommendation

1. **Record the decision here, in the Open Question table**, before changing code; append it to
   Change History with the rationale.
2. If option **B** is chosen, filter in `CameraScreen.retrySelectedQueueItems()` using
   `itemFinish` / `stopState`, so the existing `resume` semantics remain available to the
   overflow menu. Add a test that a Done row alone leaves the button ineffective.
3. If option **C** is chosen, split `clearFinished` from a new failed-only variant rather than
   changing the existing one, so `resumeQueueItems` and `retryQueueItems` keep distinct contracts.
4. If option **A** is kept, update the copy/documentation to say a second copy may be created,
   and decide explicitly what to do about SAF `(1)` suffixes and the extra library node.
5. Whichever option is chosen, add an instrumented test around `clearFinished` / `pending()` and
   the Done-row case; the current feature has no coverage of this path.

## Change History

- 2026-12-05 — Created as an open question after tracing the fun-bar retry path. Recorded that
  retry clears `timestamp_itemfinish` for every selected id without a state predicate, that a
  cleared success row is therefore re-executed by the transfer service, that Done rows can be
  selected and the button stays enabled, and that the retry bypasses the picker's duplicate
  check and can create a second file and library node. Linked the broader `FOTLAB-DATABS-000004`
  R9 definition against the earlier failed-only advice in `CAMERA-QUEUED-000001`. No code changed;
  the reasonableness of the behaviour is left open for discussion.
