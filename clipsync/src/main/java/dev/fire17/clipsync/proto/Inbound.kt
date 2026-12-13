package dev.fire17.clipsync.proto

/**
 * Mac → phone image files (served by ui/InboundImageProvider to the clipboard). Pure JVM.
 * Only files named `<64 lowercase hex sha256>.<png|jpeg|gif|webp>` are ever served.
 */
object Inbound {
    /** Newest images kept on disk so a paste minutes later still resolves. */
    const val KEEP = 10

    private val NAME = Regex("^[0-9a-f]{64}\\.(png|jpeg|gif|webp)$")

    /** MIME type for a protocol fmt (or extension / mime alias); null if not an image we serve. */
    fun mimeOf(fmt: String?): String? = when (ImgFmt.normFmt(fmt)) {
        "png" -> "image/png"
        "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        else -> null
    }

    fun isServable(name: String?): Boolean = name != null && NAME.matches(name)

    /** File name for an inbound image, or null if sha/fmt are not acceptable. */
    fun fileName(sha: String, fmt: String): String? {
        val f = ImgFmt.normFmt(fmt) ?: return null
        return "${sha.lowercase()}.$f".takeIf { isServable(it) }
    }

    /** MIME type of a served file name (the provider's getType). */
    fun mimeOfName(name: String?): String? = if (isServable(name)) mimeOf(name!!.substringAfterLast('.')) else null

    /**
     * Which files to delete: every non-servable leftover (e.g. a crashed .tmp), plus servable files
     * beyond the newest [keep]. [protect] (the image on the clipboard right now) is never deleted
     * and counts toward [keep]. Entries are (name, lastModified).
     */
    fun toPrune(entries: List<Pair<String, Long>>, keep: Int = KEEP, protect: String? = null): List<String> {
        val junk = entries.filter { !isServable(it.first) && it.first != protect }.map { it.first }
        val served = entries.filter { isServable(it.first) }
        val protectedPresent = protect != null && served.any { it.first == protect }
        val room = (keep - if (protectedPresent) 1 else 0).coerceAtLeast(0)
        val old = served.filter { it.first != protect }.sortedByDescending { it.second }.drop(room).map { it.first }
        return junk + old
    }
}
