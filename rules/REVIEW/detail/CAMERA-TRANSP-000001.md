# PTP/IP command-channel serialization — every transaction is serialized end to end; interleaving is only possible between transactions, and that is accepted

- ID: CAMERA-TRANSP-000001
- Status: Observation
- Priority: P2
- Created: 2026-12-09
- Owner: —
- Related: `FOTLAB-SURVEY-000003`, `CAMERA-CONNCT-000002`, `CAMERA-OPCODE-000001`, `CAMERA-QUEUED-000004`

## Background & Goal

Triggered by the streaming-listing change in the camera grid (`608f3f9`): the grid now paints on `GetObjectHandles` and issues **one `GetObjectInfo` transaction per handle**, while visible cells additionally issue `GetThumb` transactions. The open questions were:

1. Do those commands leave the client through one serialized path (mutex) or in parallel?
2. Does PTP/IP require the client to serialize?
3. May a command be injected *inside* a data phase, or only between transactions?
4. Does TCP itself allow such an interleaving, and how does our reader treat an unexpected packet?

Static reading only — no code was changed, `pmca/` was not touched. This item records the answer and the decision taken on it.

## Finding

### F1. Two layers of mutex serialize every PTP transaction 📄

- `PtpSession` holds a `Mutex`; `execute()`, `deviceInfo()`, `open()` and `close()` all run inside `mutex.withLock {}`, and the transaction id is allocated **inside** the lock (`PtpSession.kt:85-99`, `:68-83`, `:114-129`, `:164-170`). Consequence: ids are strictly monotonic and always match wire order — no out-of-order tid can be produced locally.
- `IpPtpTransport` holds a second `Mutex`; `transact()` holds it for the **entire** transaction — writing `COMMAND_REQUEST`, writing `START_DATA`/`DATA`, and reading all the way to the matching `COMMAND_RESPONSE` (`IpPtpTransport.kt:177-235`). `open()`/`close()` use the same lock (`:108-130`).

So the client has four concurrent producers — the listing flow, one thumbnail coroutine per visible cell, the download coroutine, and the keepalive `GetDeviceInfo` — and all of them collapse into a single queue. `feature/camera` contains **no** `Semaphore`, `limitedParallelism` or `async`, i.e. nothing bounds or reorders that queue.

### F2. Serialization granularity is one transaction, not one transfer 📄

`DownloadAction.executePtp` loops `GetPartialObject` chunk by chunk, and **each chunk is its own transaction** taking the lock independently (`DownloadAction.kt:57-72`). The lock is therefore released between chunks, and the camera can legitimately observe:

```text
… End Data → Response(chunk n) | COMMAND_REQUEST(thumb) → … → Response | COMMAND_REQUEST(chunk n+1) → …
```

The same holds for the listing: each `GetObjectInfo` is a self-contained transaction, so a thumbnail request slots in between two of them. This is the client's **only** interleaving point, and it sits at a transaction boundary — never inside a data phase.

### F3. The standard requires serialization inside a transaction and defines exactly one in-band interruption 📄 ❔

Per `FOTLAB-SURVEY-000003` (a transcription of PIMA 15740:2000 and PTP/IP, **not** the primary PDF):

- PIMA §9.3 — a transaction is an atomic invocation of one operation; within a session transactions are synchronous and blocking and **only one may run at a time**; structure is `Operation Request → [Data Phase] → Operation Response` (`FOTLAB-SURVEY-000003.md:70-81`).
- PTP/IP — the command/data connection carries operation request, response and data; events use the separate event connection; the data-in sequence is `Start Data → Data×N → End Data → Operation Response` (`:343-435`).
- The only packet defined to appear **during** a running transaction is `Cancel` (type 11, carrying the transaction id): the responder answers `Transaction Cancelled (0x201F)` and drains the remaining data packets (`:433`, `:440`).

❔ Unverified: the exact MUST/SHOULD wording of CIPA DC-X005 on "no other operation request may be received during a data phase" — the survey is a secondary source. The reading above is therefore a conclusion from the transaction model, not a quotation.

### F4. TCP frames by length prefix, so "interleaving" is a protocol-level question 📄

