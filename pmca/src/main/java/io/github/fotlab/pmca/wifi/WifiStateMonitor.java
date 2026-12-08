package io.github.fotlab.pmca.wifi;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.WifiManager;

import com.sony.wifi.direct.DirectConfiguration;
import com.sony.wifi.direct.DirectManager;

import java.util.ArrayList;
import java.util.List;

import io.github.fotlab.pmca.lifecycle.Resource;
import io.github.fotlab.pmca.server.ServerLog;

/**
 * DirectManager broadcast listener — PMCA-compatible WiFi state monitor.
 *
 * <p>LISTENING is DirectManager-only; the radio itself is switched with the
 * public {@code WifiManager} in {@link WifiModeController} (PMCADemo does the
 * same). There is no SupplicantState / NetworkInfo polling here — DirectManager
 * broadcasts already carry every transition this screen needs.
 *
 * <p>Only 5 DirectManager broadcast actions are registered:
 * <ul>
 *   <li>{@code DIRECT_STATE_CHANGED} — Direct subsystem enable/disable</li>
 *   <li>{@code GROUP_CREATE_SUCCESS} — Group Owner created (carries DirectConfiguration)</li>
 *   <li>{@code GROUP_CREATE_FAILURE} — Permanent failure</li>
 *   <li>{@code STA_CONNECTED} — Client joined AP (MAC address)</li>
 *   <li>{@code STA_DISCONNECTED} — Client left AP</li>
 * </ul>
 *
 * <p>Plus ONE public-Android probe, because DirectManager cannot report it:
 * {@code WifiManager.WIFI_STATE_CHANGED_ACTION}. {@code setWifiEnabled(true)}
 * only means "request accepted"; whether the radio really came up is only
 * observable here. PMCADemo registers exactly this receiver for the same reason
 * (WifiDirectActivity.java:88, 117-126). Without it a failed radio bring-up
 * would look identical to a slow one.
 *
 * <p>Thread safety: Listener callbacks fire on Android main looper (BroadcastReceiver
 * dispatches there). Callers should not block inside callbacks.
 */
public class WifiStateMonitor implements Resource {

    // ========================================================================
    // DirectManager constants — all from stub, no local duplication
    // ========================================================================
    private static final String DIRECT_STATE_CHANGED = DirectManager.DIRECT_STATE_CHANGED_ACTION;
    private static final String GROUP_CREATE_SUCCESS = DirectManager.GROUP_CREATE_SUCCESS_ACTION;
    private static final String GROUP_CREATE_FAILURE = DirectManager.GROUP_CREATE_FAILURE_ACTION;
    private static final String STA_CONNECTED        = DirectManager.STA_CONNECTED_ACTION;
    private static final String STA_DISCONNECTED     = DirectManager.STA_DISCONNECTED_ACTION;

    private static final String EXTRA_DIRECT_CONFIG  = DirectManager.EXTRA_DIRECT_CONFIG;
    private static final String EXTRA_STA_ADDR       = DirectManager.EXTRA_STA_ADDR;

    private static final int DIRECT_STATE_ENABLED    = DirectManager.DIRECT_STATE_ENABLED;

    // ========================================================================
    // Listener — consumer of DirectManager events only
    // ========================================================================

    public interface Listener {
        /** WiFi radio (WifiManager) state — ENABLING / ENABLED / DISABLING / DISABLED. */
        void onWifiStateChanged(int state);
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

    // DirectManager-only receivers — all registered in start()
    private final BroadcastReceiver wifiStateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            int state = i.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN);
            if (log != null) log.info("WiFi", "radio state → " + wifiStateName(state));
            for (Listener l : listeners) l.onWifiStateChanged(state);
        }
    };
    private final BroadcastReceiver directStateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            int state = i.getIntExtra(DirectManager.EXTRA_DIRECT_STATE, -1);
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
            // Sony GO hard-codes 192.168.122.1 — confirmed by stubs + PMCADemo.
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
        if (log != null) log.info("WiFi", "WifiStateMonitor started (1 WifiManager + 5 DirectManager receivers)");
    }

    public synchronized void stop() {
        if (!started) return;
        try { context.unregisterReceiver(wifiStateReceiver); }      catch (Throwable ignored) {}
        try { context.unregisterReceiver(directStateReceiver); }   catch (Throwable ignored) {}
        try { context.unregisterReceiver(groupSuccessReceiver); }   catch (Throwable ignored) {}
        try { context.unregisterReceiver(groupFailReceiver); }     catch (Throwable ignored) {}
        try { context.unregisterReceiver(staConnectedReceiver); }  catch (Throwable ignored) {}
        try { context.unregisterReceiver(staDisconnectedReceiver); } catch (Throwable ignored) {}
        started = false;
        if (log != null) log.info("WiFi", "WifiStateMonitor stopped");
    }

    // ========================================================================
    // Resource contract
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
            case WifiManager.WIFI_STATE_DISABLING: return "DISABLING";
            case WifiManager.WIFI_STATE_DISABLED:  return "DISABLED";
            case WifiManager.WIFI_STATE_ENABLING:  return "ENABLING";
            case WifiManager.WIFI_STATE_ENABLED:   return "ENABLED";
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
