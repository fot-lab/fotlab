package io.github.fotlab.pmca.server;

import android.content.Context;
import android.os.Environment;

import java.io.File;

/**
 * All writable paths for pmca — rooted under DCIM so we stay inside the
 * camera's standard media tree. Never touch the device's internal NAND;
 * always stay on external storage (SD card in Sony PMCA terminology).
 *
 * <p>Every path this class returns is under:
 *   {@code /mnt/sdcard/DCIM/iptp/{log,swap,tmp,var}/}
 *
 * <p>Regression from the previous Documents/iptp tree: writing outside
 * DCIM on ILCE-7 was an unnecessary escalation. DCIM is the only directory
 * the camera firmware guarantees to PMCA apps.
 *
 * <p>Call {@link #ensureDirectories(Context)} early (Service.onCreate or
 * Activity.onCreate) to create the whole tree once. Idempotent — directories
 * already present are a no-op.
 */
public final class StoragePaths {

    private StoragePaths() { /* non-instantiable */ }

    /**
     * Root: /mnt/sdcard/DCIM/iptp/
     * Fallback to /mnt/sdcard/iptp/ if DCIM does not exist on this device
     * (should not happen on Sony cameras).
     */
    public static File rootDir(Context ctx) {
        File external = Environment.getExternalStorageDirectory();
        File dcimDir = new File(external, "DCIM");
        if (dcimDir.exists() && dcimDir.isDirectory()) {
            return new File(dcimDir, "iptp");
        }
        return new File(external, "iptp");
    }

    /** iptp/log/ — rotated log files. */
    public static File logDir(Context ctx)   { return new File(rootDir(ctx), "log"); }
    /** iptp/swap/ — future swap (e.g. overflow data during GetPartialObject). */
    public static File swapDir(Context ctx)  { return new File(rootDir(ctx), "swap"); }
    /** iptp/tmp/ — temp, scratch, short-lived files. */
    public static File tmpDir(Context ctx)   { return new File(rootDir(ctx), "tmp"); }
    /** iptp/var/ — persistent bounded-variable files (max size enforced). */
    public static File varDir(Context ctx)   { return new File(rootDir(ctx), "var"); }

    /**
     * Idempotent create-all. Call once at boot. Returns true if EVERY
     * directory exists after this call (either already-existed or created
     * now). If any one fails (SD card ejected, permission denied), returns
     * false — caller should log and continue in RAM-only mode.
     */
    public static boolean ensureDirectories(Context ctx) {
        File[] dirs = new File[]{ rootDir(ctx), logDir(ctx), swapDir(ctx), tmpDir(ctx), varDir(ctx) };
        boolean ok = true;
        for (int i = 0; i < dirs.length; i++) {
            File d = dirs[i];
            if (!d.exists()) {
                ok &= d.mkdirs();
            } else if (!d.isDirectory()) {
                ok = false; // file with same name is a block
            }
        }
        return ok;
    }
}
