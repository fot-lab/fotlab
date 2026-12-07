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
import io.github.fotlab.pmca.mdns.MdnsAnnouncer;
import io.github.fotlab.pmca.wifi.WifiModeController;

/**
 * Foreground Service that owns the whole PMCA bridge runtime.
 *
 * <p>Why foreground? On Android 2.3.7 (Gingerbread), the low-memory killer
 * is very aggressive — Services without {@link #startForeground(int, Notification)}
 * get killed within minutes of the user switching away from the Activity,
 * even more so when the camera runs the bridge behind the lens cover /
 * playback mode. startForeground() pins a persistent notification that
 * tells ActivityManager "don't kill this process".
 *
 * <p>What this Service owns:
 *   - {@link PtpIpServer}  — TCP 15740 server thread
 *   - {@link MdnsAnnouncer} — UDP 5353 mDNS listener + announcer
 *   - {@link WifiModeController} — AP / STA WiFi state machine
 *   - {@link ServerLog} singleton, plus an EventBus-like flow from each
 *     subsystem into the Activity-bound observers.
 *
 * <p>Binding model (Java 6, no @Bind / Dagger / Hilt): the Activity
 * {@code bindService()} and gets a {@link BridgeBinder} which exposes
 * references to the state getters + log. No AIDL needed — everything runs
 * in the same process, so Binder.sharedPool works as plain Java object
 * exchange.
 *
 * <p>Lifecycle (Service):
 *   - {@link #onCreate} — instantiate subsystems, build notification.
 *   - {@link #onStartCommand} — startForeground + start PTP thread + start mDNS.
 *   - {@link #onBind} — return BridgeBinder for the Activity.
 *   - {@link #onDestroy} — tear down PTP thread, mDNS, WiFi, restore the
 *     camera's auto-power-off setting, call stopForeground.
 *
 * <p>Threads:
 *   - Main thread: Service lifecycle + Binder replies (fast).
 *   - PTP/IP thread: {@link PtpIpServer#serveForever}.
 *   - mDNS listener thread: inside {@link MdnsAnnouncer}.
 *   - WiFi: synchronous calls on binder thread / main thread.
 *
 * <p>Compatibility: Java 6, Android 2.3.7. Notification.Builder was added in
 * API 11 so we use the legacy {@link Notification} constructor +
 * {@link Notification#setLatestEventInfo}.
 */
public class PmcBridgeService extends Service {

    /** Notification id — must be non-zero; system treats 0 as "no notification". */
    private static final int NOTIF_ID = 1001;

    /** Default notification icon — system builtin "service" icon. Using a plain
     * android.R.drawable so we don't need to ship our own icon resource. */
    private static final int NOTIF_ICON = android.R.drawable.ic_dialog_info;

    // ========================================================================
    // Instance fields
    // ========================================================================

    private DcimProvider dcimProvider;
    private PtpObjectCatalog catalog;
    private PtpIpServer ptpServer;
    private Thread ptpThread;
    private MdnsAnnouncer mdnsAnnouncer;
    private WifiModeController wifiController;

    private ServerLog log;

    /** True while APO is suppressed; prevents duplicate lifecycle broadcasts. */
    private boolean apoDisabled = false;

    private final IBinder binder = new BridgeBinder();
    private boolean running = false;

    // ========================================================================
    // Lifecycle
    // ========================================================================

    @Override
    public void onCreate() {
        super.onCreate();
        log = ServerLog.getInstance();

        // --- SD card paths & bounded log ---
        StoragePaths.ensureDirectories(this);
        log.enableSdCardLog(StoragePaths.logDir(this));

        dcimProvider = new FileSystemDcimProvider();
        catalog = new PtpObjectCatalog(dcimProvider);
        ptpServer = new PtpIpServer(dcimProvider, catalog, log);
        mdnsAnnouncer = new MdnsAnnouncer();
        mdnsAnnouncer.setLog(log);
        wifiController = new WifiModeController(this);
        wifiController.setLog(log);
        wifiController.setModeListener(new WifiModeController.ModeListener() {
            @Override public void onModeChanged(WifiModeController.Mode mode) {
                // APO is suppressed ONLY while our own WiFi Direct AP is up —
                // same scope as PMCADemo WifiActivity. Never disable it for
                // STA or idle: that would keep the camera awake for no reason.
                setAutoPowerOffEnabled(mode != WifiModeController.Mode.AP);
            }
        });
        wifiController.startMonitoring();   // register DirectManager + WifiManager receivers

        log.info("SYS", "Service created");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) {
            log.debug("SYS", "onStartCommand (already running, skip)");
            return START_NOT_STICKY;
        }
        running = true;

        // Foreground pinning — the single most important line in this method.
        startForeground(NOTIF_ID, buildNotification("PTP/IP bridge starting..."));

        log.info("SYS", "startForeground pinned, DCIM path = " + dcimProvider.getRootPath());

