package io.github.fotlab.pmca.wifi;

import android.content.Context;
import android.net.NetworkInfo;

import io.github.fotlab.pmca.server.ServerLog;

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

    private Mode mode = Mode.OFF;
    /** True from startAp() until GROUP_CREATE_SUCCESS/FAILED — GO is being started. */
    private boolean apRequested = false;
    private final Context context;

    public final ApManager apManager;
    public final StaManager staManager;
    public final WifiStateMonitor monitor;

    /** Cached values from successful broadcast events. */
    private String currentSsid;
    private String currentIp;

    /** Optional log — set by PmcBridgeService. */
    private ServerLog log;

    /** Mode transition sink — PmcBridgeService uses it to manage APO. */
    public interface ModeListener {
        void onModeChanged(Mode mode);
    }
    private ModeListener modeListener;
    public void setModeListener(ModeListener l) { this.modeListener = l; }

    private void notifyModeChanged() {
        if (modeListener != null) modeListener.onModeChanged(mode);
    }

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
            // DIRECT_STATE_ENABLED → now safe to start GO. mode stays OFF
            // until onGroupCreated, so it cannot be used as "we asked for AP"
            // here — apRequested is the guard instead.
            synchronized (WifiModeController.this) {
                if (!apRequested || mode == Mode.AP) return;
                apRequested = false; // one-shot — never start GO twice
            }
            boolean ok = apManager.startGroupOwner();
            if (!ok && log != null) log.error("WiFi", "startGroupOwner() failed after DIRECT_STATE_ENABLED");
        }
        @Override public void onGroupCreated(String ssid, String psk, String goIp) {
            synchronized (WifiModeController.this) {
                mode = Mode.AP;
                currentSsid = ssid;
                currentIp   = goIp;
            }
            if (log != null) log.info("WiFi", "AP mode ready SSID=" + ssid + " IP=" + goIp);
            notifyModeChanged();
        }
        @Override public void onGroupCreateFailed() {
            synchronized (WifiModeController.this) {
                mode = Mode.OFF;
                currentSsid = null;
                currentIp = null;
            }
            if (log != null) log.error("WiFi", "AP mode FAILED — Group create failed");
            notifyModeChanged();
        }
        @Override public void onNetworkStateChanged(NetworkInfo.DetailedState state) {
            if (state == NetworkInfo.DetailedState.CONNECTED) {
                // Only claim STA mode if we requested it — if we know we're in AP, ignore
                synchronized (WifiModeController.this) {
                    if (mode == Mode.STA) {
                        currentSsid = IpAddressProvider.getCurrentSsid(context);
                        currentIp   = IpAddressProvider.getCurrentWifiIp(context);
                        if (log != null) log.info("WiFi", "STA connected SSID=" + currentSsid + " IP=" + currentIp);
                    }
                }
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
    // Public API — called from Service or Activity
    // ========================================================================

    public synchronized Mode getMode() { return mode; }

    /**
     * Switches AP mode on. Triggers the async sequence documented above.
     * Returns true if the sequence started; actual AP-ready status comes
     * later via {@code onGroupCreated} broadcast.
     */
    public synchronized boolean startAp() {
        switch (mode) {
            case AP:
                return true;
            case STA:
                if (log != null) log.info("WiFi", "tearing down STA to start AP");
                staManager.disconnect();
                break;
        }
        currentSsid = null;
        currentIp   = null;
        boolean ok = apManager.enableAp(true);
        if (ok) {
            // We don't know AP is up yet — wait for GROUP_CREATE_SUCCESS.
            // mode stays OFF so UI never claims AP-ready prematurely, but
            // apRequested lets onDirectEnabled() know this GO is ours.
            apRequested = true;
            if (log != null) log.info("WiFi", "AP enable sequence started — waiting for DIRECT_STATE_ENABLED → startGo");
        } else {
            if (log != null) log.error("WiFi", "AP enable sequence FAILED (DirectManager unavailable or Wifi off)");
        }
        return ok;
    }

    /** Switches STA mode on with given open SSID (sync enough for our use). */
    public synchronized boolean startStaOpen(String ssid) {
        boolean ok = staManager.connectOpen(ssid);
        if (ok) {
            mode = Mode.STA;
            currentSsid = ssid;
            currentIp   = IpAddressProvider.getCurrentWifiIp(context);
            if (log != null) log.info("WiFi", "STA connected SSID='" + ssid + "' IP=" + currentIp);
            notifyModeChanged();
        } else {
            if (log != null) log.error("WiFi", "STA connect FAILED ssid=" + ssid);
        }
        return ok;
    }

    /** Switches STA mode on with WPA/WPA2. */
    public synchronized boolean startStaWpa(String ssid, String psk) {
        boolean ok = staManager.connectWpa(ssid, psk);
        if (ok) {
            mode = Mode.STA;
            currentSsid = ssid;
            currentIp   = IpAddressProvider.getCurrentWifiIp(context);
            if (log != null) log.info("WiFi", "STA WPA connected SSID='" + ssid + "' IP=" + currentIp);
            notifyModeChanged();
        } else {
            if (log != null) log.error("WiFi", "STA WPA connect FAILED ssid=" + ssid);
        }
        return ok;
    }

    /** Tear down whatever mode is running. Idempotent. */
    public synchronized void stopAll() {
        String prevMode = mode.name();
        switch (mode) {
            case AP:
                apManager.enableAp(false);
                break;
            case STA:
                staManager.disconnect();
                break;
        }
        mode = Mode.OFF;
        apRequested = false;
        currentSsid = null;
        currentIp   = null;
        if (log != null) log.info("WiFi", prevMode + " → OFF");
        notifyModeChanged();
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
    public synchronized String currentIp() {
        if (mode == Mode.AP) return ApManager.GO_IP_ADDRESS;
        if (mode == Mode.STA) return currentIp;
        return null;
    }

    /** Returns the current SSID or GO pre-shared SSID, or null. */
    public synchronized String currentSsid() {
        if (currentSsid != null) return currentSsid;
        if (mode == Mode.AP) return apManager.readSsid();
        if (mode == Mode.STA) return IpAddressProvider.getCurrentSsid(context);
        return null;
    }
}
