package io.github.fotlab.pmca.wifi;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.NetworkInfo;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import io.github.fotlab.pmca.lifecycle.Resource;
import io.github.fotlab.pmca.server.ServerLog;

/**
 * Centralizes all Sony DirectManager + WifiManager broadcast listening.
 * Replaces the six ad-hoc BroadcastReceivers PMCADemo registers in each
 * Activity with one well-documented, multi-caster object.
 *
 * <p>Four event categories:
 * <ul>
 *   <li>WifiManager state changes — enabling/enabled/disabling/disabled</li>
 *   <li>DirectManager state changes — DIRECT_STATE_ENABLING → DIRECT_STATE_ENABLED triggers
 *       {@link Listener#onDirectEnabled()} (who then calls {@link ApManager#startGroupOwner()})</li>
 *   <li>Group lifecycle — SUCCESS carries DirectConfiguration (ssid/psk/ip); FAILURE is terminal</li>
 *   <li>Station (client) connect/disconnect — we know an STA IP when it joins</li>
 * </ul>
 *
 * <p>Usage:
 * <pre>
 *   monitor = new WifiStateMonitor(context);
 *   monitor.addListener(new WifiStateMonitor.Listener() {
 *       void onDirectEnabled() { apManager.startGroupOwner(); }
 *       void onGroupCreated(String ssid, String psk, String goIp) { ... }
 *       void onGroupCreateFailed() { ... }
 *   });
 *   monitor.start();   // register all receivers
 *   monitor.stop();    // unregister when Service/Activity tears down
 * </pre>
 *
 * <p>Thread safety: Listener callbacks fire on the Android main looper thread
 * (BroadcastReceiver dispatches there). The Activity or Service that owns
 * this monitor should not block inside callbacks — spawn a thread or use
 * Handler if you need to do heavy work (none of our callbacks are heavy).
 */
public class WifiStateMonitor implements Resource {

    // ========================================================================
    // DirectManager broadcast actions — all from DirectManager static fields
    // ========================================================================
    /** DIRECT_STATE_CHANGED_ACTION — DIRECT_STATE_ENABLING/ENABLED/... */
    private static final String DIRECT_STATE_CHANGED        = "com.sony.wifi.direct.DIRECT_STATE_CHANGED_ACTION";
    /** GROUP_CREATE_SUCCESS_ACTION — extra "direct_config" = DirectConfiguration Parcelable */
    private static final String GROUP_CREATE_SUCCESS        = "com.sony.wifi.direct.GROUP_CREATE_SUCCESS_ACTION";
    /** GROUP_CREATE_FAILURE_ACTION */
    private static final String GROUP_CREATE_FAILURE        = "com.sony.wifi.direct.GROUP_CREATE_FAILURE_ACTION";
    /** STA_CONNECTED_ACTION — extra "sta_addr" = String MAC */
    private static final String STA_CONNECTED              = "com.sony.wifi.direct.STA_CONNECTED_ACTION";
    /** STA_DISCONNECTED_ACTION — extra "sta_addr" = String MAC */
    private static final String STA_DISCONNECTED           = "com.sony.wifi.direct.STA_DISCONNECTED_ACTION";

    /** Extra keys matching DirectManager constants */
    private static final String EXTRA_DIRECT_STATE = "direct_state";
    private static final String EXTRA_DIRECT_CONFIG = "direct_config";
    private static final String EXTRA_STA_ADDR = "sta_addr";

    /** DirectManager.DIRECT_STATE_ENABLED = 4 */
    private static final int DIRECT_STATE_ENABLED = 4;
    /** DirectManager.DIRECT_STATE_DISABLED = 1 */
    private static final int DIRECT_STATE_DISABLED = 1;

    // ========================================================================
    // Listener interface — consumer of events
    // ========================================================================

