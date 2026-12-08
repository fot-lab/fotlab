package io.github.fotlab.pmca.iptp;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.KeyEvent;
import android.widget.TextView;

import com.sony.jp.androidsystemstateservice.AndroidSystemStateService;
import com.sony.scalar.hardware.avio.DisplayManager;
import com.sony.scalar.sysutil.didep.Gpelibrary;

import io.github.fotlab.pmca.dcim.DcimProvider;
import io.github.fotlab.pmca.dcim.FileSystemDcimProvider;
import io.github.fotlab.pmca.dcim.PtpObjectCatalog;
import io.github.fotlab.pmca.keymap.CameraKeyDispatcher;
import io.github.fotlab.pmca.keymap.KeymapAction;
import io.github.fotlab.pmca.lifecycle.LifecycleScope;
import io.github.fotlab.pmca.lifecycle.Resource;
import io.github.fotlab.pmca.mdns.MdnsAnnouncer;
import io.github.fotlab.pmca.server.ServerEvent;
import io.github.fotlab.pmca.server.ServerLog;
import io.github.fotlab.pmca.state.BridgeEvent;
import io.github.fotlab.pmca.state.BridgeState;
import io.github.fotlab.pmca.state.Effect;
import io.github.fotlab.pmca.state.StateStore;
import io.github.fotlab.pmca.util.StateText;
import io.github.fotlab.pmca.wifi.WifiModeController;

/**
 * PMCA Dashboard Activity — Activity-only + PMCADemo-verified widgets only.
 *
 * <p>WIDGET RULES (strict PMCA compliance):
 * <ul>
 *   <li>ONLY {@code android.widget.TextView} — PMCADemo uses it everywhere
 *       (log.xml, activity_wifi.xml, camera.xml). Zero other widget types.</li>
 *   <li>Layout root: {@code RelativeLayout} — PMCADemo 6/6 layouts use it.</li>
 *   <li>NO {@code Button} / {@code ScrollView} / {@code LinearLayout} /
 *       {@code ListView}: PMCADemo's list screens pull in ArrayAdapter,
 *       LayoutInflater and {@code android.R.layout.*}; we reproduce the same
 *       interaction with plain TextViews instead.</li>
 * </ul>
 *
 * <p>UI MODEL — a five-row menu rendered into ONE TextView (see
 * {@link StateText#menuText}). This is PMCADemo's D-pad list behaviour without
 * the AdapterView: D-pad moves a '&gt;' cursor, ENTER "clicks" the row
 * (PMCADemo's {@code onItemClick}), MENU/SK1 backs out. Every row is wired to a
 * real subsystem; nothing here is decorative.
 *
 * <p>Physical keys (scan codes verbatim from the OpenMemories
 * {@code ScalarInput.j} stub — see {@code keymap/KeyScanCodes}):
 * <pre>
 *   UP / DOWN      → move the menu cursor
 *   ENTER / PLAY   → activate the highlighted row
 *   MENU / SK1     → back: stop everything and exit
 *   FN             → shortcut: WiFi AP row
 *   C1             → shortcut: PTP server row
 *   MOVIE (STASTOP)→ shortcut: jump the log to the newest line
 * </pre>
 *
 * <p>LIFECYCLE RULES — full parity with PMCADemo BaseActivity:
 * <pre>
 *   onResume → DisplayManager.create + Gpelibrary.setColorDepth(HIGH)
 *             → notifyPmcaAppInfo
 *             → StateStore: SERVICE_CREATE + SERVICE_START (the reducers that
 *               make UI_AP_REQUEST legal; effects drive PTP/monitor)
 *             → LifecycleScope.acquire: wifiMonitor → ptp → mdns → displayHold → apo
 *             → sendApo(false)
 *
 *   onPause  → Gpelibrary.setColorDepth(LOW) + DisplayManager.release
 *             → LifecycleScope.release (reverse order) → sendApo(true)
 * </pre>
 *
 * <p>ALL Android WiFi API calls (WifiManager, WifiInfo, SupplicantState,
 * NetworkInfo) are removed. ALL Sony WiFi is via DirectManager stub only —
 * which is Wi-Fi Direct (P2P) and can only act as Group Owner here; there is
 * no infrastructure-STA path in DirectManager (see OPENMEMORIES-API-WIFI.md).
 * NO Service / Binder / startService / bindService.
 */
