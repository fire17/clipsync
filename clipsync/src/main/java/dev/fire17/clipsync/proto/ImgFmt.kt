package dev.fire17.clipsync.proto

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Image clip helpers (keyboard ClipImg.kt semantics). Pure JVM. */
object ImgFmt {
    /** Decoded-bytes cap shared with the Mac (IMG_MAX): ~11 MB on the wire, inside the 45 s window. */
    const val MAX_BYTES = 8 * 1024 * 1024

    private val FMTS = setOf("png", "jpeg", "gif", "webp")
    private val PATH_EXTS = setOf("png", "jpg", "jpeg", "gif", "webp")

    fun validFmt(fmt: String?): Boolean = fmt != null && fmt in FMTS

    /** Normalize a mime type / extension / wire value to a protocol fmt, or null. */
    fun normFmt(raw: String?): String? {
        val s = (raw ?: return null).lowercase().substringAfterLast('/').substringAfterLast('.')
        return when (s) {
            "jpg", "jpeg" -> "jpeg"
            "png", "gif", "webp" -> s
            else -> null
        }
    }

    /** Format from magic bytes — never from a name or mime. */
    fun sniff(b: ByteArray): String? {
        if (b.size < 12) return null
        fun at(i: Int) = b[i].toInt() and 0xff
        if (at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47) return "png"
        if (at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF) return "jpeg"
        if (at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x38) return "gif"
        if (at(0) == 0x52 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x46 &&
            at(8) == 0x57 && at(9) == 0x45 && at(10) == 0x42 && at(11) == 0x50) return "webp"
        return null
    }

    /** Is this copied text an absolute path to an image file (by shape only; caller checks the file)? */
    fun looksLikeImagePath(text: String): Boolean {
        val s = text.trim()
        if (!s.startsWith("/") || s.length > 4096 || s.contains('\n')) return false
        return s.substringAfterLast('.', "").lowercase() in PATH_EXTS
    }

    /** Bounded reader: null if the source passes [cap] bytes or throws. Closes [input]. */
    fun readCapped(input: InputStream, cap: Int = MAX_BYTES): ByteArray? = runCatching {
        input.use { s ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                if (n == 0) continue
                total += n
                if (total > cap) return null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }.getOrNull()
}
