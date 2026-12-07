package io.github.fotlab.pmca.wifi;

import android.content.Context;
import android.net.wifi.WifiManager;

import com.sony.wifi.direct.DirectConfiguration;
import com.sony.wifi.direct.DirectManager;

import java.util.List;

import io.github.fotlab.pmca.server.ServerLog;

/**
 * Starts the camera's Direct (AP) mode so a PTP/IP client can connect
 * directly without a surrounding router.
 *
 * <p>Sony PMCA devices (ILCE-7 / ILCE-7 II / etc.) expose WiFi Direct via the
 * proprietary {@code com.sony.wifi.direct.DirectManager} system service. The
 * enable sequence — verified against PMCADemo which is known to work on real
 * devices — is:
 *
 * <ol>
 *   <li>{@code wifiManager.setWifiEnabled(true)}  — WiFi must be on first</li>
 *   <li>{@code directManager.setDirectEnabled(true)} — enables Direct subsystem</li>
 *   <li>Wait for {@code DIRECT_STATE_ENABLED} broadcast</li>
 *   <li>{@code directManager.getConfigurations()} — fetch pre-shared GO configs</li>
 *   <li>{@code directManager.startGo(networkId)} — bring up the Group Owner</li>
 *   <li>Wait for {@code GROUP_CREATE_SUCCESS} broadcast — then SSID/PSK known</li>
 * </ol>
 *
 * <p>All Sony API calls are strong-typed against the compileOnly stub. The
 * real DirectManager + DirectConfiguration implementations come from
 * /system/framework/wifi-direct.jar on the camera's bootclasspath — same
 * mechanism as Gpelibrary and DisplayManager.
 *
 * <p>Async model: {@link #enableAp(boolean)} starts the sequence. The caller
 * registers a {@link WifiStateMonitor.Listener} to receive
 * {@code onGroupCreated(ssid, psk)} or {@code onGroupCreateFailed()} callbacks.
 * This class never blocks waiting for broadcast state.
 */
public class ApManager {

    /** Sony DirectManager GO (Group Owner) default IP address. */
    public static final String GO_IP_ADDRESS = "192.168.122.1";

    private final Context context;

    private DirectManager directManager;
    private volatile boolean initialized = false;

    private ServerLog log;
    public void setLog(ServerLog log) { this.log = log; }

    public ApManager(Context ctx) {
        this.context = ctx.getApplicationContext();
    }

    /**
     * Resolves DirectManager via {@code context.getSystemService(WIFI_DIRECT_SERVICE)}.
     * Returns true if DirectManager is available (Sony PMCA device).
     * Called implicitly by {@link #enableAp(boolean)} if not yet initialized.
     */
    public synchronized boolean init() {
        if (initialized) return directManager != null;
        try {
            Object svc = context.getSystemService(DirectManager.WIFI_DIRECT_SERVICE);
            directManager = (DirectManager) svc;
            initialized = true;
            if (directManager == null) {
                if (log != null) log.error("WiFi", "DirectManager service not found — not a Sony PMCA device");
                return false;
            }
            if (log != null) log.info("WiFi", "DirectManager initialized OK");
            return true;
        } catch (Throwable t) {
            initialized = true;
            if (log != null) log.error("WiFi", "DirectManager init FAILED: " + t.getMessage());
            return false;
        }
    }

    // ========================================================================
    // Public API — called by WifiModeController
    // ========================================================================

    /**
     * Begins the "enable Direct → start GO" sequence. Async: caller must
     * have registered a {@link WifiStateMonitor.Listener} to receive
     * {@code onGroupCreated(ssid, psk)} or {@code onGroupCreateFailed()}.
     *
     * Returns true if the sequence was started; false if DirectManager
     * is unavailable (non-Sony device) or WiFi is off.
     */
    public synchronized boolean enableAp(boolean enable) {
        if (!init()) return false;

        try {
            WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return false;

            if (enable) {
                if (!wm.isWifiEnabled()) {
                    wm.setWifiEnabled(true);
                    if (log != null) log.info("WiFi", "setWifiEnabled(true)");
                }
                boolean result = directManager.setDirectEnabled(true);
                if (log != null) log.info("WiFi", "DirectManager.setDirectEnabled(true) → " + result);
                return result;
            } else {
                try {
                    directManager.removeGroup();
                    if (log != null) log.info("WiFi", "DirectManager.removeGroup()");
                } catch (Throwable ignored) {}
                boolean result = directManager.setDirectEnabled(false);
                if (log != null) log.info("WiFi", "DirectManager.setDirectEnabled(false) → " + result);
                return result;
            }
        } catch (Throwable t) {
            if (log != null) log.error("WiFi", "enableAp(" + enable + ") FAILED: " + t.getMessage());
            return false;
        }
    }

    /**
     * Step 4 of the enable sequence — called by WifiStateMonitor when
     * DIRECT_STATE_ENABLED fires. Picks the last configuration from
     * DirectManager.getConfigurations() and calls startGo(networkId).
     * Returns true if startGo was initiated (async, waits GROUP_CREATE_SUCCESS).
     */
    public synchronized boolean startGroupOwner() {
        if (!init() || directManager == null) return false;
        try {
            List<DirectConfiguration> configs = directManager.getConfigurations();
            if (configs == null || configs.isEmpty()) {
                if (log != null) log.error("WiFi", "DirectManager.getConfigurations() returned empty");
                return false;
            }
            DirectConfiguration lastConfig = configs.get(configs.size() - 1);
            int networkId = lastConfig.getNetworkId();
            boolean result = directManager.startGo(networkId);
            if (log != null) log.info("WiFi", "DirectManager.startGo(networkId=" + networkId + ") → " + result);
            return result;
        } catch (Throwable t) {
            if (log != null) log.error("WiFi", "startGroupOwner FAILED: " + t.getMessage());
            return false;
        }
    }

    /** Returns true if Direct is currently enabled (best-effort, no broadcast needed). */
    public boolean isDirectEnabled() {
        if (!initialized || directManager == null) return false;
        try { return directManager.isDirectEnabled(); }
        catch (Throwable t) { return false; }
    }

    /**
     * Convenience: reads the network SSID from the last DirectConfiguration.
     * Useful for UI display even before GO is fully up.
     */
    public String readSsid() {
        if (!init() || directManager == null) return null;
        try {
            List<DirectConfiguration> configs = directManager.getConfigurations();
            if (configs == null || configs.isEmpty()) return null;
            return configs.get(configs.size() - 1).getSsid();
        } catch (Throwable t) { return null; }
    }
}
