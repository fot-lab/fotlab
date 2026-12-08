package io.github.fotlab.pmca.keymap;

/**
 * Sony ILCE-7 / ILCE-7 a / ILCE-7 II key scan codes as exposed by the PMCA
 * framework. These go into {@link android.view.KeyEvent#getScanCode()} — a
 * separate field from {@link android.view.KeyEvent#getKeyCode()}. Android keyCode
 * values vary between OEMs and even between camera modules, but scan codes are
 * OEM-specific per device and stable across firmware updates.
 *
 * <p><b>SOURCE OF TRUTH:</b> every constant below is copied verbatim from the
 * OpenMemories stub
 * {@code external/OpenMemories-Framework/stubs/src/main/jasmin/com/sony/scalar/sysutil/ScalarInput.j}.
 * PMCADemo reads the same values through {@code ScalarInput}.
 *
 * <p>Do NOT invent, renumber or "simplify" these values. An earlier revision of
 * this file used 1..20-style placeholders, which silently broke every physical
 * key on the camera: {@code KeyEvent.getScanCode()} never produces those
 * numbers. When adding a key, copy the integer from the stub and cite it.
 */
public final class KeyScanCodes {

    private KeyScanCodes() { /* non-instantiable */ }

    // ========================================================================
    // Direction pad (D-pad) — ScalarInput.ISV_KEY_*
    // ========================================================================

    public static final int ISV_KEY_UP    = 103;
    public static final int ISV_KEY_LEFT  = 105;
    public static final int ISV_KEY_RIGHT = 106;
    public static final int ISV_KEY_DOWN  = 108;

    // ========================================================================
    // Confirm / back / menu
    // ========================================================================

    /** Centre "OK" button in the D-pad cluster — confirm the selection. */
    public static final int ISV_KEY_ENTER = 232;
    /** "MENU" button — PMCADemo maps it to onMenu (our BACK). */
    public static final int ISV_KEY_MENU  = 514;
    /**
     * "SK1" — the soft key the camera firmware also reports for the MENU
     * action. PMCADemo treats MENU and SK1 identically (onMenuKeyDown).
     */
    public static final int ISV_KEY_SK1 = 229;
    /** "SK2" — paired with DELETE by PMCADemo (onDeleteKeyDown). */
    public static final int ISV_KEY_SK2 = 513;

    // ========================================================================
    // Body keys
    // ========================================================================

    /** Playback button — in an app context PMCADemo uses it as a plain key. */
    public static final int ISV_KEY_PLAY   = 207;
    /** Trash / delete. */
    public static final int ISV_KEY_DELETE = 595;
    /** Fn button. */
    public static final int ISV_KEY_FN     = 520;
    /** AEL / exposure lock. */
    public static final int ISV_KEY_AEL    = 532;
    /** Movie record start/stop ("STASTOP" in the Sony API). */
    public static final int ISV_KEY_STASTOP = 515;
    /** Custom button 1 (C1). */
    public static final int ISV_KEY_CUSTOM1 = 622;

    // ========================================================================
    // Shutter buttons — half press (S1_1) / full press (S2)
    // ========================================================================

    public static final int ISV_KEY_S1_1 = 516;
    public static final int ISV_KEY_S2   = 518;

    // ========================================================================
    // Dials
    // ========================================================================

    public static final int ISV_KEY_MODE_DIAL    = 572;
    public static final int ISV_DIAL_1_CLOCKWISE  = 525;
    public static final int ISV_DIAL_1_COUNTERCW  = 526;
    public static final int ISV_DIAL_2_CLOCKWISE  = 528;
    public static final int ISV_DIAL_2_COUNTERCW  = 529;
}