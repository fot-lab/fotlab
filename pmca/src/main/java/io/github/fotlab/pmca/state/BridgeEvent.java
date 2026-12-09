package io.github.fotlab.pmca.state;

/**
 * The only way to mutate {@link BridgeState}: an immutable event value.
 *
 * <p>Events carry their own data (ssid/ip/sessionId/tid). Reducer never
 * calls the network, filesystem, clock or Android APIs — identical input
 * always yields identical output.
 */
public final class BridgeEvent {

    public enum Kind {
        SERVICE_CREATE,
        SERVICE_START,
        SERVICE_STOP,
        SERVICE_DESTROYED,
        UI_AP_REQUEST,
        /** Menu "WiFi AP: OFF" — tear the GO down but keep the bridge alive. */
        UI_AP_STOP,
        UI_STOP_ALL,
        WIFI_DIRECT_ENABLED,
        WIFI_GROUP_OK,
        WIFI_GROUP_FAIL,
        WIFI_STA_IP,
        PTP_STARTING,
        PTP_LISTENING,
        PTP_STOPPED,
        /** OpenSession accepted by the state machine — payload = sessionId. */
        PTP_SESSION_OPENED,
        /** CloseSession (or forced teardown) — no payload. */
        PTP_SESSION_CLOSED,
        /** A streaming transaction started — payload = transactionId. */
        PTP_TXN_BEGIN,
        /** The streaming transaction ended — payload = transactionId. */
        PTP_TXN_END,
        MDNS_STARTING,
        MDNS_STARTED,
        /** Socket / group-join / multicast-lock setup failed — goes to MdnsPhase.FAILED. */
        MDNS_FAILED,
        MDNS_STOPPED
    }

    private final Kind kind;
    private final String ssid;
    private final String ip;
    /** UINT32 payload — sessionId for PTP_SESSION_OPENED, tid for TXN_BEGIN/END. */
    private final int value;
    /** Connection Number carried by PTP_SESSION_OPENED — zero otherwise. */
    private final int connectionNumber;

    private BridgeEvent(Kind kind, String ssid, String ip, int value, int connectionNumber) {
        this.kind = kind;
        this.ssid = ssid;
        this.ip = ip;
        this.value = value;
        this.connectionNumber = connectionNumber;
    }

    public static BridgeEvent of(Kind kind) { return new BridgeEvent(kind, null, null, 0, 0); }
    public static BridgeEvent groupOk(String ssid, String ip) { return new BridgeEvent(Kind.WIFI_GROUP_OK, ssid, ip, 0, 0); }
    public static BridgeEvent staIp(String ssid, String ip) { return new BridgeEvent(Kind.WIFI_STA_IP, ssid, ip, 0, 0); }
    public static BridgeEvent sessionOpened(int sessionId, int connectionNumber) { return new BridgeEvent(Kind.PTP_SESSION_OPENED, null, null, sessionId, connectionNumber); }
    public static BridgeEvent txnBegin(int tid) { return new BridgeEvent(Kind.PTP_TXN_BEGIN, null, null, tid, 0); }
    public static BridgeEvent txnEnd(int tid) { return new BridgeEvent(Kind.PTP_TXN_END, null, null, tid, 0); }

    public Kind kind() { return kind; }
    public String ssid() { return ssid; }
    public String ip() { return ip; }
    public int value() { return value; }
    public int connectionNumber() { return connectionNumber; }

    @Override public String toString() {
        return "Event[" + kind + (ssid != null ? " ssid=" + ssid : "")
                + (ip != null ? " ip=" + ip : "")
                + (value != 0 ? " value=" + value : "")
                + (connectionNumber != 0 ? " conn=" + connectionNumber : "") + "]";
    }
}
