package dev.fire17.clipsync.proto

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream

class WireTest {
    @Test fun alpnIsExact() {
        assertArrayEquals("ccvoice-sync/1".toByteArray(Charsets.UTF_8), Wire.ALPN)
    }

    @Test fun headerIsBigEndianU32() {
        assertArrayEquals(byteArrayOf(0, 0, 0, 0), Wire.header(0))
        assertArrayEquals(byteArrayOf(0, 0, 0, 5), Wire.header(5))
        assertArrayEquals(byteArrayOf(0, 0, 1, 0), Wire.header(256))
        assertArrayEquals(byteArrayOf(0x03, 0x00, 0x00, 0x00), Wire.header(48 * 1024 * 1024))
        assertArrayEquals(byteArrayOf(0x12, 0x34, 0x56, 0x78), Wire.header(0x12345678))
    }

    @Test fun lengthRoundTrip() {
        for (n in listOf(0, 1, 255, 256, 65535, 65536, 1_000_000, Wire.MAX_FRAME_BYTES)) {
            assertEquals(n, Wire.lengthOf(Wire.header(n)))
        }
    }

    @Test fun capIs48MiB() {
        assertEquals(50_331_648, Wire.MAX_FRAME_BYTES)
        try { Wire.lengthOf(Wire.header(Wire.MAX_FRAME_BYTES + 1)); fail("over cap must throw") }
        catch (e: Wire.FrameTooLarge) { assertEquals(Wire.MAX_FRAME_BYTES + 1L, e.n) }
    }

    @Test fun topBitHeaderIsHugeNotNegative() {
        try { Wire.lengthOf(byteArrayOf(0x80.toByte(), 0, 0, 0)); fail("must throw") }
        catch (e: Wire.FrameTooLarge) { assertEquals(0x80000000L, e.n) }
        try { Wire.lengthOf(byteArrayOf(-1, -1, -1, -1)); fail("must throw") }
        catch (e: Wire.FrameTooLarge) { assertEquals(0xFFFFFFFFL, e.n) }
    }

    @Test fun encodeMatchesPythonStructPack() {
        // python: struct.pack(">I", len(b)) + b
        val body = """{"t":"clip","text":"hi"}""".toByteArray()
        val f = Wire.encode(body)
        assertEquals(4 + body.size, f.size)
        assertArrayEquals(byteArrayOf(0, 0, 0, body.size.toByte()), f.copyOfRange(0, 4))
        assertArrayEquals(body, f.copyOfRange(4, f.size))
    }

    private fun reader(bytes: ByteArray): suspend (Int) -> ByteArray {
        val s = ByteArrayInputStream(bytes)
        return { n ->
            val b = s.readNBytes(n)
            if (b.size != n) throw java.io.EOFException("short read")
            b
        }
    }

    @Test fun readFrameDecodesConsecutiveFrames() = runBlocking {
        val a = "{\"type\":\"ping\",\"t\":1}".toByteArray()
        val b = "{\"t\":\"clip\",\"text\":\"שלום ✓\"}".toByteArray(Charsets.UTF_8)
        val r = reader(Wire.encode(a) + Wire.encode(ByteArray(0)) + Wire.encode(b))
        assertArrayEquals(a, Wire.readFrame(r))
        assertEquals(0, Wire.readFrame(r).size)     // empty frame is legal, ignored upstream
        assertArrayEquals(b, Wire.readFrame(r))
    }

    @Test fun readFrameRejectsOversizeBeforeAllocating() = runBlocking {
        var asked = 0
        val r: suspend (Int) -> ByteArray = { n ->
            asked++
            if (n == 4) Wire.header(Wire.MAX_FRAME_BYTES + 1) else error("must not read the body")
        }
        try { Wire.readFrame(r); fail("must throw") } catch (_: Wire.FrameTooLarge) {}
        assertEquals(1, asked)
    }

    @Test fun readFrameInSlicesReassemblesExactly() = runBlocking {
        val big = ByteArray(1_000_003) { (it * 31).toByte() }
        val small = "{\"type\":\"ping\",\"t\":2}".toByteArray()
        val base = reader(Wire.encode(big) + Wire.encode(small))
        val asks = mutableListOf<Int>()
        val r: suspend (Int) -> ByteArray = { n -> asks += n; base(n) }
        assertArrayEquals(big, Wire.readFrame(r, slice = 256 * 1024))
        assertEquals(listOf(4, 262144, 262144, 262144, 213571), asks)
        asks.clear()
        assertArrayEquals(small, Wire.readFrame(r, slice = 256 * 1024))
        assertEquals(listOf(4, small.size), asks)            // small frames: one read, as before
    }

    @Test fun encodeRefusesOversize() {
        try { Wire.encode(ByteArray(Wire.MAX_FRAME_BYTES + 1)); fail("must throw") } catch (_: Wire.FrameTooLarge) {}
        assertTrue(Wire.encode(ByteArray(10)).size == 14)
    }
}
