package dev.fire17.clipsync.proto

/**
 * Phone→Mac image recompression (0.2.1) — the phone-side mirror of the Mac's rule
 * (PROTOCOL-lanes.md §7, ccvoice_sync.py `lane_recompress`): an OPAQUE PNG of at least
 * [MIN_BYTES] goes as a JPEG q[QUALITY] when that is at most [KEEP_RATIO] of the original
 * (saves ≥ 20%); anything with transparency, a palette, a tRNS chunk or implausible dimensions
 * is sent untouched. Lanes peers only (the caller decides). Pure JVM: the pixel work is behind
 * [Codec] so the whole decision is unit-testable; the Android codec is link/BitmapCodec.kt.
 */
object Recompress {
    const val MIN_BYTES = 512 * 1024
    const val QUALITY = 85
    const val KEEP_RATIO = 0.8
    /** Never decode more than this many ARGB bytes (≈ 12 Mpx); the phone sends the original instead. */
    const val MAX_DECODE_BYTES = 48L * 1024 * 1024

    /** What [Codec.toJpeg] found. */
    sealed class Enc {
        class Jpeg(val bytes: ByteArray, val w: Int, val h: Int) : Enc()
        /** At least one pixel has alpha < 255. */
        object HasAlpha : Enc()
        /** Decode/encode failed or would not fit in memory. */
        object Failed : Enc()
    }

    interface Codec {
        /**
         * Decode [png] and encode it as JPEG [quality]. When [checkAlpha] is true the codec must
         * return [Enc.HasAlpha] if any decoded pixel is not fully opaque.
         */
        fun toJpeg(png: ByteArray, quality: Int, checkAlpha: Boolean): Enc
    }

    /** Result of [maybe]: the bytes to send plus why. [recompressed] = payload is a new JPEG. */
    class Out(val payload: ByteArray, val recompressed: Boolean, val why: String)

    /** PNG IHDR facts, or null if [b] is not a well-formed PNG head. */
    data class PngInfo(val w: Int, val h: Int, val colorType: Int, val hasTrns: Boolean)

    private val PNG_SIG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    fun pngInfo(b: ByteArray): PngInfo? {
        if (b.size < 33) return null
        for (i in PNG_SIG.indices) if (b[i] != PNG_SIG[i]) return null
        // first chunk must be IHDR (length 13)
        if (u32(b, 8) != 13L || b[12] != 'I'.code.toByte() || b[13] != 'H'.code.toByte() ||
            b[14] != 'D'.code.toByte() || b[15] != 'R'.code.toByte()) return null
        val w = u32(b, 16)
        val h = u32(b, 20)
        if (w <= 0 || h <= 0 || w > Int.MAX_VALUE || h > Int.MAX_VALUE) return null
        val ct = b[25].toInt() and 0xff
        return PngInfo(w.toInt(), h.toInt(), ct, hasTrnsBeforeIdat(b))
    }

    /** Walk the chunk list up to the first IDAT; true if a tRNS chunk precedes it. */
    private fun hasTrnsBeforeIdat(b: ByteArray): Boolean {
        var off = 8
        while (off + 8 <= b.size) {
            val len = u32(b, off)
            val t = String(b, off + 4, 4, Charsets.ISO_8859_1)
            if (t == "tRNS") return true
            if (t == "IDAT" || t == "IEND") return false
            val next = off.toLong() + 12L + len
            if (len < 0 || next > b.size) return false
            off = next.toInt()
        }
        return false
    }

    private fun u32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xff) shl 24) or ((b[o + 1].toLong() and 0xff) shl 16) or
            ((b[o + 2].toLong() and 0xff) shl 8) or (b[o + 3].toLong() and 0xff)

    /** The savings threshold: keep the JPEG only when it is ≤ 80% of the original (≥ 20% saved). */
    fun pays(origBytes: Int, jpegBytes: Int): Boolean =
        jpegBytes > 0 && jpegBytes.toDouble() <= KEEP_RATIO * origBytes

    /** Decoding w×h as ARGB_8888 fits the memory budget (and the caller's free heap, if known). */
    fun fitsMemory(w: Int, h: Int, freeHeap: Long = Long.MAX_VALUE): Boolean {
        val need = w.toLong() * h.toLong() * 4L
        return need in 1..MAX_DECODE_BYTES && need * 2L < freeHeap   // bitmap + encoder headroom
    }

    /** True when every ARGB pixel in [px][0, n) has alpha 0xFF. */
    fun allOpaque(px: IntArray, n: Int = px.size): Boolean {
        for (i in 0 until n) if ((px[i] ushr 24) != 0xFF) return false
        return true
    }

    /**
     * The decision. Returns the original unless every rule says the JPEG is safe and pays.
     * Blocking (decodes + encodes): call off the main thread, one image at a time.
     */
    fun maybe(bytes: ByteArray, codec: Codec, freeHeap: Long = Long.MAX_VALUE): Out {
        if (bytes.size < MIN_BYTES) return Out(bytes, false, "under ${MIN_BYTES / 1024} KiB")
        val info = pngInfo(bytes) ?: return Out(bytes, false, "not png")
        // sanity (Mac rule): a real PNG is never much bigger than its raw RGBA pixels
        if (info.w.toLong() * info.h.toLong() * 4L * 11L / 10L < bytes.size) return Out(bytes, false, "implausible dims")
        val checkAlpha = when (info.colorType) {
            0, 2 -> { if (info.hasTrns) return Out(bytes, false, "tRNS transparency"); false }
            4, 6 -> true
            else -> return Out(bytes, false, "palette/other color type ${info.colorType}")
        }
        if (!fitsMemory(info.w, info.h, freeHeap)) return Out(bytes, false, "too big to decode safely")
        return when (val e = runCatching { codec.toJpeg(bytes, QUALITY, checkAlpha) }.getOrElse { Enc.Failed }) {
            is Enc.HasAlpha -> Out(bytes, false, "has transparent pixels")
            is Enc.Failed -> Out(bytes, false, "encode failed")
            is Enc.Jpeg -> when {
                ImgFmt.sniff(e.bytes) != "jpeg" -> Out(bytes, false, "encoder output not jpeg")
                e.w != info.w || e.h != info.h -> Out(bytes, false, "dims changed")
                !pays(bytes.size, e.bytes.size) -> Out(bytes, false, "saves < 20% (${e.bytes.size}/${bytes.size})")
                else -> Out(e.bytes, true, "png ${bytes.size} → jpeg ${e.bytes.size}")
            }
        }
    }
}
