package io.github.fotlab.pmca.state;

/**
 * A declarative side-effect requested by the reducer.
 *
 * <p>The reducer never performs IO. It returns Effects; the single
 * {@link EffectExecutor} installed in {@link StateStore} performs them in
 * declaration order. This is the only place allowed to touch threads,
 * sockets, broadcasts or NotificationManager.
 */
public final class Effect {

    public enum Kind {
        NONE,
        DISPLAY_HOLD_START,
        DISPLAY_HOLD_STOP,
        WIFI_MONITOR_ACQUIRE,
        WIFI_MONITOR_RELEASE,
        WIFI_ENABLE_AP,
        WIFI_DISABLE_AP,
        WIFI_START_GO,
        PTP_START,
        PTP_STOP,
        MDNS_START,
        MDNS_STOP,
        APO_SUPPRESS,
        APO_RESTORE,
        ACTIVITY_EXIT,
        UI_RENDER
    }

    private final Kind kind;
    /** Optional payload — MDNS_START carries the ip to advertise. */
    private final String arg;

    private Effect(Kind kind, String arg) { this.kind = kind; this.arg = arg; }

    public static Effect of(Kind kind) { return new Effect(kind, null); }
    public static Effect withArg(Kind kind, String arg) { return new Effect(kind, arg); }

    public Kind kind() { return kind; }
    public String arg() { return arg; }

    @Override public String toString() {
        return "Effect[" + kind + (arg != null ? " " + arg : "") + "]";
    }
}
