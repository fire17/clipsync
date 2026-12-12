package dev.fire17.clipsync.proto

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Hashes and the pairing proof. Pure JVM. The pairing secret is only ever a parameter here. */
object Crypto {
    private fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) {
            val v = x.toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return sb.toString()
    }
    private val HEX = "0123456789abcdef".toCharArray()

    fun sha256Hex(b: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(b))

    /** Text-clip dedup key, exactly the keyboard's: first 16 hex chars of sha256(utf8). */
    fun clipKey(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8)).take(16)

    /** HMAC-SHA256(key = secret utf8, msg = node id utf8) as lowercase hex (Mac `pair_proof`). */
    fun hmacHex(key: String, msg: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return hex(mac.doFinal(msg.toByteArray(Charsets.UTF_8)))
    }

    /** Constant-time string compare (no early exit on the first differing char). */
    fun constEq(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var r = 0
        for (i in a.indices) r = r or (a[i].code xor b[i].code)
        return r == 0
    }

    /** Does the Mac's pairing reply prove it holds the one-time secret? */
    fun proofOk(secret: String, ownNodeId: String, proof: String?): Boolean {
        val p = proof?.lowercase() ?: return false
        if (p.isEmpty()) return false
        return constEq(p, hmacHex(secret, ownNodeId))
    }
}
