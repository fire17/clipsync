package dev.fire17.clipsync.link

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Hard budgets for handshake steps whose FFI calls may ignore cancellation (emulator, relay: a
 * 15 s dial budget overran to 20.5 s). Each step runs DETACHED in [scope]; the caller stops
 * waiting at the budget, never later.
 *
 *  - Generation guard: every attempt gets a token; a result is returned ONLY if its token is
 *    still the newest one at the moment it completes. A late result (of an abandoned attempt)
 *    is handed to `onLate` — the caller closes it — and can never be adopted as the session,
 *    even while a newer attempt is mid-flight.
 *  - Pile-up guard: at most [maxInFlight] detached steps may be running; beyond that the gate
 *    answers [Busy] without starting another FFI call (a dead network can't spawn unbounded calls).
 *
 * Pure kotlinx.coroutines, unit-tested in HandshakeGateTest.
 */
class HandshakeGate(private val maxInFlight: Int = 2) {
    sealed class R<out T> {
        data class Ok<T>(val value: T) : R<T>()
        object Timeout : R<Nothing>()
        object Busy : R<Nothing>()
        object Stale : R<Nothing>()
    }

    private val gen = AtomicLong(0)
    private val running = AtomicInteger(0)

    val inFlight: Int get() = running.get()

    /** Invalidate every attempt still running (e.g. the link was parked). */
    fun invalidate() { gen.incrementAndGet() }

    suspend fun <T : Any> run(scope: CoroutineScope, ms: Long, onLate: (T) -> Unit, step: suspend () -> T): R<T> {
        if (running.get() >= maxInFlight) return R.Busy
        val token = gen.incrementAndGet()
        running.incrementAndGet()
        val d = scope.async {
            try { step() } finally { running.decrementAndGet() }
        }
        val r = withTimeoutOrNull(ms) { runCatching { d.await() } }
        if (r == null) {
            gen.compareAndSet(token, token + 1)          // this attempt is abandoned
            // NOT cancelled on purpose: cancelling makes Kotlin discard a result that still arrives
            // (prompt cancellation), i.e. a late QUIC connection would leak open instead of being
            // closed. The step runs to completion (bounded by maxInFlight) and its result goes to onLate.
            d.invokeOnCompletion { e -> if (e == null) runCatching { onLate(d.getCompleted()) } }
            return R.Timeout
        }
        val v = r.getOrThrow()
        if (gen.get() != token) { runCatching { onLate(v) }; return R.Stale }
        return R.Ok(v)
    }
}
