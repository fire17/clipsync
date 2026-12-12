package dev.fire17.clipsync.proto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InboundTest {
    private val sha = "a".repeat(64)
    private fun n(i: Int) = i.toString(16).padStart(64, '0')

    @Test fun mimePerFmt() {
        assertEquals("image/png", Inbound.mimeOf("png"))
        assertEquals("image/jpeg", Inbound.mimeOf("jpeg"))
        assertEquals("image/jpeg", Inbound.mimeOf("jpg"))
        assertEquals("image/gif", Inbound.mimeOf("gif"))
        assertEquals("image/webp", Inbound.mimeOf("webp"))
        assertEquals("image/png", Inbound.mimeOf("image/png"))
        assertNull(Inbound.mimeOf("bmp"))
        assertNull(Inbound.mimeOf(null))
        assertNull(Inbound.mimeOf(""))
    }

    @Test fun mimeOfNameOnlyForServable() {
        assertEquals("image/png", Inbound.mimeOfName("$sha.png"))
        assertEquals("image/jpeg", Inbound.mimeOfName("$sha.jpeg"))
        assertNull(Inbound.mimeOfName("$sha.jpg"))              // stored names are normalized: jpeg
        assertNull(Inbound.mimeOfName("$sha.png.tmp"))
        assertNull(Inbound.mimeOfName("../$sha.png"))
        assertNull(Inbound.mimeOfName("x.png"))
        assertNull(Inbound.mimeOfName(null))
    }

    @Test fun fileNameNormalizes() {
        assertEquals("$sha.jpeg", Inbound.fileName(sha, "jpg"))
        assertEquals("$sha.png", Inbound.fileName(sha.uppercase(), "png"))
        assertNull(Inbound.fileName("abc", "png"))
        assertNull(Inbound.fileName(sha, "tiff"))
        assertNull(Inbound.fileName("../" + sha.drop(3), "png"))
    }

    @Test fun pruneKeepsNewestAndProtected() {
        val files = (1..15).map { "${n(it)}.png" to it.toLong() }   // higher index = newer
        val gone = Inbound.toPrune(files, keep = 10).toSet()
        assertEquals((1..5).map { "${n(it)}.png" }.toSet(), gone)

        // The image on the clipboard is the OLDEST file: it must survive, and still only 10 remain.
        val prot = "${n(1)}.png"
        val gone2 = Inbound.toPrune(files, keep = 10, protect = prot).toSet()
        assertFalse(prot in gone2)
        assertEquals(15 - 10, gone2.size)
        assertTrue("${n(6)}.png" in gone2)
        assertFalse("${n(15)}.png" in gone2)
    }

    @Test fun pruneRemovesJunkButNotUnderKeep() {
        val files = listOf("$sha.png" to 5L, "$sha.png.tmp" to 9L, "notes.txt" to 1L)
        assertEquals(setOf("$sha.png.tmp", "notes.txt"), Inbound.toPrune(files, keep = 10).toSet())
        assertTrue(Inbound.toPrune(listOf("$sha.png" to 1L), keep = 10).isEmpty())
    }

    @Test fun keepIsAtLeastFive() {
        assertTrue(Inbound.KEEP >= 5)
    }
}
