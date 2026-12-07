package io.github.fotlab.pmca.iptp.pmca;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import io.github.fotlab.pmca.server.PmcBridgeService;
import io.github.fotlab.pmca.server.ServerLog;
import io.github.fotlab.pmca.state.BridgeEvent;
import io.github.fotlab.pmca.state.StateStore;

/**
 * PMCA lifecycle parity — ExitCompleted.
 *
 * <p>PMCADemo declares a receiver for
 * {@code com.android.server.DAConnectionManagerService.ExitCompleted} and
 * calls {@code Process.killProcess(myPid())} to release a WebView DB.
 *
 * <p>We have no WebView, but we do own a foreground Service that holds PTP,
 * mDNS and WiFi Direct state. Drive the Store to SERVICE_STOP: the reducer
 * emits ACTIVITY_EXIT so the Activity unbinds first, then the Service's
 * LifecycleScope releases everything in reverse order (audit A7).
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
        // Both halves are required:
        //  1) Store event → ACTIVITY_EXIT → Activity unbinds (A7);
        //  2) stopService → removes the "started" state so onDestroy() runs
        //     once the Activity has unbound.
        StateStore.getInstance().dispatch(BridgeEvent.of(BridgeEvent.Kind.SERVICE_STOP));
        context.stopService(new Intent(context, PmcBridgeService.class));
    }
}
