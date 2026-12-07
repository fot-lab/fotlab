package io.github.fotlab.pmca.lifecycle;

/**
 * Explicit resource contract. Every socket, thread, receiver group, log
 * writer or foreground notification is wrapped in one of these.
 *
 * <p>Both methods MUST be idempotent so LifecycleScope can call them safely.
 */
public interface Resource {
    void acquire();
    void release();
    boolean isAcquired();
}
