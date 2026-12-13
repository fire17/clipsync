package dev.fire17.clipsync.ui

import android.content.ClipDescription
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import dev.fire17.clipsync.proto.Inbound
import java.io.File

/**
 * Serves images that arrived FROM the Mac so they can be put on the phone clipboard as a content URI.
 * Not exported; the clipboard grants read access to whoever pastes (grantUriPermissions). Only files
 * in filesDir/inbound named <64-hex sha>.<fmt> are ever served — no path traversal. Every answer
 * (getType, getStreamTypes, query mime_type, typed opens) carries the real image MIME, so paste targets
 * that ask for "image/\*" get the stream.
 */
class InboundImageProvider : ContentProvider() {
    companion object {
        private const val MIME_COL = "mime_type"   // MediaStore.MediaColumns.MIME_TYPE

        fun authority(ctx: Context) = ctx.packageName + ".inbound"
        fun dir(ctx: Context) = File(ctx.filesDir, "inbound").apply { mkdirs() }

        fun uriFor(ctx: Context, name: String): Uri = Uri.Builder().scheme("content")
            .authority(authority(ctx)).appendPath(name).build()

        /** Keep the directory small: newest [Inbound.KEEP] images, never [protect] (the one on the clipboard now). */
        fun prune(ctx: Context, protect: String? = null) {
            runCatching {
                val files = dir(ctx).listFiles() ?: return
                val gone = Inbound.toPrune(files.map { it.name to it.lastModified() }, Inbound.KEEP, protect).toSet()
                files.filter { it.name in gone }.forEach { it.delete() }
            }
        }
    }

    private fun fileFor(uri: Uri): File? {
        val ctx = context ?: return null
        val name = uri.lastPathSegment ?: return null
        if (!Inbound.isServable(name) || uri.pathSegments.size != 1) return null
        return File(dir(ctx), name).takeIf { it.isFile }
    }

    override fun onCreate() = true

    override fun getType(uri: Uri): String? = Inbound.mimeOfName(uri.lastPathSegment)

    override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<String>? {
        val mime = getType(uri) ?: return null
        return if (ClipDescription.compareMimeTypes(mime, mimeTypeFilter)) arrayOf(mime) else null
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (mode != "r") throw SecurityException("read-only")
        val f = fileFor(uri) ?: throw java.io.FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    /** Typed open ("image/\*", "image/png", "*\/\*"): serve the file when its MIME matches the filter. */
    override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?): AssetFileDescriptor? {
        val mime = getType(uri) ?: throw java.io.FileNotFoundException(uri.toString())
        if (!ClipDescription.compareMimeTypes(mime, mimeTypeFilter)) {
            throw java.io.FileNotFoundException("$mime does not match $mimeTypeFilter")
        }
        val pfd = openFile(uri, "r") ?: return null
        return AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    override fun query(uri: Uri, projection: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? {
        val f = fileFor(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, MIME_COL)
        val c = MatrixCursor(cols)
        c.addRow(cols.map {
            when (it) {
                OpenableColumns.SIZE -> f.length()
                OpenableColumns.DISPLAY_NAME -> "mac-" + f.name.take(12) + "." + f.name.substringAfterLast('.')
                MIME_COL -> getType(uri)
                else -> null
            }
        })
        return c
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
