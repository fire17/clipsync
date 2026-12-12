package dev.fire17.clipsync.shots

/**
 * The ShotWatch predicate (keyboard ShotWatch.sweep), pure so it can be unit-tested:
 * among the newest MediaStore rows (newest first), take the first whose `_ID > lastId`, whose
 * DISPLAY_NAME or RELATIVE_PATH contains "screenshot" (case-insensitive), and that was added at
 * most [FRESH_S] seconds ago (DATE_ADDED is in seconds; 0 = unknown counts as fresh).
 */
object ShotFilter {
    const val FRESH_S = 15L

    data class Row(val id: Long, val name: String?, val path: String?, val addedSec: Long)

    fun isScreenshot(name: String?, path: String?): Boolean =
        (name ?: "").contains("screenshot", ignoreCase = true) ||
            (path ?: "").contains("screenshot", ignoreCase = true)

    fun pick(rows: List<Row>, lastId: Long, nowSec: Long): Row? {
        for (r in rows) {
            if (r.id <= lastId) continue
            if (!isScreenshot(r.name, r.path)) continue
            if (r.addedSec > 0L && nowSec - r.addedSec > FRESH_S) continue
            return r
        }
        return null
    }
}
