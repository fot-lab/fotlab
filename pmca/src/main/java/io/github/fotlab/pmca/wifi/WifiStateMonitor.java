package io.github.fotlab.pmca.wifi;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.NetworkInfo;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;

import com.sony.wifi.direct.DirectConfiguration;
import com.sony.wifi.direct.DirectManager;

import java.util.ArrayList;
import java.util.List;

import io.github.fotlab.pmca.lifecycle.Resource;
import io.github.fotlab.pmca.server.ServerLog;

/**
 * Centralizes all Sony DirectManager + WifiManager broadcast listening.
 * Replaces the six ad-hoc BroadcastReceivers PMCADemo registers in each
 * Activity with one well-documented, multi-caster object.
 *
 * <p>All Sony API calls are strong-typed against the compileOnly stub:
 *   - DirectManager.* action/extra/state constants
 *   - DirectConfiguration cast from broadcast parcelable extras
 *
 * Four event categories:
 * <ul>
 *   <li>WifiManager state changes — enabling/enabled/disabling/disabled</li>
 *   <li>DirectManager state changes — DIRECT_STATE_ENABLING → DIRECT_STATE_ENABLED
 *       triggers {@link Listener#onDirectEnabled()} (caller then invokes
 *       WifiModeController.startGroupOwner())</li>
 *   <li>Group lifecycle — SUCCESS carries DirectConfiguration (ssid/psk); FAILURE is terminal</li>
 *   <li>Station (client) connect/disconnect — we know an STA MAC when it joins</li>
 * </ul>
 *
 * <p>Thread safety: Listener callbacks fire on the Android main looper thread
 * (BroadcastReceiver dispatches there). Callers should not block inside callbacks.
 */
public class WifiStateMonitor implements Resource {

    // ========================================================================
    // DirectManager constants — all from stub, no local duplication
    // ========================================================================
    private static final String DIRECT_STATE_CHANGED   = DirectManager.DIRECT_STATE_CHANGED_ACTION;
    private static final String GROUP_CREATE_SUCCESS   = DirectManager.GROUP_CREATE_SUCCESS_ACTION;
    private static final String GROUP_CREATE_FAILURE   = DirectManager.GROUP_CREATE_FAILURE_ACTION;
    private static final String STA_CONNECTED          = DirectManager.STA_CONNECTED_ACTION;
    private static final String STA_DISCONNECTED       = DirectManager.STA_DISCONNECTED_ACTION;

    private static final String EXTRA_DIRECT_STATE    = DirectManager.EXTRA_DIRECT_STATE;
    private static final String EXTRA_DIRECT_CONFIG   = DirectManager.EXTRA_DIRECT_CONFIG;
    private static final String EXTRA_STA_ADDR         = DirectManager.EXTRA_STA_ADDR;

    private static final int DIRECT_STATE_ENABLED     = DirectManager.DIRECT_STATE_ENABLED;

    // ========================================================================
    // Listener interface — consumer of events
    // ========================================================================

    public interface Listener {
        void onWifiStateChanged(int state);
        void onNetworkStateChanged(NetworkInfo.DetailedState state);
        void onDirectStateChanged(int state);
        /** Direct subsystem is enabled — caller should now invoke startGroupOwner(). */
        void onDirectEnabled();
        /** GO Group created successfully — we know SSID, PSK, and GO IP. */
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
            // DirectConfiguration Parcelable — strong-type cast, no reflection.
            DirectConfiguration cfg = (DirectConfiguration) i.getParcelableExtra(EXTRA_DIRECT_CONFIG);
            String ssid = cfg != null ? cfg.getSsid() : null;
            String psk  = cfg != null ? cfg.getPreSharedKey() : null;
            // Sony GO hard-codes 192.168.122.1 — confirmed by PMCADemo MY_IP_ADDRESS
            // and actual Sony ILCE-7 dumps where no custom IP config is possible.
            String goIp = WifiModeController.GO_IP_ADDRESS;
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
    // Resource contract — explicit lifecycle
    // ========================================================================

    @Override public void acquire() { start(); }
    @Override public void release() { stop(); }
    @Override public boolean isAcquired() { return isStarted(); }

    public synchronized boolean isStarted() { return started; }

    // ========================================================================
    // Helpers
    // ========================================================================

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
            case DirectManager.DIRECT_STATE_DISABLING: return "DISABLING";
            case DirectManager.DIRECT_STATE_DISABLED:  return "DISABLED";
            case DirectManager.DIRECT_STATE_ENABLING:  return "ENABLING";
            case DirectManager.DIRECT_STATE_ENABLED:   return "ENABLED";
            default: return "UNKNOWN(" + s + ")";
        }
    }
}
