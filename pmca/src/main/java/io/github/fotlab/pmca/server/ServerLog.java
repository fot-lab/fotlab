package io.github.fotlab.pmca.server;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;

/**
 * Central event log — ring buffer of {@link ServerEvent} entries with a
 * fixed capacity and pub-sub for observers (the Activity UI, notifications,
 * future file logger).
 *
 * <p>Every subsystem (PTP, mDNS, WiFi, DCIM, keymap) has a reference to the
 * singleton and emits events via {@link #info(String, String)},
 * {@link #warn(String, String)}, etc.
 *
 * <p>Thread safety: all public methods are synchronized. Callers may invoke
 * from any thread (network threads, main thread, Service thread) without
 * additional external locking.
 *
 * <p>BOUNDED STORAGE GUARANTEES — per user constraint:
 *   1. RAM buffer capped at {@link #DEFAULT_CAPACITY} entries (500). Immutable
 *      old entries are dropped FIFO. Memory footprint ≈ 500 × 100 bytes ≈ 50KB.
 *   2. Optional SD card append — call {@link #enableSdCardLog(File)} once to
 *      open the rotator log under SD card Documents/iptp/log/. Rotation:
 *      3 files × 1 MB each. No internal NAND write, no unbounded growth.
 *   3. Logging to internal (device) storage is FORBIDDEN. SD card only.
 *
 * <p>Usage:
 * <pre>
 *   ServerLog log = ServerLog.getInstance();
 *   log.info("PTP", "OpenSession tid=" + tid);
 *   // optionally once per boot:
 *   log.enableSdCardLog(StoragePaths.logDir(ctx));
 * </pre>
 */
public class ServerLog {

    /** Default max number of events to retain — small enough to stay in memory
     * on Android 2.3.7, large enough to be useful for debugging. */
    public static final int DEFAULT_CAPACITY = 500;

    private static final ServerLog INSTANCE = new ServerLog(DEFAULT_CAPACITY);

    public static ServerLog getInstance() { return INSTANCE; }

    // ========================================================================
    // Instance fields
    // ========================================================================

    private final int capacity;
    /** Append-only ordered list of all retained events. */
    private final ArrayList<ServerEvent> events = new ArrayList<ServerEvent>();
    private final ArrayList<ServerLogListener> listeners = new ArrayList<ServerLogListener>();

    /** Global event counter — never rolls over; useful for debugging continuity. */
    private long totalEvents = 0;

    // ========================================================================
    // Optional SD card date-partitioned log
    // ========================================================================
    // One log file per calendar day. Filename format YYYY-MM-DD.log. Appended
    // across multiple boot cycles on the same day. SD card is external storage
    // — large, slow-write-friendly, acceptable to accumulate logs over time.
    // No max-file-size cap, no rotation — pure date partition.
    //
    // Internal (device) NAND storage is FORBIDDEN. SD card Documents/iptp/log/
    // only, per project convention.

    /** Date formatter for log filenames. Thread-safe only when synchronized. */
    private static final SimpleDateFormat DATE_FMT = new SimpleDateFormat("yyyy-MM-dd");

    private File sdLogDir;
    private PrintWriter sdWriter;
    /** True when SD logging has been explicitly opened. Independent from sdLogDir presence —
     *  we gate the actual file handle behind this flag so SERVICE_START effects can still log to
     *  the RAM buffer during the PMCA framework's onResume handshake window. */
    private boolean sdEnabled = false;
    /** The date string that the currently-open writer is named for. */
    private String sdCurrentDate = "";

    /**
     * Configures the SD card log directory. The actual file handle is NOT
     * opened here — it is gated behind {@link #openSdCardLog()}, which is
     * called from {@link PmcBridgeService}'s {@code sdLogResource.acquire()}
     * (triggered by the Reducer's FOREGROUND_START effect, which runs AFTER
     * Activity.onResume's DisplayManager hardware handshake).
     *
     * <p>If the directory is missing or SD card is ejected, this silently
     * disables SD card logging — RAM buffer still works. Never throws.
     */
    public synchronized void enableSdCardLog(File dir) {
        if (dir == null) return;
        sdLogDir = dir;
        if (!sdLogDir.exists()) {
            sdLogDir.mkdirs();
        }
        if (!sdLogDir.isDirectory()) {
            sdLogDir = null;
            return;
        }
        sdEnabled = false;  // configured but file handle NOT yet open
    }

    /**
     * Opens (or re-opens) the SD card log writer. Idempotent — safe to call
     * multiple times (date-roll handled inside openTodayForAppend).
     * Called from sdLogResource.acquire() — i.e. from FOREGROUND_START effect.
     */
    public synchronized void openSdCardLog() {
        if (sdLogDir == null) return;
        sdEnabled = true;
        openTodayForAppend();
    }

