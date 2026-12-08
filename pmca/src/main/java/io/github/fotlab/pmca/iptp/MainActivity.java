package io.github.fotlab.pmca.iptp;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.Layout;
import android.text.StaticLayout;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.sony.jp.androidsystemstateservice.AndroidSystemStateService;
import com.sony.scalar.hardware.avio.DisplayManager;
import com.sony.scalar.sysutil.didep.Gpelibrary;

import io.github.fotlab.pmca.dcim.DcimProvider;
import io.github.fotlab.pmca.dcim.FileSystemDcimProvider;
import io.github.fotlab.pmca.dcim.PtpObjectCatalog;
import io.github.fotlab.pmca.keymap.CameraKeyDispatcher;
import io.github.fotlab.pmca.keymap.KeymapAction;
import io.github.fotlab.pmca.keymap.VirtualKey;
import io.github.fotlab.pmca.lifecycle.LifecycleScope;
import io.github.fotlab.pmca.lifecycle.Resource;
import io.github.fotlab.pmca.mdns.MdnsAnnouncer;
import io.github.fotlab.pmca.server.ServerEvent;
import io.github.fotlab.pmca.server.ServerLog;
import io.github.fotlab.pmca.state.BridgeEvent;
import io.github.fotlab.pmca.state.BridgeState;
import io.github.fotlab.pmca.state.Effect;
import io.github.fotlab.pmca.state.StateStore;
import io.github.fotlab.pmca.ui.UiAction;
import io.github.fotlab.pmca.ui.UiKeyRouter;
import io.github.fotlab.pmca.ui.UiMode;
import io.github.fotlab.pmca.util.StateText;
import io.github.fotlab.pmca.wifi.WifiModeController;

