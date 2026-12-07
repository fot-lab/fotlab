package io.github.fotlab.pmca.keymap;

/**
 * Mapping from a device's key scan code to a {@link KeymapAction}.
 *
 * <p>Each camera model gets its own implementation (one class per flavor).
 * The interface is intentionally small — {@link #resolve(int)} returns
 * the semantic action or {@link KeymapAction#UNKNOWN} if the scan code
 * doesn't map to anything.
 *
 * <p>Why interface? So flavors can replace the default
 * {@link SonyIlce7KeymapTable} via their source set — no runtime reflection
 * needed, no factory class hierarchy.
 */
public interface KeymapTable {

    /**
     * Resolves a raw scan code to a semantic action.
     *
     * @param scanCode {@link android.view.KeyEvent#getScanCode()} value
     * @return semantic action, or {@link KeymapAction#UNKNOWN} if unmapped
     */
    KeymapAction resolve(int scanCode);
}
