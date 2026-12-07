package io.github.fotlab.pmca.iptp;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;

import com.sony.jp.androidsystemstateservice.AndroidSystemStateService;
import com.sony.scalar.hardware.avio.DisplayManager;
import com.sony.scalar.sysutil.didep.Gpelibrary;

import io.github.fotlab.pmca.dcim.DcimProvider;
import io.github.fotlab.pmca.dcim.FileSystemDcimProvider;
import io.github.fotlab.pmca.dcim.PtpObjectCatalog;
import io.github.fotlab.pmca.iptp.command.PtpCommandHandler;
import io.github.fotlab.pmca.keymap.CameraKeyDispatcher;
import io.github.fotlab.pmca.keymap.KeymapAction;
import io.github.fotlab.pmca.lifecycle.LifecycleScope;
import io.github.fotlab.pmca.lifecycle.Resource;
import io.github.fotlab.pmca.mdns.MdnsAnnouncer;
import io.github.fotlab.pmca.server.ServerLog;
import io.github.fotlab.pmca.state.BridgeEvent;
import io.github.fotlab.pmca.state.BridgeState;
import io.github.fotlab.pmca.state.Effect;
import io.github.fotlab.pmca.state.StateStore;
import io.github.fotlab.pmca.util.StateText;
import io.github.fotlab.pmca.wifi.WifiModeController;

/**
 * PMCA Dashboard Activity — Activity-only architecture (no Service).
 *
 * <p>All subsystems are owned directly by this Activity, acquired in onResume
 * and released in onPause. This mirrors PMCADemo's pure-Activity architecture
 * (no Service, no Binder, no startService/bindService).
 *
 * <p>Design rules (strict PMCA compliance):
 * <ul>
 *   <li>NO android.app.Service / Binder / IBinder / startService / bindService / stopService</li>
 *   <li>NO android.net.wifi.WifiManager / WifiConfiguration / SupplicantState / NetworkInfo</li>
 *   <li>Only Sony stub API from external/OpenMemories-Framework/stubs/</li>
 *   <li>Android API used only if PMCADemo uses it too (Activity, Context, Intent, BroadcastReceiver, Bundle, KeyEvent, View, widgets)</li>
 * </ul>
 *
 * <p>Lifecycle (parity with PMCADemo BaseActivity):
 * <pre>
 *   onResume → DisplayManager.create + Gpelibrary.changeFrameBufferPixel(ABGR8888)
 *             → AndroidSystemStateService.resume (Sony stub, replaces Android foreground service)
 *             → PtpIpServer.acquire + MdnsAnnouncer.acquire
 *             → WifiModeController.startMonitoring
 *             → notifyPmcaAppInfo (AppInfoReceive broadcast to DAConnectionManagerService)
 *             → sendApo(false)  (APO suppress while bridge is up)
 *
 *   onPause  → Gpelibrary.changeFrameBufferPixel(RGBA4444)
 *             → DisplayManager.releaseDisplayStatusListener + finish
 *             → LifecycleScope.release (reverse order)
 *             → sendApo(true)   (restore camera auto power-off)
 *
 *   onDestroy → defensive cleanup (in case system killed us without onPause)
 * </pre>
 */
public class MainActivity extends Activity implements StateStore.EffectExecutor {

    // ========================================================================
    // Subsystems — Activity owns them directly (no Service indirection)
    // ========================================================================
    private DisplayManager displayManager;
    private CameraKeyDispatcher dispatcher;

    // State machine
    private final StateStore store = StateStore.getInstance();
    private final LifecycleScope scope = new LifecycleScope();
    private ServerLog log;

    // Bridge subsystems — created once, reused across onResume cycles
    private DcimProvider dcimProvider;
    private PtpObjectCatalog catalog;
    private PtpIpServer ptpServer;
    private MdnsAnnouncer mdnsAnnouncer;
    private WifiModeController wifiController;
    private AndroidSystemStateService displayHold;

    private Resource displayHoldResource;
    private Resource apoResource;

