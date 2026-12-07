package io.github.fotlab.pmca.iptp;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;

import com.sony.scalar.hardware.avio.DisplayManager;
import com.sony.scalar.sysutil.didep.Gpelibrary;

import io.github.fotlab.pmca.keymap.CameraKeyDispatcher;
import io.github.fotlab.pmca.keymap.KeymapAction;
import io.github.fotlab.pmca.server.PmcBridgeService;
import io.github.fotlab.pmca.server.ServerLog;
import io.github.fotlab.pmca.state.BridgeState;
import io.github.fotlab.pmca.state.StateStore;
import io.github.fotlab.pmca.util.StateText;

/**
 * Dashboard Activity. It never owns runtime state — it observes the single
 * {@link StateStore} and renders immutable snapshots via pure helpers.
 *
 * <p>Lifecycle parity + explicit release:
 * <ul>
 *   <li>onCreate → startService + bindService + register ACTION_EXIT receiver</li>
 *   <li>onServiceConnected → subscribe log listener AND state listener</li>
 *   <li>onDestroy / STOP ALL / BACK / ACTION_EXIT → unsubscribe, unbind, stopService</li>
 * </ul>
 * Fixes A4 / A6 / A10: every subscription is removed exactly once, and a
 * destroyed guard rejects late callbacks from bindService or log emitters.
 */
public class MainActivity extends Activity {

    private DisplayManager displayManager;
    private CameraKeyDispatcher dispatcher;

    private PmcBridgeService service;
    private boolean bound = false;
    private volatile boolean destroyed = false;

    private ServerLog.ServerLogListener logListener;
    private StateStore.StateListener stateListener;
    private boolean logSubscribed = false;
    private boolean stateSubscribed = false;

    private BroadcastReceiver exitReceiver;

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

    // ========================================================================
    // Lifecycle
    // ========================================================================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        destroyed = false;

