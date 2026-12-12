package dev.fire17.clipsync.proto

/** Reconnect ladder (protocol §3): 1,2,4,8 s capped at 15 s; 60 s after 10 failures, 5 min after
 *  30 — but never over 15 s while the screen is on (he is holding the phone). */
object Backoff {
    const val MIN_MS = 1_000L
    const val MAX_MS = 15_000L
    const val SLOW_AFTER = 10
    const val SLOW_MAX_MS = 60_000L
    const val IDLE_AFTER = 30
    const val IDLE_MAX_MS = 300_000L

    fun forAttempt(attempts: Int, screenOn: Boolean): Long {
        val slow = when {
            attempts >= IDLE_AFTER -> IDLE_MAX_MS
            attempts >= SLOW_AFTER -> SLOW_MAX_MS
            else -> (MIN_MS shl (attempts - 1).coerceIn(0, 20)).coerceAtMost(MAX_MS)
        }
        return if (screenOn) slow.coerceAtMost(MAX_MS) else slow
    }
}
