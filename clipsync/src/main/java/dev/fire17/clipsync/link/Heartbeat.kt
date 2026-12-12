package dev.fire17.clipsync.link

/**
 * Heartbeat + watchdog timing (notes/ccvoice-protocol.md §3). Pure JVM so the invariants are unit-tested.
 *
 * The Mac pings every 15 s and drops a link after 45 s without a COMPLETE inbound frame (any frame
 * counts). We answer every Mac ping at once (Link.queuePong) and also ping on our own, ≤ 25 s apart in
 * every state (screen off included — this used to be 60 s), so the Mac sees ≥ 1 frame from us per
 * ~15-25 s even if one direction is momentarily quiet.
 */
object Heartbeat {
    const val MAC_PING_MS = 15_000L
    const val MAC_WATCHDOG_MS = 45_000L

    const val PING_MS = 15_000L          // screen on
    const val PING_IDLE_MS = 20_000L     // screen off / Doze (was 60 s)
    const val MAX_PING_GAP_MS = 25_000L  // hard ceiling, any state

    const val NO_FRAME_MS = 45_000L      // our own watchdog
    const val TICK_MS = 3_000L
    const val TICK_IDLE_MS = 5_000L      // was 12 s; ping spacing ≤ PING_IDLE_MS + TICK_IDLE_MS
    /** A supervisor tick later than its period by more than this = the process was frozen. */
    const val FREEZE_SLACK_MS = 10_000L

    fun pingEvery(screenOn: Boolean): Long = if (screenOn) PING_MS else PING_IDLE_MS
    fun tick(screenOn: Boolean): Long = if (screenOn) TICK_MS else TICK_IDLE_MS
    fun pingDue(now: Long, lastPingAt: Long, screenOn: Boolean): Boolean = now - lastPingAt >= pingEvery(screenOn)

    /** The wait that just ended overran its period by > [FREEZE_SLACK_MS]: the process was frozen. */
    fun thawed(waitStart: Long, now: Long, tickMs: Long): Boolean =
        waitStart > 0L && now - waitStart > tickMs + FREEZE_SLACK_MS

    /**
     * Our watchdog verdict. Drop only when the link has been silent > [NO_FRAME_MS] and we are not in the
     * middle of our own (credited) write. [graceThaw] = this is the first tick after a CPU/process freeze
     * (and the previous tick was not one): frames may already sit in the receive buffer unread, so we
     * ping (the probe) and decide on the next tick instead of killing a healthy link. Never skips twice.
     */
    fun shouldDrop(now: Long, lastFrameAt: Long, writeSince: Long, graceThaw: Boolean): Boolean {
        if (lastFrameAt <= 0L) return false
        if (now - lastFrameAt <= NO_FRAME_MS) return false
        if (writeSince != 0L && now - writeSince < NO_FRAME_MS) return false
        return !graceThaw
    }
}
