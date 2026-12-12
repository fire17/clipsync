package dev.fire17.clipsync.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import dev.fire17.clipsync.AppLog
import dev.fire17.clipsync.BuildConfig
import dev.fire17.clipsync.Prefs
import dev.fire17.clipsync.SyncService
import dev.fire17.clipsync.link.Link
import dev.fire17.clipsync.shizuku.ShizukuClient
import dev.fire17.clipsync.shots.ShotWatch

/** One plain screen: status rows, pairing, toggles, grants, and the last few log lines. */
class MainActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var shizukuRow: TextView
    private lateinit var linkRow: TextView
    private lateinit var clipRow: TextView
    private lateinit var shotRow: TextView
    private lateinit var inRow: TextView
    private lateinit var serviceBtn: Button
    private lateinit var shizukuBtn: Button
    private lateinit var photosBtn: Button
    private lateinit var batteryBtn: Button
    private lateinit var logView: TextView

    private val tick = object : Runnable {
        override fun run() { render(); main.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Link.init(this)
        setContentView(build())
        askNotificationsOnce()
    }

    override fun onResume() {
        super.onResume()
        Link.nudge()
        SyncService.refresh(this)
        main.post(tick)
    }

    override fun onPause() {
        main.removeCallbacks(tick)
        super.onPause()
    }

    // ---------- layout ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
        this.text = text; textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false
        setOnClickListener { onClick() }
    }

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private fun toggle(text: String, key: String, def: Boolean, after: () -> Unit = {}) = Switch(this).apply {
        this.text = text; textSize = 15f
        isChecked = Prefs.of(this@MainActivity).getBoolean(key, def)
        setPadding(0, dp(8), 0, dp(8))
        setOnCheckedChangeListener { _, on -> Prefs.set(this@MainActivity, key, on); after(); SyncService.refresh(this@MainActivity) }
    }

    private fun build(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        col.addView(label("ClipSync ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})", 22f, true))
        col.addView(label("Phone clipboard + screenshots → your Mac over CC Voice Sync. No keyboard needed.", 13f))

        col.addView(label("Status", 17f, true))
        shizukuRow = label(""); linkRow = label(""); clipRow = label(""); shotRow = label(""); inRow = label("")
        listOf(shizukuRow, linkRow, clipRow, shotRow, inRow).forEach { col.addView(it) }

        serviceBtn = button("") {
            if (SyncService.running) SyncService.stop(this) else if (!Link.paired) toast("Pair with your Mac first")
            else SyncService.start(this, "ui")
            main.postDelayed({ render() }, 300)
        }
        col.addView(serviceBtn)

        col.addView(label("Pairing", 17f, true))
        col.addView(label("On the Mac: menubar ▸ Pair (or `ccvoice-sync pair`). This re-pins the Mac to THIS app; " +
            "the CCVoice keyboard's sync will then be rejected — switch it off there.", 13f))
        col.addView(button("Scan the Mac's pairing QR") { startActivity(Intent(this, QrScanActivity::class.java)) })
        val paste = EditText(this).apply {
            hint = "…or paste the QR JSON  {\"v\":1,\"node\":…,\"secret\":…}"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            textSize = 13f
        }
        col.addView(paste)
        col.addView(button("Pair from pasted JSON") {
            val txt = paste.text.toString()
            paste.setText("")    // the one-time secret does not linger in the field
            startPair(this, txt)
        })
        col.addView(button("Unpair") {
            AlertDialog.Builder(this).setMessage("Forget the paired Mac?")
                .setPositiveButton("Unpair") { _, _ -> Link.unpair(); render() }
                .setNegativeButton("Cancel", null).show()
        })

        col.addView(label("Sync", 17f, true))
        col.addView(toggle("Clipboard (via Shizuku)", Prefs.K_CLIPBOARD, true))
        col.addView(toggle("Screenshots", Prefs.K_SCREENSHOTS, true) {
            if (Prefs.screenshots(this) && !ShotWatch.permitted(this)) requestPermissions(ShotWatch.permissions(), REQ_PHOTOS)
        })
        col.addView(toggle("Apply Mac clips to this phone", Prefs.K_APPLY_MAC, true))
        col.addView(toggle("Start on boot", Prefs.K_BOOT, false))

        col.addView(label("Grants", 17f, true))
        shizukuBtn = button("") { onShizukuButton() }
        photosBtn = button("") { onPhotosButton() }
        batteryBtn = button("") { requestBatteryExemption() }
        col.addView(shizukuBtn); col.addView(photosBtn); col.addView(batteryBtn)

        col.addView(label("Log", 17f, true))
        logView = TextView(this).apply {
            textSize = 11f; typeface = Typeface.MONOSPACE; setTextColor(Color.DKGRAY)
            gravity = Gravity.START
        }
        col.addView(logView)
        // targetSdk 35 forces edge-to-edge: keep content clear of the status/navigation bars.
        return ScrollView(this).apply { fitsSystemWindows = true; addView(col) }
    }

    private fun render() {
        val sz = ShizukuClient.state(this)
        shizukuRow.text = "Shizuku: " + when {
            sz == ShizukuClient.State.OK && ShizukuClient.listening -> "ok — clipboard listener active"
            sz == ShizukuClient.State.OK && !SyncService.running -> "ok (starts with the service)"
            sz == ShizukuClient.State.OK -> "ok — " + (ShizukuClient.lastError ?: "attaching…")
            else -> sz.label
        }
        linkRow.text = "Mac link: " + when (Link.state) {
            Link.State.UNPAIRED -> "unpaired"
            Link.State.CONNECTED -> Link.detail
            else -> Link.detail
        }
        clipRow.text = "Last clip sent: ${Link.lastClipSent}"
        shotRow.text = "Last screenshot sent: ${Link.lastShotSent}" +
            if (Prefs.screenshots(this) && ShotWatch.partialOnly(this)) "\n⚠ Photos access is \"selected photos\" only — allow all" else ""
        inRow.text = "Last from Mac: ${Link.lastInbound}"
        serviceBtn.text = if (SyncService.running) "Stop sync service" else "Start sync service"
        shizukuBtn.text = when (sz) {
            ShizukuClient.State.NOT_INSTALLED -> "Shizuku: not installed (get it from Play / GitHub)"
            ShizukuClient.State.NOT_RUNNING -> "Shizuku: not running — open Shizuku and start it"
            ShizukuClient.State.NEEDS_PERMISSION -> "Grant Shizuku permission"
            ShizukuClient.State.DENIED -> "Shizuku permission denied — open Shizuku to allow"
            ShizukuClient.State.OK -> "Shizuku permission: granted ✓"
        }
        photosBtn.text = if (ShotWatch.permitted(this)) "Photos (screenshots): granted ✓" else "Allow photos access (for screenshots)"
        val pm = getSystemService(PowerManager::class.java)
        batteryBtn.text = if (pm.isIgnoringBatteryOptimizations(packageName)) "Battery: unrestricted ✓"
            else "Allow running in background (battery)"
        logView.text = AppLog.tail(14).joinToString("\n")
    }

    // ---------- grants ----------

    private fun onShizukuButton() {
        when (ShizukuClient.state(this)) {
            ShizukuClient.State.NEEDS_PERMISSION -> ShizukuClient.requestPermission()
            ShizukuClient.State.NOT_RUNNING, ShizukuClient.State.DENIED -> openShizukuApp()
            ShizukuClient.State.NOT_INSTALLED -> runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")))
            }
            ShizukuClient.State.OK -> {}
        }
    }

    private fun openShizukuApp() {
        val i = packageManager.getLaunchIntentForPackage(ShizukuClient.SHIZUKU_PKG)
        if (i != null) startActivity(i) else toast("Open the Shizuku app and start it")
    }

    private fun onPhotosButton() {
        if (ShotWatch.permitted(this)) return
        if (ShotWatch.partialOnly(this) || shouldShowRequestPermissionRationale(ShotWatch.permission()).not() &&
            Prefs.of(this).getBoolean("photos_asked", false)) {
            // Partial or permanently denied: only the app's permission page can fix it.
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            return
        }
        Prefs.set(this, "photos_asked", true)
        requestPermissions(ShotWatch.permissions(), REQ_PHOTOS)
    }

    /** User-initiated only (Play policy): the standard system dialog. */
    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }.onFailure { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }

    private fun askNotificationsOnce() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !Prefs.of(this).getBoolean("notif_asked", false)) {
            Prefs.set(this, "notif_asked", true)
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == REQ_PHOTOS) SyncService.refresh(this)
        render()
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQ_PHOTOS = 31
        private const val REQ_NOTIF = 32

        /** Shared by paste + scanner: pair, then (on success) start the service while a screen is visible. */
        fun startPair(a: Activity, qrText: String, after: (() -> Unit)? = null) {
            Link.pair(qrText) { ok, err ->
                a.runOnUiThread {
                    if (ok) {
                        Toast.makeText(a, "Paired with ${Link.peerName} ✓", Toast.LENGTH_LONG).show()
                        SyncService.start(a, "paired")
                    } else {
                        Toast.makeText(a, "Pairing failed: ${err ?: "unknown"}", Toast.LENGTH_LONG).show()
                    }
                    after?.invoke()
                }
            }
        }
    }
}
