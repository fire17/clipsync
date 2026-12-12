package dev.fire17.clipsync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.fire17.clipsync.link.Link

/**
 * "Start on boot": BOOT_COMPLETED (and app update) → start the foreground service, if the toggle is on
 * and we are paired. A specialUse FGS may be started from BOOT_COMPLETED on Android 15 (dataSync may not).
 * Shizuku is usually NOT up yet at boot (it needs wireless debugging); ShizukuClient keeps a sticky
 * binder listener plus a 5 s → 5 min backoff retry, so the clipboard listener attaches when it appears.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val a = intent.action ?: return
        if (a != Intent.ACTION_BOOT_COMPLETED && a != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Link.init(ctx)
        val boot = a != Intent.ACTION_MY_PACKAGE_REPLACED
        val want = if (boot) Prefs.startOnBoot(ctx) else Prefs.serviceWanted(ctx)
        if (want && Link.paired) SyncService.start(ctx, a.substringAfterLast('.'))
    }
}
