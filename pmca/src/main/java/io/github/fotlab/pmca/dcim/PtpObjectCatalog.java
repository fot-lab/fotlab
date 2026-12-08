package io.github.fotlab.pmca.dcim;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;

import io.github.fotlab.pmca.iptp.command.opcodes.PtpStd;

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
 *
 * <p>BOUNDED STORAGE NOTE — the handle→entry HashMap is O(N) and fully
 * materialized because PTP requires O(1) handle→entry lookup (GetObject,
 * GetObjectInfo, GetPartialObject, etc. all require random access). We do
 * NOT try to lazy-load entries because that would make GetObject require
 * filesystem scans per handle — slower, more error-prone, and breaks the
 * client-facing contract.
 *
 * <p>What we DO stream: handle filtering and handle iteration for
 * GetObjectHandles. See {@link #streamHandlesFor(long, int)} which returns
 * a zero-allocation Iterable that the command handler can encode directly
 * into chunked PTP/IP packets.
 */
public class PtpObjectCatalog {

    private static final int ROOT_HANDLE = 0;

    /** Handle → entry — O(1) random access, fully materialized. Cannot stream. */
    private final HashMap<Integer, DcimEntry> handleToEntry;
    /** Path → handle index. */
    private final HashMap<String, Integer> pathToHandle;
    /** Parent handle → list of child handles. Sorted order maintained. */
    private final HashMap<Integer, ArrayList<Integer>> childrenOfParent;

    private final DcimProvider provider;

    public PtpObjectCatalog(DcimProvider provider) {
        this.provider = provider;
        this.handleToEntry = new HashMap<Integer, DcimEntry>();
        this.pathToHandle = new HashMap<String, Integer>();
        this.childrenOfParent = new HashMap<Integer, ArrayList<Integer>>();
    }

    // ========================================================================
    // Build — uses Iterator-based listing to skip one intermediate collection
    // ========================================================================

    public void build() {
        handleToEntry.clear();
        pathToHandle.clear();
        childrenOfParent.clear();

        String rootPath = provider.getRootPath();

        // "DCIM" here is a PTP object label (ObjectFileName of the storage root),
        // not a filesystem path — the filesystem root itself comes from the provider.
        DcimEntry.DirectoryEntry root = new DcimEntry.DirectoryEntry(
                rootPath, "DCIM", "");
        handleToEntry.put(ROOT_HANDLE, root);
        pathToHandle.put(rootPath, ROOT_HANDLE);
        childrenOfParent.put(ROOT_HANDLE, new ArrayList<Integer>());

        scanRecursive(rootPath, ROOT_HANDLE, 1);
    }

    /**
     * Recursively scans a directory using the iterator API — avoids the
     * intermediate DcimEntry[] array that listDirectory() creates.
     */
    private int scanRecursive(String dirPath, int parentHandle, int nextHandle) {
        Iterator<DcimEntry> it = provider.listDirectoryIterator(dirPath);
        ArrayList<Integer> handleList = childrenOfParent.get(parentHandle);

        while (it.hasNext()) {
            DcimEntry e = it.next();
            int h = nextHandle++;
            handleToEntry.put(h, e);
            pathToHandle.put(e.path, h);
            handleList.add(h);

            if (e.isDirectory()) {
                childrenOfParent.put(h, new ArrayList<Integer>());
                nextHandle = scanRecursive(e.path, h, nextHandle);
            }
        }
        return nextHandle;
    }

    // ========================================================================
    // O(1) random access queries — unchanged, required by PTP protocol
    // ========================================================================

    public DcimEntry getEntry(int handle) { return handleToEntry.get(handle); }
    public boolean hasHandle(int handle)   { return handleToEntry.containsKey(handle); }
    public int size()                      { return handleToEntry.size(); }

    public int parentHandleOf(int handle) {
        if (handle == ROOT_HANDLE) return ROOT_HANDLE;
        DcimEntry e = handleToEntry.get(handle);
        if (e == null) return ROOT_HANDLE;
        Integer parent = pathToHandle.get(e.parentPath);
        return (parent != null) ? parent.intValue() : ROOT_HANDLE;
    }

    // ========================================================================
    // Children list
    // ========================================================================

    /** Returns live ArrayList reference — caller MUST NOT modify. */
    public List<Integer> childrenOf(int parentHandle) {
        ArrayList<Integer> list = childrenOfParent.get(parentHandle);
        return list != null ? list : new ArrayList<Integer>();
    }

    // ========================================================================
    // Legacy full-list API — retained for any caller that wants it.
    // ========================================================================

    /**
     * Returns a NEW ArrayList every call — allocates! Prefer
     * {@link #streamHandlesFor(long, int)} for PTP responses that encode
     * handles directly into chunked packets.
     */
    public List<Integer> getHandlesFor(long parentHandle, int formatCode) {
        ArrayList<Integer> out = new ArrayList<Integer>();
        for (Integer h : candidatesFor(parentHandle)) {
            if (formatMatches(h, formatCode)) out.add(h);
        }
        return out;
    }

    // ========================================================================
    // Streaming Iterable — zero allocation, caller iterates directly
    // ========================================================================

    /**
     * Filter + iterate over handles. No intermediate ArrayList is built.
     * The returned Iterable reads directly from the catalog's internal
     * structures and yields handles one-by-one. Perfect for GetObjectHandles
     * response encoding where every handle is written into the socket.
     *
     * <p>Example:
     * <pre>
     *   for (int h : catalog.streamHandlesFor(PARENT_ALL, 0)) {
     *       writeHandleToChunk(h);
     *   }
     * </pre>
     *
     * <p>IMPORTANT: the Iterable is live over catalog internals. Do NOT call
     * build() while iterating. Caller holds no external state beyond this
     * catalog being stable (which it is — built once, immutable after).
     */
    public Iterable<Integer> streamHandlesFor(final long parentHandle, final int formatCode) {
        return new Iterable<Integer>() {
            @Override public Iterator<Integer> iterator() {
                return new FilteredIterator(candidatesFor(parentHandle).iterator(), formatCode);
            }
        };
    }

    // ========================================================================
    // Internal helpers for candidate gathering + format filter
    // ========================================================================

    /**
     * Returns a fresh sorted list of candidate handles.
     *
     * <p>Handle 0 is the storage root association itself; PIMA 15740 forbids
     * returning 0x00000000 as an ObjectHandle, so it is never a candidate — the
     * root's CHILDREN are what a listing asks for (ParentObjectHandle =
     * 0xFFFFFFFF). ParentObjectHandle = 0x00000000 means "any parent", i.e. every
     * object in the storage except the root.
     */
    private ArrayList<Integer> candidatesFor(long parentHandle) {
        if (parentHandle == PtpStd.PARENT_ALL) {
            ArrayList<Integer> all = new ArrayList<Integer>(handleToEntry.keySet());
            all.remove(Integer.valueOf(ROOT_HANDLE));
            Collections.sort(all);
            return all;
        } else if (parentHandle == PtpStd.PARENT_ROOT) {
            // childrenOf returns a live reference that IS already sorted at build time.
            return new ArrayList<Integer>(childrenOfParent.get(ROOT_HANDLE));
        } else {
            ArrayList<Integer> kids = childrenOfParent.get((int) parentHandle);
            return (kids != null) ? new ArrayList<Integer>(kids) : new ArrayList<Integer>();
        }
    }

    /**
     * True if handle passes the ObjectFormatCode filter. formatCode = 0 means
     * "any format" (PIMA 15740 GetObjectHandles/GetNumObjects). A directory's
     * ObjectFormat is 0x3001 (Association), so a directory matches ONLY a 0x3001
     * filter — returning folders for a JPEG filter would contradict the
     * ObjectInfo we report for them.
     */
    private boolean formatMatches(int handle, int formatCode) {
        if (formatCode == 0) return true;
        DcimEntry e = handleToEntry.get(handle);
        if (e == null) return false;
        int actual = e.isDirectory() ? PtpStd.FORMAT_ASSOCIATION
                                     : FileTypeMapper.objectFormatOf(e.name);
        return actual == formatCode;
    }

    // ========================================================================
    // Filtering iterator — yields only handles matching formatCode
    // ========================================================================

    private final class FilteredIterator implements Iterator<Integer> {
        private final Iterator<Integer> source;
        private final int formatCode;
        private Integer next;

        FilteredIterator(Iterator<Integer> source, int formatCode) {
            this.source = source;
            this.formatCode = formatCode;
            advance();
        }

        private void advance() {
            while (source.hasNext()) {
                Integer h = source.next();
                if (formatMatches(h.intValue(), formatCode)) {
                    next = h;
                    return;
                }
            }
            next = null;
        }

        @Override public boolean hasNext()  { return next != null; }
        @Override public Integer next() {
            if (next == null) throw new java.util.NoSuchElementException();
            Integer out = next; next = null; advance(); return out;
        }
        @Override public void remove() { throw new UnsupportedOperationException(); }
    }
}
