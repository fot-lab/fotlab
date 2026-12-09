package io.github.fotlab.pmca.state;

/**
 * PURE state transition function. No IO, no Android APIs, no clock, no
 * randomness. Given the same (state, event) it always returns the same
 * Transition — this is what makes the state graph statically checkable.
 *
 * <p>Rules encoded here:
 *  - late/duplicate broadcasts are dropped by phase guards (A9);
 *  - mDNS is started only after AP/STA IP is actually known (A3);
 *  - SERVICE_STOP always emits ACTIVITY_EXIT so the Activity unbinds first (A7);
 *  - terminal state forces all axes to their stopped value.
 */
public final class Reducer {

    private Reducer() { /* non-instantiable */ }

    public static Transition apply(BridgeState s, BridgeEvent e) {
        switch (e.kind()) {
            case SERVICE_CREATE:
                // NEW = first launch in this process. DESTROYED = the previous
                // Activity exited cleanly and the camera launched us again;
                // the singleton store is still alive, so creation must re-arm
                // every axis instead of being refused forever.
                if (s.service() != BridgeState.ServicePhase.NEW
                        && s.service() != BridgeState.ServicePhase.DESTROYED) {
                    return Transition.unchanged(s);
                }
                return Transition.to(
                        s.with(BridgeState.ServicePhase.CREATED,
                                BridgeState.WifiPhase.OFF,
                                BridgeState.PtpPhase.STOPPED,
                                BridgeState.PtpSessionPhase.CLOSED,
                                BridgeState.MdnsPhase.STOPPED,
                                BridgeState.ApoPhase.NORMAL,
                                null, null, 0, 0, -1),
                        Effect.of(Effect.Kind.UI_RENDER));

            case SERVICE_START:
                if (s.service() != BridgeState.ServicePhase.CREATED) return Transition.unchanged(s);
                return Transition.to(
                        s.withService(BridgeState.ServicePhase.RUNNING)
                                .withPtp(BridgeState.PtpPhase.STARTING),
                        Effect.of(Effect.Kind.DISPLAY_HOLD_START),
                        Effect.of(Effect.Kind.WIFI_MONITOR_ACQUIRE),
                        Effect.of(Effect.Kind.PTP_START),
                        Effect.of(Effect.Kind.UI_RENDER));

            case UI_AP_REQUEST:
                // AP request is meaningful only on a running service, and only
                // from OFF / FAILED. Re-requests while pending/ready are no-ops.
                if (s.service() != BridgeState.ServicePhase.RUNNING) return Transition.unchanged(s);
                if (s.wifi() != BridgeState.WifiPhase.OFF
                        && s.wifi() != BridgeState.WifiPhase.FAILED) return Transition.unchanged(s);
                return Transition.to(
                        s.withWifi(BridgeState.WifiPhase.ENABLE_PENDING).withNetwork(null, null),
                        Effect.of(Effect.Kind.WIFI_ENABLE_AP),
                        Effect.of(Effect.Kind.UI_RENDER));

            case UI_AP_STOP:
                // Menu row "WiFi AP" while the GO is up/pending: drop the group
                // and the beacon but STAY in the app (unlike SERVICE_STOP, which
                // exits). Idempotent — a second press in OFF changes nothing.
                if (s.service() != BridgeState.ServicePhase.RUNNING) return Transition.unchanged(s);
                if (s.wifi() != BridgeState.WifiPhase.ENABLE_PENDING
                        && s.wifi() != BridgeState.WifiPhase.GROUP_PENDING
                        && s.wifi() != BridgeState.WifiPhase.AP_READY
                        && s.wifi() != BridgeState.WifiPhase.FAILED) return Transition.unchanged(s);
                return Transition.to(
                        s.withWifi(BridgeState.WifiPhase.OFF)
                                .withNetwork(null, null)
                                .withMdns(BridgeState.MdnsPhase.STOPPED)
                                .withApo(BridgeState.ApoPhase.NORMAL),
                        Effect.of(Effect.Kind.MDNS_STOP),
                        Effect.of(Effect.Kind.WIFI_DISABLE_AP),
                        Effect.of(Effect.Kind.APO_RESTORE),
                        Effect.of(Effect.Kind.UI_RENDER));

            case WIFI_DIRECT_ENABLED:
                // One-shot guard: only ENABLE_PENDING may start the GO.
                if (s.wifi() != BridgeState.WifiPhase.ENABLE_PENDING) return Transition.unchanged(s);
                return Transition.to(
                        s.withWifi(BridgeState.WifiPhase.GROUP_PENDING),
                        Effect.of(Effect.Kind.WIFI_START_GO),
                        Effect.of(Effect.Kind.UI_RENDER));

            case WIFI_GROUP_OK:
                if (s.wifi() != BridgeState.WifiPhase.GROUP_PENDING) return Transition.unchanged(s);
                // IP is a REQUIRED input — never synthesize it inside the reducer.
                if (e.ip() == null) return Transition.unchanged(s);
                return Transition.to(
                        // mdns is keyed off the ENDPOINT, not the WiFi mode: if it
                        // is already serving answers, an endpoint refresh must not
                        // push the axis back to STARTING (no onStarted would follow).
                        withMdnsStarting(s.withWifi(BridgeState.WifiPhase.AP_READY)
                                .withNetwork(e.ssid(), e.ip()))
                                .withApo(BridgeState.ApoPhase.SUPPRESSED),
                        Effect.of(Effect.Kind.APO_SUPPRESS),
                        Effect.withArg(Effect.Kind.MDNS_START, e.ip()),
                        Effect.of(Effect.Kind.UI_RENDER));

            case WIFI_GROUP_FAIL:
                // Failure can arrive either from the enable step (DirectManager
                // missing / refusing) or from startGo.
                if (s.wifi() != BridgeState.WifiPhase.GROUP_PENDING
                        && s.wifi() != BridgeState.WifiPhase.ENABLE_PENDING) return Transition.unchanged(s);
                return Transition.to(
                        s.withWifi(BridgeState.WifiPhase.FAILED).withNetwork(null, null)
                                .withApo(BridgeState.ApoPhase.NORMAL),
                        Effect.of(Effect.Kind.APO_RESTORE),
                        Effect.of(Effect.Kind.UI_RENDER));

            case WIFI_STA_IP:
                if (s.wifi() != BridgeState.WifiPhase.STA_CONNECTING) return Transition.unchanged(s);
                if (e.ip() == null) return Transition.unchanged(s);
                return Transition.to(
                        withMdnsStarting(s.withWifi(BridgeState.WifiPhase.STA_READY)
                                .withNetwork(e.ssid(), e.ip())),
                        Effect.withArg(Effect.Kind.MDNS_START, e.ip()),
                        Effect.of(Effect.Kind.UI_RENDER));

            case PTP_STARTING:
                if (s.ptp() != BridgeState.PtpPhase.STOPPED) return Transition.unchanged(s);
                return Transition.to(s.withPtp(BridgeState.PtpPhase.STARTING));

            case PTP_LISTENING:
                if (s.ptp() != BridgeState.PtpPhase.STARTING) return Transition.unchanged(s);
                return Transition.to(s.withPtp(BridgeState.PtpPhase.LISTENING),
                        Effect.of(Effect.Kind.UI_RENDER));

            case PTP_STOPPED:
                if (s.ptp() == BridgeState.PtpPhase.STOPPED) return Transition.unchanged(s);
                // Listener gone ⇒ any session died with it.
                return Transition.to(s.withPtp(BridgeState.PtpPhase.STOPPED)
                        .withSession(BridgeState.PtpSessionPhase.CLOSED, 0, 0)
                        .withActiveTid(-1));

            case PTP_SESSION_OPENED:
                // OpenSession is legal only on a running bridge with a
                // listening server. Caller (PtpCommandHandler) decides the
                // response code — Reducer just gates the state transition.
                //
                // §1.6.2 — one TCP command channel = one Connection Number =
                // one session. When a session already exists the Reducer
                // returns unchanged; the caller then distinguishes:
                //   - same Connection Number → SESSION_ALREADY_OPEN (idempotent
                //     retry on the same link — PIMA 15740 §10.5.2)
                //   - different Connection Number → DEVICE_BUSY (standard
                //     §1.6.3 — responder limits concurrent sessions and tells
                //     the initiator to release the connection and retry later)
                if (s.service() != BridgeState.ServicePhase.RUNNING) return Transition.unchanged(s);
                if (s.ptp() != BridgeState.PtpPhase.LISTENING) return Transition.unchanged(s);
                if (e.value() <= 0) return Transition.unchanged(s);
                if (e.connectionNumber() <= 0) return Transition.unchanged(s);
                if (s.ptpSession() != BridgeState.PtpSessionPhase.CLOSED) return Transition.unchanged(s);
                return Transition.to(s.withSession(BridgeState.PtpSessionPhase.OPEN, e.value(), e.connectionNumber()),
                        Effect.of(Effect.Kind.UI_RENDER));

            case PTP_SESSION_CLOSED:
                if (s.ptpSession() != BridgeState.PtpSessionPhase.OPEN) return Transition.unchanged(s);
                // Closing a session implicitly ends any in-flight transaction.
                return Transition.to(s.withSession(BridgeState.PtpSessionPhase.CLOSED, 0, 0)
                        .withActiveTid(-1),
                        Effect.of(Effect.Kind.UI_RENDER));

            case PTP_TXN_BEGIN:
                // Only one streaming transaction at a time; BEGIN with a tid
                // already active (or without a session) is a no-op — the
                // caller answers DEVICE_BUSY in that case.
                if (s.ptpSession() != BridgeState.PtpSessionPhase.OPEN) return Transition.unchanged(s);
                if (s.activeTid() != -1 || e.value() <= 0) return Transition.unchanged(s);
                return Transition.to(s.withActiveTid(e.value()));

            case PTP_TXN_END:
                // Stale END (mismatched tid) is ignored — only the owner may
                // release the transaction slot.
                if (s.ptpSession() != BridgeState.PtpSessionPhase.OPEN) return Transition.unchanged(s);
                if (s.activeTid() != e.value()) return Transition.unchanged(s);
                return Transition.to(s.withActiveTid(-1));

            case MDNS_STARTING:
                if (s.mdns() != BridgeState.MdnsPhase.STOPPED) return Transition.unchanged(s);
                return Transition.to(s.withMdns(BridgeState.MdnsPhase.STARTING));

            case MDNS_STARTED:
                if (s.mdns() != BridgeState.MdnsPhase.STARTING) return Transition.unchanged(s);
                return Transition.to(s.withMdns(BridgeState.MdnsPhase.ANNOUNCING),
                        Effect.of(Effect.Kind.UI_RENDER));

            case MDNS_FAILED:
                // Only a pending/active responder can fail. A failure that lands
                // during teardown (STOPPING) must not resurrect the axis.
                if (s.mdns() != BridgeState.MdnsPhase.STARTING
                        && s.mdns() != BridgeState.MdnsPhase.ANNOUNCING) {
                    return Transition.unchanged(s);
                }
                return Transition.to(s.withMdns(BridgeState.MdnsPhase.FAILED),
                        Effect.of(Effect.Kind.UI_RENDER));

            case MDNS_STOPPED:
                if (s.mdns() == BridgeState.MdnsPhase.STOPPED) return Transition.unchanged(s);
                return Transition.to(s.withMdns(BridgeState.MdnsPhase.STOPPED));

            case SERVICE_STOP:
                if (s.service() == BridgeState.ServicePhase.DESTROYED
                        || s.service() == BridgeState.ServicePhase.STOPPING) return Transition.unchanged(s);
                // Idempotent from any other phase. ACTIVITY_EXIT makes the
                // Activity unbind BEFORE the Service is torn down (A7).
                return Transition.to(
                        s.withService(BridgeState.ServicePhase.STOPPING)
                                .withPtp(BridgeState.PtpPhase.STOPPING)
                                .withSession(BridgeState.PtpSessionPhase.CLOSED, 0, 0)
                                .withActiveTid(-1)
                                .withMdns(BridgeState.MdnsPhase.STOPPING)
                                .withWifi(BridgeState.WifiPhase.OFF)
                                .withApo(BridgeState.ApoPhase.NORMAL),
                        Effect.of(Effect.Kind.MDNS_STOP),
                        Effect.of(Effect.Kind.WIFI_DISABLE_AP),
                        Effect.of(Effect.Kind.APO_RESTORE),
                        Effect.of(Effect.Kind.ACTIVITY_EXIT),
                        Effect.of(Effect.Kind.UI_RENDER));

            case UI_STOP_ALL:
                return apply(s, BridgeEvent.of(BridgeEvent.Kind.SERVICE_STOP));

            case SERVICE_DESTROYED:
                if (s.service() != BridgeState.ServicePhase.STOPPING) return Transition.unchanged(s);
                return Transition.to(
                        s.with(BridgeState.ServicePhase.DESTROYED, BridgeState.WifiPhase.OFF,
                                BridgeState.PtpPhase.STOPPED, BridgeState.PtpSessionPhase.CLOSED,
                                BridgeState.MdnsPhase.STOPPED, BridgeState.ApoPhase.NORMAL,
                                null, null, 0, 0, -1),
                        Effect.of(Effect.Kind.UI_RENDER));

            default:
                return Transition.unchanged(s);
        }
    }

    /**
     * Endpoint-driven mDNS arm. A new/updated AP or STA endpoint only moves the
     * axis to STARTING when the responder is genuinely idle; if it is already
     * ANNOUNCING (i.e. serving answers — IP changed, second mode came up) the
     * axis stays there and the MDNS_START effect just re-subscribes the socket
     * on the new address. Nothing is broadcast on that transition.
     */
    private static BridgeState withMdnsStarting(BridgeState s) {
        BridgeState.MdnsPhase m = s.mdns();
        if (m == BridgeState.MdnsPhase.STOPPED || m == BridgeState.MdnsPhase.FAILED) {
            return s.withMdns(BridgeState.MdnsPhase.STARTING);
        }
        return s;
    }
}
