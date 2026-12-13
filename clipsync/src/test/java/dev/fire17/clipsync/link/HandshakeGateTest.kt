package dev.fire17.clipsync.link

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** The emulator overran a 15 s dial budget to 20.5 s: the FFI ignored cancellation. These pin the guards. */
class HandshakeGateTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** A step that ignores cancellation (like the FFI connect) and completes when [release] fires. */
    private fun stubborn(release: CompletableDeferred<Unit>, value: String): suspend () -> String =
        { withContext(NonCancellable) { release.await() }; value }

    @Test fun budgetHoldsEvenIfTheStepIgnoresCancellation(): Unit = runBlocking {
        val g = HandshakeGate()
        val release = CompletableDeferred<Unit>()
        val t0 = System.currentTimeMillis()
        val r = g.run(scope, 200, onLate = { _: String -> }, step = stubborn(release, "late"))
        assertEquals(HandshakeGate.R.Timeout, r)
        assertTrue("returned at the budget, not when the step finished", System.currentTimeMillis() - t0 < 1_500)
        release.complete(Unit)
    }

    @Test fun lateResultIsClosedAndNeverAdoptedEvenWhileANewerAttemptRuns(): Unit = runBlocking {
        val g = HandshakeGate()
        val late = Collections.synchronizedList(mutableListOf<String>())
        val r1 = CompletableDeferred<Unit>()
        assertEquals(HandshakeGate.R.Timeout, g.run(scope, 100, onLate = { v: String -> late += v }, step = stubborn(r1, "conn-1")))
        // attempt 2 is mid-flight when attempt 1's connection finally arrives
        val r2 = CompletableDeferred<Unit>()
        val second = scope.async2 { g.run(scope, 5_000, onLate = { v: String -> late += v }, step = stubborn(r2, "conn-2")) }
        r1.complete(Unit)
        withTimeout(2_000) { while (late.isEmpty()) delay(10) }
        assertEquals(listOf("conn-1"), late)       // closed by the caller's onLate
        r2.complete(Unit)
        assertEquals(HandshakeGate.R.Ok("conn-2"), second.await())   // only the CURRENT attempt is adopted
    }

    @Test fun staleCompletionIsHandedBackNotReturned(): Unit = runBlocking {
        val g = HandshakeGate()
        val late = Collections.synchronizedList(mutableListOf<String>())
        val r1 = CompletableDeferred<Unit>()
        val first = scope.async2 { g.run(scope, 5_000, onLate = { v: String -> late += v }, step = stubborn(r1, "old")) }
        delay(50)
        g.invalidate()                              // e.g. park() while the dial is in flight
        r1.complete(Unit)
        assertEquals(HandshakeGate.R.Stale, first.await())
        assertEquals(listOf("old"), late)
    }

    @Test fun atMostTwoDetachedAttemptsPileUp(): Unit = runBlocking {
        val g = HandshakeGate(maxInFlight = 2)
        val hold = CompletableDeferred<Unit>()
        var started = 0
        val step: suspend () -> String = { started++; withContext(NonCancellable) { hold.await() }; "x" }
        assertEquals(HandshakeGate.R.Timeout, g.run(scope, 50, onLate = { _: String -> }, step = step))
        assertEquals(HandshakeGate.R.Timeout, g.run(scope, 50, onLate = { _: String -> }, step = step))
        assertEquals(2, g.inFlight)
        assertEquals(HandshakeGate.R.Busy, g.run(scope, 50, onLate = { _: String -> }, step = step))
        assertEquals("no third FFI call started", 2, started)
        hold.complete(Unit)
        withTimeout(2_000) { while (g.inFlight > 0) delay(10) }
        assertEquals(HandshakeGate.R.Ok("x"), g.run(scope, 1_000, onLate = { _: String -> }, step = { "x" }))
    }

    @Test fun exceptionsPropagate(): Unit = runBlocking {
        val g = HandshakeGate()
        try {
            g.run(scope, 1_000, onLate = { _: String -> }, step = { throw java.io.IOException("no route") })
            throw AssertionError("swallowed")
        } catch (_: java.io.IOException) {}
        assertEquals(0, g.inFlight)
    }

    private fun <T> CoroutineScope.async2(block: suspend () -> T) = async(Dispatchers.Default) { block() }
}
