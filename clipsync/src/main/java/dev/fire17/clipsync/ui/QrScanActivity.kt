@file:Suppress("DEPRECATION")

package dev.fire17.clipsync.ui

import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Camera
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import dev.fire17.clipsync.proto.PairQr
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Scan the Mac's pairing QR — the keyboard's SyncQrActivity approach: classic Camera preview frames
 * decoded with zxing-core (QR is orientation-agnostic, so the rotated NV21 buffer decodes as-is).
 * Camera permission is requested here, only when the user asked to pair. The decoded text never
 * touches disk; it goes straight to Link.pair and is forgotten.
 */
class QrScanActivity : Activity() {
    private var camera: Camera? = null
    private var holder: SurfaceHolder? = null
    private val reader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }
    private val busy = AtomicBoolean(false)
    private val done = AtomicBoolean(false)
    private lateinit var hint: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val surface = SurfaceView(this)
        root.addView(surface, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        hint = TextView(this).apply {
            text = "Point at the pairing QR on your Mac"
            setTextColor(Color.WHITE); textSize = 15f; gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(140, 0, 0, 0)); setPadding(24, 18, 24, 18)
        }
        root.addView(hint, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        setContentView(root)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { holder = h; maybeStart() }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {}
            override fun surfaceDestroyed(h: SurfaceHolder) { holder = null; stopCamera() }
        })
    }

    private fun maybeStart() {
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.CAMERA), 2); return
        }
        holder?.let { startCamera(it) }
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(code, p, r)
        if (code != 2) return
        if (r.firstOrNull() == PackageManager.PERMISSION_GRANTED) holder?.let { startCamera(it) }
        else { toast("Camera permission is needed to scan — or paste the QR JSON instead"); finish() }
    }

    private fun startCamera(h: SurfaceHolder) {
        if (camera != null || done.get()) return
        try {
            val cam = Camera.open()
            val p = cam.parameters
            if (p.supportedFocusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE))
                p.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
            cam.parameters = p
            cam.setDisplayOrientation(90)
            cam.setPreviewDisplay(h)
            cam.setPreviewCallback { data, c ->
                if (done.get() || data == null || !busy.compareAndSet(false, true)) return@setPreviewCallback
                val size = c.parameters.previewSize
                Thread { try { decode(data, size.width, size.height) } finally { busy.set(false) } }.start()
            }
            cam.startPreview()
            camera = cam
        } catch (t: Throwable) {
            toast("Camera failed: ${t.message}"); finish()
        }
    }

    private fun decode(nv21: ByteArray, w: Int, h: Int) {
        val text = try {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(PlanarYUVLuminanceSource(nv21, w, h, 0, 0, w, h, false)))).text
        } catch (_: Throwable) { null } finally { reader.reset() } ?: return
        if (PairQr.parse(text) == null) { runOnUiThread { hint.text = "Not a CC Voice Sync QR — keep scanning" }; return }
        if (!done.compareAndSet(false, true)) return
        runOnUiThread {
            stopCamera()
            hint.text = "Pairing…"
            MainActivity.startPair(this, text) { finish() }
        }
    }

    private fun stopCamera() {
        camera?.let { c -> runCatching { c.setPreviewCallback(null); c.stopPreview(); c.release() } }
        camera = null
    }

    override fun onPause() { if (!done.get()) stopCamera(); super.onPause() }
    override fun onResume() { super.onResume(); if (!done.get()) maybeStart() }
    override fun onDestroy() { stopCamera(); super.onDestroy() }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
}
