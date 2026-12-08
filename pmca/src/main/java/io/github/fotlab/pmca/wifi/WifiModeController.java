package io.github.fotlab.pmca.wifi;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import com.sony.wifi.direct.DirectConfiguration;
import com.sony.wifi.direct.DirectManager;

import java.util.List;

import io.github.fotlab.pmca.server.ServerLog;
import io.github.fotlab.pmca.state.BridgeEvent;
import io.github.fotlab.pmca.state.BridgeState;
import io.github.fotlab.pmca.state.StateStore;

/**
 * PMCA-compatible WiFi controller — DirectManager (Sony stub) for the group,
 * WifiManager (public Android API) for the radio itself.
 *
 * <p>Both are needed, and the order matters. {@code DirectManager.setDirectEnabled(true)}
 * does NOT bring the WiFi radio up by itself; with the radio off no
 * {@code DIRECT_STATE_CHANGED} broadcast ever arrives, so the state machine sits
 * in ENABLE_PENDING forever ("AP pressed, nothing happens"). PMCADemo does
 * {@code wifiManager.setWifiEnabled(true)} first, then
 * {@code directManager.setDirectEnabled(true)}
 * (external/PMCADemo/.../WifiDirectActivity.java:94-95), and reverses the order
 * on teardown. This class mirrors that.
 *
 * <p>Sequence — parity with PMCADemo WifiDirectActivity:
 * <pre>
 *   startAp() → emit UI_AP_REQUEST → WIFI_DIRECT_ENABLED (from DirectManager broadcast)
 *   → DirectManager.getConfigurations() → lastConfig.getNetworkId()
 *   → DirectManager.startGo(id) → GROUP_CREATE_SUCCESS broadcast
 *   → SSID / PSK known; GO IP is always 192.168.122.1 (Sony hard-coded)
 * </pre>
 *
 * <p>No STA mode yet — PMCA WiFi is AP-only for now; the STA path is researched
 * but not wired (see pmca/agents/struct/OPENMEMORIES-API-WIFI.md §6).
 *
 * <p>Thread safety: startAp/stopAp called from UI thread via StateStore dispatch;
 * Listener callbacks fire on main looper (BroadcastReceiver). All DirectManager
 * access is serialized on {@code this}.
 */
public class WifiModeController {

    /** Sony DirectManager GO default IP — Sony firmware hard-codes this, per stubs + PMCADemo. */
    public static final String GO_IP_ADDRESS = "192.168.122.1";

    public enum Mode { OFF, AP }

    private final Context context;
    private StateStore store;
    public final WifiStateMonitor monitor;
    private DirectManager directManager;
    private WifiManager wifiManager;
    private ServerLog log;

    /**
     * Broadcast-miss insurance, and the only thing standing between "radio takes
     * a few seconds to come up" and a premature FAIL: we POLL rather than judge
     * once. Total budget ≈ {@code ENABLE_POLL_MAX × ENABLE_POLL_MS} = 15s, which
     * covers a cold WiFi bring-up on this hardware; a fast broadcast ends the
     * poll immediately because the phase has already moved on.
     */
    private static final long ENABLE_POLL_MS = 500L;
    private static final int ENABLE_POLL_MAX = 30;
    private int enablePollCount;
    private Handler mainHandler;

    private final Runnable enableWatchdog = new Runnable() {
        @Override public void run() {
            BridgeState s = snap();
            if (s.wifi() != BridgeState.WifiPhase.ENABLE_PENDING) { enablePollCount = 0; return; }

            boolean on;
            try {
                on = directManager != null && directManager.isDirectEnabled();
            } catch (Throwable t) {
                on = false;
            }
            if (on) {
                int waited = enablePollCount * (int) ENABLE_POLL_MS;
                enablePollCount = 0;
                if (log != null) log.info("WiFi", "DirectManager up after " + waited
                        + "ms (no broadcast seen) — continuing");
                postEvent(BridgeEvent.of(BridgeEvent.Kind.WIFI_DIRECT_ENABLED));
                return;
            }
            if (++enablePollCount >= ENABLE_POLL_MAX) {
                enablePollCount = 0;
                if (log != null) log.error("WiFi", "WiFi Direct did not come up within "
                        + (ENABLE_POLL_MAX * ENABLE_POLL_MS) + "ms — giving up");
                postEvent(BridgeEvent.of(BridgeEvent.Kind.WIFI_GROUP_FAIL));
                return;
            }
            if (mainHandler != null) mainHandler.postDelayed(this, ENABLE_POLL_MS);
        }
    };

    public void setStore(StateStore s) { this.store = s; }
    public void setLog(ServerLog log) {
        this.log = log;
        monitor.setLog(log);
    }

    private BridgeState snap() {
        return store != null ? store.snapshot() : BridgeState.initial();
    }
    private void emit(BridgeEvent e) {
        if (store != null) store.dispatch(e);
    }