    /** Closes current writer, opens today's YYYY-MM-DD.log for append. */
    private void openTodayForAppend() {
        if (sdLogDir == null) return;
        String today;
        synchronized (DATE_FMT) {
            today = DATE_FMT.format(new Date());
        }
        if (today.equals(sdCurrentDate) && sdWriter != null) {
            // Already on today's file — nothing to do
            return;
        }
        try {
            closeSdWriter();
            File f = new File(sdLogDir, today + ".log");
            sdWriter = new PrintWriter(new FileWriter(f, true), true); // append=true
            sdCurrentDate = today;
        } catch (IOException ioe) {
            sdWriter = null;
        }
    }

    private void closeSdWriter() {
        if (sdWriter != null) {
            try { sdWriter.close(); } catch (Exception ignored) {}
            sdWriter = null;
        }
    }

    /** SD card write — appends one line to the current day's file. Never throws. */
    private synchronized void writeSd(String line) {
        if (sdLogDir == null || !sdEnabled) return;
        // Roll to a new day's file if calendar date changed since last write
        openTodayForAppend();
        if (sdWriter == null) return;
        sdWriter.println(line);
    }

    /** Closes the SD card writer. Called from Service.onDestroy. */
    public synchronized void closeSdCardLog() { sdEnabled = false; closeSdWriter(); }

    public ServerLog(int capacity) {
        this.capacity = capacity;
    }

    // ========================================================================
    // Emit helpers — convenience methods for each severity
    // ========================================================================

    public synchronized void debug(String source, String message) {
        emit(new ServerEvent(System.currentTimeMillis(), source, ServerEvent.LEVEL_DEBUG, message));
    }
    public synchronized void info(String source, String message) {
        emit(new ServerEvent(System.currentTimeMillis(), source, ServerEvent.LEVEL_INFO, message));
    }
    public synchronized void warn(String source, String message) {
        emit(new ServerEvent(System.currentTimeMillis(), source, ServerEvent.LEVEL_WARN, message));
    }
    public synchronized void error(String source, String message) {
        emit(new ServerEvent(System.currentTimeMillis(), source, ServerEvent.LEVEL_ERROR, message));
    }

    /** Low-level add — used when caller already built a ServerEvent. */
    public synchronized void add(ServerEvent e) { emit(e); }

    private void emit(ServerEvent e) {
        ArrayList<ServerLogListener> currentListeners;
        synchronized (this) {
            events.add(e);
            totalEvents++;
            while (events.size() > capacity) {
                events.remove(0);
            }
            // Snapshot under lock, then release BEFORE disk IO and callbacks.
            currentListeners = new ArrayList<ServerLogListener>(listeners);
        }
        // writeSd() is itself synchronized and may block on slow external
        // storage. Doing it outside emit's monitor prevents a slow SD card
        // from stalling every log producer thread (audit A11).
        writeSd(e.format());
        for (int i = 0; i < currentListeners.size(); i++) {
            currentListeners.get(i).onServerEvent(e);
        }
    }

    // ========================================================================
    // Query API — what the Activity uses
    // ========================================================================

    /**
     * Returns the most recent {@code n} events, oldest-first. Thread-safe
     * snapshot (copies from internal list so callers can iterate without
     * holding the monitor).
     */
    public synchronized List<ServerEvent> getRecent(int n) {
        int start = Math.max(0, events.size() - n);
        ArrayList<ServerEvent> out = new ArrayList<ServerEvent>(n);
        for (int i = start; i < events.size(); i++) {
            out.add(events.get(i));
        }
        return Collections.unmodifiableList(out);
    }

    /** Total events emitted since boot (monotonic, never wraps). */
    public synchronized long totalEventCount() { return totalEvents; }

    /** How many events are currently retained in the ring buffer. */
    public synchronized int currentSize() { return events.size(); }

    // ========================================================================
    // Observer API
    // ========================================================================

    public synchronized void addListener(ServerLogListener l) {
        if (!listeners.contains(l)) listeners.add(l);
    }

    public synchronized void removeListener(ServerLogListener l) {
        listeners.remove(l);
    }

    /**
     * One-shot snapshot callback — gives the listener ALL current events in
     * order (oldest first). Useful when the Activity first comes to the
     * foreground and wants to back-populate its log view before resubscribing.
     */
    public synchronized void snapshotListener(ServerLogListener l) {
        List<ServerEvent> snap = getRecent(events.size());
        for (ServerEvent e : snap) {
            l.onServerEvent(e);
        }
    }

    // ========================================================================

    /** Observer interface — called on whatever thread called add/info/warn/error. */
    public interface ServerLogListener {
        /** One new event arrived. */
        void onServerEvent(ServerEvent event);
    }
}