    public interface Listener {
        void onWifiStateChanged(int state);
        void onNetworkStateChanged(NetworkInfo.DetailedState state);
        void onDirectStateChanged(int state);
        /** Direct subsystem is enabled — caller should now call apManager.startGroupOwner(). */
        void onDirectEnabled();
        /** GO Group created successfully — we know SSID, PSK, and GO IP (always 192.168.122.1 on Sony). */
        void onGroupCreated(String ssid, String psk, String goIp);
        void onGroupCreateFailed();
        void onStationConnected(String staMacAddress);
        void onStationDisconnected(String staMacAddress);
    }

    // ========================================================================
    // Instance state
    // ========================================================================

    private final Context context;
    private final List<Listener> listeners = new ArrayList<Listener>();
    private ServerLog log;
    public void setLog(ServerLog log) { this.log = log; }

    private boolean started = false;

    // Receivers — all registered in start()
    private final BroadcastReceiver wifiStateReceiver   = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            int state = i.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN);
            if (log != null) log.info("WiFi", "WifiManager state → " + wifiStateName(state));
            for (Listener l : listeners) l.onWifiStateChanged(state);
        }
    };
    private final BroadcastReceiver supplicantReceiver  = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            SupplicantState s = (SupplicantState) i.getParcelableExtra(WifiManager.EXTRA_NEW_STATE);
            NetworkInfo.DetailedState ds = WifiInfo.getDetailedStateOf(s);
            if (log != null) log.info("WiFi", "Supplicant → " + ds);
            for (Listener l : listeners) l.onNetworkStateChanged(ds);
        }
    };
    private final BroadcastReceiver networkStateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            NetworkInfo ni = (NetworkInfo) i.getParcelableExtra(WifiManager.EXTRA_NETWORK_INFO);
            if (ni != null) {
                if (log != null) log.info("WiFi", "Network → " + ni.getDetailedState());
                for (Listener l : listeners) l.onNetworkStateChanged(ni.getDetailedState());
            }
        }
    };
    private final BroadcastReceiver directStateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            int state = i.getIntExtra(EXTRA_DIRECT_STATE, -1);
            if (log != null) log.info("WiFi", "DirectManager state → " + directStateName(state));
            for (Listener l : listeners) l.onDirectStateChanged(state);
            if (state == DIRECT_STATE_ENABLED) {
                for (Listener l : listeners) l.onDirectEnabled();
            }
        }
    };
    private final BroadcastReceiver groupSuccessReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            Object cfg = i.getParcelableExtra(EXTRA_DIRECT_CONFIG);
            String ssid = readReflective(cfg, "getSsid");
            String psk  = readReflective(cfg, "getPreSharedKey");
            // Sony GO hard-codes 192.168.122.1 — this is confirmed both by PMCADemo MY_IP_ADDRESS
            // and by actual Sony ILCE-7 dumps where no custom IP config is possible.
            String goIp = ApManager.GO_IP_ADDRESS;
            if (log != null) log.info("WiFi", "Group created SSID=" + ssid + " PSK=" + psk + " IP=" + goIp);
            for (Listener l : listeners) l.onGroupCreated(ssid, psk, goIp);
        }
    };
    private final BroadcastReceiver groupFailReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (log != null) log.error("WiFi", "Group create FAILED");
            for (Listener l : listeners) l.onGroupCreateFailed();
        }
    };
    private final BroadcastReceiver staConnectedReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String mac = i.getStringExtra(EXTRA_STA_ADDR);
            if (log != null) log.info("WiFi", "Station connected: " + mac);
            for (Listener l : listeners) l.onStationConnected(mac);
        }
    };
    private final BroadcastReceiver staDisconnectedReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String mac = i.getStringExtra(EXTRA_STA_ADDR);
            if (log != null) log.info("WiFi", "Station disconnected: " + mac);
            for (Listener l : listeners) l.onStationDisconnected(mac);
        }
    };

    public WifiStateMonitor(Context ctx) {
        this.context = ctx.getApplicationContext();
    }

    // ========================================================================
    // Listener management
    // ========================================================================

    public synchronized void addListener(Listener l) { listeners.add(l); }
    public synchronized void removeListener(Listener l) { listeners.remove(l); }

    // ========================================================================
    // Start / Stop receiver registration
    // ========================================================================

    public synchronized void start() {
        if (started) return;
        IntentFilter f;

        f = new IntentFilter();
        f.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        context.registerReceiver(wifiStateReceiver, f);

        f = new IntentFilter();
        f.addAction(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION);
        context.registerReceiver(supplicantReceiver, f);

        f = new IntentFilter();
        f.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        context.registerReceiver(networkStateReceiver, f);

        f = new IntentFilter();
        f.addAction(DIRECT_STATE_CHANGED);
        context.registerReceiver(directStateReceiver, f);

        f = new IntentFilter();
        f.addAction(GROUP_CREATE_SUCCESS);
        context.registerReceiver(groupSuccessReceiver, f);

        f = new IntentFilter();
        f.addAction(GROUP_CREATE_FAILURE);
        context.registerReceiver(groupFailReceiver, f);

        f = new IntentFilter();
        f.addAction(STA_CONNECTED);
        context.registerReceiver(staConnectedReceiver, f);

        f = new IntentFilter();
        f.addAction(STA_DISCONNECTED);
        context.registerReceiver(staDisconnectedReceiver, f);

        started = true;
        if (log != null) log.info("WiFi", "WifiStateMonitor started (8 receivers registered)");
    }

    public synchronized void stop() {
        if (!started) return;
        try { context.unregisterReceiver(wifiStateReceiver); }     catch (Throwable ignored) {}
        try { context.unregisterReceiver(supplicantReceiver); }    catch (Throwable ignored) {}
        try { context.unregisterReceiver(networkStateReceiver); }  catch (Throwable ignored) {}
        try { context.unregisterReceiver(directStateReceiver); }   catch (Throwable ignored) {}
        try { context.unregisterReceiver(groupSuccessReceiver); }  catch (Throwable ignored) {}
        try { context.unregisterReceiver(groupFailReceiver); }     catch (Throwable ignored) {}
        try { context.unregisterReceiver(staConnectedReceiver); }  catch (Throwable ignored) {}
        try { context.unregisterReceiver(staDisconnectedReceiver); } catch (Throwable ignored) {}
        started = false;
        if (log != null) log.info("WiFi", "WifiStateMonitor stopped");
    }

    // ========================================================================
    // Resource contract — explicit lifecycle (delegates to idempotent start/stop)
    // ========================================================================

    @Override public void acquire() { start(); }
    @Override public void release() { stop(); }
    @Override public boolean isAcquired() { return isStarted(); }

    public synchronized boolean isStarted() { return started; }

    // ========================================================================
    // Helpers
    // ========================================================================

    /** Read a String property from DirectConfiguration by reflective method call. */
    private static String readReflective(Object obj, String methodName) {
        if (obj == null) return null;
        try {
            Method m = obj.getClass().getMethod(methodName);
            return (String) m.invoke(obj);
        } catch (Throwable t) { return null; }
    }

    private static String wifiStateName(int s) {
        switch (s) {
            case WifiManager.WIFI_STATE_ENABLING:  return "ENABLING";
            case WifiManager.WIFI_STATE_ENABLED:   return "ENABLED";
            case WifiManager.WIFI_STATE_DISABLING: return "DISABLING";
            case WifiManager.WIFI_STATE_DISABLED:  return "DISABLED";
            default: return "UNKNOWN(" + s + ")";
        }
    }
    private static String directStateName(int s) {
        switch (s) {
            case 0: return "DISABLING";
            case 1: return "DISABLED";
            case 3: return "ENABLING";
            case 4: return "ENABLED";
            default: return "UNKNOWN(" + s + ")";
        }
    }
}
