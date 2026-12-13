package dev.fire17.clipsync.link

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/**
 * The 0.1.2 risk area, as tests: the read loop answers pings by enqueueing, so a write that is
 * blocked (flow control on a throttled relay) can never park it; urgent frames overtake bulk.
 */
class CtlQueueTest {
    private fun b(s: String) = s.toByteArray()

    @Test fun offerNeverSuspendsEvenWhileTheWriterIsBlocked() = runBlocking {
        val q = CtlQueue()
        val gate = CompletableDeferred<Unit>()
        val written = Collections.synchronizedList(mutableListOf<String>())
        val writer = launch(Dispatchers.Default) { q.run { gate.await(); written += String(it) } }
        // writer is now stuck on its first frame; the "read loop" keeps answering 1000 pings
        assertTrue(q.offer(b("first"), urgent = false))
        val t0 = System.nanoTime()
        repeat(1000) { assertTrue(q.offer(b("pong$it"), urgent = true)) }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("1000 offers took $ms ms while the writer was blocked", ms < 500)
        gate.complete(Unit)
        withTimeout(5_000) { while (written.size < 1001) delay(5) }
        writer.cancelAndJoin()
    }

    @Test fun urgentOvertakesQueuedBulk() = runBlocking {
        val q = CtlQueue()
        val gate = CompletableDeferred<Unit>()
        val written = Collections.synchronizedList(mutableListOf<String>())
        // enqueue BEFORE the writer starts: 3 texts, then a pong
        q.offer(b("text1"), false); q.offer(b("text2"), false); q.offer(b("text3"), false)
        q.offer(b("pong"), true)
        val writer = launch(Dispatchers.Default) { q.run { gate.await(); written += String(it) } }
        gate.complete(Unit)
        withTimeout(5_000) { while (written.size < 4) delay(5) }
        assertEquals("pong", written[0])
        assertEquals(listOf("text1", "text2", "text3"), written.drop(1))
        writer.cancelAndJoin()
    }

    @Test fun sendReportsSuccessAndFailure() = runBlocking {
        val q = CtlQueue()
        var fail = false
        var died: Throwable? = null
        val writer = launch(Dispatchers.Default) {
            try { q.run { if (fail) throw java.io.IOException("gone") } } catch (t: java.io.IOException) { died = t }
        }
        assertTrue(q.send(b("ok"), 2_000))
        fail = true
        assertFalse(q.send(b("boom"), 2_000))
        writer.join()
        assertTrue("run() rethrows the transport error (Link ends the session on it)", died != null)
        assertFalse("closed queue refuses", q.offer(b("late"), true))
        assertFalse(q.send(b("late"), 100))
    }

    @Test fun sendTimesOutWhenTheWriterIsStuck() = runBlocking {
        val q = CtlQueue()
        val writer = launch(Dispatchers.Default) { q.run { delay(10_000) } }
        val t0 = System.currentTimeMillis()
        assertFalse(q.send(b("x"), 200))
        assertTrue(System.currentTimeMillis() - t0 < 2_000)
        writer.cancelAndJoin()
    }

    @Test fun closeFailsPendingSends() = runBlocking {
        val q = CtlQueue()
        val pending = async { q.send(b("never written"), 5_000) }
        delay(50)
        q.close()
        assertFalse(pending.await())
    }
}
