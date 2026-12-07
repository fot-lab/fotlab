package io.github.fotlab.pmca.iptp;

import android.app.Activity;
import android.os.Bundle;
import android.view.KeyEvent;

/**
 * Entry point for the PMCA bridge app.
 *
 * This file is intentionally minimal — it is a placeholder until the full
 * PTP/IP server + WiFi management implementation lands. See
 * pmca/agents/design/architecture.md for the full architecture.
 *
 * Android 2.3.7 (API 10) constraints:
 *   - Extends android.app.Activity (not AppCompatActivity / ComponentActivity)
 *   - Uses traditional View system (no Compose)
 *   - All third-party libs must support Java 6 bytecode
 */
public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // TODO: wire up the UI once View layouts exist.
        // setContentView(R.layout.activity_home);
    }

    /**
     * Physical key dispatch — Sony PMCA devices expose camera buttons as
     * Android key events with Sony-specific scan codes. The full mapping
     * lives in pmca/agents/design/keymap.md. For now we just log them.
     */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        int scanCode = event.getScanCode();
        // TODO: dispatch through CameraKeyDispatcher once the keymap layer exists.
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        return super.onKeyUp(keyCode, event);
    }
}
