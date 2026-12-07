package io.github.fotlab.pmca.wifi;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.lang.reflect.Method;

/**
 * Manages STA mode — joining an existing WiFi network so we can advertise
 * our PTP/IP server on that network for a wired PTP client.
 *
 * <p>Android 2.3.7 has WifiManager.enableNetwork() — deprecated but works.
 * We keep it simple: connect to one saved network and rely on Android's DHCP
 * to give us an IP. Advanced features (WiFi Direct, enterprise auth) are out
 * of scope.
 */
public class StaManager {

    private final Context context;

    public StaManager(Context ctx) {
        this.context = ctx.getApplicationContext();
    }

    /**
     * Connects to an open WiFi network with SSID {@code ssid}.
     * Returns true on success.
     */
    public boolean connectOpen(String ssid) {
        WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        if (wm == null) return false;
        if (!wm.isWifiEnabled()) {
            wm.setWifiEnabled(true);
        }

        android.net.wifi.WifiConfiguration cfg = new android.net.wifi.WifiConfiguration();
        cfg.SSID = "\"" + ssid + "\"";
        cfg.allowedAuthAlgorithms.set(android.net.wifi.WifiConfiguration.AuthAlgorithm.OPEN);

        int netId = wm.addNetwork(cfg);
        if (netId == -1) return false;
        boolean enabled = wm.enableNetwork(netId, true);
        wm.saveConfiguration();
        return enabled;
    }

    /**
     * Connects to a WPA/WPA2 network with SSID + pre-shared key.
     */
    public boolean connectWpa(String ssid, String psk) {
        WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        if (wm == null) return false;
        if (!wm.isWifiEnabled()) wm.setWifiEnabled(true);

        android.net.wifi.WifiConfiguration cfg = new android.net.wifi.WifiConfiguration();
        cfg.SSID = "\"" + ssid + "\"";
        cfg.preSharedKey = "\"" + psk + "\"";
        cfg.allowedKeyManagement.set(android.net.wifi.WifiConfiguration.KeyMgmt.WPA_PSK);

        int netId = wm.addNetwork(cfg);
        if (netId == -1) return false;
        boolean enabled = wm.enableNetwork(netId, true);
        wm.saveConfiguration();
        return enabled;
    }

    /** Disconnects from any STA connection. */
    public boolean disconnect() {
        WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        return wm != null && wm.disconnect();
    }
}
