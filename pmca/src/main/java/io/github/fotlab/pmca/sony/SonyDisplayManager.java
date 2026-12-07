package io.github.fotlab.pmca.sony;

import android.content.Context;

import java.lang.reflect.Method;

/**
 * Wraps the Sony PMCA display hardware manager via reflection — same
 * pattern as {@link io.github.fotlab.pmca.wifi.ApManager} for DirectManager.
 *
 * <p>Why reflection? pmca builds standalone (no OpenMemories-Framework
 * compile stub dependency), yet on ILCE-7 we MUST call into Sony's display
 * subsystem before our Activity can safely run — without this handshake the
 * framebuffer stays at {@code RGBA4444} (low precision) and our Activity
 * inherits a display state the PMCA framework does not recognize, which
 * in the worst case crashes system_server.
 *
 * <p>Parity with PMCADemo {@code BaseActivity}:
 * <pre>
 *   // onResume:
 *   displayManager = DisplayManager.create(this);
 *   displayManager.addListener(this);
 *   setColorDepth(true);   // Gpelibrary.changeFrameBufferPixel(ABGR8888)
 *   notifyAppInfo();
 *
 *   // onPause:
 *   setColorDepth(false);  // Gpelibrary.changeFrameBufferPixel(RGBA4444)
 *   displayManager.release();
 * </pre>
 *
 * <p>Thread safety: the manager is created/released on the main looper
 * thread only. No cross-thread locking needed — matches PMCADemo lifecycle.
 *
 * <p>Java 6 / API 10 — no lambdas, no try-with-resources.
 */
public class SonyDisplayManager {

    /** HIGH = ABGR8888 (Android default), LOW = RGBA4444 (Sony camera default). */
    public static final int DEPTH_HIGH = 0;
    public static final int DEPTH_LOW  = 1;

    private static final String DISPLAY_MGR_CLASS = "com.sony.scalar.hardware.avio.DisplayManager";
    private static final String GPELIB_CLASS       = "com.sony.scalar.sysutil.didep.Gpelibrary";
    private static final String FB_CLASS           = GPELIB_CLASS + "$GS_FRAMEBUFFER_TYPE";

    // Reflection cache — populated once in init()
    private Object displayManager;          // com.sony.scalar.hardware.avio.DisplayManager
    private Method  dmFinish;               // finish()V
    private Method  dmReleaseListener;      // releaseDisplayStatusListener()V

    private Method  gpeChangeFB;            // changeFrameBufferPixel(GS_FRAMEBUFFER_TYPE)V
    private Object  fbAbgr8888;             // GS_FRAMEBUFFER_TYPE.ABGR8888 enum
    private Object  fbRgba4444;             // GS_FRAMEBUFFER_TYPE.RGBA4444 enum

    private volatile boolean initialized = false;

    public SonyDisplayManager() { }

    /**
     * Resolves all Sony PMCA display APIs. Must succeed on ILCE-7; returns
     * false on non-Sony devices where these classes don't exist.
     */
    public synchronized boolean init() {
        if (initialized) return displayManager != null;

        try {
            Class<?> dmCls = Class.forName(DISPLAY_MGR_CLASS);
            displayManager = dmCls.newInstance();
            dmFinish = dmCls.getMethod("finish");
            try { dmReleaseListener = dmCls.getMethod("releaseDisplayStatusListener"); }
            catch (NoSuchMethodException ignored) { /* some ROMs lack this */ }

            Class<?> gpeCls = Class.forName(GPELIB_CLASS);
            gpeChangeFB = gpeCls.getMethod("changeFrameBufferPixel", Class.forName(FB_CLASS));

            Class<?> fbCls = Class.forName(FB_CLASS);
            fbAbgr8888 = fbCls.getField("ABGR8888").get(null);
            fbRgba4444 = fbCls.getField("RGBA4444").get(null);

            initialized = true;
            return true;
        } catch (Throwable t) {
            initialized = true;
            return false;
        }
    }

    /**
     * Sets the framebuffer pixel format. MUST be called on every onResume
     * (HIGH = ABGR8888) before any Service/Network work, and on every
     * onPause (LOW = RGBA4444) to restore Sony camera default.
     *
     * @return true if the call reached Sony's Gpelibrary. false means we
     *         are on a non-Sony device or the API was missing.
     */
    public boolean setColorDepth(boolean highQuality) {
        if (!init() || gpeChangeFB == null) return false;
        Object target = highQuality ? fbAbgr8888 : fbRgba4444;
        try {
            gpeChangeFB.invoke(null, target);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Releases the Sony display subsystem. Call once in onPause/onDestroy.
     * Idempotent — safe to call even if init() failed.
     */
    public synchronized void release() {
        if (!initialized || displayManager == null) { initialized = false; return; }
        try {
            if (dmReleaseListener != null) dmReleaseListener.invoke(displayManager);
        } catch (Throwable ignored) {}
        try {
            if (dmFinish != null) dmFinish.invoke(displayManager);
        } catch (Throwable ignored) {}
        displayManager = null;
        initialized = false;
    }

    /** True if this device is running Sony PMCA display hardware. */
    public boolean isCamera() { return init(); }
}