        // PTP/IP server — daemon thread so it auto-exits if we're killed.
        ptpThread = new Thread(new Runnable() {
            @Override public void run() {
                ptpServer.serveForever();
            }
        }, "PTP/IP server");
        ptpThread.setDaemon(true);
        ptpThread.start();

        // Don't auto-start mDNS or WiFi — let the Activity wire them up after
        // bind, with user input (SSID choice, etc.). We're a bridge, not a
        // firmware replacement. Activity calls startAp() / startStaOpen()
        // via WifiModeController after the user picks a mode.

        updateNotification("PTP/IP bridge running — waiting for WiFi + clients");
        // Explicit lifecycle: this Service is started/stopped by MainActivity
        // and ExitCompletedReceiver. START_STICKY would resurrect it after a
        // kill and leave the camera awake with no UI — don't do that.
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        log.debug("SYS", "Activity bound");
        return binder;
    }

    @Override
    public void onDestroy() {
        // Tear down everything in reverse order. Best-effort — Service killed
        // means process is about to die anyway, but we're polite.
        log.info("SYS", "Service destroying");

        if (ptpThread != null) ptpThread.interrupt();
        mdnsAnnouncer.stop();
        wifiController.setModeListener(null); // avoid APO chatter during teardown
        wifiController.stopAll();
        wifiController.stopMonitoring();   // unregister all Wifi/Direct receivers
        setAutoPowerOffEnabled(true);      // always hand APO back to the camera

        // Close SD card log last — this is where the shutdown line is written
        log.closeSdCardLog();

        stopForeground(true);
        running = false;
        super.onDestroy();
    }

    // ========================================================================
    // PMCA auto-power-off (APO) — exact protocol from PMCADemo BaseActivity
    // ========================================================================

    /**
     * Sends the same {@code DAConnectionManagerService.apo} broadcast as
     * PMCADemo. Callers are the AP mode transition and Service teardown only.
     * State flag keeps this idempotent — no broadcast when unchanged.
     */
    private synchronized void setAutoPowerOffEnabled(boolean enable) {
        if (!apoDisabled == enable) return;
        Intent intent = new Intent("com.android.server.DAConnectionManagerService.apo");
        intent.putExtra("apo_info", enable ? "APO/NORMAL" : "APO/NO");
        sendBroadcast(intent);
        apoDisabled = !enable;
        if (log != null) log.info("PMCA", "auto power-off " + (enable ? "NORMAL" : "NO"));
    }

    // ========================================================================
    // Notification management — API 10 compatible
    // ========================================================================

    /**
     * Android 2.3.7 Notification: constructor takes (icon, ticker, when),
     * then we call setLatestEventInfo() to fill the expanded view. No
     * Notification.Builder — that is API 11.
     */
    private Notification buildNotification(String text) {
        long when = System.currentTimeMillis();
        Notification n = new Notification(NOTIF_ICON, "FotLab PMCA Bridge", when);
        // FLAG_FOREGROUND_SERVICE keeps the notification pinned even when the
        // user swipes it away — we also use it to satisfy startForeground.
        n.flags |= Notification.FLAG_FOREGROUND_SERVICE | Notification.FLAG_NO_CLEAR;
        // setLatestEventInfo() is the only way to fill the expanded view on
        // API 10, but the method was removed from the public stubs in API 23
        // (so compiling against compileSdk 25 cannot see it). Call it through
        // reflection: present on the device we target, absent on new platforms
        // where the ticker text alone is enough.
        try {
            Notification.class
                .getMethod("setLatestEventInfo",
                        android.content.Context.class,
                        CharSequence.class, CharSequence.class,
                        android.app.PendingIntent.class)
                .invoke(n, this, "FotLab PMCA Bridge", text, null);
        } catch (Throwable ignored) {
            // API 23+ / absent method — nothing to do.
        }
        return n;
    }

    public void updateNotification(String text) {
        startForeground(NOTIF_ID, buildNotification(text));
    }

    // ========================================================================
    // Public API (callable from Activity via Binder)
    // ========================================================================

    public ServerLog getLog() { return log; }
    public WifiModeController getWifiController() { return wifiController; }
    public MdnsAnnouncer getMdnsAnnouncer() { return mdnsAnnouncer; }
    public PtpIpServer getPtpServer() { return ptpServer; }
    public boolean isRunning() { return running; }

    /** Called by Activity after WiFi is up and we know our IP. */
    public void startMdns(String instanceName, String hostname, int port, String ip) {
        mdnsAnnouncer.start(instanceName, hostname, port, ip);
    }

    public void stopMdns() { mdnsAnnouncer.stop(); }

    public void reannounceMdns() { mdnsAnnouncer.reannounce(); }

    // ========================================================================

    /**
     * Binder — Activity gets this from onBind and uses it to access
     * service state + log. Java 6 — plain Binder subclass, no @Binder.
     */
    public class BridgeBinder extends Binder {
        public PmcBridgeService getService() { return PmcBridgeService.this; }
    }
}
