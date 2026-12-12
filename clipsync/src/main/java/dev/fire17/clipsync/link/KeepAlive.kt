package dev.fire17.clipsync.link

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock

/**
 * A partial WakeLock held ONLY while a session is live, so the CPU stays up to answer the Mac's 15 s
 * pings in Doze / screen off (the Mac drops a link after 45 s without a frame). Released the moment
 * the session ends or the service parks. Acquired with a timeout that the supervisor renews, so a
 * missed release can never pin the CPU for more than [TIMEOUT_MS].
 *
 * No WifiLock: WIFI_MODE_FULL_HIGH_PERF is a no-op since API 34 and FULL_LOW_LATENCY only applies
 * while the app is in the foreground with the screen on, i.e. never when it would matter.
 */
internal object KeepAlive {
    private const val TAG = "clipsync:link"
    private const val TIMEOUT_MS = 10 * 60_000L
    private const val RENEW_MS = 4 * 60_000L

    private var wl: PowerManager.WakeLock? = null
    private var renewedAt = 0L

    @Synchronized
    fun hold(ctx: Context?, on: Boolean) {
        if (!on) {
            runCatching { wl?.let { if (it.isHeld) it.release() } }
            renewedAt = 0L
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (wl?.isHeld == true && now - renewedAt < RENEW_MS) return
        val lock = wl ?: run {
            val pm = ctx?.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG).apply { setReferenceCounted(false) }.also { wl = it }
        }
        runCatching { lock.acquire(TIMEOUT_MS) }   // non-refcounted: re-acquire just re-arms the timeout
        renewedAt = now
    }
}
