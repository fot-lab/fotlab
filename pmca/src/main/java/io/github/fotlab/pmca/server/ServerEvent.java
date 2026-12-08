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
     * RECORD form — the full-fidelity line, used by the (currently unimplemented)
     * file/syslog sink.
     *
     * <p>Follows the RFC 5424 header order, keeping only the three fields this
     * product needs and dropping the rest:
     * <pre>
     *   &lt;PRI&gt; TIMESTAMP APP-NAME MSG
     *   &lt;3&gt; 2026-12-08T14:32:05.123+0800 WiFi AP mode FAILED — Group create failed
     * </pre>
     * Dropped on purpose: VERSION (always 1), HOSTNAME (one device), PROCID,
     * MSGID, STRUCTURED-DATA (no syslog consumer parses them).
     *
     * <p>PRI here is the real RFC PRI numeral (severity only, facility 0), NOT the
     * one-letter display tag — a numeral is what any syslog reader expects in the
     * record, while the letter is a screen-space compromise.
     */
    public String format() {
        StringBuilder sb = new StringBuilder(96);
        sb.append('<').append(level).append("> ");
        sb.append(recordTimestamp(timestamp)).append(' ');
        sb.append(source == null || source.length() == 0 ? "-" : source).append(' ');
        sb.append(message);
        return sb.toString();
    }

    /**
     * DISPLAY form — what the camera LCD shows: {@code "[I] 14:32:05 OpenSession
     * tid=42"}.
     *
     * <p>Same field order as the record (priority first, then time, then text),
     * but only three fields survive: the priority is a single bracketed letter
     * instead of the {@code <PRI>} numeral, the timestamp is cut to
     * {@code HH:MM:SS}, and APP-NAME is not shown at all (it stays in the
     * record). On a 3" LCD where a whole line is ~30 characters, dropping the
     * module column buys back the words that actually matter.
     *
     * <p>{@code [I]} keeps the one-letter severity visually delimited: a bare
     * leading "I " reads like the start of a word, whereas the brackets make the
     * column scannable down the left edge.
     */
    public String formatDisplay() {
        StringBuilder sb = new StringBuilder(64);
        sb.append('[').append(tag(level)).append("] ");
        java.util.Date d = new java.util.Date(timestamp);
        sb.append(String.format("%02d:%02d:%02d ",
                d.getHours(), d.getMinutes(), d.getSeconds()));
        sb.append(message);
        return sb.toString();
    }

    /**
     * Full ISO 8601 timestamp for the record: {@code yyyy-MM-ddTHH:mm:ss.SSSZ}.
     *
     * <p>Two deliberate simplifications vs RFC 5424: the offset renders as
     * {@code +0800} instead of {@code +08:00} (the colon form is a Java 7 pattern
     * letter, unavailable on this Dalvik), and the zone is the device default.
     */
    public static String recordTimestamp(long millis) {
        return new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ")
                .format(new java.util.Date(millis));
    }
}
