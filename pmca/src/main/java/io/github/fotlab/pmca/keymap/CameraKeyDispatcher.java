package io.github.fotlab.pmca.keymap;

import android.view.KeyEvent;

/**
 * Converts raw Android KeyEvents (with Sony PMCA scan codes) into
 * {@link KeymapAction} instances and dispatches them to registered
 * listeners.
 *
 * <p>Usage: attach this to an Activity in {@code onKeyDown} /
 * {@code onKeyUp}, and register one or more {@link KeyActionListener}.
 * Multiple listeners are called in order; if any returns {@code true} the
 * dispatcher stops and reports the event as consumed (so callers should
 * return {@code true} from their Activity's onKey handlers — see example
 * in {@code MainActivity}).
 *
 * <p>Thread safety: all dispatch happens on whatever thread calls
 * {@link #dispatchKeyDown} / {@link #dispatchKeyUp}. MainActivity will call
 * these from the main thread.
 */
public class CameraKeyDispatcher {

    private final KeymapTable table;
    private final java.util.ArrayList<KeyActionListener> listeners =
            new java.util.ArrayList<KeyActionListener>();

    public CameraKeyDispatcher(KeymapTable table) {
        this.table = table;
    }

    /** Convenience — uses {@link SonyIlce7KeymapTable} as default. */
    public CameraKeyDispatcher() {
        this(new SonyIlce7KeymapTable());
    }

    public void addListener(KeyActionListener l) {
        listeners.add(l);
    }

    public boolean dispatchKeyDown(KeyEvent event) {
        int scanCode = event.getScanCode();
        KeymapAction action = table.resolve(scanCode);
        if (action == KeymapAction.UNKNOWN) return false;
        for (KeyActionListener l : listeners) {
            if (l.onAction(action)) return true;
        }
        return false;
    }

    /** onKeyUp is optional — dispatch returns false if no listener handled. */
    public boolean dispatchKeyUp(KeyEvent event) {
        return false;
    }

    /**
     * True when this key is claimed by the keymap. Used by the Activity to
     * swallow the matching ACTION_UP (and auto-repeat) so the same physical
     * press cannot also reach the view tree.
     */
    public boolean isMapped(KeyEvent event) {
        return table.resolve(event.getScanCode()) != KeymapAction.UNKNOWN;
    }

    // ========================================================================

    public interface KeyActionListener {
        /**
         * Called once per key event with the resolved semantic action.
         *
         * @return true if this listener consumed the event (prevents further dispatch),
         *         false otherwise
         */
        boolean onAction(KeymapAction action);
    }
}
