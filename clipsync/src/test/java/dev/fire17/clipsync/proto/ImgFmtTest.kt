package dev.fire17.clipsync.proto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class ImgFmtTest {
    private fun bytes(vararg head: Int, len: Int = 16) = ByteArray(len).also { b -> head.forEachIndexed { i, v -> b[i] = v.toByte() } }

    @Test fun sniffMagicBytes() {
        assertEquals("png", ImgFmt.sniff(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)))
        assertEquals("jpeg", ImgFmt.sniff(bytes(0xFF, 0xD8, 0xFF, 0xE0)))
        assertEquals("gif", ImgFmt.sniff(bytes(0x47, 0x49, 0x46, 0x38, 0x39, 0x61)))
        assertEquals("webp", ImgFmt.sniff(bytes(0x52, 0x49, 0x46, 0x46, 1, 2, 3, 4, 0x57, 0x45, 0x42, 0x50)))
    }

    @Test fun sniffRejects() {
        assertNull("RIFF but WAVE", ImgFmt.sniff(bytes(0x52, 0x49, 0x46, 0x46, 1, 2, 3, 4, 0x57, 0x41, 0x56, 0x45)))
        assertNull("BMP", ImgFmt.sniff(bytes(0x42, 0x4D)))
        assertNull("too short (<12)", ImgFmt.sniff(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)))
        assertNull(ImgFmt.sniff(ByteArray(0)))
        assertNull("JPEG needs 3 magic bytes", ImgFmt.sniff(bytes(0xFF, 0xD8, 0x00)))
    }

    @Test fun normFmt() {
        assertEquals("jpeg", ImgFmt.normFmt("image/jpeg"))
        assertEquals("jpeg", ImgFmt.normFmt("jpg"))
        assertEquals("jpeg", ImgFmt.normFmt("photo.JPG"))
        assertEquals("png", ImgFmt.normFmt("image/png"))
        assertEquals("webp", ImgFmt.normFmt("image/webp"))
        assertNull(ImgFmt.normFmt("image/heic"))
        assertNull(ImgFmt.normFmt("text/plain"))
        assertNull(ImgFmt.normFmt(null))
    }

    @Test fun validFmtIsTheFourWireValues() {
        listOf("png", "jpeg", "gif", "webp").forEach { assertTrue(ImgFmt.validFmt(it)) }
        listOf("jpg", "PNG", "bmp", "", null).forEach { assertFalse(ImgFmt.validFmt(it)) }
    }

    @Test fun capIs8MiB() {
        assertEquals(8 * 1024 * 1024, ImgFmt.MAX_BYTES)
        val ok = ImgFmt.readCapped(ByteArrayInputStream(ByteArray(1000)), cap = 1000)
        assertEquals(1000, ok!!.size)
        assertNull(ImgFmt.readCapped(ByteArrayInputStream(ByteArray(1001)), cap = 1000))
    }

    @Test fun imagePathShape() {
        assertTrue(ImgFmt.looksLikeImagePath("/storage/emulated/0/DCIM/Screenshots/Screenshot_1.png"))
        assertTrue(ImgFmt.looksLikeImagePath("  /sdcard/a.JPEG \n".trimEnd()))
        assertFalse(ImgFmt.looksLikeImagePath("relative/a.png"))
        assertFalse(ImgFmt.looksLikeImagePath("/sdcard/a.txt"))
        assertFalse(ImgFmt.looksLikeImagePath("/a.png\n/b.png"))
    }
}
