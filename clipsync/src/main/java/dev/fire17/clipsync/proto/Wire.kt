package dev.fire17.clipsync.proto

/**
 * CC Voice Sync framing (notes/ccvoice-protocol.md §1.1): `[u32 big-endian length][UTF-8 JSON]`.
 * The 48 MiB ceiling is shared with the Mac (`MAX_FRAME_BYTES`); a larger length means the stream
 * is desynced or hostile and the link must be dropped, never allocated.
 *
 * Pure JVM on purpose: no android.* imports, so the unit tests exercise the exact code that runs.
 */
object Wire {
    const val ALPN_STR = "ccvoice-sync/1"
    val ALPN: ByteArray get() = ALPN_STR.toByteArray(Charsets.UTF_8)

    const val MAX_FRAME_BYTES = 48 * 1024 * 1024

    class FrameTooLarge(val n: Long) : IllegalStateException("frame too large: $n")

    /** 4-byte big-endian length prefix. */
    fun header(n: Int): ByteArray {
        require(n >= 0) { "negative length" }
        return byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())
    }

    /**
     * Length from a 4-byte header, read as UNSIGNED. Anything over [MAX_FRAME_BYTES] throws
     * (a header with the top bit set is a ~2-4 GB length, not a negative one).
     */
    fun lengthOf(h: ByteArray): Int {
        require(h.size == 4) { "header must be 4 bytes" }
        val n = ((h[0].toLong() and 0xff) shl 24) or ((h[1].toLong() and 0xff) shl 16) or
            ((h[2].toLong() and 0xff) shl 8) or (h[3].toLong() and 0xff)
        if (n > MAX_FRAME_BYTES) throw FrameTooLarge(n)
        return n.toInt()
    }

    /** Header + body in one array (tests, small frames). The live writer sends the two parts
     *  as two contiguous writes under one mutex instead, to avoid copying big frames. */
    fun encode(payload: ByteArray): ByteArray {
        if (payload.size > MAX_FRAME_BYTES) throw FrameTooLarge(payload.size.toLong())
        val out = ByteArray(4 + payload.size)
        System.arraycopy(header(payload.size), 0, out, 0, 4)
        System.arraycopy(payload, 0, out, 4, payload.size)
        return out
    }

    /**
     * Reads one frame through [readExact]. A zero length is an empty frame (ignored upstream).
     * The body is read in pieces of at most [slice] bytes so the caller can see progress on a big frame.
     */
    suspend fun readFrame(readExact: suspend (Int) -> ByteArray, slice: Int = Int.MAX_VALUE): ByteArray {
        require(slice > 0) { "slice must be positive" }
        val n = lengthOf(readExact(4))
        if (n == 0) return ByteArray(0)
        if (n <= slice) return readExact(n)
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val want = minOf(slice, n - off)
            val part = readExact(want)
            check(part.size == want) { "short read: ${part.size} of $want" }
            System.arraycopy(part, 0, out, off, want)
            off += want
        }
        return out
    }
}
