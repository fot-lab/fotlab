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
    /** Single source of truth — session/transaction phases live HERE, not in fields. */
    private final StateStore store;

    /**
     * We re-scan DCIM on every OpenSession — cheap on Sony PMCA devices
     * (filesystem is the camera's own SD card, small enough to re-list).
     * Also re-scan on any OpenSession (idempotent).
     */
    private boolean scanOnOpen = true;

    public PtpCommandHandler(DcimProvider provider, PtpObjectCatalog catalog, PacketWriter writer) {
        this(provider, catalog, writer, null);
    }

    public PtpCommandHandler(DcimProvider provider, PtpObjectCatalog catalog, PacketWriter writer, ServerLog log) {
        this(provider, catalog, writer, log, StateStore.getInstance());
    }

    public PtpCommandHandler(DcimProvider provider, PtpObjectCatalog catalog, PacketWriter writer,
                             ServerLog log, StateStore store) {
        this.provider = provider;
        this.catalog = catalog;
        this.writer = writer;
        this.log = log;
        this.store = store;
    }

    private void lInfo(String msg)  { if (log != null) log.info("PTP", msg); }
    private void lWarn(String msg)  { if (log != null) log.warn("PTP", msg); }
    private void lError(String msg) { if (log != null) log.error("PTP", msg); }
    private void lDebug(String msg) { if (log != null) log.debug("PTP", msg); }

    // ========================================================================
    // Main dispatch
    // ========================================================================

    /**
     * CIPA DC-X005 §2.3.1 — HasDataPhaseFlag values.
     *  0 = no data phase
     *  1 = client → server data phase (SendObject, SendObjectInfo — pmca 不支持)
     *  2 = server → client data phase (GetObject, GetObjectHandles 等 — 我们支持)
     */
    public static final int NO_DATA_PHASE   = 0;
    public static final int CLIENT_TO_SERVER = 1;
    public static final int SERVER_TO_CLIENT = 2;

    /** 当前正在流式传输的 DataPhaseSender — 被 CANCEL 包中断。*/
    private volatile DataPhaseSender activeDataSender = null;
    /** 当前流式传输对应的 TransactionID — 收到 CANCEL 时用来判定是否命中。*/
    private volatile int activeTid = -1;
    /** 本连接成功打开的 sessionId（若持有）— 连接意外断开时用于释放全局会话槽。 */
    private volatile int ownedSessionId = 0;

    /**
     * Handles one decoded command. Returns the transaction status; caller
     * loops on return to process the next command.
     *
     * @param opcode             16-bit opcode from the command packet
     * @param transactionId      UINT32 (always echoed back verbatim in response)
     * @param params             decoded UINT32 parameter array (0–5 elements)
     * @param hasDataPhaseFlag   UINT16 flag from COMMAND_REQUEST payload (CIPA DC-X005 §2.3.1)
     */
    public void handle(int opcode, int transactionId, long[] params, int hasDataPhaseFlag) {
        // 规范 §2.3.1：HasDataPhaseFlag=1 意味着 client→server data phase。
        // pmca 不支持任何写入类 opcode (SendObject/SendObjectInfo 等)。
        // 客户端如果宣称要给我们发 data phase，直接在 command 阶段拒绝，
        // 不等整个 data phase 发完才发现没 handler。
        if (hasDataPhaseFlag == CLIENT_TO_SERVER && !isServerWriteOp(opcode)) {
            lWarn("opcode 0x" + Integer.toHexString(opcode) +
                    " declared client→server data phase, not supported");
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
     * Called by PtpIpServer when a CANCEL packet (type=0x0000000B) arrives
     * mid-data-phase. We stop the current streaming transaction and return
     * so the command loop can send TRANSACTION_CANCELLED.
     *
     * <p>CIPA DC-X005 §2.3.13 — 服务器收到 CANCEL 后，应终止当前事务
     * 并回复 TRANSACTION_CANCELLED。
     */
    public void cancelCurrentTransaction() {
        DataPhaseSender sender = activeDataSender;
        if (sender != null) {
            lInfo("CANCEL received — cancelling active transaction tid=" + activeTid);
            sender.cancel();
        } else {
            // No transaction in flight: late CANCEL — drop it instead of
            // corrupting the protocol stream (it was consumed by the reader).
            lInfo("CANCEL received — no active transaction, ignored");
        }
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
     * on SESSION_ALREADY_OPEN forever. Only the owner releases it.
     */
    public void releaseSessionIfOwner() {
        int owned = ownedSessionId;
        if (owned == 0) return;
        ownedSessionId = 0;
        BridgeState snap = store.snapshot();
        if (snap.ptpSession() == BridgeState.PtpSessionPhase.OPEN && snap.sessionId() == owned) {
            lInfo("connection ended — releasing session " + Integer.toHexString(owned));
            store.dispatch(BridgeEvent.of(BridgeEvent.Kind.PTP_SESSION_CLOSED));
        }
    }

    /**
     * Returns true if this opcode is one we intentionally accept client→server
     * data phases for. Currently pmca 不支持任何写入。保留入口，将来加
     * SendObject/SendObjectInfo 时在此处加 opcode。
     */
    private static boolean isServerWriteOp(int opcode) {
        // pmca 是只读 server — 没有任何 opcode 接受 client→server data phase
        return false;
    }

    /** Dispatch table — one method per opcode we implement. */
    private void handleOp(int opcode, int tid, long[] params) {
        switch (opcode) {
            case PtpStd.GET_STORAGE_IDS:    handleGetStorageIds(tid, params); break;
            case PtpStd.GET_STORAGE_INFO:   handleGetStorageInfo(tid, params); break;
            case PtpStd.GET_NUM_OBJECTS:    handleGetNumObjects(tid, params); break;
            case PtpStd.GET_OBJECT_HANDLES: handleGetObjectHandles(tid, params); break;
            case PtpStd.GET_OBJECT_INFO:    handleGetObjectInfo(tid, params); break;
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
        if (store.snapshot().ptpSession() == BridgeState.PtpSessionPhase.OPEN) {
            lWarn("OpenSession while session " + Integer.toHexString(store.snapshot().sessionId())
                    + " already open");
            writeResponse(PtpStd.SESSION_ALREADY_OPEN, tid);
            return;
        }
        int hint = (params.length > 0) ? (int) params[0] : 0;
        // Positive UINT32 session id — hint wins, else a time-based fallback.
        int sessionId = hint != 0 ? hint : (int) (System.currentTimeMillis() & 0x7FFFFFFFL);
        BridgeState after = store.dispatch(BridgeEvent.sessionOpened(sessionId));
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
                lInfo("OpenSession catalog built in " + (System.currentTimeMillis() - t0) +
                        "ms, " + catalog.size() + " entries, sessionId=" + sessionId);
            } catch (Throwable t) {
                lError("OpenSession catalog build failed: " + t.getMessage());
            }
        } else {
            lInfo("OpenSession sessionId=" + sessionId +
                    " (DCIM available=" + provider.isAvailable() + ")");
        }
        writeResponse(PtpStd.OK, tid, sessionId);
    }

    private void handleCloseSession(int tid, long[] params) {
        if (store.snapshot().ptpSession() != BridgeState.PtpSessionPhase.OPEN) {
            writeResponse(PtpStd.SESSION_NOT_OPEN, tid);
            return;
        }
        lInfo("CloseSession sessionId=" + store.snapshot().sessionId());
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
    // GET_STORAGE_INFO — data phase, exactly 214 bytes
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
    // GET_NUM_OBJECTS — data phase, exactly 8 bytes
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
        byte[] payload = new byte[4];
        java.nio.ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putInt(handles.size());
        sendInMemoryAndRespond(payload, tid, PtpStd.OK);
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

        int chunkSize = DataPhaseSender.DEFAULT_CHUNK_SIZE;
        byte[] chunk = new byte[chunkSize];
        int chunkLen = 0;

        for (int i = 0; i < handles.size(); i++) {
            int handle = handles.get(i);
            if (i == 0) {
                chunk[chunkLen++] = (byte) (handles.size() & 0xFF);
                chunk[chunkLen++] = (byte) ((handles.size() >> 8) & 0xFF);
                chunk[chunkLen++] = (byte) ((handles.size() >> 16) & 0xFF);
                chunk[chunkLen++] = (byte) ((handles.size() >> 24) & 0xFF);
            }
            chunk[chunkLen++] = (byte) (handle & 0xFF);
            chunk[chunkLen++] = (byte) ((handle >> 8) & 0xFF);
            chunk[chunkLen++] = (byte) ((handle >> 16) & 0xFF);
            chunk[chunkLen++] = (byte) ((handle >> 24) & 0xFF);

            if (chunkLen >= chunkSize) {
                boolean last = (i == handles.size() - 1);
                if (last) writer.writeEndData(tid, chunk, chunkLen);
                else      writer.writeDataChunk(tid, chunk, chunkLen);
                chunkLen = 0;
            }
        }
        if (chunkLen > 0) writer.writeEndData(tid, chunk, chunkLen);
        else              writer.writeEndDataEmpty(tid);
    }

    // ========================================================================
    // GET_OBJECT_INFO — data phase, exactly 157 bytes
    // ========================================================================

    private void handleGetObjectInfo(int tid, long[] params) {
        if (params.length < 1) {
            writeResponse(PtpStd.PARAMETER_NOT_SUPPORTED, tid);
            return;
        }
        int handle = (int) params[0];
        DcimEntry e = catalog.getEntry(handle);
        if (e == null) {
            writeResponse(PtpStd.INVALID_OBJECT_HANDLE, tid);
            return;
        }
        byte[] payload = ObjectInfoBuilder.buildObjectInfo(
                0x00010001L, catalog.parentHandleOf(handle), e);
        sendInMemoryAndRespond(payload, tid, PtpStd.OK);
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
        if (params.length < 3) {
            writeResponse(PtpStd.PARAMETER_NOT_SUPPORTED, tid);
            return;
        }
        int handle = (int) params[0];
        long offset = params[1];
        long maxBytes = params[2];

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
        if (offset >= fileSize) {
            writeResponse(PtpStd.INVALID_TRANSACTION_ID, tid); // convention: EOF offset
            return;
        }
        long realLen = Math.min(maxBytes, fileSize - offset);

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