public class MainActivity extends Activity implements StateStore.EffectExecutor {

    // ========================================================================
    // Sony hardware — stub-verified, no reflection
    // ========================================================================
    private DisplayManager displayManager;
    private AndroidSystemStateService displayHold;

    // ========================================================================
    // Subsystems — Activity owns them directly (no Service)
    // ========================================================================
    private final StateStore store = StateStore.getInstance();
    private final LifecycleScope scope = new LifecycleScope();
    private ServerLog log;
    private CameraKeyDispatcher dispatcher;

    private DcimProvider dcimProvider;
    private PtpObjectCatalog catalog;
    private PtpIpServer ptpServer;
    private MdnsAnnouncer mdnsAnnouncer;
    private WifiModeController wifiController;

    private Resource displayHoldResource;
    private Resource apoResource;

    // ========================================================================
    // UI — PMCADemo-verified widgets only (TextView only)
    // ========================================================================
    private TextView statusLine;
    private TextView menuView;
    private TextView logView;

    /**
     * Log view capacity in lines. Deliberately equal to
     * {@link ServerLog#DEFAULT_CAPACITY}: the ring and the view keep the same
     * number of entries, so nothing retained is left unrenderable and nothing
     * rendered has already been dropped.
     */
    private static final int LOG_VIEW_MAX_LINES = ServerLog.DEFAULT_CAPACITY;

    /** Menu cursor — always in [0, StateText.ROW_COUNT). */
    private int menuIndex = StateText.ROW_WIFI;

