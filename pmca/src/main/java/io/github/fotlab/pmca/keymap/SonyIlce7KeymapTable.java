package io.github.fotlab.pmca.keymap;

/**
 * Default scan-code → {@link KeymapAction} table for Sony ILCE-7 / ILCE-7 a.
 *
 * <p>Scan codes come from {@link KeyScanCodes} (verbatim from the OpenMemories
 * {@code ScalarInput.j} stub). The mapping mirrors PMCADemo's
 * {@code BaseActivity.onKeyDown} switch, which is the only reference
 * implementation that is known to work on this firmware:
 *
 * <pre>
 *   ISV_KEY_UP/DOWN/LEFT/RIGHT  → NAV_*        (D-pad moves the menu cursor)
 *   ISV_KEY_ENTER               → SELECT       (centre OK = "click" the row)
 *   ISV_KEY_MENU, ISV_KEY_SK1   → BACK         (PMCADemo: onMenuKeyDown)
 *   ISV_KEY_PLAY                → SELECT       (playback doubles as OK)
 *   ISV_KEY_DELETE, ISV_KEY_SK2 → BACK         (PMCADemo: onDeleteKeyUp → onBackPressed)
 *   ISV_KEY_FN                  → TOGGLE_WIFI_MODE
 *   ISV_KEY_CUSTOM1             → TOGGLE_PTP_SERVER
 *   ISV_KEY_STASTOP             → SHOW_LOG
 * </pre>
 *
 * <p>Deliberately NOT mapped: shutter (S1_1/S2) and the dials. In PMCA the app
 * replaces the shooting UI, so half/full press carry no meaning here; mapping
 * them to SELECT would fire menu actions while the user grabs the camera.
 * Dials stay free for a future "scroll the log" binding.
 *
 * <p>Override this in flavor-specific source sets — flavor classes with the
 * same simple name shadow this one via normal Java classpath resolution.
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

            // --- Back / menu --------------------------------------------------
            case KeyScanCodes.ISV_KEY_MENU:  return KeymapAction.BACK;
            case KeyScanCodes.ISV_KEY_SK1:   return KeymapAction.BACK;
            case KeyScanCodes.ISV_KEY_DELETE: return KeymapAction.BACK;
            case KeyScanCodes.ISV_KEY_SK2:   return KeymapAction.BACK;

            // --- Direct shortcuts for the menu rows ---------------------------
            case KeyScanCodes.ISV_KEY_FN:      return KeymapAction.TOGGLE_WIFI_MODE;
            case KeyScanCodes.ISV_KEY_CUSTOM1: return KeymapAction.TOGGLE_PTP_SERVER;
            case KeyScanCodes.ISV_KEY_STASTOP: return KeymapAction.SHOW_LOG;

            // --- Not bound on purpose (see class javadoc) ---------------------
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