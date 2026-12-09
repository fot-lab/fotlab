package io.github.fotlab.pmca.iptp.command;

import java.io.IOException;
import java.io.InputStream;

import io.github.fotlab.pmca.dcim.DcimProvider;
import io.github.fotlab.pmca.dcim.PtpObjectCatalog;
import io.github.fotlab.pmca.dcim.DcimEntry;
import io.github.fotlab.pmca.iptp.command.opcodes.PtpStd;
import io.github.fotlab.pmca.iptp.command.transfer.DataPhaseSender;
import io.github.fotlab.pmca.iptp.command.transfer.ObjectInfoBuilder;
import io.github.fotlab.pmca.iptp.command.transfer.PacketWriter;
import io.github.fotlab.pmca.server.ServerLog;
import io.github.fotlab.pmca.state.BridgeEvent;
import io.github.fotlab.pmca.thumbnail.ThumbnailFacts;
import io.github.fotlab.pmca.thumbnail.ThumbnailProvider;
import io.github.fotlab.pmca.thumbnail.ThumbnailResult;
import io.github.fotlab.pmca.state.BridgeState;
import io.github.fotlab.pmca.state.StateStore;

/**
 * Dispatches one COMMAND_REQUEST packet to the right opcode handler and
 * writes the appropriate response + optional data phase.
 *
 * <p>Each call to {@link #handle} processes exactly one transaction. The
 * caller (PtpTransaction loop) reads the next packet after this method
 * returns.
 *
 * <p>Thread safety: one PtpCommandHandler per PTP/IP connection — not shared
 * between clients.
 */
public class PtpCommandHandler {

    private final DcimProvider provider;
    private final PtpObjectCatalog catalog;
    private final PacketWriter writer;
    private final ServerLog log;
    /** Thumbnail extraction for GetThumb (0x100A) — own package, no avindex. */
    private final ThumbnailProvider thumbs;
    /** Single source of truth — session/transaction phases live HERE, not in fields. */
    private final StateStore store;
    /**
     * PTP/IP Connection Number assigned to THIS TCP command channel during the
     * Init handshake (PTP/IP §1.6.2). Used to answer OpenSession correctly:
     * same-Connection-Number retry → SESSION_ALREADY_OPEN (idempotent);
     * different-Connection-Number while a session is held → DEVICE_BUSY (§1.6.3).
     */
    private final int connectionNumber;

    /**
     * We re-scan DCIM on every OpenSession — cheap on Sony PMCA devices
     * (filesystem is the camera's own SD card, small enough to re-list).
     * Also re-scan on any OpenSession (idempotent).
     */
    private boolean scanOnOpen = true;

    public PtpCommandHandler(int connectionNumber, DcimProvider provider, PtpObjectCatalog catalog, PacketWriter writer) {
        this(connectionNumber, provider, catalog, writer, null);
    }

    public PtpCommandHandler(int connectionNumber, DcimProvider provider, PtpObjectCatalog catalog, PacketWriter writer, ServerLog log) {
        this(connectionNumber, provider, catalog, writer, log, StateStore.getInstance());
    }

    public PtpCommandHandler(int connectionNumber, DcimProvider provider, PtpObjectCatalog catalog, PacketWriter writer,
                             ServerLog log, StateStore store) {
        this.connectionNumber = connectionNumber;
        this.provider = provider;
        this.catalog = catalog;
        this.writer = writer;
        this.log = log;
        this.store = store;
        this.thumbs = new ThumbnailProvider(log);
    }

    private void lInfo(String msg)  { if (log != null) log.info("PTP", msg); }
    private void lWarn(String msg)  { if (log != null) log.warn("PTP", msg); }
    private void lError(String msg) { if (log != null) log.error("PTP", msg); }
    private void lDebug(String msg) { if (log != null) log.debug("PTP", msg); }

    // ========================================================================
    // Main dispatch
    // ========================================================================

    /** 当前正在流式传输的 DataPhaseSender — 被 CANCEL 包中断。*/
    private volatile DataPhaseSender activeDataSender = null;
    /** 当前流式传输对应的 TransactionID — 收到 CANCEL 时用来判定是否命中。*/
    private volatile int activeTid = -1;
    /** 本连接成功打开的 sessionId（若持有）— 连接意外断开时用于释放全局会话槽。 */
    private volatile int ownedSessionId = 0;
    /**
     * CANCEL 先于 worker 到达时暂存的事务号（单槽即可：PTP 一个会话同一时刻只有
     * 一个事务在途）。{@link #handle} 见到该 tid 会直接用 TRANSACTION_CANCELLED
     * 收尾，而不是把命令真的执行一遍。
     */
    private volatile int pendingCancelTid = -1;

