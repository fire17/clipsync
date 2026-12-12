package dev.fire17.clipsync.shots

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import dev.fire17.clipsync.AppLog
import dev.fire17.clipsync.Prefs
import dev.fire17.clipsync.proto.ImgFmt

/**
 * Screenshot auto-sync — the CCVoice keyboard's ShotWatch logic, hosted by the foreground service:
 * ONE ContentObserver on MediaStore images (descendants), on a private HandlerThread; a burst is
 * coalesced with one posted runnable after 400 ms; the sweep queries the newest 3 rows and picks the
 * first `_ID > lastId` whose name/path contains "screenshot" and was added ≤ 15 s ago ([ShotFilter]);
 * the id is CLAIMED (and persisted) before reading so nothing replays after a restart; an empty or
 * unreadable file is retried 3× every 300 ms (posted, never a sleep); over 8 MiB is skipped.
 * Dedup by sha256 happens in Link.sendImage. No grant → the observer is never registered.
 */
object ShotWatch {
    private const val COALESCE_MS = 400L
    private const val RETRY_MS = 300L
    private const val RETRIES = 3
    private const val ROWS = 3
    private const val USER_SELECTED = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"

    @Volatile private var observer: ContentObserver? = null
    @Volatile private var thread: HandlerThread? = null
    @Volatile private var handler: Handler? = null
    @Volatile private var app: Context? = null
    @Volatile private var sink: ((ByteArray, String) -> Unit)? = null
    @Volatile private var lastId = 0L

    val running: Boolean get() = observer != null

    fun permission(): String = android.Manifest.permission.READ_MEDIA_IMAGES

    /** What to hand requestPermissions(): on 34+ both, per the platform's partial-access contract. */
    fun permissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 34) arrayOf(permission(), USER_SELECTED) else arrayOf(permission())

    private fun granted(ctx: Context, p: String) =
        runCatching { ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    fun permitted(ctx: Context): Boolean = granted(ctx, permission())

    /** "Select photos…" on 34+: new screenshots are invisible to us. */
    fun partialOnly(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= 34 && !permitted(ctx) && granted(ctx, USER_SELECTED)

    fun start(ctx: Context, onShot: (ByteArray, String) -> Unit) {
        if (observer != null) return
        if (!permitted(ctx)) return
        val a = ctx.applicationContext
        app = a
        sink = onShot
        lastId = runCatching { Prefs.of(a).getLong(Prefs.K_SHOT_LAST, 0L) }.getOrDefault(0L)
        val t = HandlerThread("clipsync-shot").apply { start() }
        val h = Handler(t.looper)
        thread = t; handler = h
        val obs = object : ContentObserver(h) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                h.removeCallbacks(scan)
                h.postDelayed(scan, COALESCE_MS)
            }
        }
        val ok = runCatching {
            a.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, obs)
        }.isSuccess
        if (ok) { observer = obs; AppLog.log("shot", "watcher on") }
        else { thread = null; handler = null; sink = null; t.quitSafely() }
    }

    fun stop() {
        val obs = observer ?: return
        observer = null
        runCatching { app?.contentResolver?.unregisterContentObserver(obs) }
        handler?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        thread = null; handler = null; sink = null
        AppLog.log("shot", "watcher off")
    }

    private val scan = Runnable { runCatching { sweep() } }

    private val PROJ = arrayOf(
        MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.RELATIVE_PATH, MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.SIZE,
    )

    private fun sweep() {
        val a = app ?: return
        if (observer == null) return
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, MediaStore.Images.Media.DATE_ADDED + " DESC")
            putInt(ContentResolver.QUERY_ARG_LIMIT, ROWS)
        }
        val rows = ArrayList<ShotFilter.Row>(ROWS)
        runCatching {
            a.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, PROJ, args, null)?.use { c ->
                val iId = c.getColumnIndex(MediaStore.Images.Media._ID)
                if (iId < 0) return
                val iName = c.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                val iPath = c.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
                val iDate = c.getColumnIndex(MediaStore.Images.Media.DATE_ADDED)
                while (c.moveToNext()) {
                    rows += ShotFilter.Row(
                        c.getLong(iId),
                        if (iName >= 0) c.getString(iName) else null,
                        if (iPath >= 0) c.getString(iPath) else null,
                        if (iDate >= 0) c.getLong(iDate) else 0L,
                    )
                }
            }
        }
        val hit = ShotFilter.pick(rows, lastId, System.currentTimeMillis() / 1000L) ?: return
        lastId = hit.id
        runCatching { Prefs.of(a).edit().putLong(Prefs.K_SHOT_LAST, hit.id).apply() }
        read(a, ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, hit.id), hit.name ?: "", 0)
    }

    private fun read(a: Context, uri: Uri, name: String, attempt: Int) {
        // Read with a cap one byte past the limit so "over 8 MiB" is distinguishable from "unreadable".
        val bytes = runCatching {
            a.contentResolver.openInputStream(uri)?.let { ImgFmt.readCapped(it, ImgFmt.MAX_BYTES + 1) }
        }.getOrNull()
        if (bytes == null || bytes.isEmpty()) {
            if (attempt < RETRIES) handler?.postDelayed({ runCatching { read(a, uri, name, attempt + 1) } }, RETRY_MS)
            else AppLog.log("shot", "skipped — unreadable after $RETRIES retries (or over 8 MiB)")
            return
        }
        if (bytes.size > ImgFmt.MAX_BYTES) { AppLog.log("shot", "skipped — over the 8 MiB cap"); return }
        sink?.invoke(bytes, name)
    }
}
