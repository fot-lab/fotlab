package com.sony.jp.androidsystemstateservice;

/**
 * Stub only — real class lives in AndroidSystemStateService on Sony PMCA cameras.
 * compileOnly scope, never packaged into APK.
 *
 * <p>This is Sony's PMCA-official foreground-management API. The PMCA Android
 * build is stripped down — {@code Service.startForeground()} / Notification
 * {@code FLAG_FOREGROUND_SERVICE} do NOT exist. Instead, a PMCA app keeps the
 * "display subsystem" alive via these calls, matched 1:1 with its own
 * display/depth toggle lifecycle.
 *
 * <p>Usage pattern (matches PMCADemo BaseActivity):
 * <pre>
 *   AndroidSystemStateService ss = new AndroidSystemStateService(context);
 *   ss.resume();   // acquire display subsystem — replaces startForeground
 *   ss.suspend();  // release display subsystem — replaces stopForeground
 * </pre>
 */
public class AndroidSystemStateService {
    public AndroidSystemStateService(android.content.Context ctx) { /* stub */ }
    public boolean resume()  { return true; }
    public boolean suspend() { return true; }
}
