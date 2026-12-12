package dev.fire17.clipsync

import android.content.Context
import android.content.SharedPreferences

/** App-private settings. The iroh secret key also lives in this file (MODE_PRIVATE, allowBackup=false). */
object Prefs {
    private const val FILE = "clipsync"
    const val K_CLIPBOARD = "sync_clipboard"
    const val K_SCREENSHOTS = "sync_screenshots"
    const val K_APPLY_MAC = "apply_mac_clips"
    const val K_BOOT = "start_on_boot"
    const val K_RUNNING = "service_wanted"
    const val K_SHOT_LAST = "shot_last_id"

    fun of(ctx: Context): SharedPreferences = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun clipboard(ctx: Context) = of(ctx).getBoolean(K_CLIPBOARD, true)
    fun screenshots(ctx: Context) = of(ctx).getBoolean(K_SCREENSHOTS, true)
    fun applyMac(ctx: Context) = of(ctx).getBoolean(K_APPLY_MAC, true)
    fun startOnBoot(ctx: Context) = of(ctx).getBoolean(K_BOOT, false)
    fun serviceWanted(ctx: Context) = of(ctx).getBoolean(K_RUNNING, false)

    fun set(ctx: Context, key: String, v: Boolean) { of(ctx).edit().putBoolean(key, v).apply() }
}