`IpHandshake.readPacket` reads an 8-byte header and then `declared − 8` bytes (`IpHandshake.kt:261-269`), so any byte-aligned packet can be parsed out of a TCP stream. TCP permits an arbitrary write; the protocol decides its meaning. Two writers on one stream would corrupt framing — which is exactly why the event connection has `eventWriteMutex` (`IpPtpTransport.kt:58-65`).

### F5. What our client does with an unexpected packet 📄

| Read path | Unexpected packet | Effect |
| --- | --- | --- |
| `waitForResponse` (no data phase) | not `COMMAND_RESPONSE` → `continue`; mismatched transaction id → `continue` (`IpPtpTransport.kt:238-246`) | the foreign response is **dropped permanently**; its sender would time out |
| `readCommandAckPayload` (data-in) | `START_DATA` skipped; `DATA`/`END_DATA` appended **without checking the transaction id**; `COMMAND_RESPONSE` with mismatched id → `continue`; everything else (`EVENT` 8, `PING` 13, `CANCEL` 11, `COMMAND_REQUEST` 6) dropped by `else -> continue` (`:255-281`) | see F6 |
| `readDataSocket` (Fuji type-11 / 55742) | 8-byte length prefix + payload, then drain the command channel until the matching `COMMAND_RESPONSE`; other packets dropped; `IOException` breaks out with `responseCode = -1` (`:291-334`) | `-1` reaches `checkResponse`, which throws `PtpResponseException` — never mistaken for success |
| event reader | `EVENT` → `MutableSharedFlow`, `PING` → reply `PONG`, `PONG` → complete the waiter, `else -> Unit` (`:346-376`) | 1 s read timeout is the poll interval, not a link failure |

### F6. Residual risks recorded separately from the interleaving verdict 📄

These are not part of the "may we interleave?" answer; they are adjacent findings met while reading the same code.

1. **`DATA`/`END_DATA` payload is not matched against the transaction id.** A stray data phase would be concatenated into the current payload — silent corruption rather than an error. Low probability for browsing operations (small datasets), zero protection on a sloppy device.
2. **`CANCEL` (type 11) is invisible to us, and we can never send one.** Both readers drop it via `else -> continue`, and `PtpContainer.ipCancel()` has **no call site anywhere in the repository** (`PtpContainer.kt:341-347`). A user "cancel transfer" cancels the coroutine only; the camera is never told, and the channel stays occupied until the transaction finishes or the socket times out. Same family as `CAMERA-QUEUED-000004` (service-level-only cancel).
3. **Thumbnail transactions are unbounded and uncached.** Every visible cell launches its own coroutine, there is no concurrency cap and no repository-level thumbnail cache (bitmaps live in a `remember(handle)`), so scrolling enqueues tens of `GetThumb` transactions that compete with the streaming listing for the same lock — the practical cause of long-lived skeleton cells.
4. **`ping()` correctly bypasses the session lock** (`PtpSession.kt:101-112`, `IpPtpTransport.kt:144-175`): it travels on the event connection and is the only packet that can reach the device while a long transfer owns the command channel. This is *not* command-channel interleaving and needs no change.

## Impact / Conflict

**Decision (user, 2026-12-09):** interleaving between transactions, with every transaction complete, is acceptable — no architecture change is requested for serialization.

Consequences worth keeping on record:

- Serialization is a property of the design, not an accident: the session lock plus the transport lock mean a future "high-priority command" feature must be built as **transaction-boundary scheduling** (a priority queue in front of `PtpSession.execute`) or over the event connection. Writing into an open data phase is not an option.
- Mid-data-phase injection would additionally break a single-reader responder (the `pmca/` server loop cannot read a packet while streaming — recorded in `pmca/agents/review/LIFECYCLE-STATE-AUDIT.md` A2). Noted for context only; out of scope here.
- No conflict with existing rules. Complements `CAMERA-CONNCT-000002` F4 (transport-level shared state), `CAMERA-OPCODE-000001` (bearer affinity per opcode) and `FOTLAB-SURVEY-000003` (protocol reference).

## Recommendation

- **Accept as-is for serialization** — no change to the mutex layering.
- Optional, independent follow-ups, smallest first:
  1. Match `DATA`/`END_DATA` against the transaction id and discard mismatches.
  2. Either wire `ipCancel()` into the transfer-cancel path or delete the unused builder, so the client's cancel story is explicit rather than accidental.
  3. Cap concurrent thumbnail transactions (`Semaphore`) and add a repository-level thumbnail cache — the largest remaining UX win after the streaming listing.
  4. ❔ Real-device probe: on an ILCE body, send a `COMMAND_REQUEST` between two `GetPartialObject` transactions and observe whether it is ignored, queued or treated as a protocol error. Unverified until measured.

