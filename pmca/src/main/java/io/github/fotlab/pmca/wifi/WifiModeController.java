package io.github.fotlab.pmca.wifi;

import android.content.Context;
import android.net.NetworkInfo;

import io.github.fotlab.pmca.server.ServerLog;
import io.github.fotlab.pmca.state.BridgeEvent;
import io.github.fotlab.pmca.state.BridgeState;
import io.github.fotlab.pmca.state.StateStore;

/**
 * Top-level WiFi controller combining mode state (OFF/AP/STA) with
 * Sony DirectManager async broadcast callbacks.
 *
 * <p>AP enable sequence — now correct per PMCADemo-verified flow:
 * <pre>
 *   WifiModeController.startAp()
 *     → apManager.enableAp(true)                 [sync: wifi on, setDirectEnabled(true)]
 *     → WifiStateMonitor                         [async: broadcast fires]
 *         onDirectEnabled()
 *           → apManager.startGroupOwner()        [sync: getConfigurations + startGo]
 *         onGroupCreated(ssid, psk, goIp)
 *           → mode = AP, cache ssid/ip          [async: GO up, ready for clients]
 * </pre>
 *
 * <p>STA sequence — simpler (WifiManager is synchronous enough for our use):
 * <pre>
 *   WifiModeController.startStaOpen(ssid)
 *     → staManager.connectOpen(ssid)            [sync: addNetwork + enableNetwork]
 *     → WifiStateMonitor.onNetworkStateChanged(CONNECTED)
 *         → mode = STA, cache ssid/ip           [async: DHCP complete]
 * </pre>
 *
 * <p>Thread safety: startAp/startStaOpen/stopAll called from UI thread;
 * Listener callbacks fire on main looper. All state mutations are
 * synchronized on {@code this} for cross-thread safety.
 */
public class WifiModeController {

    public enum Mode { OFF, AP, STA }

    /**
     * No local `mode` / `apRequested` copy: the StateStore snapshot is the
     * single source of truth (audit A9). A late broadcast cannot resurrect
     * AP state because the reducer guards on phase.
     */
    private final Context context;
    private StateStore store;

    public final ApManager apManager;
    public final StaManager staManager;
    public final WifiStateMonitor monitor;

    /** Optional log — set by PmcBridgeService. */
    private ServerLog log;

    public void setStore(StateStore s) { this.store = s; }

    private BridgeState snap() {
        return store != null ? store.snapshot() : BridgeState.initial();
    }

    private void emit(BridgeEvent e) {
        if (store != null) store.dispatch(e);
    }

    /**
     * APO is no longer driven by a mode listener. It is an Effect of the
     * WIFI_GROUP_OK / WIFI_GROUP_FAIL / SERVICE_STOP transitions, executed
     * once by PmcBridgeService's EffectExecutor (single writer).
     */
    public void setLog(ServerLog log) {
        this.log = log;
        apManager.setLog(log);
        monitor.setLog(log);
    }

    /** Internal Listener implementation — bridges broadcasts to mode state. */
    private final WifiStateMonitor.Listener listener = new WifiStateMonitor.Listener() {
        @Override public void onWifiStateChanged(int state) { /* log only, Monitor handles */ }
        @Override public void onDirectStateChanged(int state) { /* log only */ }
        @Override public void onDirectEnabled() {
            // Phase guard lives in the reducer: only ENABLE_PENDING may start GO.
            // Duplicate DIRECT_STATE_ENABLED broadcasts are naturally ignored.
            emit(BridgeEvent.of(BridgeEvent.Kind.WIFI_DIRECT_ENABLED));
        }
        @Override public void onGroupCreated(String ssid, String psk, String goIp) {
            emit(BridgeEvent.groupOk(ssid, goIp));
            if (log != null) log.info("WiFi", "AP mode ready SSID=" + ssid + " IP=" + goIp);
        }
        @Override public void onGroupCreateFailed() {
            emit(BridgeEvent.of(BridgeEvent.Kind.WIFI_GROUP_FAIL));
            if (log != null) log.error("WiFi", "AP mode FAILED — Group create failed");
        }
        @Override public void onNetworkStateChanged(NetworkInfo.DetailedState state) {
            if (state != NetworkInfo.DetailedState.CONNECTED) return;
            if (snap().wifi() != BridgeState.WifiPhase.STA_CONNECTING) return;
            String ssid = IpAddressProvider.getCurrentSsid(context);
            String ip = IpAddressProvider.getCurrentWifiIp(context);
            if (ip != null) {
                emit(BridgeEvent.staIp(ssid, ip));
                if (log != null) log.info("WiFi", "STA connected SSID=" + ssid + " IP=" + ip);
            }
        }
        @Override public void onStationConnected(String mac) {
            if (log != null) log.info("WiFi", "Client joined AP: " + mac + " (PTP server at " + ApManager.GO_IP_ADDRESS + ":15740)");
        }
        @Override public void onStationDisconnected(String mac) {
            if (log != null) log.info("WiFi", "Client left AP: " + mac);
        }
    };

