package io.github.fotlab.pmca.iptp.pmca;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import io.github.fotlab.pmca.server.PmcBridgeService;
import io.github.fotlab.pmca.server.ServerLog;

/**
 * PMCA lifecycle parity — ExitCompleted.
 *
 * <p>PMCADemo declares a receiver for
 * {@code com.android.server.DAConnectionManagerService.ExitCompleted} and
 * calls {@code Process.killProcess(myPid())} to release a WebView DB.
 *
 * <p>We have no WebView, but we do own a foreground Service that holds PTP,
 * mDNS and WiFi Direct state. Stop the Service so its onDestroy() releases
 * all of that (and hands APO back to the camera) before the process ends.
 *
 * <p>Static parity fix only — no on-device evidence that the absence of
 * this receiver alone causes a camera reboot.
 *
 * <p>Reference: external/PMCADemo/app/src/main/java/com/github/ma1co/pmcademo/app/ExitCompletedReceiver.java
 */
public class ExitCompletedReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        ServerLog.getInstance().info("PMCA", "ExitCompleted received");
        context.stopService(new Intent(context, PmcBridgeService.class));
    }
}
