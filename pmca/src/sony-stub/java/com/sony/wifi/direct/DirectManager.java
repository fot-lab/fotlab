package com.sony.wifi.direct;

import java.util.List;

/**
 * Stub only — the real class lives in /system/framework/wifi-direct.jar on Sony PMCA cameras.
 * We obtain instances via {@code context.getSystemService(WIFI_DIRECT_SERVICE)},
 * matching PMCADemo's BaseActivity pattern exactly.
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
