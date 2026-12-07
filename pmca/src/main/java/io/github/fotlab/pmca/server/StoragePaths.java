package io.github.fotlab.pmca.server;

import android.content.Context;
import android.os.Environment;

import java.io.File;

/**
 * All writable paths for pmca — rooted at the device's external storage
 * "Documents" directory (SD card in Sony PMCA terminology). Never touch
 * the device's internal NAND — that area is slow, wears out, and we're
 * explicitly forbidden from writing there.
 *
 * <p>Every path this class returns is under:
 *   {@code /mnt/sdcard/Documents/iptp/{log,swap,tmp,var}/}
 *
 * <p>Call {@link #ensureDirectories(Context)} early (Service.onCreate or
 * Activity.onCreate) to create the whole tree once — directories are a
 * no-op if they already exist.
 *
 * <p>All returned files/dirs are canonical paths; callers never need to
 * join or test for trailing slashes themselves.
 */
public final class StoragePaths {

    private StoragePaths() { /* non-instantiable */ }

    /** Root: /mnt/sdcard/Documents/iptp/ (or whatever Environment.getExternalStorageDirectory() gives). */
    public static File rootDir(Context ctx) {
        File external = Environment.getExternalStorageDirectory();
        File docDir = new File(external, "Documents");
        return new File(docDir, "iptp");
    }

    /** iptp/log/ — log files (if we ever do write them). */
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
        for (File d : dirs) {
            if (!d.exists()) {
                ok &= d.mkdirs();
            } else if (!d.isDirectory()) {
                ok = false; // file with same name is a block
            }
        }
        return ok;
    }
}
