package io.github.fotlab.pmca.wifi;

import android.content.Context;
import android.net.NetworkInfo;
import android.net.wifi.WifiManager;

import com.sony.wifi.direct.DirectConfiguration;
import com.sony.wifi.direct.DirectManager;

import java.util.List;

import io.github.fotlab.pmca.server.ServerLog;
import io.github.fotlab.pmca.state.BridgeEvent;
import io.github.fotlab.pmca.state.BridgeState;
import io.github.fotlab.pmca.state.StateStore;

/**
 * Top-level WiFi controller combining mode state (OFF/AP/STA) with
 * Sony DirectManager async broadcast callbacks.
 *
 * <p>All Sony API calls are strong-typed against the compileOnly stub.
 * Real DirectManager + DirectConfiguration come from /system/framework/wifi-direct.jar
 * on the camera bootclasspath — same mechanism as Gpelibrary and DisplayManager.
 *
 * <p>AP enable sequence — parity with PMCADemo WifiDirectActivity:
 * <pre>
 *   startAp() → WiFi on → DirectManager.setDirectEnabled(true)
 *   → DIRECT_STATE_ENABLED broadcast → DirectManager.getConfigurations()
 *   → lastConfig.getNetworkId() → DirectManager.startGo(id)
 *   → GROUP_CREATE_SUCCESS broadcast → SSID/PSK known
 * </pre>
 *
 * <p>Thread safety: startAp/startStaOpen/stopAll called from UI thread;
 * Listener callbacks fire on main looper. All state mutations are
 * synchronized on {@code this} for cross-thread safety.
 */
public class WifiModeController {

    /** Sony DirectManager GO (Group Owner) default IP address — PTP protocol constant, not Sony API. */
    public static final String GO_IP_ADDRESS = "192.168.122.1";

    public enum Mode { OFF, AP, STA }

    private final Context context;
    private StateStore store;
    private StaManager staManager;
    private WifiStateMonitor monitor;
    private DirectManager directManager;
    private ServerLog log;

    public void setStore(StateStore s) { this.store = s; }

    private BridgeState snap() {
        return store != null ? store.snapshot() : BridgeState.initial();
    }
    private void emit(BridgeEvent e) {
        if (store != null) store.dispatch(e);
    }

    public void setLog(ServerLog log) {
        this.log = log;
        monitor.setLog(log);
    }

    /** Resolves DirectManager once via context.getSystemService. */
    public synchronized boolean initDirect() {
        if (directManager != null) return true;
        try {
            directManager = (DirectManager) context.getSystemService(DirectManager.WIFI_DIRECT_SERVICE);
            if (directManager == null) {
                if (log != null) log.error("WiFi", "DirectManager service not found");
                return false;
            }
            return true;
        } catch (Throwable t) {
            if (log != null) log.error("WiFi", "DirectManager init FAILED: " + t.getMessage());
            return false;
        }
    }

    /** Internal Listener implementation — bridges broadcasts to mode state. */
    private final WifiStateMonitor.Listener listener = new WifiStateMonitor.Listener() {
        @Override public void onWifiStateChanged(int state) { }
        @Override public void onDirectStateChanged(int state) { }
        @Override public void onDirectEnabled() {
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
            if (log != null) log.info("WiFi", "Client joined AP: " + mac + " (PTP server at " + GO_IP_ADDRESS + ":15740)");
        }
        @Override public void onStationDisconnected(String mac) {
            if (log != null) log.info("WiFi", "Client left AP: " + mac);
        }
    };

    public WifiModeController(Context ctx) {
        this.context = ctx.getApplicationContext();
        this.staManager = new StaManager(this.context);
        this.monitor = new WifiStateMonitor(this.context);
        monitor.addListener(listener);
    }

    // ========================================================================
    // Public API — direct strong-type Sony calls (no wrapper)
    // ========================================================================

    /** enableAp — enable or disable Sony Direct subsystem. */
    public synchronized boolean enableAp(boolean enable) {
        if (!initDirect()) return false;
        try {
            WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return false;

            if (enable) {
                if (!wm.isWifiEnabled()) { wm.setWifiEnabled(true); }
                boolean r = directManager.setDirectEnabled(true);
                if (log != null) log.info("WiFi", "DirectManager.setDirectEnabled(true) → " + r);
                return r;
            } else {
                try { directManager.removeGroup(); } catch (Throwable ignored) {}
                boolean r = directManager.setDirectEnabled(false);
                if (log != null) log.info("WiFi", "DirectManager.setDirectEnabled(false) → " + r);
                return r;
            }
        } catch (Throwable t) {
            if (log != null) log.error("WiFi", "enableAp(" + enable + ") FAILED: " + t.getMessage());
            return false;
        }
    }

