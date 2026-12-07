package com.sony.scalar.sysutil.didep;

/**
 * Stub only — the real implementation lives in
 * /system/framework/scalar-sysutil.jar on Sony PMCA cameras.
 * compileOnly scope, never packaged into APK.
 */
public class Gpelibrary {

    public enum GS_FRAMEBUFFER_TYPE {
        ABGR8888,
        RGBA4444
    }

    public static void changeFrameBufferPixel(GS_FRAMEBUFFER_TYPE type) { /* stub */ }
}
