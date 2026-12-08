package io.github.fotlab.pmca.keymap;

/**
 * Virtual keys — the middle layer between physical scan codes and UI actions.
 *
 * <p>Why this layer exists: the physical key that drives "menu" is a per-model
 * detail (ILCE-7 sends scan code 514; other bodies may differ, and the product
 * may later move the function to another button). The UI must not care. So the
 * chain is fixed at three steps:
 *
 * <pre>
 *   physical scan code
 *        │  KeymapTable.resolve()        (per-model table)
 *        ▼
 *   KeymapAction  (NAV_LEFT / SELECT / MENU / ...)
 *        │  VirtualKeys.from()           (this class)
 *        ▼
 *   VirtualKey    (FOCUS_LEFT / CONFIRM / MENU / ...)
 *        │  UiKeyRouter.resolve(key, mode, focus)
 *        ▼
 *   UiAction      (START_AP / STOP_AP / EXIT_APP / FOCUS_STA / ...)
 *        │
 *        ▼
 *   MainActivity executes it
 * </pre>
 *
 * <p>Swapping the physical button later = edit {@link SonyIlce7KeymapTable}
 * only. Changing what MENU means in a given screen = edit
 * {@code ui/UiKeyRouter} only. Neither touches the other.
 */
public enum VirtualKey {
    FOCUS_UP,
    FOCUS_DOWN,
    FOCUS_LEFT,
    FOCUS_RIGHT,
    /** Enter / OK — activate the focused control. */
    CONFIRM,
    /** The single "menu" key. On this device it is the only way to leave a mode. */
    MENU;

    /**
     * Translates a resolved {@link KeymapAction} into a virtual key.
     *
     * @return the virtual key, or {@code null} when the action has no UI meaning
     *         (the caller then lets the platform handle the event)
     */
    public static VirtualKey from(KeymapAction action) {
        switch (action) {
            case NAV_UP:    return FOCUS_UP;
            case NAV_DOWN:  return FOCUS_DOWN;
            case NAV_LEFT:  return FOCUS_LEFT;
            case NAV_RIGHT: return FOCUS_RIGHT;
            case SELECT:    return CONFIRM;
            case MENU:      return MENU;
            default:        return null;
        }
    }
}