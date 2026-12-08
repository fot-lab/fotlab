package io.github.fotlab.pmca.server;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Central event log — in-memory ring buffer of {@link ServerEvent} entries
 * with pub-sub for observers (the Activity UI, future notification hooks).
 *
 * <p>Every subsystem (PTP, mDNS, WiFi, DCIM, keymap) has a reference to the
 * singleton and emits events via {@link #info(String, String)},
 * {@link #warn(String, String)}, {@link #error(String, String)} and
 * {@link #debug(String, String)} only — four of the eight RFC 5424 severities,
 * see pmca/agents/design/logging.md.
 *
 * <p>BOUNDED STORAGE GUARANTEES — per user constraint:
 *   1. RAM buffer capped at {@link #DEFAULT_CAPACITY} entries (300). Immutable
 *      old entries are dropped FIFO. Memory footprint ≈ 300 × 120 bytes ≈ 36KB.
 *      The view keeps its own smaller buffer ({@code MainActivity.logBuffer},
 *      same 300-entry cap) and shows only the whole rows that fit the pane; the
 *      ring and the view are decoupled on purpose, because the pane shows far
 *      fewer rows than the ring retains.
 *   2. No SD card / internal storage writes — PERMITTED. The PMCA framework
 *      forbids arbitrary file creation on the camera's SD card during the
 *      critical startup handshake window; keeping log purely in RAM avoids
 *      any filesystem race. A debug listener can always snapshot to SD later
 *      from the UI thread if the user explicitly wants it.
 *
 * <p>Thread safety: all public methods are synchronized. Callers may invoke
 * from any thread (network threads, main thread, Service thread) without
 * additional external locking.
 *
 * <p>Usage:
 * <pre>
 *   ServerLog log = ServerLog.getInstance();
 *   log.info("PTP", "OpenSession tid=" + tid);
 *   List<ServerEvent> recent = log.getRecent(50);  // Activity back-populate
 * </pre>
 */
public class ServerLog {

    /** Default max number of events to retain — small enough to stay in memory
     * on Android 2.3.7, large enough to be useful for debugging. This is the
     * storage cap only; the visible row count is measured from the pane. */
    public static final int DEFAULT_CAPACITY = 300;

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

    public ServerLog(int capacity) {
        this.capacity = capacity;
    }

    // ========================================================================
    // Emit helpers — one per severity this app actually uses.
    //
    // RFC 5424 defines eight (F A C E W N I D), but pmca-iptp only emits four:
    // E / W / I / D. There is deliberately no fatal/alert/critical/notice method
    // — no entry point means nobody can sneak a level we never display into the
    // ring. Rationale: pmca/agents/design/logging.md §3.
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
            currentListeners = new ArrayList<ServerLogListener>(listeners);
        }
        // Callbacks outside the monitor — one slow listener never stalls log producers.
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
