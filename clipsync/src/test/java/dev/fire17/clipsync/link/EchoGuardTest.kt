package dev.fire17.clipsync.link

import dev.fire17.clipsync.proto.Crypto
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class EchoGuardTest {
    @Test fun appliedTextIsAnEcho() {
        val g = EchoGuard()
        val h = Crypto.clipKey("from the mac")
        g.markApplied(h, 1_000L)
        assertTrue(g.isEcho(h, 1_500L))
        assertTrue("listener may fire twice", g.isEcho(h, 1_600L))
        assertFalse(g.isEcho(Crypto.clipKey("something else"), 1_500L))
    }

    @Test fun survivesAnInterleavedOutboundSend() {
        // The single-slot lastClipHash would be overwritten by an outbound send; the guard keeps both.
        val g = EchoGuard()
        val img = "f".repeat(64)
        g.markApplied(img, 1_000L)
        g.markApplied(Crypto.clipKey("later inbound text"), 1_100L)
        assertTrue(g.isEcho(img, 1_200L))
    }

    @Test fun expiresSoGenuineRecopyStillSyncs() {
        val g = EchoGuard(ttlMs = 10_000L)
        val h = "abc"
        g.markApplied(h, 0L)
        assertTrue(g.isEcho(h, 10_000L))
        assertFalse(g.isEcho(h, 10_001L))
        assertFalse(g.isEcho(h, 10_002L))
    }

    @Test fun boundedAndClearable() {
        val g = EchoGuard(max = 3)
        (1..5).forEach { g.markApplied("h$it", 0L) }
        assertFalse(g.isEcho("h1", 1L))
        assertFalse(g.isEcho("h2", 1L))
        assertTrue(g.isEcho("h5", 1L))
        g.clear()
        assertFalse(g.isEcho("h5", 1L))
    }

    @Test fun pongSlotCoalescesToNewest() {
        val p = PongSlot()
        assertNull(p.take())
        assertTrue("first ping launches a sender", p.offer(1L))
        assertFalse("second ping while pending does not", p.offer(2L))
        assertFalse(p.offer(3L))
        assertEquals(3L, p.take())
        assertNull(p.take())
        assertTrue("slot free again", p.offer(4L))
        assertEquals(4L, p.take())
        assertTrue(p.offer(null))
        assertEquals(0, p.take())
    }
}
