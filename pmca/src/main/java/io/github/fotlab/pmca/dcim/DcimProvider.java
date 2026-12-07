package io.github.fotlab.pmca.dcim;

import java.io.IOException;
import java.io.InputStream;

/**
 * Abstraction over where DCIM entries live — lets the rest of pmca code work
 * against either a {@link FileSystemDcimProvider} (java.io.File, the
 * implementation we actually use on Sony PMCA devices) or something else in
 * the future (MediaStore, SAF, a test fixture, etc.).
 *
 * <p>All methods are synchronous, blocking. PtpIpServer runs its own threads
 * so blocking here is fine. The interface is small by design — intentionally
 * minimal surface area: list, read, open stream.
 */
public interface DcimProvider {

    /** Returns the absolute path to the DCIM root directory. */
    String getRootPath();

    /** Returns true if the DCIM root exists and is readable. */
    boolean isAvailable();

    /** Lists one directory as a full array. Returns empty array if path doesn't exist or has no children. */
    DcimEntry[] listDirectory(String dirPath);

    /**
     * Iterator-based directory listing — zero intermediate array. Iterates
     * children in the same order as listDirectory (directories first, then
     * files, both case-insensitive alpha). Removes one allocation layer when
     * caller only needs to consume entries sequentially.
     */
    java.util.Iterator<DcimEntry> listDirectoryIterator(String dirPath);

    /** Opens an InputStream for one file. Caller is responsible for closing. */
    InputStream openFileStream(String filePath) throws IOException;

    /** Returns total storage capacity in bytes (for GetStorageInfo). */
    long getTotalCapacity();

    /** Returns free storage capacity in bytes (for GetStorageInfo). */
    long getFreeCapacity();
}
