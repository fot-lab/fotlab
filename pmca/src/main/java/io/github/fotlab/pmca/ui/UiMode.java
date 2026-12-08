package io.github.fotlab.pmca.ui;

import io.github.fotlab.pmca.state.BridgeState;

/**
 * The two screen states the camera app can be in.
 *
 * <p>Their only difference is what the MENU key means, and what the operation
 * area shows:
 *
 * <pre>
 *   STANDBY  — WiFi is off. Hint: "Press MENU to exit."   Buttons: AP / STA
 *   HOTAP    — Sony Direct group owner is up. Hint: "Press MENU to stop."
 *              Operation area shows SSID + passphrase instead of buttons
 * </pre>
 *
 * <p>Derived from {@link BridgeState.WifiPhase}; it is never stored twice.
 */
public enum UiMode {
    STANDBY,
    HOTAP;

    /** Maps the bridge's WiFi axis onto the screen state. */
    public static UiMode from(BridgeState.WifiPhase phase) {
        return phase == BridgeState.WifiPhase.AP_READY ? HOTAP : STANDBY;
    }

    public boolean isHotAp() { return this == HOTAP; }
}