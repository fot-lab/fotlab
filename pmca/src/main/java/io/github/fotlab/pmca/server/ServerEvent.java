package io.github.fotlab.pmca.server;

/**
 * One line of log produced by the PMCA bridge. Carries: timestamp, source
 * module, severity, and free-form message. Events flow from all subsystems
 * (PTP/IP, mDNS, WiFi, DCIM, keymap) into the single {@link ServerLog} ring
 * buffer, which the foreground Activity observes.
 *
 * <p>This is intentionally a lightweight static-final-class — no inheritance,
 * no Android dependencies, works fine in unit tests. Immutability is enforced
 * via final fields set once in the constructor.
 *
 * <p>Severity levels follow RFC 5424 §6.2.1 (0 = most severe, 7 = least):
 * F/A/C/E/W/N/I/D. The numbers are the RFC numbers verbatim, so any external
 * reader knows what a {@code 3} means. This app only ever emits E/W/I/D —
 * see pmca/agents/design/logging.md for why the other four are defined but
 * unused.
 */
public final class ServerEvent {

    // RFC 5424 severity — SMALLER NUMBER = MORE SEVERE.
    public static final int LEVEL_FATAL    = 0;   // F — not used by pmca-iptp
    public static final int LEVEL_ALERT    = 1;   // A — not used by pmca-iptp
    public static final int LEVEL_CRITICAL = 2;   // C — not used by pmca-iptp
    public static final int LEVEL_ERROR    = 3;   // E
    public static final int LEVEL_WARN     = 4;   // W
    public static final int LEVEL_NOTICE   = 5;   // N — not used by pmca-iptp
    public static final int LEVEL_INFO     = 6;   // I
    public static final int LEVEL_DEBUG    = 7;   // D

    public final long timestamp;   // System.currentTimeMillis()
    public final String source;     // "PTP", "mDNS", "WiFi", "DCIM", "KEY", "SYS"
    public final int level;         // RFC 5424 severity (see constants above)
    public final String message;    // free-form

    public ServerEvent(long timestamp, String source, int level, String message) {
        this.timestamp = timestamp;
        this.source = source;
        this.level = level;
        this.message = message;
    }

    /** Single-letter severity tag: F A C E W N I D. */
    public static String tag(int level) {
        switch (level) {
            case LEVEL_FATAL:    return "F";
            case LEVEL_ALERT:    return "A";
            case LEVEL_CRITICAL: return "C";
            case LEVEL_ERROR:    return "E";
            case LEVEL_WARN:     return "W";
            case LEVEL_NOTICE:   return "N";
            case LEVEL_INFO:     return "I";
            case LEVEL_DEBUG:    return "D";
            default:             return "?";
        }
    }

    /**
     * Formats as {@code "14:32:05 I [PTP  ] OpenSession tid=42"}.
     *
     * <p>Column order follows the RFC 5424 header order (TIMESTAMP before the
     * identifying field), with severity pulled out of PRI and placed right after
     * the timestamp — the whole PRI/facility concept is dropped because we have
     * no syslog transport. Single-letter severity on purpose: "[ERROR]" costs
     * four extra columns on a 3" LCD where a whole line is ~30 characters
     * (pmca/agents/design/logging.md §5).
     */
    public String format() {
        StringBuilder sb = new StringBuilder(64);
        java.util.Date d = new java.util.Date(timestamp);
        // Simplified TIMESTAMP: RFC 5424 uses full ISO 8601 with offset; a camera
        // session never spans midnight and has no transport, so HH:MM:SS is enough.
        sb.append(String.format("%02d:%02d:%02d ",
                d.getHours(), d.getMinutes(), d.getSeconds()));
        sb.append(tag(level)).append(' ');
        sb.append(String.format("%-5s ", "[" + source + "]"));
        sb.append(message);
        return sb.toString();
    }
}