    public WifiModeController(Context ctx) {
        this.context = ctx.getApplicationContext();
        this.apManager = new ApManager(this.context);
        this.staManager = new StaManager(this.context);
        this.monitor = new WifiStateMonitor(this.context);
        monitor.addListener(listener);
    }

    // ========================================================================
    // Public API — all state read from / written to the StateStore
    // ========================================================================

    /** Derived from the single source of truth — no cached copy. */
    public Mode getMode() {
        BridgeState.WifiPhase w = snap().wifi();
        if (w == BridgeState.WifiPhase.AP_READY) return Mode.AP;
        if (w == BridgeState.WifiPhase.STA_CONNECTING || w == BridgeState.WifiPhase.STA_READY) return Mode.STA;
        return Mode.OFF;
    }

    /**
     * Requests AP mode. The reducer decides whether the request is legal;
     * the actual AP-ready state arrives later via WIFI_GROUP_OK.
     */
    public boolean startAp() {
        BridgeState next = snap();
        // Tear down STA first if needed (side effect, not state mutation).
        if (next.wifi() == BridgeState.WifiPhase.STA_READY
                || next.wifi() == BridgeState.WifiPhase.STA_CONNECTING) {
            if (log != null) log.info("WiFi", "tearing down STA to start AP");
            staManager.disconnect();
        }
        emit(BridgeEvent.of(BridgeEvent.Kind.UI_AP_REQUEST));
        return snap().wifi() == BridgeState.WifiPhase.ENABLE_PENDING;
    }

    /** Switches STA mode on with given open SSID. */
    public boolean startStaOpen(String ssid) {
        boolean ok = staManager.connectOpen(ssid);
        if (ok) recordStaConnect(ssid);
        else if (log != null) log.error("WiFi", "STA connect FAILED ssid=" + ssid);
        return ok;
    }

    /** Switches STA mode on with WPA/WPA2. */
    public boolean startStaWpa(String ssid, String psk) {
        boolean ok = staManager.connectWpa(ssid, psk);
        if (ok) recordStaConnect(ssid);
        else if (log != null) log.error("WiFi", "STA WPA connect FAILED ssid=" + ssid);
        return ok;
    }

    private void recordStaConnect(String ssid) {
        String ip = IpAddressProvider.getCurrentWifiIp(context);
        if (ip != null) emit(BridgeEvent.staIp(ssid, ip));
        if (log != null) log.info("WiFi", "STA connected SSID='" + ssid + "' IP=" + ip);
    }

    /** Tear down whatever mode is running. Idempotent — no local state to clear. */
    public void stopAll() {
        BridgeState.WifiPhase prev = snap().wifi();
        if (prev == BridgeState.WifiPhase.AP_READY
                || prev == BridgeState.WifiPhase.GROUP_PENDING
                || prev == BridgeState.WifiPhase.ENABLE_PENDING) {
            apManager.enableAp(false);
        } else if (prev == BridgeState.WifiPhase.STA_READY
                || prev == BridgeState.WifiPhase.STA_CONNECTING) {
            staManager.disconnect();
        }
        // SERVICE_STOP drives the reducer to STOPPING; the final state is
        // committed by SERVICE_DESTROYED after all resources are released.
        emit(BridgeEvent.of(BridgeEvent.Kind.SERVICE_STOP));
        if (log != null) log.info("WiFi", prev + " → STOPPING");
    }

    /** Start the broadcast monitor — call from Service.onCreate or Activity.onResume. */
    public void startMonitoring() { monitor.start(); }

    /** Stop the broadcast monitor — call from Service.onDestroy or Activity.onPause. */
    public void stopMonitoring() { monitor.stop(); }

    // ========================================================================
    // Read-only snapshot for UI / mDNS / PTP server
    // ========================================================================

    /**
     * Returns the device's current IP address on the WiFi interface.
     * In AP mode this is always Sony's hard-coded GO address 192.168.122.1.
     * In STA mode we read from WifiManager.getConnectionInfo().
     * Returns null if neither mode is up.
     */
    public String currentIp() {
        BridgeState s = snap();
        if (s.wifi() == BridgeState.WifiPhase.AP_READY) return ApManager.GO_IP_ADDRESS;
        if (s.wifi() == BridgeState.WifiPhase.STA_READY) return s.ip();
        return null;
    }

    /** Returns the current SSID or GO pre-shared SSID, or null. */
    public String currentSsid() {
        BridgeState s = snap();
        if (s.ssid() != null) return s.ssid();
        if (s.wifi() == BridgeState.WifiPhase.AP_READY) return apManager.readSsid();
        if (s.wifi() == BridgeState.WifiPhase.STA_READY) return IpAddressProvider.getCurrentSsid(context);
        return null;
    }
}