    // ========================================================================
    // Thread safety
    // ========================================================================
    private volatile boolean destroyed = false;
    private boolean logSubscribed = false;
    private ServerLog.ServerLogListener logListener;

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
                System.exit(0); // PMCADemo uses 0 — clean exit
            }
        });

        setContentView(R.layout.activity_home);

        // UI widgets — only TextView (PMCADemo-verified)
        statusLine = (TextView) findViewById(R.id.status_line);
        menuView   = (TextView) findViewById(R.id.menu_view);
        logView    = (TextView) findViewById(R.id.log_view);

        // Bridge subsystems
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
            @Override public void onStarted()  { store.dispatch(BridgeEvent.of(BridgeEvent.Kind.MDNS_STARTED)); }
            @Override public void onStopped()  { store.dispatch(BridgeEvent.of(BridgeEvent.Kind.MDNS_STOPPED)); }
        });

        // Sony hardware — optional (may fail on non-Sony devices)
        try { displayHold = new AndroidSystemStateService(this); } catch (Throwable t) {
            log.warn("PMCA", "AndroidSystemStateService unavailable");
            displayHold = null;
        }

        buildResources();
        store.setEffectExecutor(this);
        store.addListener(uiStateListener);

        // A8: self-heal APO
        sendApo(true);

        dispatcher = new CameraKeyDispatcher();
        dispatcher.addListener(new CameraKeyDispatcher.KeyActionListener() {
            @Override public boolean onAction(KeymapAction action) {
                return handleSemanticAction(action);
            }
        });

        subscribeLog();

        //
        // Arm the state machine. Without SERVICE_CREATE the store stays in NEW
        // and every UI_AP_REQUEST is silently dropped (the reducer guards on
        // service == RUNNING) — that was the "AP button does nothing" bug.
        //
        store.dispatch(BridgeEvent.of(BridgeEvent.Kind.SERVICE_CREATE));
        render(store.snapshot());
    }

    /** Registration order = acquisition order; release is automatic reverse. */
    private void buildResources() {
        displayHoldResource = new Resource() {
            private boolean on;
            @Override public void acquire() {
                if (on) return; on = true;
                if (displayHold != null) {
                    boolean r = displayHold.resume();
                    if (log != null) log.info("PMCA", "AndroidSystemStateService.resume() → " + r);
                }
            }
            @Override public void release() {
                if (!on) return; on = false;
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
                if (!on) return; on = false;
                sendApo(true);
            }
            @Override public boolean isAcquired() { return on; }
        };

        scope.add(wifiController.monitor);     // 1 — 5 DirectManager broadcast receivers
        scope.add(ptpServer);                  // 2 — TCP/15740
        scope.add(mdnsAnnouncer);              // 3 — UDP/5353
        scope.add(displayHoldResource);        // 4 — Sony display subsystem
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

        //
        // Start the bridge BEFORE acquiring resources: SERVICE_START puts ptp
        // into STARTING, so the PTP_LISTENING fired by the accept loop is
        // accepted by the reducer instead of being dropped as a stale event.
        // Both dispatches are idempotent (guards on NEW/DESTROYED and CREATED).
        //
        store.dispatch(BridgeEvent.of(BridgeEvent.Kind.SERVICE_CREATE));
        store.dispatch(BridgeEvent.of(BridgeEvent.Kind.SERVICE_START));
        ensurePtpStarting();

        // Acquire all resources (reverse-order release on pause)
        scope.acquire();
        log.info("PMCA", "PTP/IP server listening on port " + PtpIpServer.PTP_PORT);

        render(store.snapshot());
    }

    /**
     * After a pause/resume cycle the server was torn down but the store may
     * still be RUNNING: re-arm the PTP axis so the next onListening is legal.
     */
    private void ensurePtpStarting() {
        BridgeState s = store.snapshot();
        if (s.service() == BridgeState.ServicePhase.RUNNING
                && s.ptp() == BridgeState.PtpPhase.STOPPED
                && !ptpServer.isAcquired()) {
            store.dispatch(BridgeEvent.of(BridgeEvent.Kind.PTP_STARTING));
        }
    }

    @Override
    protected void onPause() {
        // Restore camera default framebuffer + release DisplayManager
        try { Gpelibrary.changeFrameBufferPixel(Gpelibrary.GS_FRAMEBUFFER_TYPE.RGBA4444); } catch (Throwable ignored) {}
        if (displayManager != null) {
            try { displayManager.releaseDisplayStatusListener(); } catch (Throwable ignored) {}
            try { displayManager.finish(); } catch (Throwable ignored) {}
            displayManager = null;
        }

        ptpServer.release();
        scope.release();
        for (Throwable t : scope.drainFailures()) {
            if (log != null) log.error("PMCA", "resource release failed: " + t.getMessage());
        }

        super.onPause();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;

        // Defensive cleanup (in case system killed us without onPause)
        try { Gpelibrary.changeFrameBufferPixel(Gpelibrary.GS_FRAMEBUFFER_TYPE.RGBA4444); } catch (Throwable ignored) {}
        if (displayManager != null) {
            try { displayManager.releaseDisplayStatusListener(); } catch (Throwable ignored) {}
            try { displayManager.finish(); } catch (Throwable ignored) {}
            displayManager = null;
        }

        store.setEffectExecutor(null);
        store.removeListener(uiStateListener);
        if (logSubscribed && logListener != null) log.removeListener(logListener);
        logSubscribed = false;
        sendApo(true);

        //
        // Terminal transition: STOPPING → DESTROYED re-arms the store for the
        // next launch (DESTROYED is the only phase SERVICE_CREATE accepts
        // besides NEW). ACTIVITY_EXIT is skipped here because we are already
        // being destroyed.
        //
        store.dispatch(BridgeEvent.of(BridgeEvent.Kind.SERVICE_STOP));
        store.dispatch(BridgeEvent.of(BridgeEvent.Kind.SERVICE_DESTROYED));

        super.onDestroy();
    }

    /** PMCA lifecycle — parity with PMCADemo BaseActivity.notifyAppInfo(). */
    private void notifyPmcaAppInfo() {
        try {
            Intent intent = new Intent("com.android.server.DAConnectionManagerService.AppInfoReceive");
            intent.putExtra("package_name", getPackageName());
            intent.putExtra("class_name", getClass().getName());
            sendBroadcast(intent);
            if (log != null) log.info("PMCA", "AppInfoReceive broadcast sent");
        } catch (Throwable ignored) {}
    }

    /** Parity with PMCADemo APO protocol — exact action + extra key. */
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
            case DISPLAY_HOLD_START: displayHoldResource.acquire(); break;
            case DISPLAY_HOLD_STOP:  displayHoldResource.release(); break;
            case WIFI_MONITOR_ACQUIRE: wifiController.monitor.acquire(); break;
            case WIFI_MONITOR_RELEASE: wifiController.monitor.release(); break;
            case WIFI_ENABLE_AP:
                if (!wifiController.effectEnableAp()) {
                    log.error("WiFi", "WIFI_ENABLE_AP effect failed");
                    // DirectManager refused / missing → leave ENABLE_PENDING and
                    // surface FAILED instead of hanging on "STARTING" forever.
                    store.dispatch(BridgeEvent.of(BridgeEvent.Kind.WIFI_GROUP_FAIL));
                }
                break;
            case WIFI_DISABLE_AP:
                wifiController.effectDisableAp();
                break;
            case WIFI_START_GO:
                if (!wifiController.effectStartGo()) {
                    log.error("WiFi", "WIFI_START_GO effect failed");
                    store.dispatch(BridgeEvent.of(BridgeEvent.Kind.WIFI_GROUP_FAIL));
                }
                break;
            case PTP_START: ptpServer.acquire(); break;
            case PTP_STOP: ptpServer.release(); break;
            case MDNS_START:
                String ip = effect.arg() != null ? effect.arg() : WifiModeController.GO_IP_ADDRESS;
                mdnsAnnouncer.configure("FotLab", "fotlab-pmca", PtpIpServer.PTP_PORT, ip);
                mdnsAnnouncer.acquire();
                break;
            case MDNS_STOP: mdnsAnnouncer.release(); break;
            case APO_SUPPRESS: sendApo(false); break;
            case APO_RESTORE: sendApo(true); break;
            case ACTIVITY_EXIT:
                if (!isFinishing()) finish();
                break;
            case UI_RENDER: case NONE: default: break;
        }
    }

    // ========================================================================
    // StateListener + LogListener — UI updates on main thread only
    // ========================================================================

    private final StateStore.StateListener uiStateListener = new StateStore.StateListener() {
        @Override public void onStateChanged(final BridgeState snapshot) {
            if (destroyed) return;
            runOnUiThread(new Runnable() {
                @Override public void run() { if (!destroyed) render(snapshot); }
            });
        }
    };

    private void subscribeLog() {
        if (logSubscribed) return;
        java.util.List<ServerEvent> history = log.getRecent(log.currentSize());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < history.size(); i++) sb.append(history.get(i).format()).append('\n');
        // Same cap as the incremental path: a back-populate must never show more
        // lines than one event later would keep.
        logView.setText(StateText.truncateTail(sb.toString(), LOG_VIEW_MAX_LINES));

        logListener = new ServerLog.ServerLogListener() {
            @Override public void onServerEvent(final ServerEvent event) {
                if (destroyed) return;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (destroyed) return;
                        StringBuilder sb2 = new StringBuilder();
                        sb2.append(logView.getText()).append(event.format()).append('\n');
                        logView.setText(StateText.truncateTail(sb2.toString(), LOG_VIEW_MAX_LINES));
                    }
                });
            }
        };
        log.addListener(logListener);
        logSubscribed = true;
    }

    private void render(BridgeState s) {
        statusLine.setText(StateText.statusLine(s));
        menuView.setText(StateText.menuText(s, menuIndex));
    }

    private void renderMenu() {
        menuView.setText(StateText.menuText(store.snapshot(), menuIndex));
    }

    // ========================================================================
    // Key dispatch — D-pad navigation + ENTER "click", PMCADemo semantics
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

    /**
     * @return true when the key was consumed. Returning false lets the platform
     *         handle it (and matches PMCADemo's per-key return values).
     */
    private boolean handleSemanticAction(KeymapAction action) {
        switch (action) {
            case NAV_UP:
                moveCursor(-1);
                return true;
            case NAV_DOWN:
                moveCursor(1);
                return true;
            case NAV_LEFT:
            case NAV_RIGHT:
                // Reserved: page the log by ±1 screen once we add paging.
                return true;
            case SELECT:
                activateRow(menuIndex);
                return true;
            case BACK:
                requestExit();
                return true;
            case TOGGLE_WIFI_MODE:
                toggleWifiAp();
                return true;
            case TOGGLE_PTP_SERVER:
                togglePtpServer();
                return true;
            case SHOW_LOG:
                logView.scrollBy(0, 100000);   // jump to the newest line
                return true;
            case TOGGLE_MDNS:
                toggleMdns();
                return true;
            default:
                return false;
        }
    }

    private void moveCursor(int delta) {
        menuIndex = (menuIndex + delta + StateText.ROW_COUNT) % StateText.ROW_COUNT;
        renderMenu();
    }

    /** "Click" the highlighted row — PMCADemo's onItemClick equivalent. */
    private void activateRow(int row) {
        switch (row) {
            case StateText.ROW_WIFI:  toggleWifiAp(); break;
            case StateText.ROW_PTP:   togglePtpServer(); break;
            case StateText.ROW_MDNS:  toggleMdns(); break;
            case StateText.ROW_CLEAR:
                logView.setText("");
                log.info("UI", "log view cleared (ring buffer kept)");
                break;
            case StateText.ROW_EXIT:  requestExit(); break;
            default: break;
        }
    }

    // ========================================================================
    // Row actions — every row maps to a real subsystem call
    // ========================================================================

    private void toggleWifiAp() {
        BridgeState s = store.snapshot();
        if (wifiController.isApActive()) {
            log.info("UI", "WiFi AP → stopping (GO down, app stays)");
            wifiController.stopAp();
            return;
        }
        if (!wifiController.startAp()) {
            log.warn("UI", "WiFi AP request rejected — bridge is " + s.service());
        }
    }

    private void togglePtpServer() {
        if (ptpServer.isAcquired()) {
            log.info("UI", "PTP server → stopping");
            ptpServer.release();          // callback dispatches PTP_STOPPED
            return;
        }
        BridgeState s = store.snapshot();
        if (s.ptp() != BridgeState.PtpPhase.STOPPED) {
            log.warn("UI", "PTP server busy (" + s.ptp() + ")");
            return;
        }
        store.dispatch(BridgeEvent.of(BridgeEvent.Kind.PTP_STARTING));
        ptpServer.acquire();              // callback dispatches PTP_LISTENING
        log.info("UI", "PTP server → starting on :" + PtpIpServer.PTP_PORT);
    }

    private void toggleMdns() {
        if (mdnsAnnouncer.isAcquired()) {
            log.info("UI", "mDNS → stopping");
            mdnsAnnouncer.release();      // callback dispatches MDNS_STOPPED
            return;
        }
        BridgeState s = store.snapshot();
        String ip = s.ip();
        if (ip == null) {
            log.warn("UI", "mDNS needs an IP — start WiFi AP first");
            return;
        }
        if (s.mdns() != BridgeState.MdnsPhase.STOPPED) {
            log.warn("UI", "mDNS busy (" + s.mdns() + ")");
            return;
        }
        store.dispatch(BridgeEvent.of(BridgeEvent.Kind.MDNS_STARTING));
        mdnsAnnouncer.configure("FotLab", "fotlab-pmca", PtpIpServer.PTP_PORT, ip);
        mdnsAnnouncer.acquire();
        log.info("UI", "mDNS → announcing fotlab-pmca at " + ip);
    }

    private void requestExit() {
        log.info("UI", "exit requested");
        store.dispatch(BridgeEvent.of(BridgeEvent.Kind.SERVICE_STOP));
        if (!isFinishing()) finish();
    }

    // ========================================================================
    // Public
    // ========================================================================

    public StateStore getStore() { return store; }
    public ServerLog getLog() { return log; }
    public Context getPmcaContext() { return this; }
}