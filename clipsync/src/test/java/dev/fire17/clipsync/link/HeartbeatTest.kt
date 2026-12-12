package dev.fire17.clipsync.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatTest {
    @Test fun pingCadenceAtMost25sInEveryState() {
        for (on in listOf(true, false)) {
            assertTrue("ping period screenOn=$on", Heartbeat.pingEvery(on) <= Heartbeat.MAX_PING_GAP_MS)
            // Worst-case real spacing = period + one tick of lateness.
            assertTrue("ping+tick screenOn=$on", Heartbeat.pingEvery(on) + Heartbeat.tick(on) <= Heartbeat.MAX_PING_GAP_MS)
        }
        assertEquals(25_000L, Heartbeat.MAX_PING_GAP_MS)
        assertTrue(Heartbeat.MAX_PING_GAP_MS < Heartbeat.MAC_WATCHDOG_MS)
    }

    @Test fun macTimingFromProtocol() {
        assertEquals(15_000L, Heartbeat.MAC_PING_MS)
        assertEquals(45_000L, Heartbeat.MAC_WATCHDOG_MS)
    }

    @Test fun ourWatchdogToleratesTwoMissedMacPings() {
        // Mac pings every 15 s: a healthy link always delivers a frame well inside our window.
        assertTrue(Heartbeat.NO_FRAME_MS >= 3 * Heartbeat.MAC_PING_MS)
        assertTrue(Heartbeat.NO_FRAME_MS > 2 * Heartbeat.pingEvery(false))
    }

    @Test fun pingDue() {
        assertTrue(Heartbeat.pingDue(now = 100_000L, lastPingAt = 0L, screenOn = false))
        assertFalse(Heartbeat.pingDue(now = 100_000L, lastPingAt = 90_000L, screenOn = false))
        assertTrue(Heartbeat.pingDue(now = 100_000L, lastPingAt = 80_000L, screenOn = false))
        assertTrue(Heartbeat.pingDue(now = 100_000L, lastPingAt = 85_000L, screenOn = true))
    }

    @Test fun watchdogDropsOnlyWhenSilent() {
        val now = 1_000_000L
        assertFalse(Heartbeat.shouldDrop(now, lastFrameAt = 0L, writeSince = 0L, graceThaw = false))
        assertFalse(Heartbeat.shouldDrop(now, now - 44_000L, 0L, false))
        assertFalse(Heartbeat.shouldDrop(now, now - 45_000L, 0L, false))
        assertTrue(Heartbeat.shouldDrop(now, now - 46_000L, 0L, false))
    }

    @Test fun watchdogSparesOwnWriteInFlight() {
        val now = 1_000_000L
        assertFalse(Heartbeat.shouldDrop(now, now - 60_000L, writeSince = now - 30_000L, graceThaw = false))
        // A write stuck for longer than the window no longer protects the link.
        assertTrue(Heartbeat.shouldDrop(now, now - 60_000L, writeSince = now - 50_000L, graceThaw = false))
    }

    @Test fun thawGetsOneProbeTick() {
        val tick = Heartbeat.tick(false)
        assertFalse(Heartbeat.thawed(waitStart = 0L, now = 100_000L, tickMs = tick))
        assertFalse(Heartbeat.thawed(waitStart = 100_000L, now = 100_000L + tick + 1_000L, tickMs = tick))
        assertTrue(Heartbeat.thawed(waitStart = 100_000L, now = 100_000L + tick + Heartbeat.FREEZE_SLACK_MS + 1, tickMs = tick))
        val now = 1_000_000L
        assertFalse(Heartbeat.shouldDrop(now, now - 120_000L, 0L, graceThaw = true))
        assertTrue(Heartbeat.shouldDrop(now, now - 120_000L, 0L, graceThaw = false))
    }
}