    public WifiModeController(Context ctx) {
        this.context = ctx.getApplicationContext();
        this.monitor = new WifiStateMonitor(this.context);
        monitor.addListener(listener);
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

    /** SSID / passphrase of the last group that came up — shown in the hot-AP pane. */
    private volatile String lastSsid;
    private volatile String lastPsk;

    /** Internal Listener — bridges DirectManager broadcasts to StateStore events. */
    private final WifiStateMonitor.Listener listener = new WifiStateMonitor.Listener() {
        @Override public void onDirectStateChanged(int state) { }
        @Override public void onDirectEnabled() {
            emit(BridgeEvent.of(BridgeEvent.Kind.WIFI_DIRECT_ENABLED));
        }
        @Override public void onGroupCreated(String ssid, String psk, String goIp) {
            lastSsid = ssid;
            lastPsk = psk;
            emit(BridgeEvent.groupOk(ssid, goIp));
            if (log != null) log.info("WiFi", "AP mode ready SSID=" + ssid + " IP=" + goIp);
        }
        @Override public void onGroupCreateFailed() {
            lastPsk = null;
            emit(BridgeEvent.of(BridgeEvent.Kind.WIFI_GROUP_FAIL));
            if (log != null) log.error("WiFi", "AP mode FAILED — Group create failed");
        }
        @Override public void onStationConnected(String mac) {
            if (log != null) log.info("WiFi", "Client joined AP: " + mac + " (PTP server at " + GO_IP_ADDRESS + ":15740)");
        }
        @Override public void onStationDisconnected(String mac) {
            if (log != null) log.info("WiFi", "Client left AP: " + mac);
        }
    };

    // ========================================================================
    // Public API — strong-type Sony DirectManager stub only (no Android WiFi APIs)
    // ========================================================================

    /** enableAp — enable or disable Sony Direct subsystem. */
    public synchronized boolean enableAp(boolean enable) {
        if (!initDirect()) return false;
        try {
            if (enable) {
                //
                // PMCADemo order, and it matters: WifiManager is switched on BEFORE
                // DirectManager. DirectManager alone does not bring the radio up, and
                // with the radio down no DIRECT_STATE_CHANGED broadcast ever arrives —
                // which is exactly the "AP requested, nothing happens" symptom.
                // (external/PMCADemo/.../WifiDirectActivity.java:94-95)
                //
                WifiManager wm = wifi();
                if (wm != null) {
                    boolean wr = wm.setWifiEnabled(true);
                    if (log != null) log.info("WiFi", "WifiManager.setWifiEnabled(true) → " + wr);
                } else if (log != null) {
                    log.warn("WiFi", "WifiManager unavailable — trying DirectManager alone");
                }

                boolean r = directManager.setDirectEnabled(true);
                if (log != null) log.info("WiFi", "DirectManager.setDirectEnabled(true) → " + r);
                if (r) {
                    scheduleEnableWatchdog();
                } else {
                    // "false" can mean "already on" on some builds, so only fail
                    // when the state really is off — otherwise the watchdog poll
                    // below would have recovered us anyway.
                    boolean alreadyOn = false;
                    try { alreadyOn = directManager.isDirectEnabled(); } catch (Throwable ignored) {}
                    if (log != null) log.warn("WiFi", "setDirectEnabled(true) returned false, isDirectEnabled=" + alreadyOn);
                    if (alreadyOn) {
                        postEvent(BridgeEvent.of(BridgeEvent.Kind.WIFI_DIRECT_ENABLED));
                    } else {
                        postEvent(BridgeEvent.of(BridgeEvent.Kind.WIFI_GROUP_FAIL));
                    }
                }
                return r;
            } else {
                try { directManager.removeGroup(); } catch (Throwable ignored) {}
                boolean r = directManager.setDirectEnabled(false);
                if (log != null) log.info("WiFi", "DirectManager.setDirectEnabled(false) → " + r);
                // Radio off last, so the teardown order is the mirror of the setup.
                WifiManager wm = wifi();
                if (wm != null) {
                    boolean wr = wm.setWifiEnabled(false);
                    if (log != null) log.info("WiFi", "WifiManager.setWifiEnabled(false) → " + wr);
                }
                return r;
            }
        } catch (Throwable t) {
            if (log != null) log.error("WiFi", "enableAp(" + enable + ") FAILED: " + t.getMessage());
            return false;
        }
    }

    /** WifiManager is optional: on a build without it we still try DirectManager. */
    private WifiManager wifi() {
        try {
            if (wifiManager == null) {
                wifiManager = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            }
            return wifiManager;
        } catch (Throwable t) {
            if (log != null) log.warn("WiFi", "WifiManager lookup failed: " + t.getMessage());
            return null;
        }
    }

    /** Dispatch a follow-up event off the current stack — see note in {@link #enableAp}. */
    private void postEvent(final BridgeEvent e) {
        try {
            if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper());
            mainHandler.post(new Runnable() {
                @Override public void run() { emit(e); }
            });
        } catch (Throwable t) {
            emit(e);
        }
    }