    /**
     * Handles one decoded command. Returns the transaction status; caller
     * loops on return to process the next command.
     *
     * @param opcode             16-bit opcode from the command packet
     * @param transactionId      UINT32 echoed back verbatim in the response
     * @param params             decoded UINT32 parameter array (0–5 elements)
     * @param dataPhaseInfo      DataPhaseInfo UINT32 from the COMMAND_REQUEST
     *                           header (CIPA DC-X005 §2.3.6)
     */
    public void handle(int opcode, int transactionId, long[] params, int dataPhaseInfo) {
        // §2.7.1.3 — 该事务在开始前就被 CANCEL 了：不要再执行它。
        if (transactionId == pendingCancelTid) {
            pendingCancelTid = -1;
            lInfo("tid=" + transactionId + " cancelled before execution — TRANSACTION_CANCELLED");
            writeResponse(PtpStd.TRANSACTION_CANCELLED, transactionId);
            return;
        }

        // 规范 §2.3.6 只定义了 1（无数据阶段 / data-in）和 2（data-out）两个取值。
        // 其它值属于报文格式错误：不要猜测语义，回答 GENERAL_ERROR。
        if (dataPhaseInfo != PtpStd.DATA_PHASE_IN_OR_NONE
                && dataPhaseInfo != PtpStd.DATA_PHASE_OUT) {
            lWarn("opcode 0x" + Integer.toHexString(opcode) + " tid=" + transactionId
                    + " has undefined DataPhaseInfo 0x" + Integer.toHexString(dataPhaseInfo));
            writeResponse(PtpStd.GENERAL_ERROR, transactionId);
            return;
        }

        // 规范 §2.3.6：DataPhaseInfo=2 表示 client→server data phase (data out)。
        // pmca 不支持任何写入类 opcode (SendObject/SendObjectInfo 等)。
        // 客户端如果宣称要给我们发 data phase，直接在 command 阶段拒绝，
        // 不等整个 data phase 发完才发现没 handler（剩下的 data 包由连接层丢弃）。
        if (dataPhaseInfo == PtpStd.DATA_PHASE_OUT) {
            lWarn("opcode 0x" + Integer.toHexString(opcode) +
                    " declared a data-out phase, not supported");
            writeResponse(PtpStd.OPERATION_NOT_SUPPORTED, transactionId);
            return;
        }

        // Some opcodes are allowed without an open session (OpenSession itself).
        switch (opcode) {
            case PtpStd.OPEN_SESSION:     handleOpenSession(transactionId, params); break;
            case PtpStd.CLOSE_SESSION:    handleCloseSession(transactionId, params); break;
            case PtpStd.GET_DEVICE_INFO:  handleGetDeviceInfo(transactionId); break;
            default:
                // Session gating by state snapshot — the handler keeps NO
                // session flag of its own (audit A2 companion / R3).
                if (store.snapshot().ptpSession() != BridgeState.PtpSessionPhase.OPEN) {
                    writeResponse(PtpStd.SESSION_NOT_OPEN, transactionId);
                    return;
                }
                handleOp(opcode, transactionId, params);
        }
    }

    /**
     * Called by PtpIpServer when a CANCEL packet (type=0x0000000B) arrives — on
     * the command/data channel or on the event channel (§2.3.12).
     *
     * <p>CIPA DC-X005 §2.7.1 — the Cancel packet carries the TransactionID it
     * targets, so only THAT transaction may be aborted. Three cases:
     * <ul>
     *   <li>it names the transaction that is streaming right now → abort the
     *       data phase, the caller answers TRANSACTION_CANCELLED;</li>
     *   <li>it names a transaction still waiting in the worker queue → record
     *       it, and {@link #handle} answers TRANSACTION_CANCELLED without
     *       executing it (§2.7.1.3 "取消当前事务");</li>
     *   <li>it names anything else (already finished) → ignore, exactly as the
     *       standard's "如果取消的是当前的事务" qualifier implies.</li>
     * </ul>
     *
     * @param transactionId the TransactionID carried by the CANCEL packet, or
     *                      a negative value when the packet had no payload
     */
    public void cancelCurrentTransaction(int transactionId) {
        DataPhaseSender sender = activeDataSender;
        if (sender != null && activeTid == transactionId) {
            lInfo("CANCEL for tid=" + transactionId + " — aborting active data phase");
            sender.cancel();
            return;
        }
        if (transactionId < 0) {
            lWarn("CANCEL without a TransactionID — ignored (the standard requires one)");
            return;
        }
        pendingCancelTid = transactionId;
        lInfo("CANCEL for tid=" + transactionId + " recorded (no matching data phase in flight)");
    }

