package io.github.fotlab.pmca.server;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;

import io.github.fotlab.pmca.dcim.DcimProvider;
import io.github.fotlab.pmca.dcim.FileSystemDcimProvider;
import io.github.fotlab.pmca.dcim.PtpObjectCatalog;
import io.github.fotlab.pmca.iptp.PtpIpServer;
import io.github.fotlab.pmca.lifecycle.LifecycleScope;
import io.github.fotlab.pmca.lifecycle.Resource;
import io.github.fotlab.pmca.mdns.MdnsAnnouncer;
import io.github.fotlab.pmca.state.BridgeEvent;
import io.github.fotlab.pmca.state.BridgeState;
import io.github.fotlab.pmca.state.Effect;
import io.github.fotlab.pmca.state.StateStore;
import io.github.fotlab.pmca.wifi.WifiModeController;

/**
 * Foreground Service — owner of the single {@link StateStore} and the single
 * {@link LifecycleScope}. It is the ONLY EffectExecutor: no subsystem may
 * perform side effects on behalf of the reducer.
 *
 * <p>Architecture (see pmca/agents/design/state-management.md):
 * <pre>
 *   Activity / Receivers / subsystem callbacks
 *        └─ dispatch(BridgeEvent) ─▶ StateStore ─▶ Reducer (pure)
 *                                          └─ Effect[] ─▶ THIS.execute()
 *                                                            └─ Resources
 * </pre>
 *
 * <p>All resources are acquired on SERVICE_START and released in REVERSE
 * registration order exactly once in onDestroy(). APO is restored both on
 * construction (self-heal, A8) and on release.
 *
 * <p>Java 6 / API 10. Notification.Builder is API 11 — legacy constructor
 * plus reflective setLatestEventInfo() is intentional here.
 */
