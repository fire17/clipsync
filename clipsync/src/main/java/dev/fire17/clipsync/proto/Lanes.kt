package dev.fire17.clipsync.proto

import org.json.JSONObject

/**
 * LANES v1 (clipsync-lab/macpatch/v3/PROTOCOL-lanes.md), the pure half: negotiation, lane
 * framing, the latest-wins apply rule, the prog-driven send window, liveness and the redial
 * ladder. No android.* and no iroh types, so the unit tests run the exact code that ships.
 *
 * Executable reference: macpatch/rig/lanes_client.py (proven against the v3 daemon over the
 * real n0 relay). Names below mirror it where it helps the cross-read.
 */
object Lanes {
    const val CAP = "lanes"

    /** 64 KiB: the write chunk on every lane (spec §2: never writeAll a big buffer). */
    const val CHUNK = 64 * 1024

    /** Receiver: one prog frame per this many payload bytes, never for the last byte (§3.1). */
    const val PROG_EVERY = 32 * 1024L

    /** Lane reset / stop codes (§4, §8). */
    const val RESET_SUPERSEDED = 1L
    const val RESET_STALLED = 2L

    /** A lane that moved no byte this long is reset alone; the link stays (§6). */
    const val LANE_STALL_MS = 30_000L

    /**
     * Sender: a receiver that never sends prog (an early build) — go unpaced after this (§3.1).
     * 10 s, not 3 s (0.2.1): on a throttled relay with 260–430 ms RTT the first 32 KiB + its prog
     * took > 3 s once (rig 05:58:56), and the lane dumped the rest unpaced. Applies only while NO
     * prog has been seen on the connection — see [SendWindow.unpaced].
     */
    const val NO_PROG_UNPACED_MS = 10_000L

    // ---- handshake budgets (§6 "Handshake timeouts"): separate, never folded into one ----
    const val DIAL_MS = 15_000L
    const val HELLO_WRITE_MS = 5_000L
    const val HELLO_REPLY_MS = 20_000L

    /** Phone pings this often while the screen is off (§6: ≤ 15 s is fine). */
    const val SCREEN_OFF_PING_MS = 15_000L

    /** A session that lived this long resets the redial ladder (§6). */
    const val HEALTHY_SESSION_MS = 20_000L

    /** True when the Mac's ok reply grants lanes for THIS connection (decided per connection). */
    fun granted(reply: JSONObject?, wanted: Boolean): Boolean {
        if (!wanted || reply == null) return false
        val caps = reply.optJSONArray("caps") ?: return false
        for (i in 0 until caps.length()) if (caps.optString(i) == CAP) return true
        return false
    }

    /** The Mac's terms (reply's "lanes" object), or null when lanes are not granted. */
    fun terms(reply: JSONObject?, wanted: Boolean): Terms? {
        if (!granted(reply, wanted)) return null
        return Terms.from(reply!!.optJSONObject("lanes"))
    }

    /**
     * Seconds/bytes from the reply (the Mac may tune them), clamped to sane ranges so a typo on
     * the Mac can never produce a 0 s death or a 2 GB allocation.
     */
    data class Terms(
        val pingMs: Long = 3_000L,
        val deadMs: Long = 10_000L,
        val imgMax: Int = ImgFmt.MAX_BYTES,
        val textLaneMin: Int = 16 * 1024,
        val textMax: Int = 4 * 1024 * 1024,
        val hdrMax: Int = 64 * 1024,
    ) {
        companion object {
            fun from(o: JSONObject?): Terms {
                val d = Terms()
                if (o == null) return d
                fun secs(k: String, def: Long, lo: Long, hi: Long): Long {
                    val v = o.optDouble(k, Double.NaN)
                    if (v.isNaN() || v <= 0.0) return def
                    return (v * 1000.0).toLong().coerceIn(lo, hi)
                }
                fun bytes(k: String, def: Int, lo: Int, hi: Int): Int {
                    val v = o.optLong(k, -1L)
                    if (v <= 0L) return def
                    return v.coerceIn(lo.toLong(), hi.toLong()).toInt()
                }
                val ping = secs("ping", d.pingMs, 500L, 60_000L)
                val dead = secs("dead", d.deadMs, 2_000L, 300_000L).coerceAtLeast(ping * 2)
                return Terms(
                    pingMs = ping,
                    deadMs = dead,
                    imgMax = bytes("img_max", d.imgMax, 1, 48 * 1024 * 1024),
                    textLaneMin = bytes("text_lane_min", d.textLaneMin, 1, 48 * 1024 * 1024),
                    textMax = bytes("text_max", d.textMax, 1, 48 * 1024 * 1024),
                    hdrMax = bytes("hdr_max", d.hdrMax, 64, 1024 * 1024),
                )
            }
        }
    }