    // ========================================================================
    // Transaction slot — reducer-visible, replaces the old bare volatile pair
    // ========================================================================

    /**
     * Claims the single streaming-transaction slot via the state machine.
     * Returns false when another transaction is active — caller answers
     * DEVICE_BUSY (PIMA 15740).
     */
    private boolean beginTransaction(int tid) {
        BridgeState after = store.dispatch(BridgeEvent.txnBegin(tid));
        return after.activeTid() == tid;
    }

    /** Releases the transaction slot; also clears the volatile CANCEL hooks. */
    private void endTransaction(int tid) {
        store.dispatch(BridgeEvent.txnEnd(tid));
        activeDataSender = null;
        activeTid = -1;
    }

    /**
     * Called by {@link io.github.fotlab.pmca.iptp.PtpIpServer} when THIS
     * connection ends. A camera that drops TCP without CloseSession must not
     * leave the global session slot OPEN — otherwise reconnects would starve
     * on SESSION_ALREADY_OPEN forever. Only the owner releases it, confirmed
     * by BOTH sessionId AND Connection Number (§1.6.2 — Connection Number is
     * the PTP/IP ownership axis).
     */
    public void releaseSessionIfOwner() {
        int owned = ownedSessionId;
        if (owned == 0) return;
        ownedSessionId = 0;
        BridgeState snap = store.snapshot();
        if (snap.ptpSession() == BridgeState.PtpSessionPhase.OPEN
                && snap.sessionId() == owned
                && snap.sessionConnectionNumber() == connectionNumber) {
            lInfo("connection #" + connectionNumber + " ended — releasing session "
                    + Integer.toHexString(owned));
            store.dispatch(BridgeEvent.of(BridgeEvent.Kind.PTP_SESSION_CLOSED));
        }
    }

    /** Dispatch table — one method per opcode we implement. */
    private void handleOp(int opcode, int tid, long[] params) {
        switch (opcode) {
            case PtpStd.GET_STORAGE_IDS:    handleGetStorageIds(tid, params); break;
            case PtpStd.GET_STORAGE_INFO:   handleGetStorageInfo(tid, params); break;
            case PtpStd.GET_NUM_OBJECTS:    handleGetNumObjects(tid, params); break;
            case PtpStd.GET_OBJECT_HANDLES: handleGetObjectHandles(tid, params); break;
            case PtpStd.GET_OBJECT_INFO:    handleGetObjectInfo(tid, params); break;
            case PtpStd.GET_THUMB:          handleGetThumb(tid, params); break;
            case PtpStd.GET_OBJECT:         handleGetObject(tid, params); break;
            case PtpStd.GET_PARTIAL_OBJECT: handleGetPartialObject(tid, params); break;
            default:
                // Everything else → OPERATION_NOT_SUPPORTED, including ALL vendor
                // opcodes (Sony 0x92xx, Canon 0x91xx, Nikon 0x90xx, Fuji 0xD2xx)
                lWarn("unsupported opcode 0x" + Integer.toHexString(opcode) +
                        " (vendor? bit15=" + ((opcode & 0x8000) != 0) + ")");
                writeResponse(PtpStd.OPERATION_NOT_SUPPORTED, tid);
        }
    }

    // ========================================================================
    // SESSION OPCODES
    // ========================================================================

