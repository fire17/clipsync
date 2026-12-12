package dev.fire17.clipsync.proto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest

class MsgTest {
    private fun keys(o: JSONObject) = o.keys().asSequence().toSortedSet()

    @Test fun authFrameFieldsExact() {
        val o = Msg.auth("ABCDEFGHIJKLMNOP", "nodeid123", "clipsync-0.1.1")
        assertEquals(sortedSetOf("v", "auth", "who", "app_version", "app_version_code"), keys(o))
        assertEquals(1, o.getInt("v"))
        assertEquals("ABCDEFGHIJKLMNOP", o.getString("auth"))
        assertEquals("nodeid123", o.getString("who"))
        assertEquals("clipsync-0.1.1", o.getString("app_version"))
        assertEquals(2147483647, o.getInt("app_version_code"))
    }

    @Test fun helloFrameFieldsExact() {
        val o = Msg.hello("nodeid123", "clipsync-0.1.1")
        assertEquals(sortedSetOf("v", "hello", "app_version", "app_version_code"), keys(o))
        assertEquals(1, o.getInt("v"))
        assertEquals("nodeid123", o.getString("hello"))
        assertEquals(2147483647L, o.getLong("app_version_code"))
        // the Mac's `_n(app_version_code)` must see an int, not a string
        assertTrue(o.get("app_version_code") is Int)
    }

    @Test fun pingPongEchoSameT() {
        val ping = Msg.ping(1734000000123L)
        assertEquals(sortedSetOf("type", "t"), keys(ping))
        assertEquals("ping", ping.getString("type"))
        val inbound = JSONObject("""{"type":"ping","t":1734000000123}""")
        val pong = Msg.pong(inbound.opt("t"))
        assertEquals(sortedSetOf("type", "t"), keys(pong))
        assertEquals("pong", pong.getString("type"))
        assertEquals(1734000000123L, pong.getLong("t"))
        // a float t from python time.time()*1000 is echoed unchanged too
        val f = Msg.pong(JSONObject("""{"type":"ping","t":1734000000123.5}""").opt("t"))
        assertEquals(1734000000123.5, f.getDouble("t"), 0.0)
        assertEquals(0, Msg.pong(null).getInt("t"))
        assertEquals("""{"t":"pong"}""", Msg.legacyPong().toString())
    }

    @Test fun clipFrameExact() {
        val o = Msg.clip("hello\nworld ✓ שלום")
        assertEquals(sortedSetOf("t", "text"), keys(o))
        assertEquals("clip", o.getString("t"))
        assertEquals("hello\nworld ✓ שלום", JSONObject(o.toString()).getString("text"))
    }

    @Test fun textSendableRules() {
        assertFalse(Msg.textSendable(null, false))
        assertFalse(Msg.textSendable("", false))
        assertFalse(Msg.textSendable("secret", sensitive = true))
        assertTrue(Msg.textSendable("x", false))
        assertTrue(Msg.textSendable("a".repeat(1_000_000), false))
        assertFalse(Msg.textSendable("a".repeat(1_000_001), false))
    }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test fun clipImgFrameIsValidJsonWithExactFields() {
        val img = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(300) { it.toByte() }
        val s = sha(img)
        val frame = Msg.clipImgFrame(img, "png", 968, 2249, s)
        val o = JSONObject(String(frame, Charsets.UTF_8))
        assertEquals(sortedSetOf("type", "fmt", "sha256", "w", "h", "data"), keys(o))
        assertEquals("clip_img", o.getString("type"))
        assertEquals("png", o.getString("fmt"))
        assertEquals(s, o.getString("sha256"))
        assertEquals(968, o.getInt("w"))
        assertEquals(2249, o.getInt("h"))
        val data = o.getString("data")
        assertFalse("NO_WRAP: no newlines", data.contains('\n') || data.contains('\r'))
        // python b64decode(validate=True) equivalent: strict decoder, then sha must match
        val back = java.util.Base64.getDecoder().decode(data)
        assertEquals(s, sha(back))
    }

    @Test fun clipImgFrameRefusesBadFmtOrSha() {
        val img = ByteArray(20)
        try { Msg.clipImgFrame(img, "bmp", 1, 1, "a".repeat(64)); fail() } catch (_: IllegalArgumentException) {}
        try { Msg.clipImgFrame(img, "png", 1, 1, "\"}x"); fail() } catch (_: IllegalArgumentException) {}
        try { Msg.clipImgFrame(img, "png", 1, 1, "A".repeat(64)); fail() } catch (_: IllegalArgumentException) {}
        // negative dims clamp to 0 ("0,0 if unknown")
        val o = JSONObject(String(Msg.clipImgFrame(img, "jpeg", -1, -1, "0".repeat(64))))
        assertEquals(0, o.getInt("w")); assertEquals(0, o.getInt("h"))
    }

    @Test fun parseToleratesJunk() {
        assertNull(Msg.parse(ByteArray(0)))
        assertNull(Msg.parse("not json".toByteArray()))
        assertNull(Msg.parse("[1,2]".toByteArray()))
        assertNotNull(Msg.parse("""{"type":"ota_offer","version":"9","version_code":99}""".toByteArray()))
    }

    @Test fun pairQrParse() {
        val q = PairQr.parse("""{"v":1,"node":"abc123","secret":"ABCDEFGHIJKLMNOP"}""")
        assertNotNull(q)
        assertEquals("abc123", q!!.node)
        assertEquals("ABCDEFGHIJKLMNOP", q.secret)
        assertFalse("toString must not leak the secret", q.toString().contains("ABCDEFGHIJKLMNOP"))
        assertNull(PairQr.parse("""{"v":2,"node":"abc","secret":"s"}"""))
        assertNull(PairQr.parse("""{"v":1,"node":"","secret":"s"}"""))
        assertNull(PairQr.parse("""{"v":1,"node":"abc"}"""))
        assertNull(PairQr.parse("garbage"))
        assertNull(PairQr.parse(null))
        assertNotNull(PairQr.parse("  {\"v\":1,\"node\":\"n\",\"secret\":\"s\"}\n"))
    }
}