    // ------------------------------------------------------------------ lane framing (§3)

    /** `[u32 BE header_len][header JSON]` — the head of a lane; the raw payload follows. */
    fun encodeHead(hdr: JSONObject): ByteArray = Wire.encode(hdr.toString().toByteArray(Charsets.UTF_8))

    /**
     * Image lane header. [orig] = (fmt, sha256, bytes) of the original when the payload was
     * recompressed — the same additive `orig` object the Mac sends (§3). The v3 Mac reads only
     * `type/seq/bytes/sha256/fmt` from a phone header and ignores unknown keys, so it is
     * informational there (logs/forward compat); dedup on both sides keys on what each side holds.
     */
    fun imgHeader(seq: Int, fmt: String, sha: String, w: Int, h: Int, bytes: Int,
                  orig: Triple<String, String, Int>? = null): JSONObject {
        require(ImgFmt.validFmt(fmt)) { "bad fmt" }
        val o = JSONObject().put("type", "img").put("v", 1).put("seq", seq).put("fmt", fmt)
            .put("sha256", sha).put("w", maxOf(w, 0)).put("h", maxOf(h, 0)).put("bytes", bytes)
        if (orig != null) {
            require(ImgFmt.validFmt(orig.first)) { "bad orig fmt" }
            o.put("orig", JSONObject().put("fmt", orig.first).put("sha256", orig.second).put("bytes", orig.third))
        }
        return o
    }

    fun textHeader(seq: Int, sha: String, bytes: Int): JSONObject =
        JSONObject().put("type", "text").put("v", 1).put("seq", seq).put("sha256", sha).put("bytes", bytes)

    /** A parsed, validated lane header. [origSha] is the Mac's pasteboard original (§7). */
    data class Header(
        val type: String,
        val seq: Int?,
        val bytes: Int,
        val sha: String,
        val fmt: String?,
        val origSha: String?,
    )

    sealed class Rx {
        /** A complete, verified item. */
        class Item(val header: Header, val payload: ByteArray) : Rx()
        /** Bad header / over cap / unknown type: the caller stop(2)s the stream. Link stays. */
        class Refused(val why: String) : Rx()
        /** Short read, sha or magic mismatch: discard silently. Link stays. */
        class Broken(val why: String) : Rx()
    }

    private val HEX64 = Regex("^[0-9a-f]{64}$")

    /** Validate a header JSON against the terms; null = refuse the lane. */
    fun parseHeader(raw: ByteArray, t: Terms): Header? {
        val o = Msg.parse(raw) ?: return null
        val type = o.optString("type", "")
        val n = o.optLong("bytes", -1L)
        val sha = o.optString("sha256", "").lowercase()
        if (!HEX64.matches(sha)) return null
        val seq = if (o.has("seq") && o.opt("seq") is Number) o.optInt("seq") else null
        return when (type) {
            "img" -> {
                val fmt = ImgFmt.normFmt(o.optString("fmt", "")) ?: return null
                if (n <= 0L || n > t.imgMax) return null
                val orig = o.optJSONObject("orig")?.optString("sha256", "")?.lowercase()?.takeIf { HEX64.matches(it) }
                Header("img", seq, n.toInt(), sha, fmt, orig)
            }
            "text" -> {
                if (n <= 0L || n > t.textMax) return null
                Header("text", seq, n.toInt(), sha, null, null)
            }
            else -> null   // unknown type: refuse the lane, keep the link (forward compatible)
        }
    }

