package dev.fire17.clipsync.proto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Random
import java.util.zip.CRC32

private val jpegMagic = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)

class RecompressTest {

    // ---------------------------------------------------------------- synthetic PNG heads

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val t = type.toByteArray(Charsets.ISO_8859_1)
        fun u32(v: Long) { out.write((v ushr 24).toInt() and 0xff); out.write((v ushr 16).toInt() and 0xff); out.write((v ushr 8).toInt() and 0xff); out.write(v.toInt() and 0xff) }
        u32(data.size.toLong()); out.write(t); out.write(data)
        val crc = CRC32().apply { update(t); update(data) }
        u32(crc.value)
        return out.toByteArray()
    }

    /** A PNG-shaped buffer (IHDR + optional tRNS + IDAT of junk) padded to [size] bytes. */
    private fun fakePng(w: Int, h: Int, colorType: Int, size: Int, trns: Boolean = false): ByteArray {
        val ihdr = ByteArray(13).also {
            for (i in 0..3) { it[i] = (w ushr (24 - 8 * i)).toByte(); it[4 + i] = (h ushr (24 - 8 * i)).toByte() }
            it[8] = 8; it[9] = colorType.toByte()
        }
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(chunk("IHDR", ihdr))
        if (trns) out.write(chunk("tRNS", ByteArray(6)))
        val head = out.size() + 12 + 12
        out.write(chunk("IDAT", ByteArray(maxOf(0, size - head))))
        out.write(chunk("IEND", ByteArray(0)))
        return out.toByteArray()
    }


    /** Records calls; returns a JPEG-magic buffer of [outBytes] at the given dims, or [result]. */
    private class FakeCodec(val outBytes: Int, val w: Int, val h: Int, val result: Recompress.Enc? = null) : Recompress.Codec {
        var calls = 0
        var lastCheckAlpha: Boolean? = null
        var lastQ = -1
        override fun toJpeg(png: ByteArray, quality: Int, checkAlpha: Boolean): Recompress.Enc {
            calls++; lastCheckAlpha = checkAlpha; lastQ = quality
            result?.let { return it }
            val b = ByteArray(outBytes); b[0] = 0xFF.toByte(); b[1] = 0xD8.toByte(); b[2] = 0xFF.toByte(); b[3] = 0xE0.toByte()
            return Recompress.Enc.Jpeg(b, w, h)
        }
    }

    private val W = 1080
    private val H = 2400
    private val SHOT = 1_380_000   // the measured 1.38 MB emulator screenshot

    // ---------------------------------------------------------------- size rule

    @Test fun underMinIsUntouchedAndNeverDecoded() {
        val png = fakePng(W, H, 2, Recompress.MIN_BYTES - 1)
        val c = FakeCodec(1000, W, H)
        val out = Recompress.maybe(png, c)
        assertSame(png, out.payload); assertFalse(out.recompressed); assertEquals(0, c.calls)
    }

    @Test fun exactlyMinIsConsidered() {
        val png = fakePng(W, H, 2, Recompress.MIN_BYTES)
        val c = FakeCodec(100_000, W, H)
        val out = Recompress.maybe(png, c)
        assertTrue(out.recompressed); assertEquals(1, c.calls); assertEquals(85, c.lastQ)
    }

    @Test fun nonPngIsUntouched() {
        val jpg = ByteArray(SHOT).also { System.arraycopy(jpegMagic, 0, it, 0, jpegMagic.size) }
        val c = FakeCodec(1000, W, H)
        assertSame(jpg, Recompress.maybe(jpg, c).payload); assertEquals(0, c.calls)
    }

    // ---------------------------------------------------------------- alpha rule

    @Test fun opaqueRgbScreenshotBecomesJpegWithoutAlphaScan() {
        val png = fakePng(W, H, 2, SHOT)
        val c = FakeCodec(SHOT / 5, W, H)
        val out = Recompress.maybe(png, c)
        assertTrue(out.recompressed)
        assertEquals("jpeg", ImgFmt.sniff(out.payload))
        assertEquals(false, c.lastCheckAlpha)   // color type 2 without tRNS is opaque by construction
    }

    @Test fun rgbaAsksTheCodecToScanAlpha() {
        val c = FakeCodec(SHOT / 5, W, H)
        assertTrue(Recompress.maybe(fakePng(W, H, 6, SHOT), c).recompressed)
        assertEquals(true, c.lastCheckAlpha)
        val c4 = FakeCodec(SHOT / 5, W, H)
        Recompress.maybe(fakePng(W, H, 4, SHOT), c4)
        assertEquals(true, c4.lastCheckAlpha)
    }

    @Test fun rgbaWithTransparentPixelsIsUntouched() {
        val png = fakePng(W, H, 6, SHOT)
        val out = Recompress.maybe(png, FakeCodec(0, 0, 0, Recompress.Enc.HasAlpha))
        assertSame(png, out.payload); assertFalse(out.recompressed)
    }

    @Test fun trnsChunkMeansTransparencyNoDecode() {
        val png = fakePng(W, H, 2, SHOT, trns = true)
        assertTrue(Recompress.pngInfo(png)!!.hasTrns)
        val c = FakeCodec(SHOT / 5, W, H)
        assertSame(png, Recompress.maybe(png, c).payload); assertEquals(0, c.calls)
    }

    @Test fun paletteIsUntouched() {
        val png = fakePng(W, H, 3, SHOT)
        val c = FakeCodec(SHOT / 5, W, H)
        assertSame(png, Recompress.maybe(png, c).payload); assertEquals(0, c.calls)
    }

    @Test fun allOpaqueScan() {
        assertTrue(Recompress.allOpaque(intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt())))
        assertFalse(Recompress.allOpaque(intArrayOf(0xFF000000.toInt(), 0xFEFFFFFF.toInt())))
        assertFalse(Recompress.allOpaque(intArrayOf(0x00000000)))
        assertTrue("only the first n count", Recompress.allOpaque(intArrayOf(0xFF000000.toInt(), 0), 1))
    }

    // ---------------------------------------------------------------- savings threshold

    @Test fun savingsThresholdIsTwentyPercent() {
        assertTrue(Recompress.pays(1000, 800))     // exactly 80% → keep (Mac: len(jpg) <= 0.8*len)
        assertFalse(Recompress.pays(1000, 801))
        assertTrue(Recompress.pays(1000, 1))
        assertFalse(Recompress.pays(1000, 0))
    }

    @Test fun jpegNotSmallEnoughKeepsPng() {
        val png = fakePng(W, H, 2, SHOT)
        val out = Recompress.maybe(png, FakeCodec((SHOT * 0.81).toInt(), W, H))
        assertSame(png, out.payload); assertFalse(out.recompressed)
        assertTrue(out.why.contains("20%"))
    }

    @Test fun jpegAtEightyPercentIsKept() {
        val png = fakePng(W, H, 2, SHOT)
        val out = Recompress.maybe(png, FakeCodec((png.size * 0.8).toInt(), W, H))
        assertTrue(out.recompressed)
    }

    // ---------------------------------------------------------------- safety

    @Test fun codecFailureOrThrowKeepsOriginal() {
        val png = fakePng(W, H, 2, SHOT)
        assertSame(png, Recompress.maybe(png, FakeCodec(0, 0, 0, Recompress.Enc.Failed)).payload)
        val boom = object : Recompress.Codec {
            override fun toJpeg(png: ByteArray, quality: Int, checkAlpha: Boolean): Recompress.Enc = throw OutOfMemoryError("x")
        }
        assertSame(png, Recompress.maybe(png, boom).payload)
    }

    @Test fun dimsChangedOrNotJpegKeepsOriginal() {
        val png = fakePng(W, H, 2, SHOT)
        assertSame(png, Recompress.maybe(png, FakeCodec(1000, W / 2, H / 2)).payload)
        val notJpeg = Recompress.Enc.Jpeg(ByteArray(1000), W, H)
        assertSame(png, Recompress.maybe(png, FakeCodec(0, 0, 0, notJpeg)).payload)
    }

    @Test fun implausibleDimsNeverDecoded() {
        // a 64x64 header over 1.38 MB of junk (Mac sanity rule: w*h*4*1.1 < len)
        val png = fakePng(64, 64, 2, SHOT)
        val c = FakeCodec(1000, 64, 64)
        assertSame(png, Recompress.maybe(png, c).payload); assertEquals(0, c.calls)
    }

    @Test fun hugeImageOrLowHeapNeverDecoded() {
        assertTrue(Recompress.fitsMemory(1080, 2400))
        assertTrue(Recompress.fitsMemory(3456, 2234))
        assertFalse("16k x 16k = 1 GiB ARGB", Recompress.fitsMemory(16384, 16384))
        assertFalse("not enough free heap", Recompress.fitsMemory(1080, 2400, freeHeap = 15L * 1024 * 1024))
        val png = fakePng(W, H, 2, SHOT)
        val c = FakeCodec(1000, W, H)
        assertSame(png, Recompress.maybe(png, c, freeHeap = 8L * 1024 * 1024).payload); assertEquals(0, c.calls)
    }

    @Test fun pngInfoParsesIhdr() {
        val i = Recompress.pngInfo(fakePng(1080, 2400, 6, 4096))
        assertNotNull(i); assertEquals(1080, i!!.w); assertEquals(2400, i.h); assertEquals(6, i.colorType); assertFalse(i.hasTrns)
        assertNull(Recompress.pngInfo(ByteArray(40)))
        assertNull("truncated", Recompress.pngInfo(fakePng(10, 10, 2, 100).copyOf(20)))
    }

    // ---------------------------------------------------------------- lane header `orig`

    @Test fun imgHeaderCarriesOrigOnlyWhenRecompressed() {
        val a = "a".repeat(64); val b = "b".repeat(64)
        val plain = Lanes.imgHeader(3, "png", a, W, H, SHOT)
        assertFalse(plain.has("orig"))
        val rc = Lanes.imgHeader(4, "jpeg", b, W, H, 250_000, Triple("png", a, SHOT))
        assertEquals("jpeg", rc.getString("fmt")); assertEquals(b, rc.getString("sha256")); assertEquals(250_000, rc.getInt("bytes"))
        val o = rc.getJSONObject("orig")
        assertEquals("png", o.getString("fmt")); assertEquals(a, o.getString("sha256")); assertEquals(SHOT, o.getInt("bytes"))
    }

    // ---------------------------------------------------------------- real PNG pixels (zlib-only codec)
    // android.jar (the unit-test classpath) has no javax.imageio, so the test encodes real PNGs
    // itself (filter 0 rows, Deflater) and its codec really inflates them and scans every alpha
    // byte — the same per-pixel contract BitmapCodec implements. JPEG encoding itself is proven on
    // the emulator (Bitmap.compress), not here.

    private fun realPng(w: Int, h: Int, rgba: Boolean, alphaHole: Boolean = false): ByteArray {
        val bpp = if (rgba) 4 else 3
        val raw = ByteArray((w * bpp + 1) * h)
        val r = Random(17)
        var o = 0
        for (y in 0 until h) {
            raw[o++] = 0                                     // filter: none
            for (x in 0 until w) {
                val flat = y < h / 3
                raw[o++] = (if (flat) 0xF0 else r.nextInt(256)).toByte()
                raw[o++] = (if (flat) 0xF0 else (x + y) and 0xff).toByte()
                raw[o++] = (if (flat) 0xF0 else r.nextInt(256)).toByte()
                if (rgba) raw[o++] = (if (alphaHole && x < 8 && y < 8) 0 else 0xFF).toByte()
            }
        }
        val z = java.util.zip.Deflater(6).run {
            setInput(raw); finish()
            val out = ByteArrayOutputStream(); val buf = ByteArray(65536)
            while (!finished()) out.write(buf, 0, deflate(buf)); end(); out.toByteArray()
        }
        val ihdr = ByteArray(13).also {
            for (i in 0..3) { it[i] = (w ushr (24 - 8 * i)).toByte(); it[4 + i] = (h ushr (24 - 8 * i)).toByte() }
            it[8] = 8; it[9] = (if (rgba) 6 else 2).toByte()
        }
        return ByteArrayOutputStream().apply {
            write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            write(chunk("IHDR", ihdr)); write(chunk("IDAT", z)); write(chunk("IEND", ByteArray(0)))
        }.toByteArray()
    }

    /** Inflates IDAT (filter-0 rows only, which is what realPng writes) and scans every alpha. */
    private class ZlibCodec(val jpegRatio: Double = 0.2) : Recompress.Codec {
        var scannedPixels = 0L
        override fun toJpeg(png: ByteArray, quality: Int, checkAlpha: Boolean): Recompress.Enc {
            val info = Recompress.pngInfo(png) ?: return Recompress.Enc.Failed
            val idat = ByteArrayOutputStream()
            var off = 8
            while (off + 8 <= png.size) {
                val len = ((png[off].toInt() and 0xff) shl 24) or ((png[off + 1].toInt() and 0xff) shl 16) or
                    ((png[off + 2].toInt() and 0xff) shl 8) or (png[off + 3].toInt() and 0xff)
                val t = String(png, off + 4, 4, Charsets.ISO_8859_1)
                if (t == "IDAT") idat.write(png, off + 8, len)
                off += 12 + len
            }
            val bpp = when (info.colorType) { 6 -> 4; 2 -> 3; else -> return Recompress.Enc.Failed }
            val raw = ByteArray((info.w * bpp + 1) * info.h)
            java.util.zip.Inflater().run { setInput(idat.toByteArray()); var n = 0; while (n < raw.size && !finished()) n += inflate(raw, n, raw.size - n); end() }
            if (checkAlpha && bpp == 4) {
                val row = IntArray(info.w)
                for (y in 0 until info.h) {
                    val base = y * (info.w * 4 + 1) + 1
                    for (x in 0 until info.w) row[x] = (raw[base + x * 4 + 3].toInt() and 0xff) shl 24
                    scannedPixels += info.w
                    if (!Recompress.allOpaque(row, info.w)) return Recompress.Enc.HasAlpha
                }
            }
            val j = ByteArray((png.size * jpegRatio).toInt()).also { System.arraycopy(jpegMagic, 0, it, 0, 4) }
            return Recompress.Enc.Jpeg(j, info.w, info.h)
        }
    }

    @Test fun realOpaqueRgbaPngIsScannedAndRecompressed() {
        val png = realPng(720, 1600, rgba = true)
        assertTrue("fixture ≥ 512 KiB (${png.size})", png.size >= Recompress.MIN_BYTES)
        val c = ZlibCodec()
        val out = Recompress.maybe(png, c)
        assertTrue(out.why, out.recompressed)
        assertEquals(720L * 1600L, c.scannedPixels)          // every pixel's alpha was checked
        assertEquals("jpeg", ImgFmt.sniff(out.payload))
    }

    @Test fun realPngWithTransparentPixelsIsSentUntouched() {
        val png = realPng(720, 1600, rgba = true, alphaHole = true)
        assertTrue(png.size >= Recompress.MIN_BYTES)
        val out = Recompress.maybe(png, ZlibCodec())
        assertSame(png, out.payload); assertFalse(out.recompressed)
        assertEquals("has transparent pixels", out.why)
    }

    @Test fun realOpaqueRgbPngSkipsTheScan() {
        val png = realPng(720, 1600, rgba = false)
        assertEquals(2, Recompress.pngInfo(png)!!.colorType)
        val c = ZlibCodec()
        assertTrue(Recompress.maybe(png, c).recompressed)
        assertEquals(0L, c.scannedPixels)
    }

    @Test fun realPngWhoseJpegDoesNotPayStaysPng() {
        val png = realPng(720, 1600, rgba = false)
        assertSame(png, Recompress.maybe(png, ZlibCodec(jpegRatio = 0.85)).payload)
    }
}
