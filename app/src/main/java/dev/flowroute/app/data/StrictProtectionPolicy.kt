package dev.flowroute.app.data

object StrictProtectionPolicy {
    const val MAX_RETRY_DELAY_MS = 60_000L

    fun retryDelay(attempt: Int): Long {
        val exponent = attempt.coerceIn(0, 4)
        return (5_000L shl exponent).coerceAtMost(MAX_RETRY_DELAY_MS)
    }

    fun shouldBlock(
        enabled: Boolean,
        tunnelExists: Boolean,
        vlessUnavailable: Boolean,
        qwdttUnavailable: Boolean,
    ): Boolean = enabled && tunnelExists && vlessUnavailable && qwdttUnavailable

    fun shouldRecreateTunnel(
        activeChannelQwdtt: Boolean,
        activeTunnelKey: String,
        nextChannelQwdtt: Boolean,
        nextTunnelKey: String,
    ): Boolean = activeChannelQwdtt != nextChannelQwdtt || activeTunnelKey != nextTunnelKey
}