    private void handleOpenSession(int tid, long[] params) {
        BridgeState current = store.snapshot();
        if (current.ptpSession() == BridgeState.PtpSessionPhase.OPEN) {
            // §1.6.2 — one TCP command channel = one Connection Number =
            // one session. We have two distinct cases (standard §1.6.3):
            //   1. SAME Connection Number → SESSION_ALREADY_OPEN (PIMA 15740 §10.5.2)
            //      The initiator re-issued OpenSession on the same link after
            //      a timeout / crash / retry — idempotent, we keep the existing
            //      session state and answer "already open".
            //   2. DIFFERENT Connection Number → DEVICE_BUSY
            //      A new TCP command channel arrived while we already hold a
            //      session on another link. The standard explicitly allows the
            //      responder to refuse with Device_Busy when it caps concurrent
            //      sessions (§1.6.3 "responder device may limit its supported
            //      concurrent PTP sessions"). The initiator should release the
            //      PTP connection and retry later.
            if (current.sessionConnectionNumber() == connectionNumber) {
                lWarn("OpenSession on same connection #" + connectionNumber
                        + " — sessionId=" + Integer.toHexString(current.sessionId())
                        + " already open, answering SESSION_ALREADY_OPEN (idempotent)");
            } else {
                lWarn("OpenSession on connection #" + connectionNumber
                        + " while sessionId=" + Integer.toHexString(current.sessionId())
                        + " is held by connection #" + current.sessionConnectionNumber()
                        + " — answering DEVICE_BUSY");
            }
            writeResponse(
                    current.sessionConnectionNumber() == connectionNumber
                            ? PtpStd.SESSION_ALREADY_OPEN
                            : PtpStd.DEVICE_BUSY,
                    tid);
            return;
        }
        int hint = (params.length > 0) ? (int) params[0] : 0;
        // PIMA 15740 §10.5.2 — the SessionID the initiator passed IS the session
        // id; the responder adopts it. Only a caller that sent 0 (which the
        // standard forbids) gets a locally allocated id as a last resort.
        int sessionId = hint != 0 ? hint : (int) (System.currentTimeMillis() & 0x7FFFFFFFL);
        pendingCancelTid = -1;
        BridgeState after = store.dispatch(BridgeEvent.sessionOpened(sessionId, connectionNumber));
        if (after.ptpSession() != BridgeState.PtpSessionPhase.OPEN) {
            lError("OpenSession rejected by state machine (phase="
                    + after.ptp() + ", svc=" + after.service() + ")");
            writeResponse(PtpStd.GENERAL_ERROR, tid);
            return;
        }
        ownedSessionId = sessionId;
        if (scanOnOpen && provider.isAvailable()) {
            long t0 = System.currentTimeMillis();
            try {
                catalog.build();
                lInfo("OpenSession conn#" + connectionNumber + " sessionId=" + sessionId
                        + " catalog built in " + (System.currentTimeMillis() - t0) +
                        "ms, " + catalog.size() + " entries");
            } catch (Throwable t) {
                lError("OpenSession catalog build failed: " + t.getMessage());
            }
        } else {
            lInfo("OpenSession conn#" + connectionNumber + " sessionId=" + sessionId +
                    " (DCIM available=" + provider.isAvailable() + ")");
        }
        // PIMA 15740 §10.5.2 — the OpenSession RESPONSE carries no parameters:
        // the session id is the one the initiator sent, not a value we hand back.
        writeResponse(PtpStd.OK, tid);
    }

    private void handleCloseSession(int tid, long[] params) {
        BridgeState current = store.snapshot();
        if (current.ptpSession() != BridgeState.PtpSessionPhase.OPEN) {
            writeResponse(PtpStd.SESSION_NOT_OPEN, tid);
            return;
        }
        // A different connection (one that never successfully opened a session)
        // should not close ours — from its perspective the session is not open.
        if (current.sessionConnectionNumber() != connectionNumber) {
            lWarn("CloseSession on connection #" + connectionNumber
                    + " that does not own the open session (owned by conn#"
                    + current.sessionConnectionNumber() + ") — SESSION_NOT_OPEN");
            writeResponse(PtpStd.SESSION_NOT_OPEN, tid);
            return;
        }
        lInfo("CloseSession conn#" + connectionNumber
                + " sessionId=" + Integer.toHexString(current.sessionId()));
        ownedSessionId = 0;
        store.dispatch(BridgeEvent.of(BridgeEvent.Kind.PTP_SESSION_CLOSED));
        writeResponse(PtpStd.OK, tid);
    }

    // ========================================================================
    // GET_DEVICE_INFO — data phase, small in-memory payload (pre-session 允许)
    // ========================================================================

