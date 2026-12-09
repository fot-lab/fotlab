# Camera module state-machine architecture audit — god singleton, dual-track connection state, device-mirror state in the UI layer

- ID: CAMERA-CONNCT-000002
- Status: Observation
- Priority: P1
- Created: 2026-12-07
- Owner: —
- Related: `CAMERA-CONNCT-000001`, `CAMERA-QUEUED-000001`, `CAMERA-QUEUED-000004`, `ACTION-ROLLBK-000001`

## Background & Goal

A state-design audit of the first-party camera feature (`app/src/main/kotlin/io/github/fotlab/fotlab/feature/camera/**`, static reading only, no compile) was triggered by a benchmark question: *how do mainstream file servers (SMB clients, MTP/PTP implementations) model connection, session and transfer state, and is our state machine as clean, extensible and lifecycle-complete as those references?*

Scope of the audit: connection lifecycle (`CameraCore`, `ConnectionPlan`, `LinkLifecycle`, transports), file listing/navigation/transfer flows, queue machine, UI state ownership, and every piece of implicitly shared mutable state. **Optimization of the main program is explicitly deferred by the user (2026-12-07) — this item records findings only; active optimization work is restricted to `pmca/`.**

## Finding

### F1. CameraCore is a god singleton with a three-field "current connection" composite

`CameraCore.kt` holds ~15 mutable fields (9 `@Volatile`, 1 `AtomicBoolean`, 1 process-lifetime `CoroutineScope`). "The current connection" is expressed by the trio `active: ActiveConnection?` + `activeToken: Any?` + `linkFailureHandled: AtomicBoolean`, whose consistency is maintained by temporal convention instead of a single locked transition. Known window (self-documented at `CameraCore.kt:283-286`): `activeToken = attemptToken` and `active = connection` are two separate writes; a link-broken signal arriving between them is dropped (`active == null`), and a dead link that "succeeded" is only discovered later by keepalive. Every new lifecycle path (e.g. USB hot-plug at `:172`) must manually update all three fields correctly.

### F2. Connection state is published on two independent tracks

`CameraConnectionState` (Idle/Connecting/Connected/Failed) and `CameraRetryState` (Idle/Retrying/Exhausted) are independent sealed classes emitted separately. The cross product contains semantically ambiguous pairs — e.g. `state=Idle` + `retryState=Exhausted` — and consumers (USB detach path at `LinkLifecycle`/`CameraCore:175-176`) depend on write ordering between the two flows. The queue page in `CameraScreen` re-interprets the pair with its own `if (connected)`.

### F3. Device-mirror state lives in the UI layer, hand-synchronized

`CameraScreen.kt` (1410 lines) owns ~20 `remember { mutableStateOf }` cells including the device mirror: `storages`, `path: List<CameraFolder>` (navigation stack), `objects`, `selection`, `filter`, `busy`. Synchronization with device truth is via four copies of the same `runCatching { reload… }` template (`:231-238`, `:734-741`, `:758-764`, `:779-786`). `reloadObjects` can be triggered concurrently by the event stream and by user actions — UI-layer writes are not serialized, so reload results overwrite each other and clear `selection` twice. Entering a folder pushes the path stack *before* the async reload (`:814-822`, `:839-847`); on reload failure the breadcrumb stays in the child while the list still shows the parent.

### F4. Implicit shared state outside the singleton

- `IpPtpTransport.probeUnsupportedHosts` — a process-lifetime static set (`IpPtpTransport.kt:102`); hosts marked probe-unsupported never retry across sessions, network changes or firmware updates.
- `PtpTransport.onLinkBroken` — a *mutable callback field* on the interface (`PtpTransport.kt:37`); each of the three transports re-implements the "null it then invoke" idempotency dance in `markLinkBroken()`.
- `SonyHttpTransport.capabilities`, `SonyHttpSession.opened`, `DlnaContentDirectoryTransport.resolvedRootId/sortCriteria` — per-transport bare/volatile vars.
- `CameraCore.lastSeenDevice` — never cleared on disconnect, no time validity; `retry()` keys off it.
- `_lastEvent` StateFlow never resets across connections — after reconnect, UI can observe the previous device's last event.
- `CameraRoutine._progress` — a progress StateFlow with **zero observers** (dead state duplicated against `CameraFileRepository._progress`); upload mid-progress writes only go to the dead flow, so the UI sees uploads jump 0%→100%.
- Queue rows encode state as magic strings mixed with millisecond timestamps in one text column (`CameraQueueModels.kt:83-95`); success detection is `stamp.all { it.isDigit() }` (`:57`). See `CAMERA-QUEUED-000004`.