## Change History

- 2026-12-09 — Created. Records the command-channel serialization investigation that followed the streaming-listing change (`608f3f9`): two-layer mutex serialization, transaction-granularity interleaving, the PTP/IP transaction model behind it, our readers' handling of unexpected packets, and the decision to accept transaction-boundary interleaving. Four adjacent findings kept as follow-ups (data-phase id matching, `ipCancel` unused, unbounded thumbnail transactions, real-device probe).
- 2026-12-09 — Follow-up on the probe (F6.4). Two questions were settled with better evidence: `ping()` bypassing the session lock is required rather than merely convenient (the lock guards the command channel's transaction sequence, and CIPA DC-X005 §2.3.13 obliges the responder to answer a probe immediately *including during a transfer*), and the probe's transport is legal on either TCP connection (`pmca/agents/design/ptp-ip-server.md` §2.3 whitelists PROBE on both). The host-level static blacklist turned out to have no protocol basis at all — it was our own invention, introduced in `acfa3d5` with an unmeasured premise ("older firmwares close the connection on an unknown packet type"). User decision: not allowed. The static set was removed; the "silent" verdict is now scoped to the link and reset in `open()`, so every new link probes again. See also `CAMERA-CONNCT-000002` F4, now resolved.
- 2026-12-09 — Recommendation item 1 implemented (F6.1). `readCommandAckPayload` now extracts the transaction id from `START_DATA`/`DATA`/`END_DATA` via the previously unused `PtpContainer.ipDataTransactionId` and drops any packet whose id is not the one this transaction opened, so a foreign data phase can no longer be concatenated into the object bytes. Payloads shorter than the 4-byte id are dropped instead of read past. The other two readers needed no change: `waitForResponse` discards data packets wholesale (no concatenation, no corruption) and `readDataSocket` takes object bytes from the separate socket while only matching the response id on the command channel.
- 2026-12-09 — Link-failure ownership moved into the session. Until now business code could tear the link down: `CameraCore.runFileOperation` and `objectsStream` caught `CameraLinkException` and called `reportLinkFailure`, so a single failing file operation (one thumbnail, one listing read) closed the connection and started a reconnect — including in the timeout case the transport had deliberately declined to judge (`IpPtpTransport.kt:220-228` says so in a comment; the blanket catch above it made the distinction moot). Decision (user): business code must never tear a link down, and the link is managed together with the session. Implementation: `PtpSession` now owns the verdict — an idempotent `declareLinkDead`, one `onLinkDead` observer registered in `connectPtp`, the transport's `onLinkBroken` hook reporting into the session instead of straight to `CameraCore`, `execute` failing fast once the session is dead so no command is appended to a stream that can no longer be re-aligned, and the two business call sites reduced to plain facades. `deviceInfo()` — the keepalive's PTP-level probe — is the one entry point that reports without declaring, so the three-failure budget in `LinkLifecycle.probeSession` still governs. Strictness on timeout is unchanged and intentional: PTP/IP frames carry no sync marker, so a packet abandoned half-read cannot be resynchronised; what changed is who decides, not whether.
- 2026-12-09 — Retry-budget exhaustion is now a distinct fact, not a re-worded generic failure. Question asked of the previous round ("does the UI already distinguish a spent retry budget?") answered no on three surfaces at once: `withBusyRetry` / `withBusyRetryCancellable` / `retryOnceOrError` threw the last raw refusal, so "busy on the first ask" and "busy on the third ask" were the same exception with the same text; the status line printed a bare "Transfer failed"; the queue row printed a bare "Failed". Implementation: `PtpResponseException` carries `attempts` (1 = never retried) with `retries` / `retryExhausted` derived, and every busy loop stamps the spent budget onto the answer it ultimately throws via `afterAttempts`. New `CameraFailureText` renders two forms from the same facts — full (`Gave up after N retries: 0x…`) for the notification and dialogs, compact (`retried N× · 0x2019 DeviceBusy`) for the single-line status row — and both the notification and the status row go through it, so no surface invents its own wording. Two defects were fixed on the way: `CameraActionContext.execute` dropped a `TransientBusy` result entirely when it arrived on the last opcode candidate, so a standard-then-vendor double busy surfaced as `IllegalStateException("…no attempt was made")` — the exact collapse this change set out to remove; and the same fabricated placeholder could appear for a single-candidate operation. Still merged, deliberately and with reasons: the queue row keeps only the state word `failed` because `CameraQueueItem` has no reason column (a schema change, not a wording change), and the in-screen error dialog still shows the raw exception message — which now carries the attempt count.
- 2026-12-09 — "Already connected" on the first tap: connect establishment had no session-level recovery and leaked what it opened. Symptom (reported, real device): a freshly scanned camera card, first tap, error reading that a connection/session already exists; repeated taps eventually connect. Investigation: the connect path has **no retry of its own** — one tap is one `CameraCore.connect` → one `PtpSession.open` (INIT, event INIT, GetDeviceInfo, OpenSession). The retry machinery that exists covers other phases only: per-transaction busy (`0x2019`/`0x2013`, 2 retries at 400/800 ms), the keepalive probe budget (3 failures), and the post-disconnect reconnect loop (5 attempts, 1→16 s backoff) — none of them runs during a user-initiated connect. Verified in code: (a) `PtpSession.open` treated any non-OK OpenSession response as terminal, so `0x201E SessionAlreadyOpen` went straight to the UI as the connect error; (b) `checkResponse` dropped the response parameters, discarding the existing SessionID that `0x201E` carries; (c) `connectPtp` had no `try/catch`, so a failure **after** the handshake (GetDeviceInfo timeout, OpenSession refusal, routine construction) left the command and event sockets open and the responder's session unreleased — the next tap then meets the same single connection slot still occupied, which is the "tap until it works" behaviour. Recovery ladder now implemented in `PtpSession.openSessionLocked`: on `0x201E` send CloseSession, wait 300 ms, ask OpenSession again; on plain `0x2019` DeviceBusy just wait and ask again (no session exists to close, and CloseSession there would only earn `0x2003`); bounded at 3 attempts, after which the refusal goes out unchanged with its code and parameters. Conformance note: both operations in the ladder are standard PIMA ones issued at transaction boundaries, and PTP/IP mandates no client retry cadence or budget — the 300 ms pause and the 3-attempt bound are ours by choice, not an invention over the wire. Failed establishment now closes what it opened (`connectPtp`, `connectHttpSony`, `connectDlnaContentDirectory`). Reference for the ladder: `FOTLAB-SURVEY-000004` §"Session recovery ladder" records a shipping client doing CloseSession + 300 ms + retry on `0x2019`/`0x201E`. ❔ Unverified on hardware: the exact refusal the ILCE body returns for the *first* tap (0x201E vs INIT_FAIL reason) was not captured in a log; the fix makes either case recoverable, but the initial trigger still needs a real-device capture to be explained rather than contained.
- 2026-12-09 — Response codes are no longer collapsed. The client used to know exactly one thing about a refusal — its hex value, printed in an exception message — and every caller re-derived meaning from it: the retry paths hard-coded `DEVICE_BUSY || STORE_NOT_AVAILABLE`, the fallback paths hard-coded `OPERATION_NOT_SUPPORTED || PARAMETER_NOT_SUPPORTED`, the transfer queue turned *every* `PtpResponseException` into one terminal `FAILED` with no reason, and both opcode ladders ended by fabricating `0x2002 GeneralError` when no attempt had produced an answer. New `model/PtpResponses.kt` holds the PIMA 15740 table (symbol, standard meaning, `PtpResponseKind`, retryability) plus a vendor-code fallback that says it is a vendor code instead of guessing. `PtpResponseException` now names the code in its message and exposes `response`/`responseName`/`retryable`. The retry and fallback predicates read the kind, the transfer queue separates retryable refusals (row stays unfinished, batch stops) from permanent ones (row stamped failed) and publishes the reason to the notification, and both fabricated `GeneralError`s are gone — the real refusal or an explicit "no attempt was made" goes out instead. `0x2000`–`0x2020` are now all present in `PtpStd.Response`. Deliberate "a refusal means the object is not there" fallbacks (`objectName`, storage enumeration, per-handle info during a streamed listing) were left alone: they collapse by design at a point where the caller only asks for existence, not for a diagnosis.