    /**
     * Receive one lane (§3 receiver rules): 4-byte header length, header, then exactly `bytes`
     * payload bytes. [onBytes] is called after every chunk with the payload count so far — the
     * caller refreshes liveness and decides prog frames. Never throws for a protocol problem;
     * a transport exception (reset, closed) propagates to the caller, which discards the item.
     */
    suspend fun receive(
        t: Terms,
        readExact: suspend (Int) -> ByteArray,
        read: suspend (Int) -> ByteArray?,
        onBytes: (hdr: Header, got: Long, total: Long) -> Unit,
    ): Rx {
        val lenBytes = readExact(4)
        val hl = ((lenBytes[0].toLong() and 0xff) shl 24) or ((lenBytes[1].toLong() and 0xff) shl 16) or
            ((lenBytes[2].toLong() and 0xff) shl 8) or (lenBytes[3].toLong() and 0xff)
        if (hl < 1L || hl > t.hdrMax) return Rx.Refused("header length $hl")
        val hdr = parseHeader(readExact(hl.toInt()), t) ?: return Rx.Refused("bad header")
        val buf = ByteArray(hdr.bytes)
        var got = 0
        while (got < hdr.bytes) {
            val chunk = read(minOf(CHUNK, hdr.bytes - got)) ?: break
            if (chunk.isEmpty()) break
            if (chunk.size > hdr.bytes - got) return Rx.Broken("overlong payload")
            System.arraycopy(chunk, 0, buf, got, chunk.size)
            got += chunk.size
            onBytes(hdr, got.toLong(), hdr.bytes.toLong())
        }
        if (got != hdr.bytes) return Rx.Broken("short ${got}/${hdr.bytes}")
        if (Crypto.sha256Hex(buf) != hdr.sha) return Rx.Broken("sha mismatch")
        if (hdr.type == "img" && ImgFmt.sniff(buf) != hdr.fmt) return Rx.Broken("magic mismatch")
        return Rx.Item(hdr, buf)
    }

    /** Receiver: when to send `{"type":"prog"}` — every [PROG_EVERY] bytes, never on the last. */
    class ProgClock(private val every: Long = PROG_EVERY) {
        private var next = every
        fun due(got: Long, total: Long): Boolean {
            if (got >= total || got < next) return false
            next = got + every
            return true
        }
    }

    fun prog(seq: Int, got: Long): JSONObject = JSONObject().put("type", "prog").put("seq", seq).put("got", got)
    fun ack(seq: Int): JSONObject = JSONObject().put("type", "ack").put("seq", seq)

    // ------------------------------------------------------------------ send window (§3.1)

