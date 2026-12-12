package dev.fire17.clipsync.link

import java.util.concurrent.atomic.AtomicReference

/**
 * One pending pong per session. The read loop never blocks on a write: it [offer]s the ping's t and,
 * only if no pong was already pending, launches a sender that [take]s the newest t under the write
 * mutex. Pings that arrive while a big frame is going out coalesce into ONE pong (the Mac counts any
 * frame; t is only for RTT). Pure JVM.
 */
class PongSlot {
    private object None
    private val pending = AtomicReference<Any>(None)

    /** Record a pong to send. True = no sender is pending for it yet, so the caller must launch one. */
    fun offer(t: Any?): Boolean = pending.getAndSet(t ?: 0) === None

    /** The newest pending t, clearing the slot; null if nothing is pending. */
    fun take(): Any? = pending.getAndSet(None).takeIf { it !== None }
}
