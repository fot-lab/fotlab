package io.github.fotlab.pmca.dcim;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * DcimProvider implementation backed by {@link java.io.File}.
 *
 * <p>Sony ILCE-7 / ILCE-7 II PMCA devices expose the DCIM folder at
 * {@code /mnt/sdcard/DCIM}. PMCA framework runs with the same filesystem
 * privileges as the camera itself, so {@code File.listFiles()} works
 * without any Android runtime permission dance. This is the reason we do NOT
 * use ContentResolver / MediaStore here — they would add complexity with no
 * benefit on a dedicated PMCA device.
 */
public class FileSystemDcimProvider implements DcimProvider {

    private final String rootPath;

    public FileSystemDcimProvider(String rootPath) {
        this.rootPath = rootPath;
    }

    /** Default constructor — points to /mnt/sdcard/DCIM (Sony ILCE-7). */
    public FileSystemDcimProvider() {
        this("/mnt/sdcard/DCIM");
    }

    @Override
    public String getRootPath() {
        return rootPath;
    }

    @Override
    public boolean isAvailable() {
        File f = new File(rootPath);
        return f.isDirectory();
    }

    @Override
    public DcimEntry[] listDirectory(String dirPath) {
        File dir = new File(dirPath);
        File[] children = dir.listFiles();
        if (children == null) return new DcimEntry[0];

        // Build entries, sorted: directories first, files second, both by name.
        java.util.Arrays.sort(children, new java.util.Comparator<File>() {
            @Override public int compare(File a, File b) {
                // directories first
                if (a.isDirectory() != b.isDirectory()) {
                    return a.isDirectory() ? -1 : 1;
                }
                // alpha sort (case-insensitive)
                return a.getName().toLowerCase().compareTo(b.getName().toLowerCase());
            }
        });

        java.util.List<DcimEntry> out = new java.util.ArrayList<DcimEntry>();
        for (File f : children) {
            if (f.isHidden()) continue;
            if (f.isDirectory()) {
                out.add(new DcimEntry.DirectoryEntry(
                        f.getAbsolutePath(), f.getName(), dir.getAbsolutePath()));
            } else {
                out.add(new DcimEntry.FileEntry(
                        f.getAbsolutePath(),
                        f.getName(),
                        dir.getAbsolutePath(),
                        f.length(),
                        f.lastModified(),
                        FileTypeMapper.mimeTypeOf(f.getName())));
            }
        }
        return out.toArray(new DcimEntry[0]);
    }

    @Override
    public InputStream openFileStream(String filePath) throws IOException {
        return new FileInputStream(filePath);
    }

    @Override
    public long getTotalCapacity() {
        File root = new File(rootPath);
        if (!root.exists()) return 0;
        try {
            return root.getTotalSpace();
        } catch (Throwable t) {
            return 0; // getTotalSpace() can throw on older Android API
        }
    }

    @Override
    public long getFreeCapacity() {
        File root = new File(rootPath);
        if (!root.exists()) return 0;
        try {
            return root.getUsableSpace();
        } catch (Throwable t) {
            return 0;
        }
    }
}
