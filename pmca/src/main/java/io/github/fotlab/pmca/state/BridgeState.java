package io.github.fotlab.pmca.state;

/**
 * Immutable snapshot of the whole PMCA bridge runtime.
 *
 * <p>Design rule: this object is the ONLY source of truth. Every field is
 * final; a state change produces a NEW instance through one of the
 * {@code with*} methods. No component may cache a conflicting copy.
 *
 * <p>Java 6 / API 10 compatible — no enums with bodies, no lambdas.
 */
public final class BridgeState {

    public enum ServicePhase { NEW, CREATED, RUNNING, STOPPING, DESTROYED }
    public enum WifiPhase { OFF, ENABLE_PENDING, GROUP_PENDING, AP_READY,
                            STA_CONNECTING, STA_READY, FAILED }
    public enum PtpPhase { STOPPED, STARTING, LISTENING, STOPPING }
    public enum MdnsPhase { STOPPED, STARTING, ANNOUNCING, STOPPING }
    public enum ApoPhase { NORMAL, SUPPRESSED }

    private final ServicePhase service;
    private final WifiPhase wifi;
    private final PtpPhase ptp;
    private final MdnsPhase mdns;
    private final ApoPhase apo;
    private final String ssid;
    private final String ip;
    /** Monotonic revision — observers use it to drop stale snapshots. */
    private final long revision;

    private BridgeState(ServicePhase service, WifiPhase wifi, PtpPhase ptp,
                        MdnsPhase mdns, ApoPhase apo, String ssid, String ip,
                        long revision) {
        this.service = service;
        this.wifi = wifi;
        this.ptp = ptp;
        this.mdns = mdns;
        this.apo = apo;
        this.ssid = ssid;
        this.ip = ip;
        this.revision = revision;
    }

    /** The one and only initial state. */
    public static BridgeState initial() {
        return new BridgeState(ServicePhase.NEW, WifiPhase.OFF, PtpPhase.STOPPED,
                MdnsPhase.STOPPED, ApoPhase.NORMAL, null, null, 0L);
    }

    public ServicePhase service() { return service; }
    public WifiPhase wifi()       { return wifi; }
    public PtpPhase ptp()         { return ptp; }
    public MdnsPhase mdns()       { return mdns; }
    public ApoPhase apo()         { return apo; }
    public String ssid()          { return ssid; }
    public String ip()            { return ip; }
    public long revision()        { return revision; }

    /** Returns a new snapshot with the supplied values and revision + 1. */
    public BridgeState with(ServicePhase service, WifiPhase wifi, PtpPhase ptp,
                            MdnsPhase mdns, ApoPhase apo, String ssid, String ip) {
        return new BridgeState(service, wifi, ptp, mdns, apo, ssid, ip, revision + 1);
    }

    public BridgeState withService(ServicePhase v) { return with(v, wifi, ptp, mdns, apo, ssid, ip); }
    public BridgeState withWifi(WifiPhase v)       { return with(service, v, ptp, mdns, apo, ssid, ip); }
    public BridgeState withPtp(PtpPhase v)         { return with(service, wifi, v, mdns, apo, ssid, ip); }
    public BridgeState withMdns(MdnsPhase v)       { return with(service, wifi, ptp, v, apo, ssid, ip); }
    public BridgeState withApo(ApoPhase v)         { return with(service, wifi, ptp, mdns, v, ssid, ip); }
    public BridgeState withNetwork(String s, String i) { return with(service, wifi, ptp, mdns, apo, s, i); }

    /** True when no subsystem may be running any more. */
    public boolean isTerminal() {
        return service == ServicePhase.DESTROYED
                && ptp == PtpPhase.STOPPED
                && mdns == MdnsPhase.STOPPED
                && wifi == WifiPhase.OFF
                && apo == ApoPhase.NORMAL;
    }

    @Override public String toString() {
        return "BridgeState[r=" + revision + " svc=" + service + " wifi=" + wifi
                + " ptp=" + ptp + " mdns=" + mdns + " apo=" + apo
                + " ssid=" + ssid + " ip=" + ip + "]";
    }
}
