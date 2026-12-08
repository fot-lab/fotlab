package io.github.fotlab.pmca.util;

import io.github.fotlab.pmca.state.BridgeState;

/**
 * Stateless, pure display helpers. Every method depends ONLY on its
 * arguments — no fields, no Android API, no clock. The UI never recomputes
 * state, it only formats a snapshot.
 */
public final class StateText {

    private StateText() { /* non-instantiable */ }

    public static String wifiLabel(BridgeState.WifiPhase phase) {
        if (phase == BridgeState.WifiPhase.AP_READY) return "AP";
        if (phase == BridgeState.WifiPhase.ENABLE_PENDING
                || phase == BridgeState.WifiPhase.GROUP_PENDING) return "AP…";
        if (phase == BridgeState.WifiPhase.STA_READY
                || phase == BridgeState.WifiPhase.STA_CONNECTING) return "STA";
        if (phase == BridgeState.WifiPhase.FAILED) return "FAILED";
        return "OFF";
    }

    /**
     * One-line status shown in the status bar, AFTER the fixed MENU hint.
     * Kept short on purpose: the ILCE-7 LCD is ~3" and the line must not wrap.
     */
    public static String statusSummary(BridgeState s) {
        String ssid = s.ssid() == null ? "" : "(" + s.ssid() + ")";
        String ip = s.ip() == null ? "--" : s.ip();
        return "● WiFi: " + wifiLabel(s.wifi()) + ssid
                + "  |  IP: " + ip
                + "  |  PTP: " + ptpLabel(s.ptp());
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
        if (phase == BridgeState.MdnsPhase.FAILED) return "FAIL";
        return "OFF";
    }

    /** Bounded log tail — keeps the last {@code maxLines} lines, pure. */
    public static String truncateTail(String text, int maxLines) {
        if (text == null || text.length() == 0) return "";
        String[] lines = text.split("\n");
        // A buffer that ends with '\n' splits into a trailing empty element; that
        // is not a line, and keeping it would silently waste one row of the pane.
        int end = lines.length;
        while (end > 0 && lines[end - 1].length() == 0) end--;
        if (end <= maxLines) {
            StringBuilder all = new StringBuilder();
            for (int i = 0; i < end; i++) {
                if (i > 0) all.append('\n');
                all.append(lines[i]);
            }
            return all.toString();
        }
        StringBuilder sb = new StringBuilder();
        int from = end - maxLines;
        for (int i = from; i < end; i++) {
            if (i > from) sb.append('\n');
            sb.append(lines[i]);
        }
        return sb.toString();
    }
}