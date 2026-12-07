package io.github.fotlab.pmca.keymap;

/**
 * Semantic keyboard actions exposed by {@link CameraKeyDispatcher} and
 * consumed by the UI / business logic. The keymap layer (scan codes →
 * actions) is fully decoupled — the rest of the code never references raw
 * scan codes.
 *
 * <p>Add new actions here when the product needs new input semantics.
 * Existing scan-code → action mappings are in {@link KeymapTable}
 * implementations.
 */
public enum KeymapAction {
    // Navigation
    NAV_UP,
    NAV_DOWN,
    NAV_LEFT,
    NAV_RIGHT,
    /** "Enter / Set / OK" — confirm selection, drill into a folder. */
    SELECT,
    /** "Menu / Back" — go up one level, cancel, exit current screen. */
    BACK,

    // Mode switching
    TOGGLE_PTP_SERVER,
    TOGGLE_WIFI_MODE,
    TOGGLE_MDNS,
    SHOW_LOG,

    // Media controls (future)
    PLAY_PAUSE,
    SKIP_NEXT,
    SKIP_PREV,
    DELETE_CURRENT,

    /** Any key we don't have a mapping for — UI can safely ignore. */
    UNKNOWN
}