    /**
     * Sender side: `sent − got ≤ window`, `window = clamp(rate × 0.6 s, 32 KiB, 8 MiB)`, rate an
     * EWMA of `got` growth per second (64 KiB before the first prog). One per connection: the
     * rate describes the path, not the item. Thread-safe.
     */
    class SendWindow(
        private val windowS: Double = 0.6,
        private val min: Long = 32 * 1024L,
        private val start: Long = 64 * 1024L,
        private val max: Long = 8L shl 20,
    ) {
        private var rate: Double? = null
        private var lastAt = 0L
        private var lastSeq = -1
        private var lastGot = 0L
        private val got = HashMap<Int, Long>()
        /** Any prog ever seen on this connection (the Mac's `link.prog_seen`); never reset by [forget]. */
        private var progSeen = false

        @Synchronized
        fun onProg(seq: Int, g: Long, nowMs: Long) {
            progSeen = true
            if (g <= (got[seq] ?: 0L)) return
            if (lastSeq == seq && nowMs - lastAt > 50L) {
                val inst = (g - lastGot) * 1000.0 / (nowMs - lastAt)
                rate = rate?.let { 0.7 * it + 0.3 * inst } ?: inst
            }
            if (lastSeq != seq || nowMs - lastAt > 50L) { lastAt = nowMs; lastSeq = seq; lastGot = g }
            got[seq] = g
        }

        @Synchronized fun gotOf(seq: Int): Long = got[seq] ?: 0L
        @Synchronized fun sawProg(seq: Int): Boolean = got.containsKey(seq)
        @Synchronized fun progSeen(): Boolean = progSeen

        /**
         * Per-CONNECTION pacing decision (same rule as the Mac's `prog_seen`): once the receiver
         * has sent any prog on this connection it is a prog-sending build, so a lane NEVER goes
         * unpaced — a slow prog only shrinks the window. Only a connection that has never shown a
         * prog falls back, after [graceMs] with bytes in flight and still no prog for [seq].
         */
        @Synchronized
        fun unpaced(seq: Int, sentBytes: Long, elapsedMs: Long, graceMs: Long = NO_PROG_UNPACED_MS): Boolean =
            !progSeen && !got.containsKey(seq) && sentBytes > 0L && elapsedMs > graceMs
        @Synchronized fun forget(seq: Int) { got.remove(seq) }

        @Synchronized
        fun window(): Long {
            val r = rate ?: return start
            return (r * windowS).toLong().coerceIn(min, max)
        }

        /** Bytes the sender may hand QUIC now for [seq] after [sent] payload bytes. */
        fun room(seq: Int, sent: Long): Long = window() - (sent - gotOf(seq))
    }

    // ------------------------------------------------------------------ apply rule (§4)

    /**
     * Latest wins, per connection: a seq'd item applies only if newer than every item already
     * applied; no seq (legacy) always applies. An older image finishing after a newer text never
     * overwrites the clipboard. Thread-safe.
     */
    class ApplyGate {
        private var last = 0
        @Synchronized
        fun admit(seq: Int?): Boolean {
            if (seq == null) return true
            if (seq <= last) return false
            last = seq
            return true
        }
        @Synchronized fun highest(): Int = last
    }

    // ------------------------------------------------------------------ liveness (§6)

    /**
     * Phone death rule: dead after `dead` with no inbound frame / lane byte AND no new QUIC
     * datagram (relay included); a link whose QUIC still moves but whose app frames stopped dies
     * at 3 × dead.
     */
    fun dead(nowMs: Long, lastAppRxMs: Long, lastQuicRxMs: Long, deadMs: Long): Boolean {
        val app = nowMs - lastAppRxMs
        if (app > 3 * deadMs) return true
        return app > deadMs && nowMs - lastQuicRxMs > deadMs
    }

    // ------------------------------------------------------------------ redial ladder (§6)

    /**
     * 0 s, then 1, 2, 4, 8, 15 s (and the screen-off long tail of [Backoff]); reset after a
     * session that lived ≥ [HEALTHY_SESSION_MS]. A timeout or a death is followed by an
     * immediate redial; only repeated failures wait.
     */
    class Ladder {
        var fails = 0; private set

        private fun next(screenOn: Boolean): Long {
            val w = if (fails == 0) 0L else Backoff.forAttempt(fails, screenOn)
            fails++
            return w
        }

        /** A dial / handshake failed: how long to wait before the next one. */
        @Synchronized fun onDialFailed(screenOn: Boolean): Long = next(screenOn)

        /** A session ended after [livedMs]: how long to wait before redialing. */
        @Synchronized
        fun onSessionEnded(livedMs: Long, screenOn: Boolean): Long {
            if (livedMs >= HEALTHY_SESSION_MS) fails = 0
            return next(screenOn)
        }

        /** A live session crossed the healthy mark: the next death redials at once. */
        @Synchronized fun onHealthy() { fails = 0 }
    }
}
