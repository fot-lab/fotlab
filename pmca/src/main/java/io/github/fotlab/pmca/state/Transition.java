package io.github.fotlab.pmca.state;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Immutable result of one reducer call: the next state plus ordered effects. */
public final class Transition {

    private final BridgeState state;
    private final List<Effect> effects;

    private Transition(BridgeState state, List<Effect> effects) {
        this.state = state;
        this.effects = Collections.unmodifiableList(effects);
    }

    public static Transition unchanged(BridgeState state) {
        return new Transition(state, new ArrayList<Effect>());
    }

    public static Transition to(BridgeState state, Effect... effects) {
        ArrayList<Effect> list = new ArrayList<Effect>();
        if (effects != null) {
            for (int i = 0; i < effects.length; i++) {
                if (effects[i] != null) list.add(effects[i]);
            }
        }
        return new Transition(state, list);
    }

    public BridgeState state() { return state; }
    public List<Effect> effects() { return effects; }
    public boolean hasEffects() { return !effects.isEmpty(); }
}
