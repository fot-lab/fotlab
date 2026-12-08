package io.github.fotlab.pmca.iptp.command.transfer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Streams a server→client data phase (START_DATA → DATA* → END_DATA → RESPONSE)
 * from any InputStream to the TCP socket, in bounded chunks.
 *
 * <p>This is the code path for GetObject / GetPartialObject — the two opcodes
 * where we stream file bytes back to the PTP client. The {@link PacketWriter}
 * handles each individual packet framing; {@code DataPhaseSender} orchestrates
 * the sequence and chunking.
 *
 * <p>Chunks are configurable; 64KB is the default and matches the fotlab
 * client's expected read buffer size.
 *
 * <p>Thread safety: NOT safe for concurrent streaming. One DataPhaseSender
 * per transaction.
 *
 * <p>Compatibility: Java 6.
 */
public class DataPhaseSender {

    /** Default chunk size — 64KB. Balances syscall overhead vs. memory. */
    public static final int DEFAULT_CHUNK_SIZE = 64 * 1024;

    private final PacketWriter writer;
    private final int chunkSize;

    /** True when the current transaction has been cancelled (server stops mid-stream). */
    private volatile boolean cancelled = false;

    public DataPhaseSender(PacketWriter writer) {
        this(writer, DEFAULT_CHUNK_SIZE);
    }

    public DataPhaseSender(PacketWriter writer, int chunkSize) {
        this.writer = writer;
        this.chunkSize = chunkSize;
    }

    /** Sets the cancellation flag. Called from the cancel-handler thread. */
    public void cancel() {
        cancelled = true;
    }

    /**
     * Orchestrates one data phase, reading from {@code source} and writing to
     * the TCP socket wrapped by {@code writer}.
     *
     * @param transactionId  must match the id carried in the incoming COMMAND_REQUEST
     * @param source         file/input stream to read from
     * @param totalBytes     total number of bytes that will be sent (used in START_DATA)
     * @return true if streaming completed cleanly (including reaching EOF on source
     *         before totalBytes were sent, which is also clean). false if cancelled.
     */
    public boolean stream(int transactionId, InputStream source, long totalBytes) throws IOException {
        // 1. START_DATA — declare total
        writer.writeStartData(transactionId, totalBytes);

        // An empty object still owns a data phase: DC-X005 §2.3.11 requires the
        // End Data packet to close it, otherwise the initiator waits forever for
        // data that will never arrive.
        if (totalBytes <= 0) {
            writer.writeEndDataEmpty(transactionId);
            return true;
        }

        // 2. DATA chunks + final END_DATA
        byte[] buffer = new byte[chunkSize];
        long remaining = totalBytes;

        while (remaining > 0 && !cancelled) {
            // Fill chunk — we might get less than chunkSize on the last one
            int toRead = (int) Math.min(chunkSize, remaining);
            int got = readFully(source, buffer, 0, toRead);
            if (got <= 0) {
                break; // EOF — treat as clean end
            }

            remaining -= got;

            boolean isLast = remaining <= 0;
            if (isLast) {
                writer.writeEndData(transactionId, buffer, got);
            } else {
                writer.writeDataChunk(transactionId, buffer, got);
            }
        }

        if (cancelled) {
            // Cancelled mid-stream — we sent partial data + no END_DATA.
            // Caller must send COMMAND_RESPONSE with TRANSACTION_CANCELLED.
            return false;
        }
        return true;
    }

    /**
     * Convenience overload for small in-memory payloads — used by non-streaming
     * data-phase opcodes (GetDeviceInfo, GetStorageIDs, etc.) where the whole
     * payload fits in memory. Sideskips InputStream creation for simple cases.
     *
     * <p>If payload.length <= chunkSize it goes straight into a single
     * END_DATA with no intermediate DATA packets — more efficient for small
     * object-graph packets.
     */
    public boolean sendInMemory(int transactionId, byte[] payload) throws IOException {
        if (payload.length <= chunkSize) {
            // All in one END_DATA — no DATA chunk needed.
            writer.writeStartData(transactionId, payload.length);
            writer.writeEndData(transactionId, payload, payload.length);
        } else {
            // Multiple chunks
            writer.writeStartData(transactionId, payload.length);
            int offset = 0;
            while (offset < payload.length && !cancelled) {
                int toWrite = Math.min(chunkSize, payload.length - offset);
                boolean isLast = (offset + toWrite >= payload.length);
                if (isLast) {
                    writer.writeEndData(transactionId, payload, offset, toWrite);
                } else {
                    byte[] tmp = new byte[toWrite];
                    System.arraycopy(payload, offset, tmp, 0, toWrite);
                    writer.writeDataChunk(transactionId, tmp, toWrite);
                }
                offset += toWrite;
            }
        }
        return !cancelled;
    }

    // ========================================================================
    // Helpers — package-private so PacketWriter can have overload with explicit offset.
    // ========================================================================

    /**
     * Reads up to {@code n} bytes from {@code in} into {@code buf[off..off+n)}.
     * Returns the number actually read (0 if EOF immediately). Blocks until
     * at least one byte is available, or throws IOException on error.
     */
    private static int readFully(InputStream in, byte[] buf, int off, int n) throws IOException {
        int total = 0;
        while (total < n) {
            int got = in.read(buf, off + total, n - total);
            if (got < 0) break; // EOF
            total += got;
            if (got == 0) break; // defensive — never trust InputStream
        }
        return total;
    }
}
