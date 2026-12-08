package io.github.fotlab.pmca.ui;

/**
 * What the UI should do in response to one virtual key press.
 *
 * <p>Produced ONLY by {@link UiKeyRouter} and executed ONLY by MainActivity.
 * Keeping the decision here (pure, no Android types) means the MENU behaviour
 * per state is readable in one place and unit-testable without a device.
 */
public enum UiAction {
    /** Nothing to do in this state (key swallowed). */
    NONE,
    /** Standby MENU: leave the app entirely. */
    EXIT_APP,
    /** Hot-AP MENU: drop the Direct group and fall back to standby. */
    STOP_AP,
    /** Standby CONFIRM on the AP button: bring the Direct group up. */
    START_AP,
    /** Move focus to the AP button. */
    FOCUS_AP,
    /** Move focus to the STA button. */
    FOCUS_STA
}