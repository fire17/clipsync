package dev.fire17.clipsync

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** Small in-memory event log shown in the UI. NEVER receives clip contents, secrets or keys. */
object AppLog {
    private const val MAX = 200
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun log(tag: String, msg: String) {
        Log.i("ClipSync/$tag", msg)
        lines.addLast("${fmt.format(Date())} [$tag] $msg")
        while (lines.size > MAX) lines.removeFirst()
    }

    @Synchronized
    fun tail(n: Int): List<String> = lines.toList().takeLast(n)
}