    private void handleGetDeviceInfo(int tid) {
        // GetDeviceInfo 在 OpenSession 之前就允许调用 (CIPA DC-X005 §2.3.4).
        byte[] payload = ObjectInfoBuilder.buildDeviceInfo();
        sendInMemoryAndRespond(payload, tid, PtpStd.OK);
    }

    // ========================================================================
    // GET_STORAGE_IDS — data phase, very small
    // ========================================================================

    private void handleGetStorageIds(int tid, long[] params) {
        byte[] payload = new byte[8];
        java.nio.ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putInt(0, 1).putInt(4, 0x00010001);
        sendInMemoryAndRespond(payload, tid, PtpStd.OK);
    }

    // ========================================================================
    // GET_STORAGE_INFO — data phase, variable length (34-byte fixed part + 2 strings)
    // ========================================================================

    private void handleGetStorageInfo(int tid, long[] params) {
        if (params.length < 1) {
            writeResponse(PtpStd.PARAMETER_NOT_SUPPORTED, tid);
            return;
        }
        long storageId = params[0];
        if (storageId != 0x00010001L) {
            writeResponse(PtpStd.INVALID_STORAGE_ID, tid);
            return;
        }
        byte[] payload = ObjectInfoBuilder.buildStorageInfo(
                storageId, provider.getTotalCapacity(), provider.getFreeCapacity());
        sendInMemoryAndRespond(payload, tid, PtpStd.OK);
    }

    // ========================================================================
    // GET_NUM_OBJECTS — NO data phase: the count is a response parameter
    // ========================================================================

    private void handleGetNumObjects(int tid, long[] params) {
        if (params.length < 3) {
            writeResponse(PtpStd.PARAMETER_NOT_SUPPORTED, tid);
            return;
        }
        long storageId = params[0];
        long formatCode = params[1];
        long parentHandle = params[2];
        if (storageId != 0x00010001L) {
            writeResponse(PtpStd.INVALID_STORAGE_ID, tid);
            return;
        }
        java.util.List<Integer> handles = catalog.getHandlesFor(parentHandle, (int) formatCode);
        // PIMA 15740 §10.5.6 — GetNumObjects answers with ONE response parameter
        // (the object count). It has no data phase; sending the count as a dataset
        // leaves a client that reads response parameters with NumObjects = 0.
        writeResponse(PtpStd.OK, tid, handles.size());
    }

    // ========================================================================
    // GET_OBJECT_HANDLES — data phase, variable length
    // ========================================================================

    /**
     * GetObjectHandles — simple inline path.
     *
     * User constraint: 400KB peak RAM is acceptable (≈ 100K handles). 99.9%
     * of real-world camera DCIMs are under 10K handles (40KB). Single-pass
     * inline is simpler, less CPU, faster.
     *
     * Threshold: handles ≤ 80K (≈ 320KB payload) → inline. Larger → fallback
     * streaming to 64KB chunks (rare, but keeps us safe on weird devices).
     */
    private static final int HANDLES_INLINE_THRESHOLD = 80000;

    private void handleGetObjectHandles(int tid, long[] params) {
        if (params.length < 3) {
            writeResponse(PtpStd.PARAMETER_NOT_SUPPORTED, tid);
            return;
        }
        long storageId = params[0];
        long formatCode = params[1];
        long parentHandle = params[2];
        if (storageId != 0x00010001L) {
            writeResponse(PtpStd.INVALID_STORAGE_ID, tid);
            return;
        }

        java.util.List<Integer> handles = catalog.getHandlesFor(parentHandle, (int) formatCode);
        int payloadLen = 4 + handles.size() * 4;

        lInfo("GetObjectHandles parent=0x" + Long.toHexString(parentHandle) +
                " format=0x" + Integer.toHexString((int) formatCode) +
                " → " + handles.size() + " handles (" + payloadLen + " bytes)" +
                (handles.size() > HANDLES_INLINE_THRESHOLD ? " [streaming fallback]" : ""));

        try {
            if (handles.size() <= HANDLES_INLINE_THRESHOLD) {
                byte[] payload = ObjectInfoBuilder.buildObjectHandlesList(handles);
                sendInMemoryAndRespond(payload, tid, PtpStd.OK);
            } else {
                // Fallback: streaming 64KB chunks — only triggers on > 80K handles
                streamObjectHandlesList(handles, tid, payloadLen);
            }
        } catch (IOException ioe) {
            lError("GetObjectHandles stream failed: " + ioe.getMessage());
            writeResponse(PtpStd.GENERAL_ERROR, tid);
        }
    }

