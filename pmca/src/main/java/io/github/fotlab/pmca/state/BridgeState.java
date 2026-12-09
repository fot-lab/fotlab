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
    /** PIMA 15740 session axis — CLOSED until OpenSession, OPEN until CloseSession/cleanup. */
    public enum PtpSessionPhase { CLOSED, OPEN }
    /**
     * mDNS axis. {@code ANNOUNCING} is the "socket is up and answering" state —
     * the responder never broadcasts unsolicited records, the value name is kept
     * because it is the wire name of the axis.
     */
    public enum MdnsPhase { STOPPED, STARTING, ANNOUNCING, STOPPING, FAILED }
    public enum ApoPhase { NORMAL, SUPPRESSED }

    private final ServicePhase service;
    private final WifiPhase wifi;
    private final PtpPhase ptp;
    private final PtpSessionPhase ptpSession;
    private final MdnsPhase mdns;
    private final ApoPhase apo;
    private final String ssid;
    private final String ip;
    /** Session id of the open PTP session — 0 when CLOSED. */
    private final int sessionId;
    /**
     * Connection Number that currently owns the open PTP session (PTP/IP §1.6.2 —
     * one TCP command channel = one connection = one session). Zero means no
     * connection has an open session. Used to distinguish "same-connection
     * reopen" (SESSION_ALREADY_OPEN, idempotent) from "different-connection
     * contend" (DEVICE_BUSY — the standard-specified response when the responder
     * limits concurrent sessions, §1.6.3).
     */
    private final int sessionConnectionNumber;
    /** Transaction id of the in-flight streaming transaction — -1 when idle. */
    private final int activeTid;
    /** Monotonic revision — observers use it to drop stale snapshots. */
    private final long revision;

    private BridgeState(ServicePhase service, WifiPhase wifi, PtpPhase ptp,
                        PtpSessionPhase ptpSession, MdnsPhase mdns, ApoPhase apo,
                        String ssid, String ip, int sessionId, int sessionConnectionNumber,
                        int activeTid, long revision) {
        this.service = service;
        this.wifi = wifi;
        this.ptp = ptp;
        this.ptpSession = ptpSession;
        this.mdns = mdns;
        this.apo = apo;
        this.ssid = ssid;
        this.ip = ip;
        this.sessionId = sessionId;
        this.sessionConnectionNumber = sessionConnectionNumber;
        this.activeTid = activeTid;
        this.revision = revision;
    }

    /** The one and only initial state. */
    public static BridgeState initial() {
        return new BridgeState(ServicePhase.NEW, WifiPhase.OFF, PtpPhase.STOPPED,
                PtpSessionPhase.CLOSED, MdnsPhase.STOPPED, ApoPhase.NORMAL,
                null, null, 0, 0, -1, 0L);
    }

    public ServicePhase service() { return service; }
    public WifiPhase wifi()       { return wifi; }
    public PtpPhase ptp()         { return ptp; }
    public PtpSessionPhase ptpSession() { return ptpSession; }
    public MdnsPhase mdns()       { return mdns; }
    public ApoPhase apo()         { return apo; }
    public String ssid()          { return ssid; }
    public String ip()            { return ip; }
    public int sessionId()        { return sessionId; }
    public int sessionConnectionNumber() { return sessionConnectionNumber; }
    public int activeTid()        { return activeTid; }
    public long revision()        { return revision; }

    /** Returns a new snapshot with the supplied values and revision + 1. */
    public BridgeState with(ServicePhase service, WifiPhase wifi, PtpPhase ptp,
                            PtpSessionPhase ptpSession, MdnsPhase mdns, ApoPhase apo,
                            String ssid, String ip, int sessionId, int sessionConnectionNumber,
                            int activeTid) {
        return new BridgeState(service, wifi, ptp, ptpSession, mdns, apo,
                ssid, ip, sessionId, sessionConnectionNumber, activeTid, revision + 1);
    }

    public BridgeState withService(ServicePhase v) { return with(v, wifi, ptp, ptpSession, mdns, apo, ssid, ip, sessionId, sessionConnectionNumber, activeTid); }
    public BridgeState withWifi(WifiPhase v)       { return with(service, v, ptp, ptpSession, mdns, apo, ssid, ip, sessionId, sessionConnectionNumber, activeTid); }
    public BridgeState withPtp(PtpPhase v)         { return with(service, wifi, v, ptpSession, mdns, apo, ssid, ip, sessionId, sessionConnectionNumber, activeTid); }
    public BridgeState withMdns(MdnsPhase v)       { return with(service, wifi, ptp, ptpSession, v, apo, ssid, ip, sessionId, sessionConnectionNumber, activeTid); }
    public BridgeState withApo(ApoPhase v)         { return with(service, wifi, ptp, ptpSession, mdns, v, ssid, ip, sessionId, sessionConnectionNumber, activeTid); }
    public BridgeState withNetwork(String s, String i) { return with(service, wifi, ptp, ptpSession, mdns, apo, s, i, sessionId, sessionConnectionNumber, activeTid); }

    /**
     * Session axis transition — opening sets the id AND the owning Connection
     * Number (PTP/IP §1.6.2), closing zeroes both.
     */
    public BridgeState withSession(PtpSessionPhase phase, int id, int connectionNumber) {
        boolean open = phase == PtpSessionPhase.OPEN;
        return with(service, wifi, ptp, phase, mdns, apo, ssid, ip,
                open ? id : 0,
                open ? connectionNumber : 0,
                open ? activeTid : -1);
    }

    /** Transaction axis — -1 means idle. */
    public BridgeState withActiveTid(int tid) {
        return with(service, wifi, ptp, ptpSession, mdns, apo, ssid, ip, sessionId, sessionConnectionNumber, tid);
    }

    /** True when no subsystem may be running any more. */
    public boolean isTerminal() {
        return service == ServicePhase.DESTROYED
                && ptp == PtpPhase.STOPPED
                && ptpSession == PtpSessionPhase.CLOSED
                && activeTid == -1
                && mdns == MdnsPhase.STOPPED
                && wifi == WifiPhase.OFF
                && apo == ApoPhase.NORMAL;
    }

    @Override public String toString() {
        return "BridgeState[r=" + revision + " svc=" + service + " wifi=" + wifi
                + " ptp=" + ptp + " session=" + ptpSession
                + (sessionId > 0 ? "(" + Integer.toHexString(sessionId) + ")" : "")
                + (activeTid >= 0 ? " tid=" + activeTid : "")
                + " mdns=" + mdns + " apo=" + apo
                + " ssid=" + ssid + " ip=" + ip + "]";
    }
}
