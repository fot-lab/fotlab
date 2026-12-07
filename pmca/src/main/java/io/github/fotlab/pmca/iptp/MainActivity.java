package io.github.fotlab.pmca.iptp;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;

import io.github.fotlab.pmca.keymap.CameraKeyDispatcher;
import io.github.fotlab.pmca.keymap.KeymapAction;
import io.github.fotlab.pmca.server.PmcBridgeService;
import io.github.fotlab.pmca.server.ServerEvent;
import io.github.fotlab.pmca.server.ServerLog;
import io.github.fotlab.pmca.wifi.WifiModeController;

/**
 * Main Activity — binds {@link PmcBridgeService}, observes
 * {@link ServerLog}, and renders status + log UI.
 *
 * <p>Lifecycle vs Service — fully explicit, no background drain:
 *   - onCreate → setContentView + startService + bindService
 *   - onResume → PMCA AppInfo broadcast + refresh status dots
 *   - onDestroy / STOP ALL / back key → unbind + stopService, which drives
 *     PmcBridgeService.onDestroy() to release PTP/mDNS/WiFi/APO/notification
 *
 * <p>The Service is START_NOT_STICKY: it runs only while this Activity is
 * alive. Activity = dashboard, Service = bridge, both end together.
 */
public class MainActivity extends Activity {

    // --- Keymap ---
    private CameraKeyDispatcher dispatcher;

    // --- Service binding ---
    private PmcBridgeService service;
    private boolean bound = false;

    // --- UI widgets ---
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

    // --- Log observer ---
    private ServerLog.ServerLogListener logListener;
    /** Track last line count so we know when to re-render whole history on first bind. */
    private long lastRenderedEventCount = 0;

    // ========================================================================
    // Lifecycle
    // ========================================================================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_home);

