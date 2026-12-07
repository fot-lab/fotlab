package io.github.fotlab.pmca.dcim;

/**
 * Immutable representation of one DCIM entry — either a file or a directory.
 *
 * <p>Two subclasses ({@link FileEntry} and {@link DirectoryEntry}) carry
 * per-type fields. PTP ObjectInfo building (Phase 3 transfer layer) reads
 * from these fields to populate the 157-byte ObjectInfo dataset.
 *
 * <p>This is intentionally a static-final-class design (no polymorphism via
 * interface — Java 6, no records). Use {@code instanceof} to dispatch.
 */
public abstract class DcimEntry {

    public final String path;        // Absolute filesystem path
    public final String name;        // Filename / directory name only
    public final String parentPath;  // Absolute path of parent directory

    protected DcimEntry(String path, String name, String parentPath) {
        this.path = path;
        this.name = name;
        this.parentPath = parentPath;
    }

    public abstract boolean isDirectory();

    // ========================================================================

    public static final class FileEntry extends DcimEntry {
        /** File size in bytes. */
        public final long size;
        /** Unix timestamp (ms since epoch) of last modification. */
        public final long lastModified;
        /** MIME type inferred from extension (e.g. "image/jpeg", "application/octet-stream"). */
        public final String mimeType;

        public FileEntry(String path, String name, String parentPath,
                         long size, long lastModified, String mimeType) {
            super(path, name, parentPath);
            this.size = size;
            this.lastModified = lastModified;
            this.mimeType = mimeType;
        }

        @Override
        public boolean isDirectory() { return false; }
    }

    public static final class DirectoryEntry extends DcimEntry {
        public DirectoryEntry(String path, String name, String parentPath) {
            super(path, name, parentPath);
        }

        @Override
        public boolean isDirectory() { return true; }
    }
}
