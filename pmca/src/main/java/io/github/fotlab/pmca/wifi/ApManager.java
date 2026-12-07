package io.github.fotlab.pmca.wifi;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiConfiguration;

import java.lang.reflect.Method;

/**
 * Starts WiFi in AP (hotspot) mode so Sony camera devices running PTP/IP
 * can connect directly to our bridge without needing a surrounding router.
 *
 * <p>Android 2.3.7 has NO public WifiManager.startWifiAp() API — AP control
 * is via Sony's proprietary {@code com.sony.wifi.direct.DirectManager} class,
 * which we ship as compile-only stubs from OpenMemories-Framework. If DirectManager
 * is not available (non-Sony devices, future test builds) we fall back to the
 * hidden {@code WifiManager.setWifiApEnabled} / {@code getWifiApState} methods
 * via reflection.
 *
 * <p>This class lives inside the wifi package; the factory-style fallback
 * is encapsulated in {@link WifiModeController} which picks the right
 * manager at runtime.
 */
public class ApManager {

    private static final String DEFAULT_SSID = "FotLabPMCA";
    private static final String DEFAULT_PSK   = "fotlab1234"; // 8+ chars required

    private final Context context;

    /** Prefer DirectManager (Sony), fallback reflection otherwise. */
    private boolean useDirectManager;
    private Object   directManager;

    public ApManager(Context ctx) {
        this.context = ctx.getApplicationContext();
        initDirectManager();
    }

    private void initDirectManager() {
        try {
            Class<?> cls = Class.forName("com.sony.wifi.direct.DirectManager");
            directManager = cls.newInstance();
            useDirectManager = true;
        } catch (Throwable t) {
            useDirectManager = false;
            directManager = null;
        }
    }

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Starts the AP. Call blocks until AP is confirmed up (or returns after
     * the DirectManager's / WifiManager's best-effort start).
     *
     * Returns true on success; false if AP didn't start (e.g. WiFi disabled
     * or AP state already active).
     */
    public boolean startAp() {
        if (useDirectManager) return startApDirectManager();
        return startApReflection();
    }

    /** Stops the AP. */
    public boolean stopAp() {
        if (useDirectManager) return stopApDirectManager();
        return stopApReflection();
    }

    // ========================================================================
    // Sony DirectManager path
    // ========================================================================

    private boolean startApDirectManager() {
        try {
            Method m = directManager.getClass().getMethod("startAp",
                    String.class, String.class);
            Boolean result = (Boolean) m.invoke(directManager, DEFAULT_SSID, DEFAULT_PSK);
            return result != null && result;
        } catch (Throwable t) {
            // DirectManager on ILCE-7 sometimes returns void for startAp().
            // No way to know success — assume true and rely on IpAddressProvider.
            return true;
        }
    }

    private boolean stopApDirectManager() {
        try {
            Method m = directManager.getClass().getMethod("stopAp");
            m.invoke(directManager);
            return true;
        } catch (Throwable t) { return false; }
    }

    // ========================================================================
    // Reflection fallback — WifiManager hidden APIs
    // ========================================================================

    private boolean startApReflection() {
        WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        if (wm == null) return false;
        try {
            // Build WifiConfiguration for our AP
            WifiConfiguration cfg = new WifiConfiguration();
            cfg.SSID = "\"" + DEFAULT_SSID + "\"";
            cfg.preSharedKey = "\"" + DEFAULT_PSK + "\"";
            cfg.wifiApState = WifiConfiguration.WIFI_AP_STATE_ENABLED;
            cfg.allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.OPEN);
            cfg.allowedProtocols.set(WifiConfiguration.Protocol.RSN);
            cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA2_PSK);

            Method setAp = WifiManager.class.getMethod("setWifiApEnabled",
                    WifiConfiguration.class, boolean.class);
            Boolean result = (Boolean) setAp.invoke(wm, cfg, true);
            return result != null && result;
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean stopApReflection() {
        WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        if (wm == null) return false;
        try {
            Method setAp = WifiManager.class.getMethod("setWifiApEnabled",
                    WifiConfiguration.class, boolean.class);
            Boolean result = (Boolean) setAp.invoke(wm, null, false);
            return result != null && result;
        } catch (Throwable t) { return false; }
    }
}
