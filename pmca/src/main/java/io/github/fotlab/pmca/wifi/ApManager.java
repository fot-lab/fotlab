package io.github.fotlab.pmca.wifi;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.lang.reflect.Method;
import java.util.List;

import io.github.fotlab.pmca.server.ServerLog;

/**
 * Starts the camera's Direct (AP) mode so a PTP/IP client can connect
 * directly without a surrounding router.
 *
 * <p>Sony PMCA devices (ILCE-7 / ILCE-7 II / etc.) expose WiFi Direct via the
 * proprietary {@code com.sony.wifi.direct.DirectManager} system service. The
 * correct enable sequence — verified against PMCADemo which is known to
 * work on real devices — is:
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
 * <p>This class uses reflection for ALL DirectManager calls because pmca
 * does NOT depend on OpenMemories-Framework compile stubs (we build
 * standalone with AGP 2.2.3 / JDK 8 / compileSdk 10 — the stub .j files
 * can't link). Every method we need is looked up and cached in {@link #init()}.
 * If DirectManager is not present at runtime (non-Sony device), we report
 * failure and stop. NO reflection fallback to WifiManager hidden APIs —
 * Sony PMCA doesn't expose {@code setWifiApEnabled}.
 *
 * <p>Async model: {@link #enableAp(boolean)} starts the sequence. The caller
 * registers a {@link WifiStateMonitor.Listener} on the monitor to receive
 * {@code onGroupCreated(ssid, psk)} or {@code onGroupCreateFailed()} callbacks.
 * This class never blocks waiting for broadcast state.
 */
public class ApManager {

    /** Sony DirectManager GO (Group Owner) default IP address. */
    public static final String GO_IP_ADDRESS = "192.168.122.1";

    private final Context context;

    // Reflective references — all lazily resolved in init()
    private Object directManager;                    // com.sony.wifi.direct.DirectManager instance
    private Method  setDirectEnabledMethod;          // setDirectEnabled(boolean)Z
    private Method  getConfigurationsMethod;         // getConfigurations()Ljava/util/List;
    private Method  startGoMethod;                   // startGo(I)Z
    private Method  removeGroupMethod;               // removeGroup()Z
    private Method  isDirectEnabledMethod;           // isDirectEnabled()Z

    private volatile boolean initialized = false;
    private ServerLog log;
    public void setLog(ServerLog log) { this.log = log; }

    public ApManager(Context ctx) {
        this.context = ctx.getApplicationContext();
    }

    /**
     * Resolves DirectManager service + caches all method references.
     * Returns true if DirectManager is available (Sony PMCA device).
     * Called implicitly by {@link #enableAp(boolean)} if not yet initialized.
     */
    public synchronized boolean init() {
        if (initialized) return directManager != null;

        try {
            // Sony service name — see DirectManager.WIFI_DIRECT_SERVICE = "wifi-direct"
            Method getSystemService = Context.class.getMethod("getSystemService", String.class);
            directManager = getSystemService.invoke(context, "wifi-direct");
            if (directManager == null) {
                if (log != null) log.error("WiFi", "DirectManager service not found — not a Sony PMCA device");
                initialized = true;
                return false;
            }

            Class<?> cls = directManager.getClass();
            setDirectEnabledMethod  = cls.getMethod("setDirectEnabled", boolean.class);
            getConfigurationsMethod = cls.getMethod("getConfigurations");
            startGoMethod           = cls.getMethod("startGo", int.class);
            removeGroupMethod       = cls.getMethod("removeGroup");
            isDirectEnabledMethod   = cls.getMethod("isDirectEnabled");

            initialized = true;
            if (log != null) log.info("WiFi", "DirectManager initialized OK");
            return true;
        } catch (Throwable t) {
            if (log != null) log.error("WiFi", "DirectManager init FAILED: " + t.getMessage());
            initialized = true;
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
                // Step 1: WiFi must be on before DirectManager
                if (!wm.isWifiEnabled()) {
                    wm.setWifiEnabled(true);
                    if (log != null) log.info("WiFi", "setWifiEnabled(true)");
                }
                // Step 2: enable Direct — async, waits DIRECT_STATE_ENABLED broadcast
                Boolean result = (Boolean) setDirectEnabledMethod.invoke(directManager, true);
                if (log != null) log.info("WiFi", "DirectManager.setDirectEnabled(true) → " + result);
                return result != null && result;
            } else {
                // Stop GO if running, then disable Direct
                try {
                    Object r1 = removeGroupMethod.invoke(directManager);
                    if (log != null) log.info("WiFi", "DirectManager.removeGroup() → " + r1);
                } catch (Throwable ignored) {}
                Boolean r2 = (Boolean) setDirectEnabledMethod.invoke(directManager, false);
                if (log != null) log.info("WiFi", "DirectManager.setDirectEnabled(false) → " + r2);
                return r2 != null && r2;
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
    @SuppressWarnings("unchecked")
    public synchronized boolean startGroupOwner() {
        if (!init() || directManager == null) return false;
        try {
            List<Object> configs = (List<Object>) getConfigurationsMethod.invoke(directManager);
            if (configs == null || configs.isEmpty()) {
                if (log != null) log.error("WiFi", "DirectManager.getConfigurations() returned empty");
                return false;
            }
            Object lastConfig = configs.get(configs.size() - 1);

            // DirectConfiguration.getNetworkId()I
            Method getNetworkId = lastConfig.getClass().getMethod("getNetworkId");
            int networkId = (Integer) getNetworkId.invoke(lastConfig);

            Boolean result = (Boolean) startGoMethod.invoke(directManager, networkId);
            if (log != null) log.info("WiFi", "DirectManager.startGo(networkId=" + networkId + ") → " + result);
            return result != null && result;
        } catch (Throwable t) {
            if (log != null) log.error("WiFi", "startGroupOwner FAILED: " + t.getMessage());
            return false;
        }
    }

    /** Returns true if Direct is currently enabled (best-effort, no broadcast needed). */
    public boolean isDirectEnabled() {
        if (!initialized || directManager == null) return false;
        try {
            Boolean b = (Boolean) isDirectEnabledMethod.invoke(directManager);
            return b != null && b;
        } catch (Throwable t) { return false; }
    }

    /**
     * Convenience: reads the network SSID from the last DirectConfiguration.
     * Useful for UI display even before GO is fully up.
     */
    @SuppressWarnings("unchecked")
    public String readSsid() {
        if (!init() || directManager == null) return null;
        try {
            List<Object> configs = (List<Object>) getConfigurationsMethod.invoke(directManager);
            if (configs == null || configs.isEmpty()) return null;
            Object cfg = configs.get(configs.size() - 1);
            Method m = cfg.getClass().getMethod("getSsid");
            return (String) m.invoke(cfg);
        } catch (Throwable t) { return null; }
    }
}
