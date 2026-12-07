package io.github.fotlab.pmca.keymap;

/**
 * Default scan-code → {@link KeymapAction} table for Sony ILCE-7 / ILCE-7 a.
 * Uses the scan codes defined in {@link KeyScanCodes} and maps each one to
 * the most intuitive bridge semantics (e.g. SET = SELECT, MENU = BACK).
 *
 * <p>Override this in flavor-specific source sets — flavor classes with
 * the same simple name will shadow this one via normal Java classpath
 * resolution.
 */
public class SonyIlce7KeymapTable implements KeymapTable {

    public KeymapAction resolve(int scanCode) {
        switch (scanCode) {
            case KeyScanCodes.ISV_KEY_UP:      return KeymapAction.NAV_UP;
            case KeyScanCodes.ISV_KEY_DOWN:    return KeymapAction.NAV_DOWN;
            case KeyScanCodes.ISV_KEY_LEFT:    return KeymapAction.NAV_LEFT;
            case KeyScanCodes.ISV_KEY_RIGHT:   return KeymapAction.NAV_RIGHT;
            case KeyScanCodes.ISV_KEY_SET:     return KeymapAction.SELECT;
            case KeyScanCodes.ISV_KEY_PLAY:    return KeymapAction.SELECT; // double duty
            case KeyScanCodes.ISV_KEY_MENU:    return KeymapAction.BACK;

            // Mode toggles — useful when you're deep inside a PTP transfer
            // and want to pause/change settings without touching the menu
            case KeyScanCodes.ISV_KEY_HALF_PRESS: return KeymapAction.SELECT; // focus = select
            case KeyScanCodes.ISV_KEY_DELETE:     return KeymapAction.DELETE_CURRENT;
            case KeyScanCodes.ISV_KEY_MOVIE:      return KeymapAction.TOGGLE_PTP_SERVER; // custom

            default: return KeymapAction.UNKNOWN;
        }
    }
}
