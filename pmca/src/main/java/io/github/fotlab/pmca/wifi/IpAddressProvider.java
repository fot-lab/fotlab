package io.github.fotlab.pmca.wifi;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiInfo;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Shared IP-address helper used by mDNS announcer and PTP server to know
 * what address to advertise / bind to.
 *
 * <p>Android 2.3.7 only gives us {@link WifiManager} — no ConnectivityManager,
 * no LinkProperties, no WifiIpConfiguration. The WifiManager API surface on
 * Gingerbread is minimal. This class works around that by reading the SSID
 * + IP directly from the {@link WifiInfo} and doing the IP conversion in pure Java.
 *
 * <p>Thread safety: getters read live state — call from main or background
 * thread, doesn't matter. No cached state, every call is fresh.
 */
public final class IpAddressProvider {

    private IpAddressProvider() { /* non-instantiable */ }

    /**
     * Returns the current device's IPv4 address as a dotted quad string
     * ("192.168.43.1"), or null if WiFi is not connected.
     *
     * Android WifiInfo.getIpAddress() returns an INTEGER where bytes are in
     * big-endian order (MSB first). Convert via ByteBuffer.
     */
    public static String getCurrentWifiIp(Context ctx) {
        WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
        if (wm == null) return null;
        WifiInfo info = wm.getConnectionInfo();
        if (info == null) return null;
        int ipInt = info.getIpAddress();
        if (ipInt == 0) return null;
        try {
            // Convert int → 4 bytes → dotted quad
            byte[] bytes = new byte[]{
                    (byte) (ipInt & 0xFF),
                    (byte) ((ipInt >> 8) & 0xFF),
                    (byte) ((ipInt >> 16) & 0xFF),
                    (byte) ((ipInt >> 24) & 0xFF),
            };
            InetAddress addr = InetAddress.getByAddress(bytes);
            return addr.getHostAddress();
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /** Current SSID (without quotes WifiManager adds), or null if disconnected. */
    public static String getCurrentSsid(Context ctx) {
        WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
        if (wm == null) return null;
        WifiInfo info = wm.getConnectionInfo();
        if (info == null) return null;
        String ssid = info.getSSID();
        if (ssid == null || ssid.length() == 0) return null;
        // WifiManager quotes the SSID — strip leading/trailing quotes
        if (ssid.startsWith("\"") && ssid.endsWith("\"")) {
            ssid = ssid.substring(1, ssid.length() - 1);
        }
        return ssid;
    }

    /** true if WiFi is enabled at all (AP or STA). */
    public static boolean isWifiEnabled(Context ctx) {
        WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
        return wm != null && wm.isWifiEnabled();
    }
}
