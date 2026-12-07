package io.github.fotlab.pmca.iptp.pmca;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * PMCA framework lifecycle — ExitCompleted handshake.
 *
 * <p>Sony's DAConnectionManagerService sends
 * {@code com.android.server.DAConnectionManagerService.ExitCompleted}
 * after tearing down our app. PMCADemo's implementation kills the process
 * immediately — this is the standard pattern for PMCA apps because WebView
 * DB handles and other native resources can outlive the Java VM on ILCE-7.
 *
 * <p>We do the same: process.killProcess(Process.myPid()). The Service's
 * onDestroy() has already run by the time this broadcast arrives (DAConnection-
 * ManagerService calls it explicitly), so all Resources are released.
 */
public class ExitCompletedReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        android.os.Process.killProcess(android.os.Process.myPid());
    }
}
