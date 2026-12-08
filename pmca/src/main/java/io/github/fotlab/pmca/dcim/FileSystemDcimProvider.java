package io.github.fotlab.pmca.dcim;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * DcimProvider implementation backed by {@link java.io.File}.
 *
 * <p><b>📄 已读源码</b> PMCA runs our Activity with the camera's own filesystem
 * privileges; PMCADemo reads and writes external storage directly through
 * {@code java.io.File} ({@code Logger.java:14-15}: {@code mkdirs()} +
 * {@code FileWriter}) and lists media through {@code MediaManager}, never through
 * ContentResolver / MediaStore. Same approach here.
 *
 * <p><b>❔ 未验证</b> the absolute DCIM path on ILCE-7 firmware. The root is therefore
 * resolved at runtime by {@link StoragePaths}, not hardcoded — see that class for the
 * evidence trail and the last-resort fallback.
 *
 * <p>Two listing APIs:
 *   - {@link #listDirectory(String)} — full array, retains for backward compat
 *   - {@link #listDirectoryIterator(String)} — iterator, zero intermediate
 *     collection, caller consumes sequentially. Used by catalog build.
 *
 * <p>Note: Android 2.3.7 has NO java.nio.file.DirectoryStream (API 26+).
 * {@code File.listFiles()} returns a File[] atomically — the OS does the
 * full allocation before we even see it. The iterator version still saves
 * US one {@code ArrayList<DcimEntry>} allocation layer on top. That's the
 * maximum reduction possible on API 10.
 */
public class FileSystemDcimProvider implements DcimProvider {

    private final String rootPath;

    public FileSystemDcimProvider(String rootPath) {
        this.rootPath = rootPath;
    }

    /** Root taken from {@link StoragePaths} — no literal in this class. */
    public FileSystemDcimProvider() {
        this(StoragePaths.dcimRoot());
    }

    @Override
    public String getRootPath() { return rootPath; }

    @Override
    public boolean isAvailable() {
        File f = new File(rootPath);
        return f.isDirectory();
    }

    // ========================================================================
    // listDirectory — full array (retained for compat with anything using it)
    // ========================================================================

    @Override
    public DcimEntry[] listDirectory(String dirPath) {
        File dir = new File(dirPath);
        File[] children = dir.listFiles();
        if (children == null) return new DcimEntry[0];
        sortChildren(children);

        java.util.ArrayList<DcimEntry> out = new java.util.ArrayList<DcimEntry>();
        for (File f : children) {
            if (f.isHidden()) continue;
            out.add(toEntry(f, dir));
        }
        return out.toArray(new DcimEntry[0]);
    }

    // ========================================================================
    // listDirectoryIterator — zero intermediate collection
    // ========================================================================

    @Override
    public Iterator<DcimEntry> listDirectoryIterator(String dirPath) {
        File dir = new File(dirPath);
        File[] children = dir.listFiles();
        if (children == null) return java.util.Collections.<DcimEntry>emptyList().iterator();
        sortChildren(children);
        return new DirectoryIterator(children, dir);
    }

    /**
     * Inner iterator — wraps the File[] and lazily builds a DcimEntry only
     * when next() is called. Skips hidden files like listDirectory does.
     * Returns entries in sorted order (dirs first, alpha).
     */
    private static final class DirectoryIterator implements Iterator<DcimEntry> {
        private final File[] files;
        private final File parentDir;
        private int idx = 0;
        private DcimEntry next;

        DirectoryIterator(File[] files, File parentDir) {
            this.files = files;
            this.parentDir = parentDir;
            advance();
        }

        /** Skips ahead to the next non-hidden entry. */
        private void advance() {
            while (idx < files.length) {
                File f = files[idx++];
                if (!f.isHidden()) {
                    next = toEntry(f, parentDir);
                    return;
                }
            }
            next = null;
        }

        @Override public boolean hasNext() { return next != null; }

        @Override public DcimEntry next() {
            if (next == null) throw new NoSuchElementException();
            DcimEntry out = next;
            next = null;
            advance();
            return out;
        }

        @Override public void remove() { throw new UnsupportedOperationException(); }
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    /** Sort: directories first (alpha-insensitive), then files (same). */
    private static void sortChildren(File[] children) {
        java.util.Arrays.sort(children, new java.util.Comparator<File>() {
            @Override public int compare(File a, File b) {
                if (a.isDirectory() != b.isDirectory()) {
                    return a.isDirectory() ? -1 : 1;
                }
                return a.getName().toLowerCase().compareTo(b.getName().toLowerCase());
            }
        });
    }

    /** Convert File → DcimEntry, choosing FileEntry vs DirectoryEntry. */
    private static DcimEntry toEntry(File f, File parent) {
        String parentPath = parent.getAbsolutePath();
        if (f.isDirectory()) {
            return new DcimEntry.DirectoryEntry(f.getAbsolutePath(), f.getName(), parentPath);
        } else {
            return new DcimEntry.FileEntry(
                    f.getAbsolutePath(), f.getName(), parentPath,
                    f.length(), f.lastModified(),
                    FileTypeMapper.mimeTypeOf(f.getName()));
        }
    }

    // ========================================================================
    // Capability queries — unchanged
    // ========================================================================

    @Override
    public InputStream openFileStream(String filePath) throws IOException {
        return new FileInputStream(filePath);
    }

    @Override
    public long getTotalCapacity() {
        File root = new File(rootPath);
        if (!root.exists()) return 0;
        try { return root.getTotalSpace(); } catch (Throwable t) { return 0; }
    }

    @Override
    public long getFreeCapacity() {
        File root = new File(rootPath);
        if (!root.exists()) return 0;
        try { return root.getUsableSpace(); } catch (Throwable t) { return 0; }
    }
}