    /**
     * Streaming fallback — only when handles > 80K. Encodes each handle into
     * 64KB chunk buffers directly, no intermediate List allocation. Peak
     * RAM = one chunk. Called very rarely.
     */
    private void streamObjectHandlesList(java.util.List<Integer> handles, int tid, int totalBytes)
            throws IOException {
        writer.writeStartData(tid, totalBytes);

        final int chunkSize = DataPhaseSender.DEFAULT_CHUNK_SIZE;
        byte[] chunk = new byte[chunkSize];
        int chunkLen = 0;
        int n = handles.size();

        // The dataset opens with its UINT32 element count (PIMA 15740
        // ObjectHandleArray), so the first chunk always carries those 4 bytes.
        chunk[chunkLen++] = (byte) (n & 0xFF);
        chunk[chunkLen++] = (byte) ((n >> 8) & 0xFF);
        chunk[chunkLen++] = (byte) ((n >> 16) & 0xFF);
        chunk[chunkLen++] = (byte) ((n >> 24) & 0xFF);

        for (int i = 0; i < n; i++) {
            if (chunkLen + 4 > chunkSize) {      // flush BEFORE the chunk overflows
                writer.writeDataChunk(tid, chunk, chunkLen);
                chunkLen = 0;
            }
            int handle = handles.get(i);
            chunk[chunkLen++] = (byte) (handle & 0xFF);
            chunk[chunkLen++] = (byte) ((handle >> 8) & 0xFF);
            chunk[chunkLen++] = (byte) ((handle >> 16) & 0xFF);
            chunk[chunkLen++] = (byte) ((handle >> 24) & 0xFF);
        }
        // At least the 4 count bytes are still buffered, so END_DATA is never empty.
        writer.writeEndData(tid, chunk, chunkLen);
    }

    // ========================================================================
    // GET_OBJECT_INFO — data phase, variable length (52-byte fixed part + 4 strings)
    // ========================================================================

    private void handleGetObjectInfo(int tid, long[] params) {
        if (params.length < 1) {
            writeResponse(PtpStd.PARAMETER_NOT_SUPPORTED, tid);
            return;
        }
        int handle = (int) params[0];
        // 0x00000000 is not a valid ObjectHandle (PIMA 15740): the storage root is
        // addressed through ParentObjectHandle, never as an object of its own.
        DcimEntry e = (handle == 0) ? null : catalog.getEntry(handle);
        if (e == null) {
            writeResponse(PtpStd.INVALID_OBJECT_HANDLE, tid);
            return;
        }
        // Probe this one object only; GetObjectHandles stays probe-free so listing
        // a folder costs nothing. The facts come from the same candidate ladder
        // GetThumb uses, so the advertised size always matches the payload.
        ThumbnailFacts facts = null;
        if (!e.isDirectory()) {
            DcimEntry.FileEntry fe = (DcimEntry.FileEntry) e;
            facts = thumbs.facts(fe.path, fe.name, fe.mimeType);
        }
        byte[] payload = ObjectInfoBuilder.buildObjectInfo(
                0x00010001L, catalog.parentHandleOf(handle), facts, e);
        sendInMemoryAndRespond(payload, tid, PtpStd.OK);
    }

    // ========================================================================
    // GET_THUMB — data phase, small in-memory payload, never re-encoded
    // ========================================================================

