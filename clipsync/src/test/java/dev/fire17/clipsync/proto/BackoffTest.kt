package dev.fire17.clipsync.proto

import org.junit.Assert.assertEquals
import org.junit.Test

class BackoffTest {
    @Test fun ladderScreenOff() {
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 15_000L),
            (1..6).map { Backoff.forAttempt(it, screenOn = false) })
        assertEquals(60_000L, Backoff.forAttempt(10, false))
        assertEquals(60_000L, Backoff.forAttempt(29, false))
        assertEquals(300_000L, Backoff.forAttempt(30, false))
        assertEquals(300_000L, Backoff.forAttempt(1000, false))
    }

    @Test fun screenOnCapsAt15s() {
        assertEquals(15_000L, Backoff.forAttempt(10, true))
        assertEquals(15_000L, Backoff.forAttempt(30, true))
        assertEquals(1_000L, Backoff.forAttempt(1, true))
        assertEquals(1_000L, Backoff.forAttempt(0, true))
    }
}
