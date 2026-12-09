package io.github.fotlab.fotlab.feature.camera

/**
 * The camera module's user-tunable values, and the single source of their defaults.
 *
 * Both knobs live here rather than as literals at their use sites, so the drawer, the
 * discovery code and the keepalive loop cannot drift apart on "what is the default".
 *
 * The defaults are the values a fresh install runs with: a 10 s mDNS window and a 20 s
 * keepalive probe. Nothing is stored until the user changes a value, so an install that
 * has never touched the drawer behaves exactly like one whose stored value equals the
 * default.
 */
data class CameraSettings(
    /** How long the mDNS probe waits for network cameras to answer, in seconds. */
    val mdnsTimeoutSeconds: Int = DEFAULT_MDNS_TIMEOUT_SECONDS,
    /** How often a connected network camera is probed to keep the link alive, in seconds. */
    val keepaliveIntervalSeconds: Int = DEFAULT_KEEPALIVE_INTERVAL_SECONDS,
    /**
     * When true, every PTP operation uses only standard ISO/PIMA 15740 opcodes and never
     * falls back to vendor-specific extensions even if the profile carries them.
     *
     * When false, the profile's vendor extensions (Sony 0x92xx, Canon 0x91xx, etc.) are
     * allowed — the current behavior. Some cameras are known to answer vendor commands
     * with a network-tearing response, so the safer default is standard-only.
     */
    val ptpStdOnly: Boolean = DEFAULT_PTP_STD_ONLY,
    /**
     * How many times an IP link is retried with exponential backoff before giving up.
     * Reserved for future user-facing configuration; currently read here so the
     * reconnect loop and the UI share the same value.
     */
    val maxReconnectAttempts: Int = DEFAULT_MAX_RECONNECT_ATTEMPTS,
    /**
     * The first backoff delay between reconnect attempts, in milliseconds.
     * Each failed attempt doubles it. Reserved for future user-facing configuration.
     */
    val reconnectBaseDelayMs: Long = DEFAULT_RECONNECT_BASE_DELAY_MS,
) {
    companion object {
        const val DEFAULT_MDNS_TIMEOUT_SECONDS: Int = 10
        const val DEFAULT_KEEPALIVE_INTERVAL_SECONDS: Int = 20
        const val DEFAULT_PTP_STD_ONLY: Boolean = true
        const val DEFAULT_MAX_RECONNECT_ATTEMPTS: Int = 5
        const val DEFAULT_RECONNECT_BASE_DELAY_MS: Long = 1_000L

        const val MIN_MDNS_TIMEOUT_SECONDS: Int = 1
        const val MAX_MDNS_TIMEOUT_SECONDS: Int = 60

        const val MIN_KEEPALIVE_INTERVAL_SECONDS: Int = 5
        const val MAX_KEEPALIVE_INTERVAL_SECONDS: Int = 600

        const val MIN_MAX_RECONNECT_ATTEMPTS: Int = 1
        const val MAX_MAX_RECONNECT_ATTEMPTS: Int = 10

        /** Clamp a user-supplied mDNS timeout into the supported range. */
        fun clampMdnsTimeout(seconds: Int): Int =
            seconds.coerceIn(MIN_MDNS_TIMEOUT_SECONDS, MAX_MDNS_TIMEOUT_SECONDS)

        /** Clamp a user-supplied keepalive interval into the supported range. */
        fun clampKeepaliveInterval(seconds: Int): Int =
            seconds.coerceIn(MIN_KEEPALIVE_INTERVAL_SECONDS, MAX_KEEPALIVE_INTERVAL_SECONDS)

        /** Clamp a user-supplied max-reconnect-attempts value into the supported range. */
        fun clampMaxReconnectAttempts(value: Int): Int =
            value.coerceIn(MIN_MAX_RECONNECT_ATTEMPTS, MAX_MAX_RECONNECT_ATTEMPTS)
    }
}
