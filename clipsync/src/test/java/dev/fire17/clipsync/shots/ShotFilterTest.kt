package dev.fire17.clipsync.shots

import dev.fire17.clipsync.shots.ShotFilter.Row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShotFilterTest {
    private val now = 1_765_000_000L

    @Test fun nameOrPathContainsScreenshotCaseInsensitive() {
        assertTrue(ShotFilter.isScreenshot("Screenshot_20261212_172001_Chrome.jpg", "DCIM/Screenshots/"))
        assertTrue(ShotFilter.isScreenshot("IMG_1.jpg", "Pictures/Screenshots/"))
        assertTrue(ShotFilter.isScreenshot("my SCREENSHOT.png", null))
        assertFalse(ShotFilter.isScreenshot("IMG_20261212.jpg", "DCIM/Camera/"))
        assertFalse(ShotFilter.isScreenshot(null, null))
    }

    @Test fun picksFreshNewScreenshot() {
        val rows = listOf(Row(105, "Screenshot_a.jpg", "DCIM/Screenshots/", now - 2))
        assertEquals(105L, ShotFilter.pick(rows, lastId = 100, nowSec = now)?.id)
    }

    @Test fun skipsAlreadyHandledIds() {
        val rows = listOf(Row(100, "Screenshot_a.jpg", "DCIM/Screenshots/", now))
        assertNull(ShotFilter.pick(rows, lastId = 100, nowSec = now))
        assertNull(ShotFilter.pick(rows, lastId = 200, nowSec = now))
    }

    @Test fun freshnessWindowIs15s() {
        assertEquals(15L, ShotFilter.FRESH_S)
        assertEquals(1L, ShotFilter.pick(listOf(Row(1, "Screenshot.png", null, now - 15)), 0, now)?.id)
        assertNull(ShotFilter.pick(listOf(Row(1, "Screenshot.png", null, now - 16)), 0, now))
        // DATE_ADDED unknown (0) counts as fresh, like the keyboard
        assertEquals(1L, ShotFilter.pick(listOf(Row(1, "Screenshot.png", null, 0)), 0, now)?.id)
    }

    @Test fun firstMatchingRowWinsNewestFirst() {
        val rows = listOf(
            Row(110, "IMG_camera.jpg", "DCIM/Camera/", now),        // newest, not a screenshot
            Row(109, "Screenshot_b.png", "Pictures/Screenshots/", now - 1),
            Row(108, "Screenshot_a.png", "Pictures/Screenshots/", now - 3),
        )
        assertEquals(109L, ShotFilter.pick(rows, lastId = 100, nowSec = now)?.id)
    }

    @Test fun nothingWhenNoRows() {
        assertNull(ShotFilter.pick(emptyList(), 0, now))
    }
}
