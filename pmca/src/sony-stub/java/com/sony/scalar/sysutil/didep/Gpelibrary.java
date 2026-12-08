package com.sony.scalar.sysutil.didep;

/**
 * Stub only — the real implementation is provided by the camera's own Android
 * framework at runtime. Believed to live in /system/framework/scalar-sysutil.jar
 * (❔ UNVERIFIED: path inferred, not confirmed against firmware).
 * compileOnly scope, never packaged into APK.
 */
public class Gpelibrary {

    public enum GS_FRAMEBUFFER_TYPE {
        ABGR8888,
        RGBA4444
    }

    public static void changeFrameBufferPixel(GS_FRAMEBUFFER_TYPE type) { /* stub */ }
}
