package dev.fire17.clipsync.link

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The control-stream writer of a LANES session (PROTOCOL-lanes.md §2, §6): ONE coroutine owns
 * every write on the control stream; everyone else only enqueues.
 *
 *  - [offer] never suspends. The read loop answers a ping with `offer(pong, urgent = true)` and
 *    goes straight back to reading, so the read loop can never be parked behind a write (the
 *    0.1.2 risk area, and v2's root cause R3 on the Mac).
 *  - urgent frames (pong, ack, prog, our ping) always go before queued bulk frames (text).
 *  - [send] is for callers that need the outcome (a text clip advances the dedup hash only on a
 *    successful write).
 *
 * Pure kotlinx.coroutines, no android/iroh, so the unit tests drive the exact code that ships.
 */
class CtlQueue {
    class Out(val bytes: ByteArray, val done: CompletableDeferred<Boolean>?)

    private val urgent = Channel<Out>(Channel.UNLIMITED)
    private val bulk = Channel<Out>(Channel.UNLIMITED)

    /** Enqueue without ever suspending. False only once the queue is closed (session gone). */
    fun offer(bytes: ByteArray, urgent: Boolean): Boolean =
        (if (urgent) this.urgent else bulk).trySend(Out(bytes, null)).isSuccess

    /** Enqueue and wait for the write's outcome (bounded). */
    suspend fun send(bytes: ByteArray, timeoutMs: Long): Boolean {
        val d = CompletableDeferred<Boolean>()
        if (!bulk.trySend(Out(bytes, d)).isSuccess) return false
        return withTimeoutOrNull(timeoutMs) { d.await() } ?: false
    }

    private suspend fun next(): Out {
        urgent.tryReceive().getOrNull()?.let { return it }
        return select {
            urgent.onReceive { it }   // select is biased to the first clause when both are ready
            bulk.onReceive { it }
        }
    }

    /**
     * The single writer. Runs until cancelled or until [write] throws (the transport is gone);
     * either way every frame still waiting is completed with false.
     */
    suspend fun run(write: suspend (ByteArray) -> Unit) {
        try {
            while (true) {
                val o = next()
                try {
                    write(o.bytes)
                    o.done?.complete(true)
                } catch (t: Throwable) {
                    o.done?.complete(false)
                    throw t
                }
            }
        } finally {
            close()
        }
    }

    /** Close and fail everything still queued. Idempotent. */
    fun close() {
        urgent.close(); bulk.close()
        while (true) { val o = urgent.tryReceive().getOrNull() ?: break; o.done?.complete(false) }
        while (true) { val o = bulk.tryReceive().getOrNull() ?: break; o.done?.complete(false) }
    }

    companion object {
        fun isCancel(t: Throwable) = t is CancellationException
    }
}
