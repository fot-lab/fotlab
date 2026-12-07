package io.github.fotlab.pmca.wifi;

import android.content.Context;

import io.github.fotlab.pmca.server.ServerLog;

/**
 * Top-level WiFi controller with mode state.
 *
 * <p>Valid mode transitions (valid = allowed, any other = rejected silently):
 *
 * <pre>
 *      ┌──── AP mode (camera connects to us)
 *      │
 * OFF ─┤
 *      │
 *      └──── STA mode (we join an existing WiFi)
 * </pre>
 *
 * Switching from AP → STA or STA → AP is a soft teardown + restart (AP must
 * stop before STA starts, and vice versa — Android WifiManager can't be both).
 *
 * <p>Thread safety: start/stop/switch are called from MainActivity's UI
 * thread; state is read from UI thread only. Synchronize on {@code this}
 * for robustness.
 */
public class WifiModeController {

    public enum Mode { OFF, AP, STA }

    private Mode mode = Mode.OFF;
    private final Context context;
    private ApManager apManager;
    private StaManager staManager;

    /** Optional log — set by PmcBridgeService. */
    private ServerLog log;
    public void setLog(ServerLog log) { this.log = log; }

    public WifiModeController(Context ctx) {
        this.context = ctx.getApplicationContext();
        this.apManager = new ApManager(this.context);
        this.staManager = new StaManager(this.context);
    }

    public synchronized Mode getMode() { return mode; }

    /**
     * Switches AP mode on, tearing down any prior STA connection first.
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
        boolean ok = apManager.startAp();
        if (ok) {
            mode = Mode.AP;
            if (log != null) log.info("WiFi", "AP mode started");
        } else {
            if (log != null) log.error("WiFi", "AP mode start FAILED (DirectManager + reflection both failed)");
        }
        return ok;
    }

    /** Switches STA mode on with given open SSID. */
    public synchronized boolean startStaOpen(String ssid) {
        switch (mode) {
            case AP:
                if (log != null) log.info("WiFi", "tearing down AP to start STA");
                apManager.stopAp();
                break;
            case STA:
                return true;
        }
        boolean ok = staManager.connectOpen(ssid);
        if (ok) {
            mode = Mode.STA;
            if (log != null) log.info("WiFi", "STA mode connected to open SSID '" + ssid + "'");
        } else {
            if (log != null) log.error("WiFi", "STA connect FAILED ssid=" + ssid);
        }
        return ok;
    }

    /** Switches STA mode on with WPA/WPA2. */
    public synchronized boolean startStaWpa(String ssid, String psk) {
        switch (mode) {
            case AP: apManager.stopAp(); break;
            case STA: return true;
        }
        boolean ok = staManager.connectWpa(ssid, psk);
        if (ok) {
            mode = Mode.STA;
            if (log != null) log.info("WiFi", "STA mode connected to WPA SSID '" + ssid + "'");
        } else {
            if (log != null) log.error("WiFi", "STA WPA connect FAILED ssid=" + ssid);
        }
        return ok;
    }

    /** Tear down whatever mode is running. */
    public synchronized void stopAll() {
        String prevMode = mode.name();
        switch (mode) {
            case AP: apManager.stopAp(); break;
            case STA: staManager.disconnect(); break;
        }
        mode = Mode.OFF;
        if (log != null) log.info("WiFi", prevMode + " → OFF");
    }

    // ========================================================================
    // Read-only snapshot for UI
    // ========================================================================

    /** Returns the device's current IP address on the WiFi interface, or null. */
    public String currentIp() {
        return IpAddressProvider.getCurrentWifiIp(context);
    }

    /** Returns the current SSID (AP or STA), or null. */
    public String currentSsid() {
        return IpAddressProvider.getCurrentSsid(context);
    }
}
