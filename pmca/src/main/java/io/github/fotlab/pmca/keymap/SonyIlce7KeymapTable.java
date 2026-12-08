package io.github.fotlab.pmca.keymap;

/**
 * Default scan-code → {@link KeymapAction} table for Sony ILCE-7 / ILCE-7 a.
 *
 * <p>Scan codes come from {@link KeyScanCodes}, copied verbatim from the
 * OpenMemories {@code ScalarInput.j} stub (the same values PMCADemo switches
 * on). KeyEvent.getScanCode() returns those small integers directly.
 *
 * <pre>
 *   UP / DOWN / LEFT / RIGHT    → NAV_*   (D-pad focus movement)
 *   ENTER / PLAY                → SELECT  (confirm)
 *   MENU / SK1                  → MENU    (SK1 is the menu soft-key alias)
 *   DELETE / SK2 / FN / C1 / ...→ UNKNOWN (deliberately unbound)
 * </pre>
 *
 * <p>This table is the single place to change when the physical key layout
 * differs between camera bodies. The UI never sees scan codes.
 */
public class SonyIlce7KeymapTable implements KeymapTable {

    public KeymapAction resolve(int scanCode) {
        switch (scanCode) {
            // --- D-pad navigation -------------------------------------------
            case KeyScanCodes.ISV_KEY_UP:    return KeymapAction.NAV_UP;
            case KeyScanCodes.ISV_KEY_DOWN:  return KeymapAction.NAV_DOWN;
            case KeyScanCodes.ISV_KEY_LEFT:  return KeymapAction.NAV_LEFT;
            case KeyScanCodes.ISV_KEY_RIGHT: return KeymapAction.NAV_RIGHT;

            // --- Confirm -----------------------------------------------------
            case KeyScanCodes.ISV_KEY_ENTER: return KeymapAction.SELECT;
            case KeyScanCodes.ISV_KEY_PLAY:  return KeymapAction.SELECT;

            // --- The one and only "menu" key ---------------------------------
            // SK1 is the soft-key alias of MENU in PMCADemo; treat it the same.
            case KeyScanCodes.ISV_KEY_MENU: return KeymapAction.MENU;
            case KeyScanCodes.ISV_KEY_SK1:  return KeymapAction.MENU;

            // --- Explicitly NOT mapped ---------------------------------------
            // DELETE / SK2: PMCADemo makes delete behave as "back". We do not
            // copy that — MENU is the only exit key, and a stray delete press
            // must never tear down the bridge.
            // FN / C1 / MOVIE / shutter / AEL / dials: no meaning in this screen;
            // leaving them unmapped keeps the event with the platform.
            case KeyScanCodes.ISV_KEY_DELETE:
            case KeyScanCodes.ISV_KEY_SK2:
            case KeyScanCodes.ISV_KEY_FN:
            case KeyScanCodes.ISV_KEY_CUSTOM1:
            case KeyScanCodes.ISV_KEY_STASTOP:
            case KeyScanCodes.ISV_KEY_S1_1:
            case KeyScanCodes.ISV_KEY_S2:
            case KeyScanCodes.ISV_KEY_AEL:
            case KeyScanCodes.ISV_KEY_MODE_DIAL:
            case KeyScanCodes.ISV_DIAL_1_CLOCKWISE:
            case KeyScanCodes.ISV_DIAL_1_COUNTERCW:
            case KeyScanCodes.ISV_DIAL_2_CLOCKWISE:
            case KeyScanCodes.ISV_DIAL_2_COUNTERCW:
            default: return KeymapAction.UNKNOWN;
        }
    }
}