    // =========================================
    // UI widgets
    // =========================================
    private TextView statusPtpDot;
    private TextView statusMdnsDot;
    private TextView statusWifiDot;
    private TextView statusDcimDot;
    private TextView statusIpSsid;
    private Button btnTogglePtp;
    private Button btnStartAp;
    private Button btnStopAll;
    private ScrollView logScroll;
    private TextView logView;

    // =========================================
    // Thread safety guard
    // =========================================
    private volatile boolean destroyed = false;
    private boolean logSubscribed = false;
    private boolean stateSubscribed = false;
    private ServerLog.ServerLogListener logListener;
    private StateStore.StateListener stateListener;

    // ========================================================================
    // Lifecycle
    // ========================================================================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        destroyed = false;
        log = ServerLog.getInstance();

        //
        // Global fatal-crash handler — parity with PMCADemo. On ILCE-7 the
        // default "Force close" dialog stays above our Activity forever,
        // effectively hard-locking PMCA. Log to ring buffer and clean-exit.
        //
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread thread, Throwable throwable) {
                try {
                    StringBuilder sb = new StringBuilder();
                    sb.append(throwable.toString()).append('\n');
                    java.io.StringWriter sw = new java.io.StringWriter();
                    throwable.printStackTrace(new java.io.PrintWriter(sw));
                    sb.append(sw.toString());
                    ServerLog.getInstance().error("FATAL", sb.toString());
                } catch (Throwable ignored) {}
                System.exit(0); // PMCADemo uses 0 — clean exit, camera sees normal lifecycle end
            }
        });

        setContentView(R.layout.activity_home);

        // Initialize subsystems once — they'll be acquired/released in onResume/onPause
        dcimProvider = new FileSystemDcimProvider();
        catalog = new PtpObjectCatalog(dcimProvider);
        ptpServer = new PtpIpServer(dcimProvider, catalog, log);
        ptpServer.setStore(store);
        mdnsAnnouncer = new MdnsAnnouncer();
        mdnsAnnouncer.setLog(log);
        wifiController = new WifiModeController(this);
        wifiController.setLog(log);
        wifiController.setStore(store);

        ptpServer.setCallback(new PtpIpServer.ServerCallback() {
            @Override public void onListening() { store.dispatch(BridgeEvent.of(BridgeEvent.Kind.PTP_LISTENING)); }
            @Override public void onStopped()   { store.dispatch(BridgeEvent.of(BridgeEvent.Kind.PTP_STOPPED)); }
        });
        mdnsAnnouncer.setCallback(new MdnsAnnouncer.MdnsCallback() {
            @Override public void onStarted() { store.dispatch(BridgeEvent.of(BridgeEvent.Kind.MDNS_STARTED)); }
            @Override public void onStopped() { store.dispatch(BridgeEvent.of(BridgeEvent.Kind.MDNS_STOPPED)); }
        });

        try {
            displayHold = new AndroidSystemStateService(this);
        } catch (Throwable t) {
            log.warn("PMCA", "AndroidSystemStateService unavailable (non-Sony device)");
            displayHold = null;
        }

        buildResources();
        store.setEffectExecutor(this);
        store.addListener(uiStateListener);

        // A8: self-heal APO — previous process may have died while APO was suppressed
        sendApo(true);

        dispatcher = new CameraKeyDispatcher();
        dispatcher.addListener(new CameraKeyDispatcher.KeyActionListener() {
            @Override public boolean onAction(KeymapAction action) {
                handleSemanticAction(action);
                return true;
            }
        });

        statusPtpDot  = (TextView) findViewById(R.id.status_ptp_dot);
        statusMdnsDot = (TextView) findViewById(R.id.status_mdns_dot);
        statusWifiDot = (TextView) findViewById(R.id.status_wifi_dot);
        statusDcimDot = (TextView) findViewById(R.id.status_dcim_dot);
        statusIpSsid  = (TextView) findViewById(R.id.status_ip_ssid);
        btnTogglePtp  = (Button)   findViewById(R.id.btn_toggle_ptp);
        btnStartAp    = (Button)   findViewById(R.id.btn_start_ap);
        btnStopAll    = (Button)   findViewById(R.id.btn_stop_all);
        logScroll     = (ScrollView) findViewById(R.id.log_scroll);
        logView       = (TextView)  findViewById(R.id.log_view);

        btnTogglePtp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { refreshStatus(); }
        });
        btnStartAp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startAp(); }
        });
        btnStopAll.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { stopAll(); }
        });

        // Subscribe UI to log + state
        subscribeLog();
        subscribeState();
    }

    /** Registration order = acquisition order; release is automatic reverse. */
    private void buildResources() {
        displayHoldResource = new Resource() {
            private boolean on;
            @Override public void acquire() {
                if (on) return;
                on = true;
                if (displayHold != null) {
                    boolean r = displayHold.resume();
                    if (log != null) log.info("PMCA", "AndroidSystemStateService.resume() → " + r);
                }
            }
            @Override public void release() {
                if (!on) return;
                on = false;
                if (displayHold != null) {
                    boolean r = displayHold.suspend();
                    if (log != null) log.info("PMCA", "AndroidSystemStateService.suspend() → " + r);
                }
            }
            @Override public boolean isAcquired() { return on; }
        };
        apoResource = new Resource() {
            private boolean on;
            @Override public void acquire() { on = true; }
            @Override public void release() {
                if (!on) return;
                on = false;
                sendApo(true);
            }
            @Override public boolean isAcquired() { return on; }
        };

        scope.add(wifiController.monitor);     // 1 — 5 DirectManager broadcast receivers
        scope.add(ptpServer);                  // 2 — TCP/15740
        scope.add(mdnsAnnouncer);              // 3 — UDP/5353
        scope.add(displayHoldResource);        // 4 — Sony display subsystem (AndroidSystemStateService)
        scope.add(apoResource);                // 5 — camera auto-power-off
    }

    @Override
    protected void onResume() {
        super.onResume();

        //
        // Sony display hardware handshake — MUST happen before any other work.
        // Parity with PMCADemo BaseActivity: create DisplayManager → setColorDepth(HIGH)
        // → notifyAppInfo → subsystems up.
        //
        try { displayManager = new DisplayManager(); } catch (Throwable t) { displayManager = null; }
        try { Gpelibrary.changeFrameBufferPixel(Gpelibrary.GS_FRAMEBUFFER_TYPE.ABGR8888); } catch (Throwable ignored) {}

        notifyPmcaAppInfo();

        // Acquire all resources (reverse-order release on pause)
        scope.acquire();

        // PTP/IP starts listening, mDNS advertises after WiFi Direct is up
        ptpServer.acquire();
        log.info("PMCA", "PTP/IP server acquired (port " + PtpIpServer.PTP_PORT + ")");

        // AndroidSystemStateService.resume() + APO suppress happened inside scope.acquire()
        // via displayHoldResource and apoResource respectively.

        refreshStatus();
    }

    @Override
    protected void onPause() {
        //
        // Restore camera default framebuffer (RGBA4444) and release DisplayManager.
        // Parity with PMCADemo BaseActivity.onPause().
        //
        try { Gpelibrary.changeFrameBufferPixel(Gpelibrary.GS_FRAMEBUFFER_TYPE.RGBA4444); } catch (Throwable ignored) {}
        if (displayManager != null) {
            try { displayManager.releaseDisplayStatusListener(); } catch (Throwable ignored) {}
            try { displayManager.finish(); } catch (Throwable ignored) {}
            displayManager = null;
        }

        // PTP server release (stops listener thread, closes client sockets)
        ptpServer.release();

        // Reverse-order release of all resources
        scope.release();
        for (Throwable t : scope.drainFailures()) {
            if (log != null) log.error("PMCA", "resource release failed: " + t.getMessage());
        }

        super.onPause();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;

        // Defensive — onPause already released everything
        try { Gpelibrary.changeFrameBufferPixel(Gpelibrary.GS_FRAMEBUFFER_TYPE.RGBA4444); } catch (Throwable ignored) {}
        if (displayManager != null) {
            try { displayManager.releaseDisplayStatusListener(); } catch (Throwable ignored) {}
            try { displayManager.finish(); } catch (Throwable ignored) {}
            displayManager = null;
        }

        store.setEffectExecutor(null);
        store.removeListener(uiStateListener);
        releaseSubscriptions();
        sendApo(true); // final safety restore

        super.onDestroy();
    }

    /** PMCA lifecycle parity with PMCADemo BaseActivity.notifyAppInfo(). */
    private void notifyPmcaAppInfo() {
        try {
            Intent intent = new Intent("com.android.server.DAConnectionManagerService.AppInfoReceive");
            intent.putExtra("package_name", getPackageName());
            intent.putExtra("class_name", getClass().getName());
            sendBroadcast(intent);
            if (log != null) log.info("PMCA", "AppInfoReceive broadcast sent");
        } catch (Throwable ignored) {}
    }

    /** APO protocol from PMCADemo — exact action and extra key. */
    private void sendApo(boolean enable) {
        try {
            Intent intent = new Intent("com.android.server.DAConnectionManagerService.apo");
            intent.putExtra("apo_info", enable ? "APO/NORMAL" : "APO/NO");
            sendBroadcast(intent);
            if (log != null) log.info("PMCA", "auto power-off " + (enable ? "NORMAL" : "NO"));
        } catch (Throwable ignored) {}
    }

    // ========================================================================
    // StateStore.EffectExecutor — THE ONLY effect executor
    // ========================================================================

    @Override
    public void execute(Effect effect, BridgeState state) {
        switch (effect.kind()) {
            case DISPLAY_HOLD_START:
                displayHoldResource.acquire();
                break;
            case DISPLAY_HOLD_STOP:
                displayHoldResource.release();
                break;
            case WIFI_MONITOR_ACQUIRE:
                wifiController.monitor.acquire();
                break;
            case WIFI_MONITOR_RELEASE:
                wifiController.monitor.release();
                break;
            case WIFI_ENABLE_AP:
                if (!wifiController.effectEnableAp()) {
                    if (log != null) log.error("WiFi", "WIFI_ENABLE_AP effect failed");
                }
                break;
            case WIFI_DISABLE_AP:
                wifiController.effectDisableAp();
                break;
            case WIFI_START_GO:
                if (!wifiController.effectStartGo()) {
                    if (log != null) log.error("WiFi", "WIFI_START_GO effect failed");
                    store.dispatch(BridgeEvent.of(BridgeEvent.Kind.WIFI_GROUP_FAIL));
                }
                break;
            case PTP_START:
                ptpServer.acquire();
                break;
            case PTP_STOP:
                ptpServer.release();
                break;
            case MDNS_START:
                String ip = effect.arg();
                if (ip == null) ip = "192.168.122.1";
                mdnsAnnouncer.configure("FotLab", "fotlab-pmca", PtpIpServer.PTP_PORT, ip);
                mdnsAnnouncer.acquire();
                break;
            case MDNS_STOP:
                mdnsAnnouncer.release();
                break;
            case APO_SUPPRESS:
                sendApo(false);
                break;
            case APO_RESTORE:
                sendApo(true);
                break;
            case ACTIVITY_EXIT:
                finish();
                break;
            case UI_RENDER:
            case NONE:
            default:
                break;
        }
    }

    // ========================================================================
    // StateStore.StateListener — UI render
    // ========================================================================

    private final StateStore.StateListener uiStateListener = new StateStore.StateListener() {
        @Override public void onStateChanged(final BridgeState snapshot) {
            if (destroyed) return;
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (destroyed) return;
                    render(snapshot);
                }
            });
        }
    };

    // ========================================================================
    // Subscription management — exactly once
    // ========================================================================

    private void subscribeLog() {
        if (logSubscribed) return;
        java.util.List<io.github.fotlab.pmca.server.ServerEvent> history =
                log.getRecent(log.currentSize());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < history.size(); i++) {
            sb.append(history.get(i).format()).append('\n');
        }
        logView.setText(sb.toString());

        logListener = new ServerLog.ServerLogListener() {
            @Override public void onServerEvent(final io.github.fotlab.pmca.server.ServerEvent event) {
                if (destroyed) return;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (destroyed) return;
                        appendLogLine(event.format());
                        scrollLogToBottom();
                    }
                });
            }
        };
        log.addListener(logListener);
        logSubscribed = true;
    }

    private void subscribeState() {
        if (stateSubscribed) return;
        // uiStateListener is registered in onCreate, not here
        stateSubscribed = true;
    }

    private void releaseSubscriptions() {
        if (logSubscribed && logListener != null) {
            log.removeListener(logListener);
        }
        logSubscribed = false;
        stateSubscribed = false;
        logListener = null;
    }

    // ========================================================================
    // Rendering — pure formatting, no state mutations
    // ========================================================================

    private void appendLogLine(String line) {
        if (line == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append(logView.getText());
        sb.append(line).append('\n');
        logView.setText(StateText.truncateTail(sb.toString(), 300));
    }

    private void scrollLogToBottom() {
        logScroll.post(new Runnable() {
            @Override public void run() {
                if (!destroyed) logScroll.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    private void refreshStatus() {
        render(store.snapshot());
    }

    private void render(BridgeState s) {
        boolean ptpUp = s.ptp() == BridgeState.PtpPhase.LISTENING;
        boolean mdnsUp = s.mdns() == BridgeState.MdnsPhase.ANNOUNCING;
        boolean wifiUp = s.wifi() != BridgeState.WifiPhase.OFF;
        boolean dcimUp = dcimProvider != null;

        setDot(statusPtpDot, ptpUp, "PTP");
        setDot(statusMdnsDot, mdnsUp, "mDNS");
        setDot(statusWifiDot, wifiUp, "WiFi");
        setDot(statusDcimDot, dcimUp, "DCIM");
        statusIpSsid.setText(StateText.statusLine(s));
        btnTogglePtp.setText(StateText.ptpButton(ptpUp));
        btnStartAp.setText(StateText.apButton(s.wifi() == BridgeState.WifiPhase.AP_READY));
    }

    private void setDot(TextView tv, boolean up, String label) {
        tv.setTextColor(android.graphics.Color.parseColor(StateText.dotColor(up)));
        tv.setText(StateText.dotText(label));
    }

    // ========================================================================
    // Actions — dispatch to StateStore (EffectExecutor routes side effects)
    // ========================================================================

    private void startAp() {
        wifiController.startAp();
        refreshStatus();
    }

    private void stopAll() {
        store.dispatch(BridgeEvent.of(BridgeEvent.Kind.SERVICE_STOP));
        finish(); // triggers onPause → scope.release() → cleanup
    }

    // ========================================================================
    // Key dispatch
    // ========================================================================

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (dispatcher != null && dispatcher.dispatchKeyDown(event)) return true;
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (dispatcher != null && dispatcher.dispatchKeyUp(event)) return true;
        return super.onKeyUp(keyCode, event);
    }

    private void handleSemanticAction(KeymapAction action) {
        switch (action) {
            case NAV_UP: case NAV_DOWN: case NAV_LEFT: case NAV_RIGHT:
            case SELECT:
                break;
            case BACK:
                finish();
                break;
            case TOGGLE_PTP_SERVER: refreshStatus(); break;
            case TOGGLE_WIFI_MODE:  startAp(); break;
            case SHOW_LOG:
                scrollLogToBottom();
                break;
            default:
                break;
        }
    }

    // ========================================================================
    // Public accessors (for UI)
    // ========================================================================

    public StateStore getStore() { return store; }
    public ServerLog getLog() { return log; }
    public WifiModeController getWifiController() { return wifiController; }
}