    /**
     * Broadcast-miss insurance. DirectManager answers state changes by broadcast;
     * if the ENABLED broadcast is late or dropped we would sit in ENABLE_PENDING
     * forever with no visible error. So we poll {@code isDirectEnabled()} every
     * {@link #ENABLE_POLL_MS} and continue (or fail loudly) after the budget.
     */
    private void scheduleEnableWatchdog() {
        try {
            if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper());
            mainHandler.removeCallbacks(enableWatchdog);
            enablePollCount = 0;
            mainHandler.postDelayed(enableWatchdog, ENABLE_POLL_MS);
        } catch (Throwable t) {
            if (log != null) log.warn("WiFi", "watchdog scheduling failed: " + t.getMessage());
        }
    }

    /** startGroupOwner — pick last DirectConfiguration and bring up the GO. */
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

    /** Convenience — last DirectConfiguration.getSsid() for UI display. */
    public String readSsid() {
        if (!initDirect() || directManager == null) return null;
        try {
            List<DirectConfiguration> configs = directManager.getConfigurations();
            if (configs == null || configs.isEmpty()) return null;
            return configs.get(configs.size() - 1).getSsid();
        } catch (Throwable t) { return null; }
    }

    // ========================================================================
    // State transitions
    // ========================================================================

    public Mode getMode() {
        BridgeState.WifiPhase w = snap().wifi();
        if (w == BridgeState.WifiPhase.AP_READY) return Mode.AP;
        return Mode.OFF;
    }

    public boolean startAp() {
        if (log != null) log.info("WiFi", "startAp() from " + snap().wifi());
        emit(BridgeEvent.of(BridgeEvent.Kind.UI_AP_REQUEST));
        return snap().wifi() == BridgeState.WifiPhase.ENABLE_PENDING;
    }

    /**
     * Menu toggle, "on" direction: drop the GO but keep the app (and the PTP
     * server state machine) alive. Distinct from {@link #stopAll()}, which
     * tears the whole bridge down and exits the Activity.
     *
     * @return true when a stop was actually requested
     */
    public boolean stopAp() {
        BridgeState.WifiPhase w = snap().wifi();
        if (w == BridgeState.WifiPhase.OFF || w == BridgeState.WifiPhase.FAILED) return false;
        if (mainHandler != null) mainHandler.removeCallbacks(enableWatchdog);
        emit(BridgeEvent.of(BridgeEvent.Kind.UI_AP_STOP));
        // The group is gone, so its credentials are gone too: leaving them cached
        // would show a stale SSID/PASS on the next standby→hot-AP cycle if the
        // new broadcast were missed.
        lastSsid = null;
        lastPsk = null;
        return true;
    }

    /** True while the GO is starting or up — drives the menu row label. */
    public boolean isApActive() {
        BridgeState.WifiPhase w = snap().wifi();
        return w == BridgeState.WifiPhase.ENABLE_PENDING
                || w == BridgeState.WifiPhase.GROUP_PENDING
                || w == BridgeState.WifiPhase.AP_READY;
    }

    public void stopAll() {
        BridgeState.WifiPhase prev = snap().wifi();
        if (prev == BridgeState.WifiPhase.AP_READY
                || prev == BridgeState.WifiPhase.GROUP_PENDING
                || prev == BridgeState.WifiPhase.ENABLE_PENDING) {
            enableAp(false);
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
        return null;
    }

    public String currentSsid() {
        BridgeState s = snap();
        if (s.ssid() != null) return s.ssid();
        if (lastSsid != null) return lastSsid;
        if (s.wifi() == BridgeState.WifiPhase.AP_READY) return readSsid();
        return null;
    }

    /** Passphrase of the active Direct group (PMCADemo reads the same getter). */
    public String currentPsk() {
        if (lastPsk != null) return lastPsk;
        return readPsk();
    }

    /** Last DirectConfiguration.getPreSharedKey() — fallback when no broadcast was seen. */
    public String readPsk() {
        if (!initDirect() || directManager == null) return null;
        try {
            List<DirectConfiguration> configs = directManager.getConfigurations();
            if (configs == null || configs.isEmpty()) return null;
            return configs.get(configs.size() - 1).getPreSharedKey();
        } catch (Throwable t) { return null; }
    }

    // EffectExecutor hooks — called by StateStore.execute() from MainActivity (different package).
    public boolean effectEnableAp()   { return enableAp(true); }
    public void    effectDisableAp()  { enableAp(false); }
    public boolean effectStartGo()    { return startGroupOwner(); }
}