### F5. Known lifecycle races (narrow but real)

- Reconnect's `isStillConnected()/isStillIdle()` checks run after the backoff delay (`LinkLifecycle.kt:288-290`); between check and user-`connect` cancellation there is a window where the reconnect's internal `disconnect` tears down a user-initiated connection being established.
- `findDuplicates` check and `enqueue` are not atomic (TOCTOU) in the duplicate-overwrite dialog flow.
- `_events` SharedFlow has no replay and `emit` runs via `scope.launch` — event ordering is not guaranteed and screen-absent UI silently drops events.

## Impact / Conflict

Benchmark result (mtp-rs `docs/architecture.md`, Microsoft *Inside MTP Responder*, smbj-style SMB clients):

| Reference pattern | Ours |
| --- | --- |
| Explicit three-level states (SMB: Connection→Session→Tree; MTP responder: Transport→Router→Dispatcher→Handler) | Implicit: transport/session/action layers exist but lifecycle state is not modeled — it is a 3-field composite on a singleton (F1/F2) |
| Storage as a first-class object; newtype `StorageId`/`ObjectHandle` prevents ID mix-ups | Bare `UInt` ids passed through action methods |
| Stream-based transfer with explicit mid-stream cancel that drains the pipe and keeps the session healthy | Cancel kills the service job; half-written file discarded; no resume offset (F4 / `CAMERA-QUEUED-000004`) |
| Backend seam (`MtpBackend` trait, mock backend for tests) | `TransportKind` branching spread across `TransportConnector` |
| Single source of truth / reducer-style state | 3-field composite + 20 UI `remember` cells + static sets (F1–F4) |

Consequences: every new lifecycle path must re-learn the field-update choreography; ambiguous state pairs leak into UI logic; transfer cancellation/resume semantics cannot be expressed in the current type-less queue column; the static probe-host set survives configuration changes that should invalidate it.

## Recommendation

Recorded as the target architecture for a *future, separately-approved* main-program refactor (do **not** execute under this item; main-program optimization is deferred per user decision 2026-12-07):

1. **Merge the dual track**: one `CameraLinkPhase` (Offline→Connecting→Online→Recovering(attempt)→Failed(reason)) as the single published connection state; `active/token/handled` collapse into one transition executed under one lock (fixes F1/F2 and the connect-window race F5).
2. **Hoist the device mirror** into a `CameraBrowserStore` (state + pure reducer + effects): `storages/path/objects/selection/filter` become reducer output; reload requests are serialized by construction; path-push and list-load become one atomic transition (fixes F3).
3. **Pure-function decoupling**: reducers are `(State, Action) -> (State, Effects)`; side effects only originate from returned effects. All cross-module variables become declared state — no shared bare `var`.
4. **Probe state becomes first-class**: `probeUnsupportedHosts` → per-device `ProbeState` with TTL, reset on network/config change (fixes F4).
5. **Immutable callbacks**: `onLinkBroken` moves to constructor-injected, final listener (fixes F4).
6. Transfer-side upgrades are tracked separately in `CAMERA-QUEUED-000004`.

## Change History

- 2026-12-07: Initial version. Static audit of the camera feature state design (no compile, no device), benchmarked against mtp-rs / Microsoft MTP Responder / SMB client state models. Five finding groups (F1–F5) and a six-point target architecture recorded. Main-program optimization explicitly deferred by user decision on 2026-12-07; pmca is the active optimization target.
- 2026-12-09: F4's `probeUnsupportedHosts` bullet is resolved as a small targeted fix rather than via the deferred refactor. The process-lifetime static set was removed entirely (user decision: the host-level blacklist was our own invention, not a protocol requirement); the probe verdict is now scoped to the link that saw the silence and is reset in `open()`, so every new link probes again. Rationale recorded in `CAMERA-TRANSP-000001`: CIPA DC-X005 §2.3.13 obliges the responder to answer a probe immediately, including mid-transfer, so a silence is a statement about the moment, not about the device. Recommendation item 4 narrows to "no probe state outlives the link".