        // --- Bind to Service ---
        Intent intent = new Intent(this, PmcBridgeService.class);
        startService(intent); // ensure foreground pinning even before bind
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE);

        // --- Keymap ---
        dispatcher = new CameraKeyDispatcher();
        dispatcher.addListener(new CameraKeyDispatcher.KeyActionListener() {
            @Override public boolean onAction(KeymapAction action) {
                handleSemanticAction(action);
                return true;
            }
        });

        // --- Wire up UI ---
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
            @Override public void onClick(View v) { togglePtp(); }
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
        // PMCA lifecycle parity — every PMCADemo Activity calls
        // BaseActivity.notifyAppInfo() on resume. Announce our package and
        // Activity to DAConnectionManagerService the same way.
        notifyPmcaAppInfo();
        refreshStatus();
    }

    /**
     * PMCA lifecycle parity with PMCADemo BaseActivity.notifyAppInfo().
     *
     * <p>Broadcasts the running package and Activity class on resume so
     * DAConnectionManagerService sees the same AppInfoReceive signal it gets
     * from PMCADemo. Best-effort: non-PMCA devices simply ignore the intent.
     */
    private void notifyPmcaAppInfo() {
        try {
            Intent intent = new Intent("com.android.server.DAConnectionManagerService.AppInfoReceive");
            intent.putExtra("package_name", getComponentName().getPackageName());
            intent.putExtra("class_name", getComponentName().getClassName());
            sendBroadcast(intent);
        } catch (Throwable ignored) {
            // Non-fatal — only Sony PMCA devices have this framework.
        }
    }

    @Override
    protected void onDestroy() {
        // Explicit release: unbind first, then stop the Service so its
        // onDestroy() tears down PTP/mDNS/WiFi/APO/log/foreground notification.
        if (service != null && logListener != null) {
            service.getLog().removeListener(logListener);
        }
        if (bound) {
            unbindService(serviceConnection);
            bound = false;
        }
        stopService(new Intent(this, PmcBridgeService.class));
        super.onDestroy();
    }

    // ========================================================================
    // Service connection
    // ========================================================================

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            PmcBridgeService.BridgeBinder binder = (PmcBridgeService.BridgeBinder) service;
            MainActivity.this.service = binder.getService();
            bound = true;
            setupLogListener();
            refreshStatus();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            MainActivity.this.service = null;
            bound = false;
        }
    };

    private void setupLogListener() {
        if (service == null) return;

        logListener = new ServerLog.ServerLogListener() {
            @Override public void onServerEvent(final ServerEvent event) {
                // Called from whichever thread emitted (network/service).
                // Must marshal to main before touching views.
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        appendLogLine(event.format());
                        lastRenderedEventCount++;
                        logScroll.post(new Runnable() {
                            @Override public void run() {
                                logScroll.fullScroll(View.FOCUS_DOWN);
                            }
                        });
                        // Update status dots on INFO/WARN/ERROR events
                        refreshStatus();
                    }
                });
            }
        };
        ServerLog log = service.getLog();
        // First: back-populate with ALL retained events (so user sees history
        // even if they just attached to a long-running bridge).
        java.util.List<ServerEvent> history = log.getRecent(log.currentSize());
        StringBuilder sb = new StringBuilder();
        for (ServerEvent e : history) {
            sb.append(e.format()).append('\n');
        }
        logView.setText(sb.toString());
        lastRenderedEventCount = log.totalEventCount();
        // Then subscribe to new events.
        log.addListener(logListener);
    }

    // ========================================================================
    // Log rendering
    // ========================================================================

    private void appendLogLine(String line) {
        if (line == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append(logView.getText());
        sb.append(line).append('\n');
        // Truncate to last 300 lines to keep TextView memory bounded
        String text = sb.toString();
        String[] lines = text.split("\n");
        if (lines.length > 300) {
            text = text.substring(lines[0].length());
        }
        logView.setText(text);
    }

    // ========================================================================
    // Status dots — refresh from live Service state
    // ========================================================================

    private void refreshStatus() {
        if (service == null) return;

        // PTP dot — Service itself being alive means server is listening on 15740
        boolean ptpUp = service.isRunning();
        setDot(statusPtpDot, ptpUp ? "#00FF88" : "#888888", "PTP");

        // mDNS dot — check MdnsAnnouncer internal running state via our wrapper
        boolean mdnsUp = isMdnsRunning();
        setDot(statusMdnsDot, mdnsUp ? "#00FF88" : "#888888", "mDNS");

        // WiFi dot — check WifiModeController mode
        WifiModeController.Mode mode = service.getWifiController().getMode();
        boolean wifiUp = mode != WifiModeController.Mode.OFF;
        setDot(statusWifiDot, wifiUp ? "#00FF88" : "#888888", "WiFi");

        // DCIM dot — check if DCIM provider says root is available
        boolean dcimUp = service.isRunning(); // PmcBridgeService doesn't expose provider yet
        // We'll add a provider.isAvailable() getter later; placeholder for now.
        setDot(statusDcimDot, dcimUp ? "#00FF88" : "#888888", "DCIM");

        // IP + SSID line
        String ssid = service.getWifiController().currentSsid();
        String ip   = service.getWifiController().currentIp();
        String wifiLabel = (mode == WifiModeController.Mode.OFF) ? "OFF"
                : (mode == WifiModeController.Mode.AP ? "AP" : "STA");
        String ssidLabel = (ssid == null) ? "" : ssid;
        String ipLabel   = (ip   == null) ? "--" : ip;
        statusIpSsid.setText("WiFi: " + wifiLabel + (ssidLabel.isEmpty() ? "" : "(" + ssidLabel + ")") +
                "  |  IP: " + ipLabel);

        // Button label
        btnTogglePtp.setText(ptpUp ? "PTP ON" : "PTP OFF");
        btnStartAp.setText(mode == WifiModeController.Mode.AP ? "AP ON" : "AP MODE");
    }

    private boolean isMdnsRunning() {
        // MdnsAnnouncer doesn't expose isRunning() — add later if needed.
        // For now check if last 10 events include mDNS activity.
        if (service == null) return false;
        java.util.List<ServerEvent> recent = service.getLog().getRecent(10);
        for (ServerEvent e : recent) {
            if ("mDNS".equals(e.source)) return true;
        }
        return false;
    }

    private void setDot(TextView tv, String color, String label) {
        tv.setTextColor(android.graphics.Color.parseColor(color));
        tv.setText("● " + label);
    }

    // ========================================================================
    // Action buttons
    // ========================================================================

    private void togglePtp() {
        if (service == null) return;
        // PTP server is started by PmcBridgeService.onStartCommand and never
        // stopped until Service is destroyed. This button is informative;
        // we can add start/stop capability via Service.stopPtpThread() later.
        refreshStatus();
    }

    private void startAp() {
        if (service == null) return;
        boolean ok = service.getWifiController().startAp();
        refreshStatus();
        // Auto-start mDNS once AP is up (gives us the IP we need).
        String ip = service.getWifiController().currentIp();
        if (ip != null) {
            service.startMdns("FotLab", "fotlab-pmca", 15740, ip);
        }
    }

    private void stopAll() {
        // STOP ALL means all: stopService() drives PmcBridgeService.onDestroy()
        // which tears down PTP, mDNS, WiFi, APO override, log and notification.
        stopService(new Intent(this, PmcBridgeService.class));
        finish();
    }

    // ========================================================================
    // Key dispatch
    // ========================================================================

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (dispatcher.dispatchKeyDown(event)) return true;
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (dispatcher.dispatchKeyUp(event)) return true;
        return super.onKeyUp(keyCode, event);
    }

    // ========================================================================
    // Semantic action handler
    // ========================================================================

    private void handleSemanticAction(KeymapAction action) {
        switch (action) {
            case NAV_UP:    case NAV_DOWN:
            case NAV_LEFT:  case NAV_RIGHT:
                // UI navigation — rely on View focus system once we have real layout
                break;
            case SELECT:
                break;
            case BACK:
                // Camera trash/back key exits the app, as in PMCADemo.
                // finish() drives onDestroy() → explicit Service release.
                finish();
                break;
            case TOGGLE_PTP_SERVER: togglePtp(); break;
            case TOGGLE_WIFI_MODE:  startAp(); break;
            case SHOW_LOG:
                // Scroll log to bottom
                logScroll.post(new Runnable() {
                    @Override public void run() { logScroll.fullScroll(View.FOCUS_DOWN); }
                });
                break;
            default: break;
        }
    }
}
