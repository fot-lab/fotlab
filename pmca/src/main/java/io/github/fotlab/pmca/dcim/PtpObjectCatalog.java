package io.github.fotlab.pmca.dcim;

/**
 * One DCIM path with all descendant entries flattened out.
 * Returned by {@link PtpObjectCatalog#build()} and consumed by the PTP
 * command handler to answer GetObjectHandles / GetObjectInfo / GetObject.
 *
 * <p>Handle numbers are allocated at catalog-build time (sequential,
 * starting at 1). Handle 0 = root directory (DCIM itself, per PIMA 15740
 * convention where Root Association is handle 0). Handle -1 never occurs;
 * PIMA 15740 reserves 0xFFFFFFFF (-1) as PARENT_ROOT sentinel, which we
 * handle at the command-dispatch level.
 *
 * <p>Thread safety: build() must be called ONCE from a single thread before
 * any handle lookup. After that, reads are safe from multiple threads
 * (Catalog is effectively immutable — HashMaps never change after build()).
 */
public class PtpObjectCatalog {

    /** Handle → entry (populated at build time). */
    private final java.util.HashMap<Integer, DcimEntry> handleToEntry;
    /** Path → handle index (populated at build time). */
    private final java.util.HashMap<String, Integer> pathToHandle;
    /** Parent handle → list of child handles (populated at build time). */
    private final java.util.HashMap<Integer, java.util.ArrayList<Integer>> childrenOfParent;
    /** Root handle is always 0 (PIMA 15740 §10.4.7). */
    private static final int ROOT_HANDLE = 0;

    private final DcimProvider provider;

    public PtpObjectCatalog(DcimProvider provider) {
        this.provider = provider;
        this.handleToEntry = new java.util.HashMap<Integer, DcimEntry>();
        this.pathToHandle = new java.util.HashMap<String, Integer>();
        this.childrenOfParent = new java.util.HashMap<Integer, java.util.ArrayList<Integer>>();
    }

    /**
     * One-shot catalog build. Scans DCIM root recursively and assigns a
     * unique sequential handle to every file and directory.
     */
    public void build() {
        handleToEntry.clear();
        pathToHandle.clear();
        childrenOfParent.clear();

        String rootPath = provider.getRootPath();

        // Root directory itself = handle 0
        DcimEntry.DirectoryEntry root = new DcimEntry.DirectoryEntry(
                rootPath, "DCIM", "");
        handleToEntry.put(ROOT_HANDLE, root);
        pathToHandle.put(rootPath, ROOT_HANDLE);
        childrenOfParent.put(ROOT_HANDLE, new java.util.ArrayList<Integer>());

        int nextHandle = 1;
        nextHandle = scanRecursive(rootPath, ROOT_HANDLE, nextHandle);
    }

    /** Recursively lists a directory and assigns handles. Returns next handle to assign. */
    private int scanRecursive(String dirPath, int parentHandle, int nextHandle) {
        DcimEntry[] children = provider.listDirectory(dirPath);
        java.util.ArrayList<Integer> handleList = childrenOfParent.get(parentHandle);

        for (DcimEntry e : children) {
            int h = nextHandle++;
            handleToEntry.put(h, e);
            pathToHandle.put(e.path, h);
            handleList.add(h);

            if (e.isDirectory()) {
                childrenOfParent.put(h, new java.util.ArrayList<Integer>());
                nextHandle = scanRecursive(e.path, h, nextHandle);
            }
        }
        return nextHandle;
    }

    // ========================================================================
    // Public read API — all package-private-ish for PtpCommandHandler.
    // ========================================================================

    /** Returns the DcimEntry for one handle, or null if handle is unknown. */
    public DcimEntry getEntry(int handle) {
        return handleToEntry.get(handle);
    }

    /** Returns the list of child handles for a parent handle. Empty list if none or unknown. */
    public java.util.List<Integer> childrenOf(int parentHandle) {
        java.util.ArrayList<Integer> list = childrenOfParent.get(parentHandle);
        return list != null ? list : new java.util.ArrayList<Integer>();
    }

    /** Total number of entries in catalog (including root = DCIM). */
    public int size() {
        return handleToEntry.size();
    }

    /**
     * Returns handle list filtered as per PIMA 15740 GetObjectHandles semantics.
     *
     * @param parentHandle   parent object handle (0xFFFFFFFF = PARENT_ROOT,
     *                       0 = PARENT_ALL, other = specific directory)
     * @param formatCode     0 = all formats, else filter by ObjectFormatCode
     */
    public java.util.List<Integer> getHandlesFor(long parentHandle, int formatCode) {
        java.util.ArrayList<Integer> result = new java.util.ArrayList<Integer>();

        // Step 1: gather candidate handles
        java.util.List<Integer> candidates;
        if (parentHandle == PtpStd.PARENT_ALL) {
            // All objects
            candidates = new java.util.ArrayList<Integer>(handleToEntry.keySet());
            java.util.Collections.sort(candidates);
        } else if (parentHandle == PtpStd.PARENT_ROOT) {
            // Only direct children of root
            candidates = childrenOf(ROOT_HANDLE);
        } else {
            candidates = childrenOf((int) parentHandle);
        }

        // Step 2: format filter (0 = no filter)
        if (formatCode == 0) {
            result.addAll(candidates);
        } else {
            for (Integer h : candidates) {
                DcimEntry e = handleToEntry.get(h);
                if (e == null) continue;
                // Directories always pass any format filter
                if (e.isDirectory()) {
                    result.add(h);
                } else if (FileTypeMapper.objectFormatOf(e.name) == formatCode) {
                    result.add(h);
                }
            }
        }
        return result;
    }

    /** Returns true if {@code handle} is known. */
    public boolean hasHandle(int handle) {
        return handleToEntry.containsKey(handle);
    }

    /** Returns the parent handle of a given handle, or 0 if root. */
    public int parentHandleOf(int handle) {
        if (handle == ROOT_HANDLE) return ROOT_HANDLE;
        DcimEntry e = handleToEntry.get(handle);
        if (e == null) return ROOT_HANDLE;
        Integer parent = pathToHandle.get(e.parentPath);
        return (parent != null) ? parent.intValue() : ROOT_HANDLE;
    }
}