/**
 * PMCA Dashboard Activity.
 *
 * <p>SCREEN — three fixed bands, no scrolling (embedded camera LCD):
 * <pre>
 *   status bar : "Press MENU to exit." + ● WiFi / IP / PTP
 *   log        : tail of ServerLog,  weight 1
 *   operation  : standby buttons or hot-AP info, weight 1 (same height as log)
 * </pre>
 *
 * <p>TWO STATES (see {@link UiMode}):
 * <pre>
 *   STANDBY — WiFi off. Operation area: [AP] [STA]. Hint "Press MENU to exit."
 *             MENU → leave the app.  AP + CONFIRM → bring the Direct group up.
 *   HOTAP   — Direct GO up. Operation area: SSID / PASS / endpoint.
 *             Hint "Press MENU to stop."  MENU → drop the group, back to STANDBY.
 * </pre>
 *
 * <p>KEY ROUTING — three explicit layers so the physical key can be swapped
 * without touching UI logic:
 * <pre>
 *   scan code → KeymapAction (SonyIlce7KeymapTable, per camera model)
 *             → VirtualKey   (keymap/VirtualKey)
 *             → UiAction     (ui/UiKeyRouter, depends on UiMode + focus)
 * </pre>
 * MENU is the ONLY exit key. We deliberately do not copy PMCADemo's
 * "DELETE acts as back" behaviour.
 *
 * <p>FOCUS — only the two standby buttons are focusable. D-pad LEFT/UP focuses
 * AP, RIGHT/DOWN focuses STA; repeat stays on the same button. Nothing else on
 * screen can take focus, so the camera's D-pad can never wander off the pane.
 *
 * <p>WIDGETS — LinearLayout / TextView are the ones PMCADemo demonstrably uses;
 * Button is the single product-approved exception for this screen. No
 * ScrollView anywhere: the two weighted panes split the height, so the layout
 * cannot overflow.
 *
 * <p>ALL Android WiFi API calls are removed. Sony WiFi is DirectManager only
 * (AP / Group Owner); there is no infrastructure-STA path in the firmware.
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
    // UI
    // ========================================================================
    private TextView statusHint;
    private TextView statusInfo;
    private TextView logView;

    private LinearLayout standbyPane;
    private LinearLayout hotapPane;
    private Button btnAp;
    private Button btnSta;
    private TextView apSsidView;
    private TextView apPskView;
    private TextView apEndpointView;

    /**
     * Buffered log lines kept in RAM (independent of the pane size). The pane
     * shows only as many whole lines as fit; this buffer keeps the rest so the
     * view can be re-laid out from history when the pane height changes.
     */
    private static final int LOG_BUFFER_MAX_LINES = 300;

    /**
     * How many whole lines the pane can actually show. Derived at runtime from
     * the measured height — NOT hardcoded, because a fixed count either leaves a
     * blank band or clips the newest line in half (the camera LCD rounds the
     * weighted pane height to a non-integer multiple of the line height).
     */
    private int logLineCapacity = 8;

    /** Last {@link #LOG_BUFFER_MAX_LINES} lines, independent of what is on screen. */
    private final StringBuilder logBuffer = new StringBuilder();

    /** Coalesces bursts: one pending re-render at a time, however many events land. */
    private boolean logRenderQueued = false;

    private final Runnable logRenderTick = new Runnable() {
        @Override public void run() {
            logRenderQueued = false;
            if (destroyed) return;
            recomputeLogCapacity();
            renderLogTail();
        }
    };

    /**
     * Queues one re-render on the log view. Posting (instead of rendering inline)
     * is also what makes the first render correct: a {@code post} runs after the
     * layout pass, so the pane has real pixel dimensions by then.
     */
    private void scheduleLogRender() {
        if (logRenderQueued || logView == null) return;
        logRenderQueued = true;
        logView.post(logRenderTick);
    }

    /** Current screen state — derived from the bridge, never stored elsewhere. */
    private UiMode mode = UiMode.STANDBY;

    /** Which standby button owns the D-pad: {@link UiKeyRouter#FOCUS_AP} or STA. */
    private int focusIndex = UiKeyRouter.FOCUS_AP;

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

        // UI widgets
        statusHint      = (TextView) findViewById(R.id.status_hint);
        statusInfo      = (TextView) findViewById(R.id.status_info);
        logView         = (TextView) findViewById(R.id.log_view);
        standbyPane     = (LinearLayout) findViewById(R.id.op_standby);
        hotapPane       = (LinearLayout) findViewById(R.id.op_hotap);
        btnAp           = (Button) findViewById(R.id.btn_ap);
        btnSta          = (Button) findViewById(R.id.btn_sta);
        apSsidView      = (TextView) findViewById(R.id.ap_ssid);
        apPskView       = (TextView) findViewById(R.id.ap_psk);
        apEndpointView  = (TextView) findViewById(R.id.ap_endpoint);

        btnAp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startAp("button"); }
        });
        btnSta.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                // STA is intentionally not wired: Sony PMCA WiFi is DirectManager
                // (Group Owner) only — there is no infrastructure-STA path.
                log.warn("UI", "STA mode is not available on this firmware (Direct AP only)");
            }
        });

        // Bridge subsystems
        dcimProvider = new FileSystemDcimProvider();
        // Record the DCIM root the provider picked: GetObjectHandles depends on it,
        // and this line is how a device run turns the choice into evidence.
        log.info("DCIM", "root=" + dcimProvider.getRootPath());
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
            @Override public void onFailed(String reason) {
                // Silent STARTING forever was the old behaviour; a refused socket
                // or a dead multicast lock must be visible on screen and in the log.
                log.error("mDNS", "responder failed: " + reason);
                store.dispatch(BridgeEvent.of(BridgeEvent.Kind.MDNS_FAILED));
            }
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
                return handleKeymapAction(action);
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
        restoreFocus();
    }

    /**
     * The log pane can only be sized correctly once the window has been laid out,
     * so the line capacity is computed here (API-1-safe place to observe the
     * first real measurement) and the buffered tail is re-rendered.
     */
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus || destroyed) return;
        recomputeLogCapacity();
        renderLogTail();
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

        //
        // Radio teardown on the way out — parity with PMCADemo onPause
        // (WifiDirectActivity:111-112: setDirectEnabled(false) then
        // setWifiEnabled(false)). Two layers, on purpose:
        //   1. a state-machine stop, so the screen/bridge state matches reality;
        //   2. a hardware fallback for paths that never entered the state machine
        //      (FAILED, or a pause before any broadcast arrived).
        // shutdownRadio() is a no-op when this app never switched the radio on,
        // so a plain open-and-exit cannot kill the camera's own WiFi.
        //
        if (wifiController != null) {
            BridgeState.WifiPhase w = store.snapshot().wifi();
            if (w == BridgeState.WifiPhase.ENABLE_PENDING
                    || w == BridgeState.WifiPhase.GROUP_PENDING
                    || w == BridgeState.WifiPhase.AP_READY) {
                wifiController.stopAp();
            }
            wifiController.shutdownRadio();
        }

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
        // Last line of defence: the effect executor is gone, so this calls the
        // hardware directly. Idempotent — onPause normally already did it.
        if (wifiController != null) wifiController.shutdownRadio();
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
                // The endpoint comes from the state machine (AP or STA), never
                // from a hard-coded GO address: STA later reuses this exact path.
                String ip = effect.arg();
                if (ip == null) {
                    log.error("mDNS", "MDNS_START without an endpoint — refusing to advertise");
                    store.dispatch(BridgeEvent.of(BridgeEvent.Kind.MDNS_FAILED));
                    break;
                }
                mdnsAnnouncer.configure("PMCA-iPTP", "fotlab-pmca.local.", PtpIpServer.PTP_PORT, ip);
                mdnsAnnouncer.acquire();
                break;
            case MDNS_STOP: mdnsAnnouncer.release(); break;
            case APO_SUPPRESS: sendApo(false); break;
            case APO_RESTORE: sendApo(true); break;
            case ACTIVITY_EXIT:
                if (!isFinishing()) finish();
                break;
            case NONE: default: break;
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

        // Back-fill the whole ring buffer once; the on-screen tail is derived from
        // it, so a pane whose height is still unknown renders a conservative tail
        // and is corrected as soon as layout measures it.
        logBuffer.setLength(0);
        java.util.List<ServerEvent> history = log.getRecent(log.currentSize());
        for (int i = 0; i < history.size(); i++) {
            appendLogLine(history.get(i).formatDisplay());
        }
        scheduleLogRender();

        logListener = new ServerLog.ServerLogListener() {
            @Override public void onServerEvent(final ServerEvent event) {
                if (destroyed) return;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (destroyed) return;
                        appendLogLine(event.formatDisplay());
                        scheduleLogRender();
                    }
                });
            }
        };
        log.addListener(logListener);
        logSubscribed = true;
    }

    /**
     * Appends ONE event as exactly one line.
     *
     * <p>The invariant is "the buffer is always line-terminated". It used to be
     * broken by {@link #trimLogBuffer()}: trimming drops the trailing empty entry
     * (and with it the final '\n'), so the NEXT append landed on the same line as
     * the previous one and the pane showed several events glued together. The
     * repair is two-sided — re-terminate after trimming, and re-terminate before
     * appending — so the bug cannot come back through one path alone.
     */
    private void appendLogLine(String line) {
        if (logBuffer.length() > 0 && logBuffer.charAt(logBuffer.length() - 1) != '\n') {
            logBuffer.append('\n');
        }
        logBuffer.append(line).append('\n');
        trimLogBuffer();
    }

    /**
     * Keeps the RAM buffer bounded to {@link #LOG_BUFFER_MAX_LINES} whole lines,
     * preserving the trailing '\n' so the next append still starts a new line.
     */
    private void trimLogBuffer() {
        String s = StateText.truncateTail(logBuffer.toString(), LOG_BUFFER_MAX_LINES);
        if (s.length() == logBuffer.length()) return;      // nothing trimmed
        logBuffer.setLength(0);
        logBuffer.append(s);
        if (logBuffer.length() > 0 && logBuffer.charAt(logBuffer.length() - 1) != '\n') {
            logBuffer.append('\n');
        }
    }

    /**
     * Recomputes how many WHOLE lines fit in the pane, from the measured pixel
     * height. Until the first layout pass the height is 0, so the previous value
     * (initially 8) is kept — never a guess that could overflow the view.
     */
    private void recomputeLogCapacity() {
        if (logView == null) return;
        int lineHeight = logView.getLineHeight();
        int contentHeight = logView.getHeight()
                - logView.getPaddingTop() - logView.getPaddingBottom();
        if (lineHeight <= 0 || contentHeight <= 0) return;
        int fit = contentHeight / lineHeight;
        if (fit < 1) fit = 1;
        logLineCapacity = fit;
    }

    /**
     * Puts the last whole lines that fit into the view.
     *
     * <p>Two separate limits apply and both must hold:
     * <ul>
     *   <li><b>entries</b> — the '\n' lines handed to the view;</li>
     *   <li><b>visual rows</b> — an entry that is too wide WRAPS into two rows, so
     *       an entry count alone would still overflow and clip the newest row.</li>
     * </ul>
     * So the tail is trimmed from the top until the measured {@link StaticLayout}
     * row count fits {@link #logLineCapacity}. The result sits on the bottom edge
     * and the newest line is always complete.
     */
    private void renderLogTail() {
        if (logView == null) return;

        // Cheap first pass: never consider more entries than the pane could show
        // even if none of them wrapped.
        String tail = StateText.truncateTail(logBuffer.toString(), logLineCapacity * 2);

        int width = logView.getWidth()
                - logView.getPaddingLeft() - logView.getPaddingRight();
        int contentHeight = logView.getHeight()
                - logView.getPaddingTop() - logView.getPaddingBottom();
        if (width > 0 && contentHeight > 0) {
            int guard = LOG_BUFFER_MAX_LINES;
            while (visualRows(tail, width) > logLineCapacity && guard-- > 0) {
                int nl = tail.indexOf('\n');
                if (nl < 0) break;           // a single oversized entry: nothing to drop
                tail = tail.substring(nl + 1);
            }
        }
        logView.setText(tail);
    }

    /** Rows this text actually occupies at the given content width (wrapping included). */
    private int visualRows(String text, int width) {
        try {
            StaticLayout layout = new StaticLayout(text, logView.getPaint(), width,
                    Layout.Alignment.ALIGN_NORMAL, 1.0f, 0.0f, false);
            return layout.getLineCount();
        } catch (Throwable t) {
            // Conservative fallback: treat each entry as one row.
            return text.split("\n").length;
        }
    }

    // ========================================================================
    // Render — pure function of the bridge snapshot
    // ========================================================================

    private void render(BridgeState s) {
        mode = UiMode.from(s.wifi());

        statusHint.setText(mode.isHotAp() ? R.string.hint_menu_stop : R.string.hint_menu_exit);
        statusInfo.setText(StateText.statusSummary(s, ptpServer.listenPort()));

        boolean hotap = mode.isHotAp();
        standbyPane.setVisibility(hotap ? View.GONE : View.VISIBLE);
        hotapPane.setVisibility(hotap ? View.VISIBLE : View.GONE);

        if (hotap) {
            String ssid = wifiController.currentSsid();
            String psk = wifiController.currentPsk();
            apSsidView.setText(getString(R.string.ap_ssid_fmt, ssid == null ? "--" : ssid));
            apPskView.setText(getString(R.string.ap_psk_fmt, psk == null ? "--" : psk));
            String ip = wifiController.currentIp();
            apEndpointView.setText(ip == null
                    ? getString(R.string.ap_endpoint_pending)
                    : getString(R.string.ap_endpoint_fmt, ip, ptpServer.listenPort()));
        } else {
            // While the group is coming up the buttons are inert; MENU still exits.
            boolean pending = s.wifi() == BridgeState.WifiPhase.ENABLE_PENDING
                    || s.wifi() == BridgeState.WifiPhase.GROUP_PENDING;
            btnAp.setEnabled(!pending);
            btnSta.setEnabled(!pending);
            restoreFocus();
        }
    }

    /**
     * Re-applies the D-pad cursor. Called after layout because a view that was
     * just made VISIBLE cannot take focus before it is attached.
     */
    private void restoreFocus() {
        if (mode.isHotAp()) return;
        final Button target = focusIndex == UiKeyRouter.FOCUS_STA ? btnSta : btnAp;
        target.post(new Runnable() {
            @Override public void run() { if (!destroyed) target.requestFocus(); }
        });
    }

    private void moveFocus(int index) {
        focusIndex = index < 0 ? 0 : (index >= UiKeyRouter.FOCUS_COUNT ? UiKeyRouter.FOCUS_COUNT - 1 : index);
        Button target = focusIndex == UiKeyRouter.FOCUS_STA ? btnSta : btnAp;
        if (mode.isHotAp() || !target.isEnabled()) return;
        target.requestFocus();
    }

    // ========================================================================
    // Key dispatch — intercept BEFORE the view tree so a focused Button can
    // never consume CONFIRM/MENU twice, and stop/exit semantics stay ours.
    // ========================================================================

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (dispatcher != null) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                // Swallow auto-repeat for mapped keys: holding MENU must not
                // exit the app on the second repeat.
                if (event.getRepeatCount() == 0 && dispatcher.dispatchKeyDown(event)) {
                    return true;
                }
                if (dispatcher.isMapped(event)) return true;
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                if (dispatcher.isMapped(event)) return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    /**
     * Layer 2+3 of the key chain: KeymapAction → VirtualKey → UiAction.
     *
     * @return true when this screen claimed the key
     */
    private boolean handleKeymapAction(KeymapAction action) {
        VirtualKey key = VirtualKey.from(action);
        if (key == null) return false;

        UiAction uiAction = UiKeyRouter.resolve(key, mode, focusIndex);
        switch (uiAction) {
            case EXIT_APP:
                requestExit();
                break;
            case STOP_AP:
                stopApFromMenu();
                break;
            case START_AP:
                startAp("confirm key");
                break;
            case FOCUS_AP:
                moveFocus(UiKeyRouter.FOCUS_AP);
                break;
            case FOCUS_STA:
                moveFocus(UiKeyRouter.FOCUS_STA);
                break;
            case NONE:
            default:
                break;
        }
        return true;
    }

    // ========================================================================
    // Actions
    // ========================================================================

    /** STANDBY: bring the Sony Direct group owner up (AP mode / hotspot). */
    private void startAp(String source) {
        BridgeState s = store.snapshot();
        if (mode.isHotAp() || s.wifi() == BridgeState.WifiPhase.ENABLE_PENDING
                || s.wifi() == BridgeState.WifiPhase.GROUP_PENDING) {
            return;
        }
        log.info("UI", "AP mode requested (" + source + ")");
        if (!wifiController.startAp()) {
            log.warn("UI", "AP request rejected — bridge is " + s.service());
        }
    }

    /** HOTAP + MENU: drop the group and return to STANDBY (app stays open). */
    private void stopApFromMenu() {
        log.info("UI", "MENU in hot-AP → stopping Direct group");
        if (!wifiController.stopAp()) {
            log.warn("UI", "stop requested but WiFi is " + store.snapshot().wifi());
        }
    }

    /** STANDBY + MENU: leave the app. */
    private void requestExit() {
        log.info("UI", "MENU in standby → exit requested");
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