package dev.fire17.clipsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import dev.fire17.clipsync.link.Link
import dev.fire17.clipsync.shizuku.ShizukuClient
import dev.fire17.clipsync.shots.ShotWatch
import dev.fire17.clipsync.ui.InboundImageProvider
import dev.fire17.clipsync.ui.MainActivity
import java.io.File

/**
 * The one host of everything long-lived: the iroh link, the Shizuku clipboard listener and the
 * screenshot watcher. Foreground service type `specialUse` (see notes/build.md for why not dataSync:
 * on Android 15 dataSync is capped at 6 h per 24 h and may not be started from BOOT_COMPLETED).
 */
class SyncService : Service() {

    companion object {
        private const val CHANNEL = "sync"
        private const val NOTIF_ID = 17
        const val ACTION_STOP = "dev.fire17.clipsync.STOP"
        const val ACTION_REFRESH = "dev.fire17.clipsync.REFRESH"

        @Volatile var running = false; private set

        fun start(ctx: Context, why: String) {
            Prefs.set(ctx, Prefs.K_RUNNING, true)
            AppLog.log("svc", "start requested ($why)")
            runCatching { ctx.startForegroundService(Intent(ctx, SyncService::class.java)) }
                .onFailure { AppLog.log("svc", "start refused: ${it.javaClass.simpleName}: ${it.message?.take(80)}") }
        }

        fun stop(ctx: Context) {
            Prefs.set(ctx, Prefs.K_RUNNING, false)
            ctx.stopService(Intent(ctx, SyncService::class.java))
        }

        /** Re-apply toggles while running (screenshot/clipboard switches, a fresh grant). */
        fun refresh(ctx: Context) {
            if (!running) return
            runCatching { ctx.startService(Intent(ctx, SyncService::class.java).setAction(ACTION_REFRESH)) }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val repaint = Runnable { updateNotification() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Link.init(this)
        ensureChannel()
        val ok = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 34)
                startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTIF_ID, buildNotification())
        }
        if (ok.isFailure) {
            AppLog.log("svc", "startForeground refused: ${ok.exceptionOrNull()?.javaClass?.simpleName}")
            stopSelf(); return
        }
        running = true
        Link.onStateChanged = { main.removeCallbacks(repaint); main.postDelayed(repaint, 300) }
        Link.onRemoteText = { t -> main.post { applyText(t) } }
        Link.onRemoteImage = { b, fmt, sha -> main.post { applyImage(b, fmt, sha) } }
        Link.arm()
        applyToggles()
        AppLog.log("svc", "running")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Prefs.set(this, Prefs.K_RUNNING, false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) { applyToggles(); Link.arm(); Link.nudge(); updateNotification() }
        return START_STICKY
    }

    private fun applyToggles() {
        if (Prefs.clipboard(this)) ShizukuClient.start(this) else ShizukuClient.stop()
        if (Prefs.screenshots(this)) {
            ShotWatch.start(this) { bytes, _ -> Link.sendImage(bytes, "screenshot") }
        } else ShotWatch.stop()
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacksAndMessages(null)
        Link.onStateChanged = null; Link.onRemoteText = null; Link.onRemoteImage = null
        ShotWatch.stop()
        ShizukuClient.stop()
        Link.park()
        AppLog.log("svc", "stopped")
        super.onDestroy()
    }

    // ---------- Mac → phone clipboard (toggle "apply Mac clips", default ON) ----------

    private fun applyText(t: String) {
        // Link already recorded clipKey(t) as synced BEFORE calling us, so the Shizuku listener's
        // echo of this write is deduped and never bounces back to the Mac.
        runCatching {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("Mac", t))
        }.onFailure { AppLog.log("svc", "apply text failed: ${it.javaClass.simpleName}") }
    }

    private fun applyImage(bytes: ByteArray, fmt: String, sha: String) {
        runCatching {
            val name = "$sha.$fmt"
            val f = File(InboundImageProvider.dir(this), name)
            if (!f.isFile || f.length() != bytes.size.toLong()) f.writeBytes(bytes)
            InboundImageProvider.prune(this)
            val uri = InboundImageProvider.uriFor(this, name)
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newUri(contentResolver, "Mac image", uri))
        }.onFailure { AppLog.log("svc", "apply image failed: ${it.javaClass.simpleName}") }
    }

    // ---------- notification ----------

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Clip sync", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Keeps clipboard + screenshot sync with your Mac running"
                setShowBadge(false)
            })
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, SyncService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val clip = if (ShizukuClient.listening) "clipboard on" else "clipboard: " + ShizukuClient.state(this).label
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_sync)
            .setContentTitle("ClipSync — " + Link.detail)
            .setContentText(clip + if (ShotWatch.running) " · screenshots on" else "")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    private fun updateNotification() {
        if (!running) return
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification()) }
    }
}
