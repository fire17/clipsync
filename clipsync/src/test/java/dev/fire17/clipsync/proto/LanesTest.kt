package dev.fire17.clipsync.proto

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class LanesTest {
    // ------------------------------------------------------------ negotiation (§1)

    private val grantReply = JSONObject("""{"ok":true,"name":"mac","caps":["lanes"],
        "lanes":{"v":1,"ping":3.0,"dead":10.0,"img_max":8388608,"text_lane_min":16384,"text_max":4194304,"hdr_max":65536}}""")

    @Test fun helloCarriesCapsOnlyWhenAsked() {
        val withCaps = Msg.hello("node", "clipsync-0.2.0", listOf("lanes"))
        assertEquals(JSONArray(listOf("lanes")).toString(), withCaps.getJSONArray("caps").toString())
        val plain = Msg.hello("node", "clipsync-0.2.0")
        assertFalse(plain.has("caps"))
        assertEquals(setOf("v", "hello", "app_version", "app_version_code"), plain.keys().asSequence().toSet())
    }

    @Test fun authCarriesCaps() {
        val a = Msg.auth("SECRET", "node", "clipsync-0.2.0", listOf("lanes"))
        assertEquals("lanes", a.getJSONArray("caps").getString(0))
        assertEquals("SECRET", a.getString("auth"))
    }

    @Test fun grantedOnlyWhenReplyCapsContainLanes() {
        assertTrue(Lanes.granted(grantReply, wanted = true))
        assertFalse("we did not ask", Lanes.granted(grantReply, wanted = false))
        assertFalse("old Mac: plain ok", Lanes.granted(JSONObject("""{"ok":true,"name":"mac"}"""), true))
        assertFalse(Lanes.granted(JSONObject("""{"ok":true,"caps":["other"]}"""), true))
        assertFalse(Lanes.granted(JSONObject("""{"ok":true,"caps":"lanes"}"""), true))
        assertFalse(Lanes.granted(null, true))
        assertTrue("unknown caps ignored", Lanes.granted(JSONObject("""{"ok":true,"caps":["x","lanes"]}"""), true))
    }

    @Test fun termsFromReply() {
        val t = Lanes.terms(grantReply, true)!!
        assertEquals(3_000L, t.pingMs)
        assertEquals(10_000L, t.deadMs)
        assertEquals(8 * 1024 * 1024, t.imgMax)
        assertEquals(16 * 1024, t.textLaneMin)
        assertEquals(4 * 1024 * 1024, t.textMax)
        assertEquals(64 * 1024, t.hdrMax)
        assertNull(Lanes.terms(JSONObject("""{"ok":true}"""), true))
    }

    @Test fun termsUseMacValuesAndClampNonsense() {
        val tuned = Lanes.Terms.from(JSONObject("""{"ping":2.5,"dead":7}"""))
        assertEquals(2_500L, tuned.pingMs); assertEquals(7_000L, tuned.deadMs)
        val bad = Lanes.Terms.from(JSONObject("""{"ping":0,"dead":-1,"img_max":99999999999,"hdr_max":1}"""))
        assertEquals(3_000L, bad.pingMs); assertEquals(10_000L, bad.deadMs)
        assertEquals(48 * 1024 * 1024, bad.imgMax)
        assertEquals(64, bad.hdrMax)
        val deadBelowPing = Lanes.Terms.from(JSONObject("""{"ping":3,"dead":2}"""))
        assertTrue(deadBelowPing.deadMs >= 2 * deadBelowPing.pingMs)
        assertEquals(Lanes.Terms(), Lanes.Terms.from(null))
    }

    // ------------------------------------------------------------ lane framing (§3)

    private fun png(n: Int): ByteArray {
        val b = ByteArray(n) { (it * 31).toByte() }
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(b)
        return b
    }

    /** A fake RecvStream: readExact/read over a byte array, read() returning ≤ [maxChunk]. */
    private class Src(bytes: ByteArray, val maxChunk: Int = 7000) {
        val inp = ByteArrayInputStream(bytes)
        suspend fun readExact(n: Int): ByteArray {
            val b = inp.readNBytes(n); if (b.size != n) throw java.io.EOFException("short"); return b
        }
        suspend fun read(n: Int): ByteArray? { val b = inp.readNBytes(minOf(n, maxChunk)); return if (b.isEmpty()) null else b }
    }

    private fun lane(hdr: JSONObject, payload: ByteArray) = Lanes.encodeHead(hdr) + payload

    @Test fun headerBytesMatchSpecExample() {
        val h = Lanes.imgHeader(7, "png", "a".repeat(64), 10, 20, 1234)
        val enc = Lanes.encodeHead(h)
        val body = h.toString().toByteArray(Charsets.UTF_8)
        assertArrayEquals(Wire.header(body.size), enc.copyOfRange(0, 4))
        val o = JSONObject(String(enc, 4, enc.size - 4, Charsets.UTF_8))
        assertEquals("img", o.getString("type")); assertEquals(1, o.getInt("v")); assertEquals(7, o.getInt("seq"))
        assertEquals("png", o.getString("fmt")); assertEquals(1234, o.getInt("bytes"))
    }

    @Test fun receiveRoundTripImageWithProgCallbacks() = runBlocking {
        val p = png(200_000)
        val sha = Crypto.sha256Hex(p)
        val src = Src(lane(Lanes.imgHeader(3, "png", sha, 1, 1, p.size), p))
        val clock = Lanes.ProgClock()
        val progs = mutableListOf<Long>()
        val r = Lanes.receive(Lanes.Terms(), src::readExact, src::read) { h, got, total ->
            assertEquals(3, h.seq)
            if (clock.due(got, total)) progs += got
        }
        assertTrue(r is Lanes.Rx.Item)
        r as Lanes.Rx.Item
        assertArrayEquals(p, r.payload)
        assertEquals("png", r.header.fmt)
        assertTrue("prog roughly every 32 KiB", progs.size in 5..7)
        assertTrue("never a prog for the last byte", progs.all { it < p.size })
        progs.zipWithNext().forEach { (a, b) -> assertTrue(b - a >= Lanes.PROG_EVERY) }
    }

    @Test fun receiveCarriesOrigShaOfRecompressedImage() = runBlocking {
        val j = ByteArray(5000) { 1 }.also { byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()).copyInto(it) }
        val hdr = Lanes.imgHeader(1, "jpeg", Crypto.sha256Hex(j), 0, 0, j.size)
            .put("orig", JSONObject().put("fmt", "png").put("sha256", "B".repeat(64)).put("bytes", 99999))
        val src = Src(lane(hdr, j))
        val r = Lanes.receive(Lanes.Terms(), src::readExact, src::read) { _, _, _ -> } as Lanes.Rx.Item
        assertEquals("b".repeat(64), r.header.origSha)
    }

    @Test fun receiveTextLane() = runBlocking {
        val t = "x".repeat(20_000).toByteArray()
        val src = Src(lane(Lanes.textHeader(9, Crypto.sha256Hex(t), t.size), t))
        val r = Lanes.receive(Lanes.Terms(), src::readExact, src::read) { _, _, _ -> } as Lanes.Rx.Item
        assertEquals("text", r.header.type); assertEquals(9, r.header.seq)
    }

    @Test fun shaMismatchIsBrokenNotFatal() = runBlocking {
        val p = png(5000)
        val src = Src(lane(Lanes.imgHeader(1, "png", "0".repeat(64), 0, 0, p.size), p))
        assertTrue(Lanes.receive(Lanes.Terms(), src::readExact, src::read) { _, _, _ -> } is Lanes.Rx.Broken)
    }

    @Test fun magicMismatchIsBroken() = runBlocking {
        val p = png(5000)
        val src = Src(lane(Lanes.imgHeader(1, "jpeg", Crypto.sha256Hex(p), 0, 0, p.size), p))
        assertTrue(Lanes.receive(Lanes.Terms(), src::readExact, src::read) { _, _, _ -> } is Lanes.Rx.Broken)
    }

    @Test fun shortPayloadIsBroken() = runBlocking {
        val p = png(5000)
        val full = lane(Lanes.imgHeader(1, "png", Crypto.sha256Hex(p), 0, 0, p.size), p)
        val src = Src(full.copyOfRange(0, full.size - 100))
        val r = Lanes.receive(Lanes.Terms(), src::readExact, src::read) { _, _, _ -> }
        assertTrue(r is Lanes.Rx.Broken)
    }

    @Test fun refusedHeaders() = runBlocking {
        fun rx(bytes: ByteArray) = runBlocking { val s = Src(bytes); Lanes.receive(Lanes.Terms(), s::readExact, s::read) { _, _, _ -> } }
        // header length 0 and > hdr_max
        assertTrue(rx(byteArrayOf(0, 0, 0, 0)) is Lanes.Rx.Refused)
        assertTrue(rx(Wire.header(64 * 1024 + 1)) is Lanes.Rx.Refused)
        // over img_max
        val over = Lanes.imgHeader(1, "png", "a".repeat(64), 0, 0, 1).put("bytes", 8 * 1024 * 1024 + 1)
        assertTrue(rx(Lanes.encodeHead(over)) is Lanes.Rx.Refused)
        // unknown type, bad sha, bad fmt, junk JSON
        assertTrue(rx(Lanes.encodeHead(JSONObject("""{"type":"video","bytes":5,"sha256":"${"a".repeat(64)}"}"""))) is Lanes.Rx.Refused)
        assertTrue(rx(Lanes.encodeHead(JSONObject("""{"type":"img","fmt":"png","bytes":5,"sha256":"xyz"}"""))) is Lanes.Rx.Refused)
        assertTrue(rx(Lanes.encodeHead(JSONObject("""{"type":"img","fmt":"bmp","bytes":5,"sha256":"${"a".repeat(64)}"}"""))) is Lanes.Rx.Refused)
        assertTrue(rx(Wire.encode("not json".toByteArray())) is Lanes.Rx.Refused)
    }

    @Test fun imgHeaderRejectsBadFmt() {
        try { Lanes.imgHeader(1, "bmp", "a".repeat(64), 0, 0, 1); throw AssertionError("accepted bmp") } catch (_: IllegalArgumentException) {}
    }

    // ------------------------------------------------------------ prog clock + window (§3.1)

    @Test fun progClock() {
        val c = Lanes.ProgClock(32)
        assertFalse(c.due(10, 100)); assertTrue(c.due(32, 100)); assertFalse(c.due(40, 100))
        assertTrue(c.due(70, 100)); assertFalse("never on the last byte", c.due(100, 100))
    }

    @Test fun windowStartsAt64KiBAndTracksRate() {
        val w = Lanes.SendWindow()
        assertEquals(64 * 1024L, w.window())
        assertEquals(64 * 1024L, w.room(1, 0))
        // 100 KB/s path: prog grows 10 KB per 100 ms
        var t = 1_000L
        for (i in 1..20) { w.onProg(1, i * 10_000L, t); t += 100 }
        val win = w.window()
        assertTrue("≈ 0.6 s of 100 KB/s, floor 32 KiB: $win", win in 32 * 1024L..80_000L)
        assertEquals(win - (300_000L - 200_000L), w.room(1, 300_000L))
    }

    @Test fun windowClampsFastPathAndIgnoresStaleProg() {
        val w = Lanes.SendWindow()
        w.onProg(2, 1_000_000L, 0); w.onProg(2, 101_000_000L, 1_000)  // 100 MB/s
        assertEquals(8L shl 20, w.window())
        w.onProg(2, 5, 2_000)   // stale / lower got: ignored
        assertEquals(101_000_000L, w.gotOf(2))
        assertTrue(w.sawProg(2)); w.forget(2); assertFalse(w.sawProg(2))
    }

    @Test fun unpacedOnlyOnAConnectionThatNeverSentProg() {
        val w = Lanes.SendWindow()
        assertEquals(10_000L, Lanes.NO_PROG_UNPACED_MS)
        // fresh connection, first lane: no fallback inside the 10 s grace (the 3 s rig miss)
        assertFalse("nothing sent yet", w.unpaced(1, 0L, 60_000L))
        assertFalse("3.5 s without prog is still paced", w.unpaced(1, 65_536L, 3_500L))
        assertFalse(w.unpaced(1, 65_536L, 10_000L))
        assertTrue("> grace and never any prog → early build, unpaced", w.unpaced(1, 65_536L, 10_001L))
        // the first prog arrives late: from now on this CONNECTION never goes unpaced
        w.onProg(1, 32_768L, 11_000L)
        assertTrue(w.progSeen())
        assertFalse(w.unpaced(1, 200_000L, 60_000L))
        w.forget(1)
        assertTrue("progSeen survives forget(seq)", w.progSeen())
        assertFalse("next lane: slow prog only shrinks the window", w.unpaced(2, 65_536L, 120_000L))
        // a stale/duplicate prog still counts as proof the receiver speaks prog
        val w2 = Lanes.SendWindow()
        w2.onProg(5, 0L, 0L)
        assertTrue(w2.progSeen()); assertFalse(w2.unpaced(6, 65_536L, 60_000L))
    }

    // ------------------------------------------------------------ apply rule (§4)

    @Test fun latestWins() {
        val g = Lanes.ApplyGate()
        assertTrue(g.admit(1))        // image lane starts (seq 1)
        assertTrue(g.admit(2))        // text copied after it lands first... (seq 2)
        assertFalse("older image finishing later must not apply", g.admit(1))
        assertFalse(g.admit(2))       // duplicate
        assertTrue("legacy (no seq) always applies", g.admit(null))
        assertTrue(g.admit(5)); assertEquals(5, g.highest())
    }

    // ------------------------------------------------------------ liveness (§6)

    @Test fun deathRule() {
        val dead = 10_000L
        assertFalse(Lanes.dead(20_000, 15_000, 0, dead))                    // frames recent
        assertTrue(Lanes.dead(20_000, 9_000, 9_000, dead))                  // 11 s total silence
        assertFalse("QUIC still moving (relay holding a ping)", Lanes.dead(20_000, 9_000, 19_000, dead))
        assertTrue("hung app, QUIC acks only: dies at 3x", Lanes.dead(41_000, 10_000, 40_900, dead))
        assertFalse(Lanes.dead(39_000, 10_000, 38_900, dead))
    }

    // ------------------------------------------------------------ ladder (§6)

    @Test fun ladderFirstRetryImmediateThenBacksOff() {
        val l = Lanes.Ladder()
        assertEquals(listOf(0L, 1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 15_000L),
            (1..7).map { l.onDialFailed(screenOn = true) })
    }

    @Test fun ladderResetsAfterHealthySession() {
        val l = Lanes.Ladder()
        repeat(4) { l.onDialFailed(true) }
        assertEquals("a session that lived ≥ 20 s redials at once", 0L, l.onSessionEnded(25_000, true))
        assertEquals(1_000L, l.onDialFailed(true))
        val l2 = Lanes.Ladder()
        assertEquals(0L, l2.onSessionEnded(500, true))
        assertEquals("short sessions climb", 1_000L, l2.onSessionEnded(500, true))
        l2.onHealthy()
        assertEquals(0L, l2.onSessionEnded(500, true))
    }

    @Test fun handshakeBudgetsAreSeparateAndMatchSpec() {
        assertEquals(15_000L, Lanes.DIAL_MS)
        assertEquals(20_000L, Lanes.HELLO_REPLY_MS)
        assertTrue(Lanes.HELLO_WRITE_MS in 1_000L..10_000L)
    }

    @Test fun clipCarriesSeqOnlyOnLanes() {
        assertFalse(Msg.clip("hi").has("seq"))
        assertEquals(9, Msg.clip("hi", 9).getInt("seq"))
        assertNotNull(Lanes.ack(3)); assertEquals("ack", Lanes.ack(3).getString("type"))
        assertEquals(65536L, Lanes.prog(2, 65536).getLong("got"))
    }
}
