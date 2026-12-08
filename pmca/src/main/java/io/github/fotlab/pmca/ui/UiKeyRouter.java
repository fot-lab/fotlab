package io.github.fotlab.pmca.ui;

import io.github.fotlab.pmca.keymap.VirtualKey;

/**
 * State-dependent key routing. Pure function of (key, mode, focus).
 *
 * <p>This is the layer the product asked for: the MENU key is first mapped to
 * a virtual key ({@link VirtualKey#MENU}), and only here does it acquire a
 * meaning that depends on the current {@link UiMode}:
 *
 * <pre>
 *   STANDBY + MENU   → EXIT_APP      (status hint: "Press MENU to exit.")
 *   HOTAP   + MENU   → STOP_AP       (status hint: "Press MENU to stop.")
 * </pre>
 *
 * <p>Focus movement is restricted to the two buttons of the standby pane; in
 * hot-AP mode the operation area is a read-only info pane, so every key except
 * MENU is inert. No other widget on screen is focusable.
 */
public final class UiKeyRouter {

    /** Focus index of the AP button inside the standby pane. */
    public static final int FOCUS_AP = 0;
    /** Focus index of the STA button inside the standby pane. */
    public static final int FOCUS_STA = 1;
    public static final int FOCUS_COUNT = 2;

    private UiKeyRouter() { /* non-instantiable */ }

    /**
     * @param key    virtual key resolved from the physical scan code
     * @param mode   current screen state
     * @param focus  which button is focused right now (see {@link #FOCUS_AP})
     */
    public static UiAction resolve(VirtualKey key, UiMode mode, int focus) {
        if (key == null) return UiAction.NONE;

        switch (key) {
            case MENU:
                return mode.isHotAp() ? UiAction.STOP_AP : UiAction.EXIT_APP;

            case FOCUS_LEFT:
            case FOCUS_UP:
                return mode.isHotAp() ? UiAction.NONE : UiAction.FOCUS_AP;

            case FOCUS_RIGHT:
            case FOCUS_DOWN:
                return mode.isHotAp() ? UiAction.NONE : UiAction.FOCUS_STA;

            case CONFIRM:
                if (mode.isHotAp()) return UiAction.NONE;
                return clampFocus(focus) == FOCUS_AP ? UiAction.START_AP : UiAction.NONE;

            default:
                return UiAction.NONE;
        }
    }

    private static int clampFocus(int focus) {
        return focus < 0 ? 0 : (focus >= FOCUS_COUNT ? FOCUS_COUNT - 1 : focus);
    }
}