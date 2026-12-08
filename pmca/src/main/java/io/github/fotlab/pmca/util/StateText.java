package io.github.fotlab.pmca.util;

import io.github.fotlab.pmca.state.BridgeState;

/**
 * Stateless, pure display helpers. Every method depends ONLY on its
 * arguments — no fields, no Android API, no clock. This is the "functional
 * reuse" layer: UI never recomputes state, it only formats a snapshot.
 */
public final class StateText {

    private StateText() { /* non-instantiable */ }

    public static String dotColor(boolean up) {
        return up ? "#00FF88" : "#888888";
    }

    public static String dotText(String label) {
        return "● " + label;
    }

    public static String wifiLabel(BridgeState.WifiPhase phase) {
        if (phase == BridgeState.WifiPhase.AP_READY) return "AP";
        if (phase == BridgeState.WifiPhase.ENABLE_PENDING
                || phase == BridgeState.WifiPhase.GROUP_PENDING) return "AP…";
        if (phase == BridgeState.WifiPhase.STA_READY
                || phase == BridgeState.WifiPhase.STA_CONNECTING) return "STA";
        if (phase == BridgeState.WifiPhase.FAILED) return "FAILED";
        return "OFF";
    }

    public static String statusLine(BridgeState s) {
        String ssid = s.ssid() == null ? "" : "(" + s.ssid() + ")";
        String ip = s.ip() == null ? "--" : s.ip();
        return "WiFi: " + wifiLabel(s.wifi()) + ssid + "  |  IP: " + ip
                + "  |  PTP: " + ptpLabel(s.ptp())
                + "  |  mDNS: " + mdnsLabel(s.mdns());
    }

    public static String ptpLabel(BridgeState.PtpPhase phase) {
        if (phase == BridgeState.PtpPhase.LISTENING) return "LISTEN";
        if (phase == BridgeState.PtpPhase.STARTING) return "START";
        if (phase == BridgeState.PtpPhase.STOPPING) return "STOP";
        return "OFF";
    }

    public static String mdnsLabel(BridgeState.MdnsPhase phase) {
        if (phase == BridgeState.MdnsPhase.ANNOUNCING) return "ON";
        if (phase == BridgeState.MdnsPhase.STARTING) return "START";
        if (phase == BridgeState.MdnsPhase.STOPPING) return "STOP";
        return "OFF";
    }

    // ========================================================================
    // Menu — the camera has no touch screen and, per PMCA compliance, we do not
    // use android.widget.Button. The "buttons" are rows of a single TextView:
    // the D-pad moves the '>' cursor and ENTER activates the row. That is
    // PMCADemo's ListView + onItemClick interaction, reproduced without any
    // AdapterView / Adapter / LayoutInflater / android.R.layout dependency.
    // ========================================================================

    /** Row indexes — MainActivity and the menu text must agree on these. */
    public static final int ROW_WIFI = 0;
    public static final int ROW_PTP = 1;
    public static final int ROW_MDNS = 2;
    public static final int ROW_CLEAR = 3;
    public static final int ROW_EXIT = 4;
    public static final int ROW_COUNT = 5;

    private static String row(boolean selected, String label, String state) {
        StringBuilder sb = new StringBuilder();
        sb.append(selected ? "> " : "  ");
        sb.append(label);
        for (int i = label.length(); i < 13; i++) sb.append(' ');
        sb.append(state);
        return sb.toString();
    }

    /** Full menu block; {@code selected} is clamped to a valid row. */
    public static String menuText(BridgeState s, int selected) {
        int sel = selected < 0 ? 0 : (selected >= ROW_COUNT ? ROW_COUNT - 1 : selected);
        StringBuilder sb = new StringBuilder();
        sb.append(row(sel == ROW_WIFI, "WiFi AP", wifiOnOff(s.wifi())));
        sb.append('\n');
        sb.append(row(sel == ROW_PTP, "PTP server",
                s.ptp() == BridgeState.PtpPhase.LISTENING ? "LISTEN :15740"
                        : (s.ptp() == BridgeState.PtpPhase.STARTING ? "STARTING" : "OFF")));
        sb.append('\n');
        sb.append(row(sel == ROW_MDNS, "mDNS beacon",
                s.ip() == null ? "needs AP" : mdnsLabel(s.mdns())));
        sb.append('\n');
        sb.append(row(sel == ROW_CLEAR, "Clear log", ""));
        sb.append('\n');
        sb.append(row(sel == ROW_EXIT, "Exit", ""));
        return sb.toString();
    }

    private static String wifiOnOff(BridgeState.WifiPhase phase) {
        if (phase == BridgeState.WifiPhase.AP_READY) return "ON (GO)";
        if (phase == BridgeState.WifiPhase.ENABLE_PENDING
                || phase == BridgeState.WifiPhase.GROUP_PENDING) return "STARTING";
        if (phase == BridgeState.WifiPhase.FAILED) return "FAILED";
        return "OFF";
    }

    public static String ptpButton(boolean up) { return up ? "PTP ON" : "PTP OFF"; }
    public static String apButton(boolean apReady) { return apReady ? "AP ON" : "AP MODE"; }

    /** Keeps the last N lines of a log blob — bounded memory, pure. */
    public static String truncateTail(String text, int maxLines) {
        if (text == null) return "";
        String[] lines = text.split("\n");
        if (lines.length <= maxLines) return text;
        StringBuilder sb = new StringBuilder();
        int from = lines.length - maxLines;
        for (int i = from; i < lines.length; i++) {
            if (i > from) sb.append('\n');
            sb.append(lines[i]);
        }
        return sb.toString();
    }
}
