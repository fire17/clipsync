package dev.fire17.clipsync.link

/**
 * Remembers what WE just applied to the phone clipboard from the Mac (text clipKey or image sha256),
 * so the clipboard listener firing on our own setPrimaryClip never sends it back (protocol §6.2).
 *
 * Complements Link.lastClipHash, which is a single slot: an outbound send finishing between the
 * inbound frame and the listener's echo would overwrite it and let the echo through. Entries live
 * [ttlMs] (not consumed on first hit: some OEM clipboards fire the listener twice). Short on purpose:
 * the echo lands within ~1 s, and a long TTL would swallow a genuine re-copy of the same content.
 * Pure JVM.
 */
class EchoGuard(private val ttlMs: Long = TTL_MS, private val max: Int = 32) {
    private val seen = LinkedHashMap<String, Long>()

    @Synchronized
    fun markApplied(hash: String, now: Long) {
        seen.remove(hash)
        seen[hash] = now
        while (seen.size > max) seen.remove(seen.keys.first())
    }

    @Synchronized
    fun isEcho(hash: String, now: Long): Boolean {
        val at = seen[hash] ?: return false
        if (now - at > ttlMs) { seen.remove(hash); return false }
        return true
    }

    @Synchronized
    fun clear() = seen.clear()

    companion object { const val TTL_MS = 10_000L }
}
