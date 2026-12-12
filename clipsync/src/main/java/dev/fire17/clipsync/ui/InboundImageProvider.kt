package dev.fire17.clipsync.ui

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/**
 * Serves images that arrived FROM the Mac so they can be put on the phone clipboard as a content URI.
 * Not exported; the clipboard grants read access to whoever pastes (grantUriPermissions). Only files
 * in filesDir/inbound named <64-hex sha>.<fmt> are ever served — no path traversal.
 */
class InboundImageProvider : ContentProvider() {
    companion object {
        fun authority(ctx: Context) = ctx.packageName + ".inbound"
        fun dir(ctx: Context) = File(ctx.filesDir, "inbound").apply { mkdirs() }
        private val NAME = Regex("^[0-9a-f]{64}\\.(png|jpeg|gif|webp)$")

        fun uriFor(ctx: Context, name: String): Uri = Uri.Builder().scheme("content")
            .authority(authority(ctx)).appendPath(name).build()

        /** Keep the directory small: newest 10 files. */
        fun prune(ctx: Context) {
            runCatching {
                dir(ctx).listFiles()?.sortedByDescending { it.lastModified() }?.drop(10)?.forEach { it.delete() }
            }
        }
    }

    private fun fileFor(uri: Uri): File? {
        val ctx = context ?: return null
        val name = uri.lastPathSegment ?: return null
        if (!NAME.matches(name) || uri.pathSegments.size != 1) return null
        return File(dir(ctx), name).takeIf { it.isFile }
    }

    override fun onCreate() = true

    override fun getType(uri: Uri): String? = when (uri.lastPathSegment?.substringAfterLast('.')) {
        "png" -> "image/png"; "jpeg" -> "image/jpeg"; "gif" -> "image/gif"; "webp" -> "image/webp"; else -> null
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (mode != "r") throw SecurityException("read-only")
        val f = fileFor(uri) ?: throw java.io.FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? {
        val f = fileFor(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val c = MatrixCursor(cols)
        c.addRow(cols.map { if (it == OpenableColumns.SIZE) f.length() else if (it == OpenableColumns.DISPLAY_NAME) f.name else null })
        return c
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
