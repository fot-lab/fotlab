package io.github.fotlab.pmca.state;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Single source of truth for the whole bridge runtime.
 *
 * <p>All events flow through {@link #dispatch}. The reducer runs under a
 * lock; effects and observer notifications run OUTSIDE it so an executor
 * may dispatch follow-up events (e.g. PTP_START → PTP_LISTENING) without
 * deadlocking or observing a half-updated snapshot.
 *
 * <p>Java 6 — no lambdas, no CopyOnWriteArrayList with generics shortcuts.
 */
public final class StateStore {

    public interface StateListener {
        void onStateChanged(BridgeState state);
    }

    public interface EffectExecutor {
        void execute(Effect effect, BridgeState state);
    }

    private BridgeState state;
    private final List<StateListener> listeners = new ArrayList<StateListener>();
    private EffectExecutor executor;

    /** Process-wide instance — the ONE source of truth shared by Service and Receivers. */
    private static final StateStore INSTANCE = new StateStore();
    public static StateStore getInstance() { return INSTANCE; }

    public StateStore() { this.state = BridgeState.initial(); }

    /** The current immutable snapshot — safe to hold and read at any time. */
    public synchronized BridgeState snapshot() { return state; }

    public synchronized void setEffectExecutor(EffectExecutor e) { this.executor = e; }

    public synchronized void addListener(StateListener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    public synchronized void removeListener(StateListener l) {
        if (l != null) listeners.remove(l);
    }

    /**
     * Applies one event, commits the next state, then performs effects and
     * notifications outside the lock. Returns the resulting state so callers
     * can make decisions synchronously (e.g. startAp() success).
     */
    public BridgeState dispatch(BridgeEvent event) {
        Transition transition;
        EffectExecutor currentExecutor;
        synchronized (this) {
            transition = Reducer.apply(state, event);
            state = transition.state();
            currentExecutor = executor;
        }

        List<Effect> effects = transition.effects();
        for (int i = 0; i < effects.size(); i++) {
            if (currentExecutor != null) {
                currentExecutor.execute(effects.get(i), state);
            }
        }

        if (!effects.isEmpty()) {
            notifyListeners(state);
        }
        return state;
    }

    /** Notify a copy so listeners may add/remove themselves safely. */
    private void notifyListeners(BridgeState snapshot) {
        ArrayList<StateListener> copy;
        synchronized (this) {
            copy = new ArrayList<StateListener>(listeners);
        }
        Iterator<StateListener> it = copy.iterator();
        while (it.hasNext()) {
            it.next().onStateChanged(snapshot);
        }
    }

    /** Test/audit helper — never used in production code paths. */
    public synchronized int listenerCount() { return listeners.size(); }
}
