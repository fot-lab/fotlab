package com.sony.wifi.direct;

import java.util.List;

/**
 * Stub only — the real class is provided by the camera's own Android framework at
 * runtime; believed to live in /system/framework/wifi-direct.jar
 * (❔ UNVERIFIED: path inferred, not confirmed against firmware).
 * We obtain instances via {@code context.getSystemService(WIFI_DIRECT_SERVICE)},
 * matching PMCADemo's BaseActivity pattern exactly.
 *
 * <p><b>Deliberate deviations from upstream, and why.</b>
 * <ul>
 *   <li><b>Constructor.</b> Upstream declares
 *       {@code DirectManager(android.net.wifi.IWifiManager, android.os.Handler)}
 *       (📄 {@code DirectManager.j}). {@code IWifiManager} is {@code @hide} and is not part of
 *       the public {@code android.jar}, so this module (compileSdk 25, public SDK only) cannot
 *       reference that signature. The instance is therefore never constructed here — it comes
 *       from {@code getSystemService("wifi-direct")} — and the no-arg constructor below exists
 *       only to keep the type instantiable in the stub; it is <b>not</b> an upstream member.</li>
 *   <li><b>Subset of members.</b> Only the constants and calls PMCA actually uses are declared.
 *       Upstream additionally carries ~35 broadcast/extra/state constants and ~30 methods
 *       ({@code find/listen/connect/invite/cancel/getDeviceList/getCurrentConfiguration/
 *       getDirectState*Str/getMyDevice/getStationList/removeNetwork/setDeviceName/
 *       setModelName/setSsidPostfix/setUuid/saveConfiguration/startWpsPbc/startWpsPin/
 *       createWpsPin/isValidWpsPin/...}); see {@code pmca/agents/struct/OPENMEMORIES-API-WIFI.md}.
 *       Those are omitted rather than miscopied — add them from the {@code .j} when a caller
 *       needs them. The {@code DirectConfiguration} stub, by contrast, is kept at full upstream
 *       parity because it crosses a {@code Parcelable} boundary.</li>
 * </ul>
 */
public class DirectManager {

    public static final String WIFI_DIRECT_SERVICE = "wifi-direct";

    // Broadcast action constants — same names as PMCADemo references
    public static final String DIRECT_STATE_CHANGED_ACTION   = "com.sony.wifi.direct.DIRECT_STATE_CHANGED_ACTION";
    public static final String GROUP_CREATE_SUCCESS_ACTION   = "com.sony.wifi.direct.GROUP_CREATE_SUCCESS_ACTION";
    public static final String GROUP_CREATE_FAILURE_ACTION   = "com.sony.wifi.direct.GROUP_CREATE_FAILURE_ACTION";
    public static final String STA_CONNECTED_ACTION          = "com.sony.wifi.direct.STA_CONNECTED_ACTION";
    public static final String STA_DISCONNECTED_ACTION       = "com.sony.wifi.direct.STA_DISCONNECTED_ACTION";

    public static final String EXTRA_DIRECT_STATE = "direct_state";
    public static final String EXTRA_DIRECT_CONFIG = "direct_config";
    public static final String EXTRA_STA_ADDR = "sta_addr";

    // Direct state ints
    public static final int DIRECT_STATE_DISABLING = 0;
    public static final int DIRECT_STATE_DISABLED  = 1;
    public static final int DIRECT_STATE_ENABLING  = 3;
    public static final int DIRECT_STATE_ENABLED   = 4;
    public static final int DIRECT_STATE_UNKNOWN   = -1;

    // Instance methods — stubs
    public DirectManager() { /* real one is constructed by system service */ }
    public boolean setDirectEnabled(boolean enabled) { return true; }
    @SuppressWarnings("unchecked")
    public List<DirectConfiguration> getConfigurations() { return null; }
    public boolean startGo(int networkId) { return true; }
    public boolean removeGroup() { return true; }
    public boolean isDirectEnabled() { return false; }
}
