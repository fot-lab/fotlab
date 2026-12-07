package io.github.fotlab.pmca.lifecycle;

import java.util.ArrayList;
import java.util.List;

/**
 * Owns a set of {@link Resource}s and guarantees reverse-order release.
 *
 * <p>Registration order = acquisition order. Release walks the list from
 * the end so dependants die before their dependencies. A failing resource
 * never aborts the chain — the remaining resources still get released.
 */
public final class LifecycleScope implements Resource {

    private final List<Resource> resources = new ArrayList<Resource>();
    private final List<Throwable> failures = new ArrayList<Throwable>();
    private boolean acquired = false;

    public void add(Resource r) {
        if (r == null) throw new IllegalArgumentException("resource == null");
        synchronized (this) {
            resources.add(r);
            if (acquired) {
                try { r.acquire(); } catch (Throwable t) { failures.add(t); }
            }
        }
    }

    public synchronized void acquire() {
        if (acquired) return;
        acquired = true;
        for (int i = 0; i < resources.size(); i++) {
            try { resources.get(i).acquire(); } catch (Throwable t) { failures.add(t); }
        }
    }

    public synchronized void release() {
        if (!acquired) return;
        acquired = false;
        for (int i = resources.size() - 1; i >= 0; i--) {
            try { resources.get(i).release(); } catch (Throwable t) { failures.add(t); }
        }
    }

    public synchronized boolean isAcquired() { return acquired; }

    /** Failures collected during the last acquire/release pass. */
    public synchronized List<Throwable> drainFailures() {
        ArrayList<Throwable> out = new ArrayList<Throwable>(failures);
        failures.clear();
        return out;
    }
}
