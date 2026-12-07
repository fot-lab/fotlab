package io.github.fotlab.pmca.state;

/**
 * The only way to mutate {@link BridgeState}: an immutable event value.
 *
 * <p>Events carry their own data (ssid/ip). Reducer never calls the network,
 * filesystem, clock or Android APIs — identical input always yields
 * identical output.
 */
public final class BridgeEvent {

    public enum Kind {
        SERVICE_CREATE,
        SERVICE_START,
        SERVICE_STOP,
        SERVICE_DESTROYED,
        UI_AP_REQUEST,
        UI_STOP_ALL,
        WIFI_DIRECT_ENABLED,
        WIFI_GROUP_OK,
        WIFI_GROUP_FAIL,
        WIFI_STA_IP,
        PTP_STARTING,
        PTP_LISTENING,
        PTP_STOPPED,
        MDNS_STARTING,
        MDNS_STARTED,
        MDNS_STOPPED
    }

    private final Kind kind;
    private final String ssid;
    private final String ip;

    private BridgeEvent(Kind kind, String ssid, String ip) {
        this.kind = kind;
        this.ssid = ssid;
        this.ip = ip;
    }

    public static BridgeEvent of(Kind kind) { return new BridgeEvent(kind, null, null); }
    public static BridgeEvent groupOk(String ssid, String ip) { return new BridgeEvent(Kind.WIFI_GROUP_OK, ssid, ip); }
    public static BridgeEvent staIp(String ssid, String ip) { return new BridgeEvent(Kind.WIFI_STA_IP, ssid, ip); }

    public Kind kind() { return kind; }
    public String ssid() { return ssid; }
    public String ip() { return ip; }

    @Override public String toString() {
        return "Event[" + kind + (ssid != null ? " ssid=" + ssid : "")
                + (ip != null ? " ip=" + ip : "") + "]";
    }
}
