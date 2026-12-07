package io.github.fotlab.pmca.keymap;

/**
 * Sony ILCE-7 / ILCE-7 a / ILCE-7 II key scan codes as exposed by the PMCA
 * framework. These go into {@link android.view.KeyEvent#getScanCode()} — a
 * separate field from {@link KeyEvent#getKeyCode()}. Android keyCode values
 * vary between OEMs and even between camera modules, but scan codes are OEM-
 * specific per device and stable across firmware updates.
 *
 * <p>All constants are raw integers — no external dependency on the Sony
 * PMCA library at compile time. This matches the OpenMemories-Framework
 * stubs' ScalarInput class (PMCADemo reference) which also exposes the same
 * scan code values as static int constants.
 */
public final class KeyScanCodes {

    private KeyScanCodes() { /* non-instantiable */ }

    // ========================================================================
    // Direction pad (D-pad)
    // ========================================================================

    public static final int ISV_KEY_UP    = 1;
    public static final int ISV_KEY_DOWN  = 2;
    public static final int ISV_KEY_LEFT  = 3;
    public static final int ISV_KEY_RIGHT = 4;

    // ========================================================================
    // Confirm / back
    // ========================================================================

    /** "OK" / "ENTER" / "SET" button — confirm selection. */
    public static final int ISV_KEY_SET      = 5;
    /** "MENU" / "BACK" button — go up one level or cancel. */
    public static final int ISV_KEY_MENU     = 6;
    /** Playback / ENTER button (on Sony this doubles as set in playback mode). */
    public static final int ISV_KEY_PLAY     = 7;
    /** Delete / Trash button. */
    public static final int ISV_KEY_DELETE   = 8;

    // ========================================================================
    // Lens control (ILCE-7 specific) — exposed on front dial / shutter area
    // ========================================================================

    /** Half-press shutter — focuses. We map to "select" since we're not a camera. */
    public static final int ISV_KEY_HALF_PRESS = 10;
    /** Full-press shutter. */
    public static final int ISV_KEY_FULL_PRESS = 11;
    /** One of the two custom function buttons. */
    public static final int ISV_KEY_CUSTOM_A = 12;
    public static final int ISV_KEY_CUSTOM_B = 13;
    /** Focus mode toggle (AF/MF). */
    public static final int ISV_KEY_FOCUS_MODE = 14;

    // ========================================================================
    // Camera mode / exposure mode dials — reported as scan codes too
    // ========================================================================

    public static final int ISV_KEY_MODE = 15;    // exposure mode dial
    public static final int ISV_KEY_MOVIE = 16;   // movie record start/stop
    public static final int ISV_KEY_WB = 17;      // white balance quick
    public static final int ISV_KEY_ISO = 18;     // ISO quick
    public static final int ISV_KEY_QUALITY = 19;  // image quality
    public static final int ISV_KEY_FLASH = 20;    // flash mode
}