        //
        // Global fatal-crash handler. PMCADemo does this — on a Sony camera
        // the default "Force close" dialog stays above our Activity forever,
        // which is effectively a hard-lock of the PMCA runtime. We catch, log
        // to SD card (if we have one), and exit cleanly so the camera can
        // cycle back to the home screen.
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
                // PMCADemo uses System.exit(0) — clean exit; the camera
                // sees a normal Activity lifecycle end, not a crashed one.
                System.exit(0);
            }
        });

        setContentView(R.layout.activity_home);

        Intent intent = new Intent(this, PmcBridgeService.class);
        startService(intent);
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE);

        // A7: the Service broadcasts ACTION_EXIT so the Activity unbinds
        // BEFORE the Service is destroyed. Without this, a bound client keeps
        // the Service alive after ExitCompleted.
        exitReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (destroyed) return;
                releaseBridge();
                finish();
            }
        };
        registerReceiver(exitReceiver, new IntentFilter(PmcBridgeService.ACTION_EXIT));

        dispatcher = new CameraKeyDispatcher();
        dispatcher.addListener(new CameraKeyDispatcher.KeyActionListener() {
            @Override public boolean onAction(KeymapAction action) {
                handleSemanticAction(action);
                return true;
            }
        });

        statusPtpDot   = (TextView) findViewById(R.id.status_ptp_dot);
        statusMdnsDot  = (TextView) findViewById(R.id.status_mdns_dot);
        statusWifiDot  = (TextView) findViewById(R.id.status_wifi_dot);
        statusDcimDot  = (TextView) findViewById(R.id.status_dcim_dot);
        statusIpSsid   = (TextView) findViewById(R.id.status_ip_ssid);
        btnTogglePtp   = (Button)   findViewById(R.id.btn_toggle_ptp);
        btnStartAp     = (Button)   findViewById(R.id.btn_start_ap);
        btnStopAll     = (Button)   findViewById(R.id.btn_stop_all);
        logScroll      = (ScrollView) findViewById(R.id.log_scroll);
        logView        = (TextView)  findViewById(R.id.log_view);

        btnTogglePtp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { refreshStatus(); }
        });
        btnStartAp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startAp(); }
        });
        btnStopAll.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { stopAll(); }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();

        //
        // Sony display hardware handshake — MUST happen before any other work.
        // PMCADemo BaseActivity: create DisplayManager → setColorDepth(HIGH)
        // → notifyAppInfo. Gpelibrary.changeFrameBufferPixel(ABGR8888) tells
        // the camera's display controller we own the panel at 32-bit depth.
        // Skipping this leaves the camera in a PMCA-unrecognized state — in
        // the worst case the system_server crashes and forces a reboot.
        //
        try {
            displayManager = new DisplayManager();
        } catch (Throwable t) { displayManager = null; }
        try {
            Gpelibrary.changeFrameBufferPixel(Gpelibrary.GS_FRAMEBUFFER_TYPE.ABGR8888);
        } catch (Throwable ignored) {}

        notifyPmcaAppInfo();
        refreshStatus();
    }

    @Override
    protected void onPause() {
        // Restore camera default framebuffer (RGBA4444) and release the
        // DisplayManager. PMCADemo does the same in BaseActivity.onPause().
        try { Gpelibrary.changeFrameBufferPixel(Gpelibrary.GS_FRAMEBUFFER_TYPE.RGBA4444); } catch (Throwable ignored) {}
        if (displayManager != null) {
            try { displayManager.releaseDisplayStatusListener(); } catch (Throwable ignored) {}
            try { displayManager.finish(); } catch (Throwable ignored) {}
            displayManager = null;
        }
        super.onPause();
    }

    /** PMCA lifecycle parity with PMCADemo BaseActivity.notifyAppInfo(). */
    private void notifyPmcaAppInfo() {
        try {
            Intent intent = new Intent("com.android.server.DAConnectionManagerService.AppInfoReceive");
            intent.putExtra("package_name", getComponentName().getPackageName());
            intent.putExtra("class_name", getComponentName().getClassName());
            sendBroadcast(intent);
        } catch (Throwable ignored) {
            // Non-PMCA devices simply have no such framework.
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        // Defensive — onPause already released it, but if the system killed
        // us without calling onPause we still want a clean release here.
        if (displayManager != null) {
            try { displayManager.releaseDisplayStatusListener(); } catch (Throwable ignored) {}
            try { displayManager.finish(); } catch (Throwable ignored) {}
            displayManager = null;
        }
        releaseSubscriptions();
        releaseBridge();
        if (exitReceiver != null) {
            try { unregisterReceiver(exitReceiver); }
            catch (Throwable ignored) {}
            exitReceiver = null;
        }
        super.onDestroy();
    }

    /** All subscriptions removed exactly once (A4). */
    private void releaseSubscriptions() {
        if (logSubscribed && service != null && logListener != null) {
            service.getLog().removeListener(logListener);
        }
        logSubscribed = false;
        if (stateSubscribed && service != null && stateListener != null) {
            service.getStore().removeListener(stateListener);
        }
        stateSubscribed = false;
        logListener = null;
        stateListener = null;
    }

    /** Unbind first, then stop — the Service only dies when both are done. */
    private void releaseBridge() {
        if (bound) {
            try { unbindService(serviceConnection); }
            catch (Throwable ignored) {}
            bound = false;
        }
        stopService(new Intent(this, PmcBridgeService.class));
    }

    // ========================================================================
    // Service connection
    // ========================================================================

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder ibinder) {
            // A10: bindService is async — onDestroy may have run already.
            if (destroyed) {
                try { unbindService(MainActivity.this.serviceConnection); } catch (Throwable ignored) {}
                return;
            }
            PmcBridgeService.BridgeBinder binder = (PmcBridgeService.BridgeBinder) ibinder;
            service = binder.getService();
            bound = true;
            subscribeLog();
            subscribeState();
            refreshStatus();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            // A4: losing the binder must not leave subscriptions behind.
            releaseSubscriptions();
            service = null;
            bound = false;
        }
    };

    private void subscribeLog() {
        if (service == null || logSubscribed) return;
        final ServerLog log = service.getLog();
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
        if (service == null || stateSubscribed) return;
        stateListener = new StateStore.StateListener() {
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
        service.getStore().addListener(stateListener);
        stateSubscribed = true;
    }

    // ========================================================================
    // Pure rendering — no state is computed here, only formatted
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
        if (service == null) return;
        render(service.getStore().snapshot());
    }

    private void render(BridgeState s) {
        boolean ptpUp = s.ptp() == BridgeState.PtpPhase.LISTENING;
        boolean mdnsUp = s.mdns() == BridgeState.MdnsPhase.ANNOUNCING;
        boolean wifiUp = s.wifi() != BridgeState.WifiPhase.OFF;
        boolean dcimUp = service != null && service.isRunning();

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
    // Actions
    // ========================================================================

    private void startAp() {
        if (service == null) return;
        service.getWifiController().startAp();
        refreshStatus();
    }

    private void stopAll() {
        // STORE is the single exit path: SERVICE_STOP → ACTIVITY_EXIT,
        // then releaseBridge() from the receiver / onDestroy.
        if (service != null) {
            service.getStore().dispatch(io.github.fotlab.pmca.state.BridgeEvent.of(
                    io.github.fotlab.pmca.state.BridgeEvent.Kind.SERVICE_STOP));
        }
        releaseBridge();
        finish();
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
}
