package com.sony.scalar.hardware.avio;

/**
 * Stub only — the real class is provided by the camera's own Android framework at
 * runtime. Believed to live in /system/framework/scalar.jar
 * (❔ UNVERIFIED: path inferred from AOSP conventions, not confirmed against firmware).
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