public class PmcBridgeService extends Service
        implements StateStore.EffectExecutor, StateStore.StateListener {

    /** Broadcast action used to tell the Activity to unbind and exit (A7). */
    public static final String ACTION_EXIT = "io.github.fotlab.pmca.ACTION_EXIT";

    private static final int NOTIF_ID = 1001;
    private static final int NOTIF_ICON = android.R.drawable.ic_dialog_info;

    // --- single source of truth ---
    private final StateStore store = StateStore.getInstance();
    private final LifecycleScope scope = new LifecycleScope();

    // --- subsystems ---
    private DcimProvider dcimProvider;
    private PtpObjectCatalog catalog;
    private PtpIpServer ptpServer;
    private MdnsAnnouncer mdnsAnnouncer;
    private WifiModeController wifiController;
    private ServerLog log;

    private Resource sdLogResource;
    private Resource foregroundResource;
    private Resource apoResource;

    private final IBinder binder = new BridgeBinder();

    // ========================================================================
    // Lifecycle
    // ========================================================================

    @Override
    public void onCreate() {
        super.onCreate();
        log = ServerLog.getInstance();
        StoragePaths.ensureDirectories(this);
        log.enableSdCardLog(StoragePaths.logDir(this));

        dcimProvider = new FileSystemDcimProvider();
        catalog = new PtpObjectCatalog(dcimProvider);
        ptpServer = new PtpIpServer(dcimProvider, catalog, log);
        ptpServer.setStore(store); // session/txn events flow into the StateStore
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

        buildResources();
        store.setEffectExecutor(this);
        store.addListener(this);

        // A8: self-heal APO. A previous process may have died while APO was
        // suppressed; no in-memory flag can know that, so always restore once.
        sendApo(true);
        store.dispatch(BridgeEvent.of(BridgeEvent.Kind.SERVICE_CREATE));
    }

    /** Registration order = acquisition order; release is automatic reverse. */
    private void buildResources() {
        sdLogResource = new Resource() {
            private boolean on;
            @Override public void acquire() {
                if (on) return;
                on = true;
                log.openSdCardLog();  // actually opens DCIM/iptp/log/YYYY-MM-DD.log
            }
            @Override public void release() {
                if (!on) return;
                on = false;
                log.closeSdCardLog();
            }
            @Override public boolean isAcquired() { return on; }
        };
        foregroundResource = new Resource() {
            private boolean on;
            @Override public void acquire() {
                if (on) return;
                on = true;
                startForeground(NOTIF_ID, buildNotification("PTP/IP bridge running"));
            }
            @Override public void release() {
                if (!on) return;
                on = false;
                stopForeground(true);
            }
            @Override public boolean isAcquired() { return on; }
        };
        apoResource = new Resource() {
            private boolean on;
            @Override public void acquire() { on = true; }
            @Override public void release() {
                if (!on) return;
                on = false;
                sendApo(true); // always hand power-off control back to camera
            }
            @Override public boolean isAcquired() { return on; }
        };

        scope.add(sdLogResource);           // 1
        scope.add(wifiController.monitor);  // 2 — 8 broadcast receivers
        scope.add(ptpServer);               // 3 — TCP/15740
        scope.add(mdnsAnnouncer);           // 4 — UDP/5353
        scope.add(foregroundResource);      // 5
        scope.add(apoResource);             // 6
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        store.dispatch(BridgeEvent.of(BridgeEvent.Kind.SERVICE_START));
        // Explicit lifecycle: no resurrection without a UI. START_STICKY
        // would leave the camera awake with no way to stop the bridge.
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        log.debug("SYS", "Activity bound");
        return binder;
    }

    @Override
    public void onDestroy() {
        store.dispatch(BridgeEvent.of(BridgeEvent.Kind.SERVICE_STOP));
        // ONE reverse-order release for every resource. Idempotent and
        // failure-tolerant — one broken resource never blocks the rest.
        scope.release();
        for (Throwable t : scope.drainFailures()) {
            log.error("SYS", "resource release failed: " + t.getMessage());
        }
        store.dispatch(BridgeEvent.of(BridgeEvent.Kind.SERVICE_DESTROYED));
        store.removeListener(this);
        store.setEffectExecutor(null);
        super.onDestroy();
    }

    // ========================================================================
    // StateStore.StateListener
    // ========================================================================

    @Override
    public void onStateChanged(BridgeState state) {
        // Service side needs no UI work — effects have already run.
        log.debug("STATE", state.toString());
    }

    // ========================================================================
    // THE ONLY EffectExecutor
    // ========================================================================

    @Override
    public void execute(Effect effect, BridgeState state) {
        switch (effect.kind()) {
            case FOREGROUND_START:
                // Open SD log writer BEFORE starting the foreground notification,
                // so any log emitted by foregroundResource.acquire goes to DCIM.
                // This entire effect runs AFTER Activity.onResume's DisplayManager
                // handshake — the Reducer chains FOREGROUND_START from BRIDGE_BOUND,
                // which only fires once the Service is fully bound (i.e. well past
                // the PMCA framework's critical startup window).
                sdLogResource.acquire();
                foregroundResource.acquire();
                break;
            case FOREGROUND_STOP:
                foregroundResource.release();
                sdLogResource.release();
                break;
            case WIFI_MONITOR_ACQUIRE:
                wifiController.monitor.acquire();
                break;
            case WIFI_MONITOR_RELEASE:
                wifiController.monitor.release();
                break;
            case WIFI_ENABLE_AP:
                if (!wifiController.apManager.enableAp(true)) {
                    log.error("WiFi", "WIFI_ENABLE_AP effect failed");
                }
                break;
            case WIFI_DISABLE_AP:
                wifiController.apManager.enableAp(false);
                break;
            case WIFI_START_GO:
                if (!wifiController.apManager.startGroupOwner()) {
                    log.error("WiFi", "WIFI_START_GO effect failed");
                    store.dispatch(BridgeEvent.of(BridgeEvent.Kind.WIFI_GROUP_FAIL));
                }
                break;
            case PTP_START:
                // ptp phase was already set to STARTING by SERVICE_START.
                // PTP_LISTENING arrives from the server callback on success.
                ptpServer.acquire();
                break;
            case PTP_STOP:
                ptpServer.release();
                break;
            case MDNS_START:
                mdnsAnnouncer.configure("FotLab", "fotlab-pmca", PtpIpServer.PTP_PORT, effect.arg());
                store.dispatch(BridgeEvent.of(BridgeEvent.Kind.MDNS_STARTING));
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
                sendBroadcast(new Intent(ACTION_EXIT));
                break;
            case UI_RENDER:
            case NONE:
            default:
                break;
        }
    }

    /** APO protocol from PMCADemo — exact action and extra key. */
    private void sendApo(boolean enable) {
        Intent intent = new Intent("com.android.server.DAConnectionManagerService.apo");
        intent.putExtra("apo_info", enable ? "APO/NORMAL" : "APO/NO");
        sendBroadcast(intent);
        if (log != null) log.info("PMCA", "auto power-off " + (enable ? "NORMAL" : "NO"));
    }

    // ========================================================================
    // Notification — API 10 compatible
    // ========================================================================

    private Notification buildNotification(String text) {
        long when = System.currentTimeMillis();
        Notification n = new Notification(NOTIF_ICON, "FotLab PMCA Bridge", when);
        n.flags |= Notification.FLAG_FOREGROUND_SERVICE | Notification.FLAG_NO_CLEAR;
        try {
            Notification.class
                .getMethod("setLatestEventInfo",
                        android.content.Context.class,
                        CharSequence.class, CharSequence.class,
                        android.app.PendingIntent.class)
                .invoke(n, this, "FotLab PMCA Bridge", text, null);
        } catch (Throwable ignored) {
            // API 23+ removed the method; ticker text alone is adequate.
        }
        return n;
    }

    // ========================================================================
    // Public API for the Activity
    // ========================================================================

    public StateStore getStore() { return store; }
    public ServerLog getLog() { return log; }
    public WifiModeController getWifiController() { return wifiController; }
    public MdnsAnnouncer getMdnsAnnouncer() { return mdnsAnnouncer; }
    public PtpIpServer getPtpServer() { return ptpServer; }
    public boolean isRunning() {
        return store.snapshot().service() == BridgeState.ServicePhase.RUNNING;
    }

    /** Kept for compatibility — the state machine now starts mDNS itself. */
    public void startMdns(String instanceName, String hostname, int port, String ip) {
        mdnsAnnouncer.configure(instanceName, hostname, port, ip);
        mdnsAnnouncer.acquire();
    }
    public void stopMdns() { mdnsAnnouncer.release(); }
    public void reannounceMdns() { mdnsAnnouncer.reannounce(); }

    /** Binder — plain Java object exchange, same process, no AIDL. */
    public class BridgeBinder extends Binder {
        public PmcBridgeService getService() { return PmcBridgeService.this; }
    }
}
