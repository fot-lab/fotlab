package io.github.fotlab.pmca.iptp.pmca;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import io.github.fotlab.pmca.server.ServerLog;

/**
 * PMCA lifecycle parity — BootCompleted.
 *
 * <p>PMCADemo declares a receiver for
 * {@code com.android.server.DAConnectionManagerService.BootCompleted}
 * with category {@code ANDROID.INTENT.CATEGORY.DEFAULT} and logs when it
 * fires. We mirror that declaration so our app exposes the same lifecycle
 * surface to DAConnectionManagerService; the handler only records the event
 * in our own log.
 *
 * <p>Static parity fix only — no on-device evidence that the absence of
 * this receiver alone causes a camera reboot.
 *
 * <p>Reference: external/PMCADemo/app/src/main/java/com/github/ma1co/pmcademo/app/BootCompletedReceiver.java
 */
public class BootCompletedReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        ServerLog.getInstance().info("PMCA", "BootCompleted received");
    }
}
