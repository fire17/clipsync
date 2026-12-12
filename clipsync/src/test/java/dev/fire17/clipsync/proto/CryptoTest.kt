package dev.fire17.clipsync.proto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CryptoTest {
    // RFC 4231 test case 2: key "Jefe", data "what do ya want for nothing?"
    @Test fun hmacMatchesRfc4231() {
        assertEquals("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            Crypto.hmacHex("Jefe", "what do ya want for nothing?"))
    }

    // Pinned vector computed with the Mac's own formula:
    // python3 -c 'import hmac,hashlib;print(hmac.new(b"ABCDEFGHIJKLMNOP", b"<node>", hashlib.sha256).hexdigest())'
    @Test fun proofMatchesMacPairProof() {
        val secret = "ABCDEFGHIJKLMNOP"
        val node = "ae58ff8833241ac82d6ff7611046ed67b5072d142c588d0063e942d9a75502b6"
        val expect = MAC_PROOF
        assertEquals(expect, Crypto.hmacHex(secret, node))
        assertTrue(Crypto.proofOk(secret, node, expect))
        assertTrue("case-insensitive like the keyboard", Crypto.proofOk(secret, node, expect.uppercase()))
    }

    @Test fun proofRejects() {
        val secret = "ABCDEFGHIJKLMNOP"
        val node = "nodeA"
        val good = Crypto.hmacHex(secret, node)
        assertFalse(Crypto.proofOk(secret, node, null))
        assertFalse(Crypto.proofOk(secret, node, ""))
        assertFalse("other node", Crypto.proofOk(secret, "nodeB", good))
        assertFalse("other secret", Crypto.proofOk("ZZZZZZZZZZZZZZZZ", node, good))
        val flipped = good.substring(0, 63) + (if (good[63] == '0') '1' else '0')
        assertFalse(Crypto.proofOk(secret, node, flipped))
        assertFalse("truncated", Crypto.proofOk(secret, node, good.dropLast(2)))
    }

    @Test fun constEq() {
        assertTrue(Crypto.constEq("abc", "abc"))
        assertFalse(Crypto.constEq("abc", "abd"))
        assertFalse(Crypto.constEq("abc", "ab"))
        assertTrue(Crypto.constEq("", ""))
    }

    @Test fun clipKeyIsFirst16HexOfSha256Utf8() {
        // sha256("hello") = 2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824
        assertEquals("2cf24dba5fb0a30e", Crypto.clipKey("hello"))
        assertEquals(16, Crypto.clipKey("").length)
        // sha256("") = e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855
        assertEquals("e3b0c44298fc1c14", Crypto.clipKey(""))
        // UTF-8, not UTF-16
        assertEquals(Crypto.sha256Hex("שלום".toByteArray(Charsets.UTF_8)).take(16), Crypto.clipKey("שלום"))
        assertNotEquals(Crypto.clipKey("a"), Crypto.clipKey("a "))
    }

    @Test fun sha256HexIsLowercase64() {
        val h = Crypto.sha256Hex(byteArrayOf(1, 2, 3))
        assertEquals(64, h.length)
        assertTrue(h.all { it in '0'..'9' || it in 'a'..'f' })
    }

    companion object {
        const val MAC_PROOF = "35960f90e019efcf3526bad49bcacf9f09558bf7c66e8fa82b72cf46b1d1aa99"
    }
}
