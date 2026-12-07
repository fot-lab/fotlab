package io.github.fotlab.pmca.sony;

import com.sony.scalar.hardware.avio.DisplayManager;
import com.sony.scalar.sysutil.didep.Gpelibrary;

/**
 * Sony PMCA display hardware handshake — strong-type call to the Sony stub.
 * The real DisplayManager + Gpelibrary are on the camera bootclasspath
 * (/system/framework/scalar*.jar), so the stub here is compileOnly only.
 *
 * <p>Lifecycle (parity with PMCADemo BaseActivity):
 * <pre>
 *   onResume:  dm = new DisplayManager()     // system registers internally
 *              setColorDepth(true)            // Gpelibrary.changeFrameBufferPixel(ABGR8888)
 *              notifyAppInfo()
 *   onPause:   setColorDepth(false)           // Gpelibrary.changeFrameBufferPixel(RGBA4444)
 *              dm.releaseDisplayStatusListener()
 *              dm.finish()
 * </pre>
 *
 * <p>Java 6 / API 10 — no lambdas, no try-with-resources.
 */
public class SonyDisplayManager {

    public static final boolean DEPTH_HIGH = true;   // ABGR8888 (Android default)
    public static final boolean DEPTH_LOW  = false;  // RGBA4444 (Sony camera default)

    private DisplayManager dm;

    /**
     * Creates the DisplayManager instance. The camera's system framework
     * internally wires it up — we just hold a reference for release().
     *
     * @return true on Sony cameras; false on non-Sony devices where the
     *         class is missing (caught silently for dev-emulator fallback).
     */
    public synchronized boolean init() {
        if (dm != null) return true;
        try {
            dm = new DisplayManager();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Switches the panel framebuffer pixel format. MUST be called on every
     * onResume (HIGH = ABGR8888) before any Service/Network work, and on
     * every onPause (LOW = RGBA4444) to restore the Sony camera default.
     */
    public boolean setColorDepth(boolean highQuality) {
        try {
            Gpelibrary.GS_FRAMEBUFFER_TYPE type = highQuality
                    ? Gpelibrary.GS_FRAMEBUFFER_TYPE.ABGR8888
                    : Gpelibrary.GS_FRAMEBUFFER_TYPE.RGBA4444;
            Gpelibrary.changeFrameBufferPixel(type);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Releases the Sony display subsystem. Call once in onPause/onDestroy.
     * Idempotent — safe to call even if init() failed or was never called.
     */
    public synchronized void release() {
        if (dm == null) return;
        try { dm.releaseDisplayStatusListener(); } catch (Throwable ignored) {}
        try { dm.finish(); } catch (Throwable ignored) {}
        dm = null;
    }

    /** True if this device is running Sony PMCA display hardware. */
    public boolean isCamera() {
        return init();
    }
}
