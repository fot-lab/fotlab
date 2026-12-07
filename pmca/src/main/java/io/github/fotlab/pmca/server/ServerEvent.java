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
 * <p>Severity levels are numeric (1=DEBUG, 2=INFO, 3=WARN, 4=ERROR) to avoid
 * pulling enums into every caller — but the public {@link ServerLog} API uses
 * the named constants here.
 */
public static final class ServerEvent {

    public static final int LEVEL_DEBUG = 1;
    public static final int LEVEL_INFO  = 2;
    public static final int LEVEL_WARN  = 3;
    public static final int LEVEL_ERROR = 4;

    public final long timestamp;   // System.currentTimeMillis()
    public final String source;     // "PTP", "mDNS", "WiFi", "DCIM", "KEY", "SYS"
    public final int level;         // LEVEL_DEBUG / INFO / WARN / ERROR
    public final String message;    // free-form

    public ServerEvent(long timestamp, String source, int level, String message) {
        this.timestamp = timestamp;
        this.source = source;
        this.level = level;
        this.message = message;
    }

    /** Formats as "14:32:05 [PTP]  INFO  OpenSession tid=42 sessionId=77" */
    public String format() {
        StringBuilder sb = new StringBuilder(64);
        java.util.Date d = new java.util.Date(timestamp);
        sb.append(String.format("%02d:%02d:%02d ",
                d.getHours(), d.getMinutes(), d.getSeconds()));
        sb.append(String.format("%-5s ", "[" + source + "]"));
        switch (level) {
            case LEVEL_DEBUG: sb.append("DEBUG "); break;
            case LEVEL_INFO:  sb.append("INFO  "); break;
            case LEVEL_WARN:  sb.append("WARN  "); break;
            case LEVEL_ERROR: sb.append("ERROR "); break;
            default:          sb.append("      "); break;
        }
        sb.append(message);
        return sb.toString();
    }
}
