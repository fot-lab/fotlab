package com.sony.jp.androidsystemstateservice;

/**
 * Stub for {@code com.sony.jp.androidsystemstateservice.AndroidSystemStateService}.
 * compileOnly — the real class is supplied by the camera firmware at runtime;
 * this stub is never packaged into the APK.
 *
 * <p><b>Provenance.</b> The signature below was transcribed from the OpenMemories
 * {@code stubs} Jasmin file. The framework itself documents nothing further about
 * this class; everything in the notes below is either this project's own
 * observation or explicitly marked as unknown.
 *
 * <p><b>Observed on ILCE-7 (✅ measured).</b>
 * <ul>
 *   <li>{@code new AndroidSystemStateService(context)} resolves and returns normally.
 *       If it did not, {@code MainActivity} would take its
 *       {@code catch (Throwable)} branch and log "AndroidSystemStateService
 *       unavailable" ({@code MainActivity.java:194-197}) — that branch has never
 *       been observed on a build that starts.</li>
 *   <li>{@code resume()} and {@code suspend()} are each called once per
 *       acquire / release by the lifecycle scope ({@code MainActivity.java:226-243}),
 *       and the app starts, renders, and exits without a crash or camera reboot
 *       with those calls in place.</li>
 * </ul>
 *
 * <p><b>Not established (❔ unverified).</b>
 * <ul>
 *   <li>What the returned boolean means. The value is logged
 *       ("AndroidSystemStateService.resume() → true/false") but has never been
 *       correlated with any observable change in behaviour.</li>
 *   <li>Whether calling these methods actually holds the display subsystem.
 *       There is no A/B build (with vs. without) to compare against.</li>
 *   <li>Any claim that PMCA omits {@code Service.startForeground()} or notification
 *       foreground flags. That was an earlier inference with no firmware or runtime
 *       evidence behind it, so this stub no longer asserts it.</li>
 * </ul>
 *
 * <p><b>PMCADemo does not use this class.</b> A full scan of PMCADemo finds zero
 * references; its {@code BaseActivity} relies on the OpenMemories
 * {@code framework.DisplayManager} wrapper plus DAConnectionManagerService APO
 * broadcasts. So the pattern below is this project's own, not copied from a working
 * sample — it is "runs without crashing", not "known-correct usage".
 *
 * <pre>
 *   AndroidSystemStateService ss = new AndroidSystemStateService(context);
 *   ss.resume();   // on acquire
 *   ss.suspend();  // on release
 * </pre>
 */
public class AndroidSystemStateService {
    public AndroidSystemStateService(android.content.Context ctx) { /* stub */ }
    public boolean resume()  { return true; }
    public boolean suspend() { return true; }
}