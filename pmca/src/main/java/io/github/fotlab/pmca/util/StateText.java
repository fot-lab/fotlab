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
        return "WiFi: " + wifiLabel(s.wifi()) + ssid + "  |  IP: " + ip;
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
