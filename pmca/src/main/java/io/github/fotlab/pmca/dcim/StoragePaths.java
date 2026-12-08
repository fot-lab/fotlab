package io.github.fotlab.pmca.dcim;

import android.os.Environment;

import java.io.File;

/**
 * Resolves the DCIM root at runtime so no caller carries a filesystem literal.
 *
 * <h3>Evidence</h3>
 * <ul>
 *   <li><b>📄 已读源码</b> {@code android.os.Environment#getExternalStorageDirectory()}
 *       — {@code external/PMCADemo/.../Logger.java:3,9} imports and uses it to build
 *       a real, writable path ({@code new File(Environment.getExternalStorageDirectory(),
 *       "PMCADEMO/LOG.TXT")}, then {@code mkdirs()} + {@code FileWriter} at :14-15).
 *       So the class resolves and returns a usable external-storage root on PMCA.
 *       The compliance doc previously claimed "PMCADemo 零使用 Environment"; that claim
 *       was wrong and has been corrected there.</li>
 *   <li><b>❔ 未验证</b> which literal string it returns on ILCE-7 firmware
 *       ({@code /mnt/sdcard} vs {@code /sdcard}), and whether that volume is the
 *       same one the camera writes its photos to. Nothing here depends on the
 *       literal — we only join {@code "DCIM"} onto whatever it returns — but the
 *       value is logged at startup so a single device run settles it.</li>
 * </ul>
 *
 * <h3>Resolution order</h3>
 * <ol>
 *   <li>{@code Environment.getExternalStorageDirectory()/DCIM} — 📄 evidenced above.</li>
 *   <li>{@code /mnt/sdcard/DCIM} — ❔ 未验证 fallback. This is the literal this code
 *       used to hardcode; it is kept <i>only</i> as a last resort so that removing the
 *       hardcode can never make behaviour worse than before. It is not a conclusion:
 *       if a device run shows candidate 1 wins, this branch is dead weight and can be
 *       deleted on evidence rather than on assumption.</li>
 * </ol>
 *
 * <p>No further candidates are guessed on purpose: every extra literal would be an
 * unverifiable assumption dressed up as a fallback.
 *
 * <p>Runtime strings stay ASCII on purpose — they are rendered by {@code log_view} on
 * Android 2.3.7, where an emoji would likely show up as a missing-glyph box. The
 * 📄/❔ tags belong in comments and docs, not in on-screen text.
 *
 * <p>Thread safety: {@link #dcimRoot()} is synchronized; the result is cached after
 * the first call. Callers on the network threads and the UI thread see one value.
 */
public final class StoragePaths {

    /** Subdirectory of external storage that holds camera media. */
    private static final String DCIM_DIR_NAME = "DCIM";

    /** ❔ 未验证 — legacy literal, last-resort fallback only (see class javadoc). */
    private static final String LEGACY_DCIM_ROOT = "/mnt/sdcard/DCIM";

    private static String cachedRoot;
    private static String cachedSource;

    private StoragePaths() {}

    /** Absolute DCIM root in use. Never null, never empty. */
    public static synchronized String dcimRoot() {
        ensureResolved();
        return cachedRoot;
    }

    /**
     * Human-readable description of <i>why</i> {@link #dcimRoot()} is what it is:
     * {@code "Environment.getExternalStorageDirectory()"} when the platform lookup
     * produced an existing directory, {@code "legacy literal fallback (unverified)"}
     * otherwise. Logged once at startup so an on-device run records which branch won.
     */
    public static synchronized String dcimRootSource() {
        ensureResolved();
        return cachedSource;
    }

    private static void ensureResolved() {
        if (cachedRoot != null) return;

        String fromEnvironment = externalStorageDcim();
        if (fromEnvironment != null && new File(fromEnvironment).isDirectory()) {
            cachedRoot = fromEnvironment;
            cachedSource = "Environment.getExternalStorageDirectory()";
            return;
        }

        if (new File(LEGACY_DCIM_ROOT).isDirectory()) {
            cachedRoot = LEGACY_DCIM_ROOT;
            cachedSource = "legacy literal fallback (unverified)";
            return;
        }

        // Nothing exists — report the most likely path rather than a null, and say so.
        if (fromEnvironment != null) {
            cachedRoot = fromEnvironment;
            cachedSource = "Environment.getExternalStorageDirectory() (DCIM missing)";
        } else {
            cachedRoot = LEGACY_DCIM_ROOT;
            cachedSource = "legacy literal fallback (unverified), Environment unavailable";
        }
    }

    /**
     * {@code Environment.getExternalStorageDirectory()} + {@code "/DCIM"}, or null if
     * even that call fails.
     *
     * <p>Catches {@link Throwable}, not {@link Exception}: the compliance audit still
     * lists "java.* 底层接口在 PMCA 的可用性" as ❔ 未验证, so a missing class surfaces
     * as {@link NoClassDefFoundError} at link time, not as an exception. Swallowing it
     * here degrades to the fallback instead of taking the app down during onCreate.
     * Once a device run closes the ❔, this can be narrowed to a plain try/catch.
     */
    private static String externalStorageDcim() {
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root == null) return null;
            return new File(root, DCIM_DIR_NAME).getAbsolutePath();
        } catch (Throwable t) {
            return null;
        }
    }
}