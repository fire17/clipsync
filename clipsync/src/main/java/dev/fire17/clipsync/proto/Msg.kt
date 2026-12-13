package dev.fire17.clipsync.proto

import org.json.JSONObject

/**
 * Every frame this app writes, with the exact field names of notes/ccvoice-protocol.md.
 * `app_version_code` is 2147483647 so the Mac's OTA logic says "phone already current" and
 * never offers the keyboard APK (§6.4).
 */
object Msg {
    const val APP_VERSION_CODE = Int.MAX_VALUE   // 2147483647
    const val MAX_CLIP_CHARS = 1_000_000

    /** First frame of a pairing session. Carries the one-time secret; never logged. */
    fun auth(secret: String, ownNodeId: String, appVersion: String, caps: List<String> = emptyList()): JSONObject =
        withCaps(JSONObject()
            .put("v", 1).put("auth", secret).put("who", ownNodeId)
            .put("app_version", appVersion).put("app_version_code", APP_VERSION_CODE), caps)

    /** First frame of every later session. */
    fun hello(ownNodeId: String, appVersion: String, caps: List<String> = emptyList()): JSONObject =
        withCaps(JSONObject()
            .put("v", 1).put("hello", ownNodeId)
            .put("app_version", appVersion).put("app_version_code", APP_VERSION_CODE), caps)

    /** LANES v1 §1: `"caps":["lanes"]` on the first frame (hello OR auth). Empty = the v2 frame, byte for byte. */
    private fun withCaps(o: JSONObject, caps: List<String>): JSONObject {
        if (caps.isNotEmpty()) o.put("caps", org.json.JSONArray(caps))
        return o
    }

    fun ping(t: Long): JSONObject = JSONObject().put("type", "ping").put("t", t)

    /** Answer to `{"type":"ping","t":X}` — echoes the SAME t (whatever JSON type it had). */
    fun pong(t: Any?): JSONObject = JSONObject().put("type", "pong").put("t", t ?: 0)

    /** Answer to the legacy `{"t":"ping"}`. */
    fun legacyPong(): JSONObject = JSONObject().put("t", "pong")

    /** `{"t":"clip","text":…}`; lanes sessions add the per-connection `seq` (LANES §4). */
    fun clip(text: String, seq: Int? = null): JSONObject =
        JSONObject().put("t", "clip").put("text", text).also { if (seq != null) it.put("seq", seq) }

    /** Should a phone text clip be sent at all (before dedup)? */
    fun textSendable(text: String?, sensitive: Boolean): Boolean =
        !sensitive && !text.isNullOrEmpty() && text.length <= MAX_CLIP_CHARS

    /**
     * The `clip_img` frame as UTF-8 BYTES, built around the base64 bytes (no giant String):
     * `{"type":"clip_img","fmt":..,"sha256":..,"w":..,"h":..,"data":"<base64 NO_WRAP>"}`.
     * fmt must be one of the four literals and sha plain lowercase hex — validated here, since
     * both are interpolated raw.
     */
    fun clipImgFrame(bytes: ByteArray, fmt: String, w: Int, h: Int, sha: String): ByteArray {
        require(ImgFmt.validFmt(fmt)) { "bad fmt" }
        require(sha.length == 64 && sha.all { it in '0'..'9' || it in 'a'..'f' }) { "bad sha" }
        // java.util.Base64 basic encoder = RFC 4648, no line breaks (== android Base64.NO_WRAP).
        val b64 = java.util.Base64.getEncoder().encode(bytes)
        val head = ("{\"type\":\"clip_img\",\"fmt\":\"$fmt\",\"sha256\":\"$sha\"," +
            "\"w\":${maxOf(w, 0)},\"h\":${maxOf(h, 0)},\"data\":\"").toByteArray(Charsets.UTF_8)
        val tail = "\"}".toByteArray(Charsets.UTF_8)
        val out = ByteArray(head.size + b64.size + tail.size)
        System.arraycopy(head, 0, out, 0, head.size)
        System.arraycopy(b64, 0, out, head.size, b64.size)
        System.arraycopy(tail, 0, out, head.size + b64.size, tail.size)
        return out
    }

    /** Parse a frame body; null for empty / non-JSON / non-object (ignored, link kept). */
    fun parse(raw: ByteArray): JSONObject? =
        if (raw.isEmpty()) null else runCatching { JSONObject(String(raw, Charsets.UTF_8)) }.getOrNull()
}

/**
 * The Mac's pairing QR: `{"v":1,"node":"<mac node id>","secret":"<one-time code>"}`.
 * toString() never prints the secret.
 */
class PairQr private constructor(val node: String, val secret: String) {
    override fun toString(): String = "PairQr(node=${node.take(12)}…, secret=<redacted>)"

    companion object {
        fun parse(text: String?): PairQr? {
            val o = runCatching { JSONObject((text ?: return null).trim()) }.getOrNull() ?: return null
            if (o.optInt("v", -1) != 1) return null
            val node = o.optString("node", "").trim()
            val secret = o.optString("secret", "")
            if (node.isEmpty() || secret.isEmpty()) return null
            return PairQr(node, secret)
        }
    }
}