    /**
     * PIMA 15740 §10.5.8 — GetThumb takes exactly ONE parameter (ObjectHandle)
     * and returns a JPEG dataset. There is no size request, so nothing is
     * resized: the file's own embedded thumbnail goes out verbatim.
     *
     * <p>Every "no thumbnail" outcome — other format, ARW without a usable
     * embedded JPEG, JPEG without an Exif 1st IFD — is answered with {@code
     * OPERATION_NOT_SUPPORTED (0x2005)}, never with an empty data phase and never
     * with a placeholder: a placeholder would be cached by the client as a real
     * thumbnail.
     */
    private void handleGetThumb(int tid, long[] params) {
        if (params.length < 1) {
            writeResponse(PtpStd.PARAMETER_NOT_SUPPORTED, tid);
            return;
        }
        int handle = (int) params[0];
        DcimEntry e = (handle == 0) ? null : catalog.getEntry(handle);
        if (e == null || e.isDirectory()) {
            lWarn("GetThumb handle=" + handle + (e == null ? " not in catalog" : " is a directory"));
            writeResponse(PtpStd.INVALID_OBJECT_HANDLE, tid);
            return;
        }

        DcimEntry.FileEntry fe = (DcimEntry.FileEntry) e;
        ThumbnailResult r = thumbs.getThumbnail(fe.path, fe.name, fe.mimeType);
        if (!r.isOk()) {
            // ThumbnailProvider已按原因打过日志（格式不合规/无内嵌缩略图/读失败）。
            writeResponse(PtpStd.OPERATION_NOT_SUPPORTED, tid);
            return;
        }

        lDebug("GetThumb '" + fe.name + "' " + r.size() + "B " + r.detail
                + (r.dimsFromSof ? " " + r.width + "x" + r.height : " (no SOF)"));
        sendInMemoryAndRespond(r.jpeg, tid, PtpStd.OK);
    }

    // ========================================================================
    // GET_OBJECT — data phase, STREAMING (GetObject, the core)
    // ========================================================================

    private void handleGetObject(int tid, long[] params) {
        if (params.length < 1) {
            writeResponse(PtpStd.PARAMETER_NOT_SUPPORTED, tid);
            return;
        }
        int handle = (int) params[0];
        DcimEntry e = catalog.getEntry(handle);
        if (e == null) {
            lWarn("GetObject handle=" + handle + " not found in catalog");
            writeResponse(PtpStd.INVALID_OBJECT_HANDLE, tid);
            return;
        }
        if (e.isDirectory()) {
            writeResponse(PtpStd.INVALID_OBJECT_HANDLE, tid); // can't stream a directory
            return;
        }

        // Single-transaction gate — a second concurrent stream gets DEVICE_BUSY.
        if (!beginTransaction(tid)) {
            lWarn("GetObject refused — transaction already active tid=" + store.snapshot().activeTid());
            writeResponse(PtpStd.DEVICE_BUSY, tid);
            return;
        }

        InputStream fileStream;
        long totalSize;
        try {
            fileStream = provider.openFileStream(e.path);
            totalSize = ((DcimEntry.FileEntry) e).size;
        } catch (IOException ioe) {
            endTransaction(tid);
            lError("GetObject open failed: " + e.path + " — " + ioe.getMessage());
            writeResponse(PtpStd.STORE_NOT_AVAILABLE, tid);
            return;
        }

        lInfo("GetObject '" + e.name + "' " + totalSize + " bytes");
        long t0 = System.currentTimeMillis();

        // Data-phase send, with InputStream and streaming chunks.
        DataPhaseSender sender = new DataPhaseSender(writer);
        activeDataSender = sender;
        activeTid = tid;
        try {
            boolean ok = sender.stream(tid, fileStream, totalSize);
            fileStream.close();
            if (!ok) {
                lWarn("GetObject '" + e.name + "' cancelled mid-stream");
                writeResponse(PtpStd.TRANSACTION_CANCELLED, tid);
                return;
            }
            long dt = System.currentTimeMillis() - t0;
            lInfo("GetObject '" + e.name + "' sent " + totalSize +
                    " bytes in " + dt + "ms (" +
                    (dt > 0 ? totalSize * 1000L / dt / 1024 + " KB/s" : "—") + ")");
            writeResponse(PtpStd.OK, tid);
        } catch (IOException ioe) {
            lError("GetObject '" + e.name + "' stream failed: " + ioe.getMessage());
            writeResponse(PtpStd.GENERAL_ERROR, tid);
            try { fileStream.close(); } catch (IOException ignored) {}
        } finally {
            endTransaction(tid);
        }
    }

    // ========================================================================
    // GET_PARTIAL_OBJECT — data phase, streaming with offset + max bytes
    // ========================================================================

