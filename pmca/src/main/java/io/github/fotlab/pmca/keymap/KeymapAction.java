package io.github.fotlab.pmca.keymap;

/**
 * Semantic keyboard actions produced by {@link CameraKeyDispatcher}.
 *
 * <p>Deliberately tiny: only keys the current UI actually reacts to are listed.
 * Anything else resolves to {@link #UNKNOWN}, which the Activity passes on to
 * the platform (PMCADemo does the same — its default handlers return false).
 *
 * <p>MENU is its own action. We do NOT copy PMCADemo's "DELETE acts as back"
 * behaviour: delete stays unmapped, menu is the only exit key.
 */
public enum KeymapAction {
    // Navigation
    NAV_UP,
    NAV_DOWN,
    NAV_LEFT,
    NAV_RIGHT,

    /** Enter / Play — confirm / activate the focused control. */
    SELECT,

    /** The MENU key (and its SK1 soft-key alias). Meaning depends on screen state. */
    MENU,

    /** Any key we do not react to — UI passes it to the platform. */
    UNKNOWN
}