    /** startGroupOwner — pick last configuration and bring up the GO. */
    public synchronized boolean startGroupOwner() {
        if (!initDirect()) return false;
        try {
            List<DirectConfiguration> configs = directManager.getConfigurations();
            if (configs == null || configs.isEmpty()) {
                if (log != null) log.error("WiFi", "DirectManager.getConfigurations() returned empty");
                return false;
            }
            DirectConfiguration last = configs.get(configs.size() - 1);
            int networkId = last.getNetworkId();
            boolean r = directManager.startGo(networkId);
            if (log != null) log.info("WiFi", "DirectManager.startGo(networkId=" + networkId + ") → " + r);
            return r;
        } catch (Throwable t) {
            if (log != null) log.error("WiFi", "startGroupOwner FAILED: " + t.getMessage());
            return false;
        }
    }

    /** Convenience: last DirectConfiguration.getSsid() for UI display. */
    public String readSsid() {
        if (!initDirect() || directManager == null) return null;
        try {
            List<DirectConfiguration> configs = directManager.getConfigurations();
            if (configs == null || configs.isEmpty()) return null;
            return configs.get(configs.size() - 1).getSsid();
        } catch (Throwable t) { return null; }
    }

    // ========================================================================
    // State transitions — read from StateStore
    // ========================================================================

    public Mode getMode() {
        BridgeState.WifiPhase w = snap().wifi();
        if (w == BridgeState.WifiPhase.AP_READY) return Mode.AP;
        if (w == BridgeState.WifiPhase.STA_CONNECTING || w == BridgeState.WifiPhase.STA_READY) return Mode.STA;
        return Mode.OFF;
    }

    public boolean startAp() {
        BridgeState next = snap();
        if (next.wifi() == BridgeState.WifiPhase.STA_READY
                || next.wifi() == BridgeState.WifiPhase.STA_CONNECTING) {
            if (log != null) log.info("WiFi", "tearing down STA to start AP");
            staManager.disconnect();
        }
        emit(BridgeEvent.of(BridgeEvent.Kind.UI_AP_REQUEST));
        return snap().wifi() == BridgeState.WifiPhase.ENABLE_PENDING;
    }

    public boolean startStaOpen(String ssid) {
        boolean ok = staManager.connectOpen(ssid);
        if (ok) recordStaConnect(ssid);
        else if (log != null) log.error("WiFi", "STA connect FAILED ssid=" + ssid);
        return ok;
    }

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

    public void stopAll() {
        BridgeState.WifiPhase prev = snap().wifi();
        if (prev == BridgeState.WifiPhase.AP_READY
                || prev == BridgeState.WifiPhase.GROUP_PENDING
                || prev == BridgeState.WifiPhase.ENABLE_PENDING) {
            enableAp(false);
        } else if (prev == BridgeState.WifiPhase.STA_READY
                || prev == BridgeState.WifiPhase.STA_CONNECTING) {
            staManager.disconnect();
        }
        emit(BridgeEvent.of(BridgeEvent.Kind.SERVICE_STOP));
        if (log != null) log.info("WiFi", prev + " → STOPPING");
    }

    public void startMonitoring() { monitor.start(); }
    public void stopMonitoring()  { monitor.stop(); }

    // ========================================================================
    // Read-only snapshot for UI / mDNS / PTP server
    // ========================================================================

    public String currentIp() {
        BridgeState s = snap();
        if (s.wifi() == BridgeState.WifiPhase.AP_READY) return GO_IP_ADDRESS;
        if (s.wifi() == BridgeState.WifiPhase.STA_READY) return s.ip();
        return null;
    }

    public String currentSsid() {
        BridgeState s = snap();
        if (s.ssid() != null) return s.ssid();
        if (s.wifi() == BridgeState.WifiPhase.AP_READY) return readSsid();
        if (s.wifi() == BridgeState.WifiPhase.STA_READY) return IpAddressProvider.getCurrentSsid(context);
        return null;
    }

    // Package-access for EffectExecutor — these are the same 3 calls that
    // ApManager used to wrap, now direct on DirectManager.
    boolean effectEnableAp()   { return enableAp(true); }
    void    effectDisableAp()  { enableAp(false); }
    boolean effectStartGo()    { return startGroupOwner(); }
}