    private void handleGetPartialObject(int tid, long[] params) {
        // PIMA 15740 §10.5.26 — ObjectHandle + Offset are required, MaxBytes is
        // optional; without it the rest of the object from Offset is returned.
        if (params.length < 2) {
            writeResponse(PtpStd.PARAMETER_NOT_SUPPORTED, tid);
            return;
        }
        int handle = (int) params[0];
        long offset = params[1];
        boolean hasMax = params.length >= 3;
        long maxBytes = hasMax ? params[2] : 0;

        DcimEntry e = catalog.getEntry(handle);
        if (e == null) {
            writeResponse(PtpStd.INVALID_OBJECT_HANDLE, tid);
            return;
        }
        if (e.isDirectory()) {
            writeResponse(PtpStd.INVALID_OBJECT_HANDLE, tid);
            return;
        }

        long fileSize = ((DcimEntry.FileEntry) e).size;
        if (offset > fileSize) {
            // An offset past the end is not a transaction-id problem: it is an
            // out-of-range parameter (§12 response code 0x201D).
            writeResponse(PtpStd.INVALID_PARAMETER, tid);
            return;
        }
        long realLen = hasMax ? Math.min(maxBytes, fileSize - offset) : (fileSize - offset);

        // Single-transaction gate — a second concurrent stream gets DEVICE_BUSY.
        if (!beginTransaction(tid)) {
            lWarn("GetPartialObject refused — transaction already active tid=" + store.snapshot().activeTid());
            writeResponse(PtpStd.DEVICE_BUSY, tid);
            return;
        }

        // We use RandomAccessFile here for seek — slightly more verbose than
        // FileInputStream.skip(), but more reliable for large offsets on
        // Android 2.3.7.
        java.io.RandomAccessFile raf;
        try {
            raf = new java.io.RandomAccessFile(e.path, "r");
            raf.seek(offset);
        } catch (IOException ioe) {
            endTransaction(tid);
            writeResponse(PtpStd.STORE_NOT_AVAILABLE, tid);
            return;
        }

        DataPhaseSender sender = new DataPhaseSender(writer);
        activeDataSender = sender;
        activeTid = tid;
        try {
            boolean ok = sender.stream(tid, new FileInputStreamFD(raf.getFD(), raf), realLen);
            // FileInputStreamFD is a private helper below. Cleanest way to
            // adapt RandomAccessFile's shared FD into an InputStream.
            if (!ok) {
                writeResponse(PtpStd.TRANSACTION_CANCELLED, tid);
                return;
            }
            writeResponse(PtpStd.OK, tid);
        } catch (IOException ioe) {
            writeResponse(PtpStd.GENERAL_ERROR, tid);
        } finally {
            endTransaction(tid);
            try { raf.close(); } catch (IOException ignored) {}
        }
    }

    // ========================================================================
    // Response helpers
    // ========================================================================

    private void writeResponse(int code, int tid) {
        try {
            writer.writeCommandResponse(code, tid);
        } catch (IOException ignore) {
            // TCP broke — nothing we can do here.
        }
    }

    private void writeResponse(int code, int tid, long singleParam) {
        try {
            writer.writeCommandResponse(code, tid, singleParam);
        } catch (IOException ignore) {}
    }

    /**
     * In-memory data phase + response, all in one method. Used by every
     * opcode where the payload fits in memory (most opcodes).
     *
     * Order: START_DATA + END_DATA (payload in END_DATA) → COMMAND_RESPONSE(code).
     * This matches CIPA DC-X005 Figure 14.
     */
    private void sendInMemoryAndRespond(byte[] payload, int tid, int finalCode) {
        DataPhaseSender sender = new DataPhaseSender(writer);
        try {
            sender.sendInMemory(tid, payload);
            writeResponse(finalCode, tid);
        } catch (IOException ioe) {
            writeResponse(PtpStd.GENERAL_ERROR, tid);
        }
    }

    // ========================================================================
    // InputStream adapter for RandomAccessFile (used by GetPartialObject)
    // ========================================================================

    /** InputStream wrapper for a RandomAccessFile — delegate all reads. */
    private static final class FileInputStreamFD extends java.io.InputStream {
        private final java.io.RandomAccessFile raf;
        FileInputStreamFD(Object fd, java.io.RandomAccessFile raf) { this.raf = raf; }

        @Override public int read() throws IOException { return raf.read(); }
        @Override public int read(byte[] b, int off, int len) throws IOException { return raf.read(b, off, len); }
        @Override public void close() throws IOException { /* RandomAccessFile closed externally */ }
    }
}
