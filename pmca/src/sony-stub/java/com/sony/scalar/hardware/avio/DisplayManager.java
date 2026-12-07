package com.sony.scalar.hardware.avio;

/**
 * Stub only — real class lives in /system/framework/scalar.jar on Sony PMCA cameras.
 * compileOnly scope, never packaged into APK.
 *
 * <p>We instantiate via {@code new DisplayManager()} (public no-arg constructor
 * is confirmed in the .j stub) — Sony's system framework registers the instance
 * internally. PMCADemo's BaseActivity does the same thing.
 */
public class DisplayManager {
    public DisplayManager() { /* stub */ }
    public void finish() { /* stub */ }
    public void releaseDisplayStatusListener() { /* stub */ }
}
