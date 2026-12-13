package dev.fire17.clipsync.link

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.fire17.clipsync.proto.Recompress
import java.io.ByteArrayOutputStream

/**
 * Android side of [Recompress.Codec]: BitmapFactory decode (ARGB_8888) → optional per-pixel alpha
 * scan (one row buffer, no second full-size copy) → Bitmap.compress(JPEG). Every bitmap is
 * recycled; OutOfMemoryError means "send the original".
 */
object BitmapCodec : Recompress.Codec {
    override fun toJpeg(png: ByteArray, quality: Int, checkAlpha: Boolean): Recompress.Enc {
        var bmp: Bitmap? = null
        return try {
            val o = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = false
            }
            bmp = BitmapFactory.decodeByteArray(png, 0, png.size, o) ?: return Recompress.Enc.Failed
            val w = bmp.width
            val h = bmp.height
            if (checkAlpha && bmp.hasAlpha()) {
                val row = IntArray(w)
                for (y in 0 until h) {
                    bmp.getPixels(row, 0, w, 0, y, w, 1)
                    if (!Recompress.allOpaque(row, w)) return Recompress.Enc.HasAlpha
                }
            }
            val out = ByteArrayOutputStream(png.size / 4)
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)) return Recompress.Enc.Failed
            Recompress.Enc.Jpeg(out.toByteArray(), w, h)
        } catch (_: OutOfMemoryError) {
            Recompress.Enc.Failed
        } catch (_: Throwable) {
            Recompress.Enc.Failed
        } finally {
            bmp?.recycle()
        }
    }

    /** Heap still available to this process (max − used), for [Recompress.fitsMemory]. */
    fun freeHeap(): Long = Runtime.getRuntime().let { it.maxMemory() - (it.totalMemory() - it.freeMemory()) }
}
