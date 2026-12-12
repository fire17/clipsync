package dev.fire17.clipsync.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import dev.fire17.clipsync.AppLog
import dev.fire17.clipsync.BuildConfig
import dev.fire17.clipsync.Prefs
import dev.fire17.clipsync.link.Link
import dev.fire17.clipsync.proto.ImgFmt
import dev.fire17.clipsync.proto.Msg
import dev.fire17.clipsync.ui.InboundImageProvider
import rikka.shizuku.Shizuku
import java.io.File
import java.util.concurrent.Executors

/**
 * App side of the clipboard listener: tracks Shizuku's state, binds the read-only [ClipService]
 * UserService, and turns its clip events into Link sends. Never crashes when Shizuku is missing:
 * the state just says why, and a sticky binder listener + backoff retry bind it when Shizuku comes up
 * (e.g. after boot, once wireless debugging has started Shizuku again).
 */
object ShizukuClient {
    const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    const val REQUEST_CODE = 1717

    enum class State(val label: String) {
        NOT_INSTALLED("not installed"),
        NOT_RUNNING("not running"),
        NEEDS_PERMISSION("needs permission"),
        DENIED("permission denied — allow ClipSync in the Shizuku app"),
        OK("ok"),
    }

    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor { r -> Thread(r, "clipsync-shizuku").apply { isDaemon = true } }

    @Volatile private var app: Context? = null
    @Volatile private var service: IClipService? = null
    @Volatile private var wanted = false
    @Volatile private var bound = false
    @Volatile private var retryMs = RETRY_MIN_MS
    @Volatile var listening: Boolean = false; private set
    @Volatile var lastError: String? = null; private set
    @Volatile var serviceUid: Int = -1; private set

    fun state(ctx: Context): State {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            val installed = runCatching { ctx.packageManager.getPackageInfo(SHIZUKU_PKG, 0) }.isSuccess
            return if (installed) State.NOT_RUNNING else State.NOT_INSTALLED
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(true)) return State.NOT_RUNNING
        return runCatching {
            when {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> State.OK
                Shizuku.shouldShowRequestPermissionRationale() -> State.DENIED
                else -> State.NEEDS_PERMISSION
            }
        }.getOrDefault(State.NOT_RUNNING)
    }

    /** UI only (needs a foreground activity for Shizuku's dialog). */
    fun requestPermission() {
        runCatching { Shizuku.requestPermission(REQUEST_CODE) }
            .onFailure { AppLog.log("shizuku", "permission request failed: ${it.javaClass.simpleName}") }
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener { main.post { tryBind("binder received") } }
    private val binderDead = Shizuku.OnBinderDeadListener {
        service = null; bound = false; listening = false
        AppLog.log("shizuku", "Shizuku went away — waiting for it to come back")
        scheduleRetry()
    }
    private val permResult = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == REQUEST_CODE && result == PackageManager.PERMISSION_GRANTED) main.post { tryBind("permission granted") }
    }

    /** Called by the foreground service. Idempotent. */
    fun start(ctx: Context) {
        app = ctx.applicationContext
        if (wanted) { main.post { tryBind("start") }; return }
        wanted = true
        retryMs = RETRY_MIN_MS
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceived, main)
            Shizuku.addBinderDeadListener(binderDead, main)
            Shizuku.addRequestPermissionResultListener(permResult, main)
        }
        main.post { tryBind("start") }
    }

    fun stop() {
        wanted = false
        main.removeCallbacks(retryRunnable)
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceived)
            Shizuku.removeBinderDeadListener(binderDead)
            Shizuku.removeRequestPermissionResultListener(permResult)
        }
        val svc = service
        work.execute { runCatching { svc?.stopListening() } }
        app?.let { ctx -> runCatching { Shizuku.unbindUserService(args(ctx), conn, true) } }
        service = null; bound = false; listening = false
    }

    private val retryRunnable = Runnable { tryBind("retry") }

    private fun scheduleRetry() {
        if (!wanted) return
        main.removeCallbacks(retryRunnable)
        main.postDelayed(retryRunnable, retryMs)
        retryMs = (retryMs * 2).coerceAtMost(RETRY_MAX_MS)
    }

    private fun args(ctx: Context) = Shizuku.UserServiceArgs(ComponentName(ctx.packageName, ClipService::class.java.name))
        .daemon(false)
        .processNameSuffix("clip")
        .debuggable(false)
        .version(BuildConfig.VERSION_CODE)

    private fun tryBind(why: String) {
        val ctx = app ?: return
        if (!wanted) return
        if (service != null && listening) return
        val st = state(ctx)
        if (st != State.OK) {
            lastError = "Shizuku: ${st.label}"
            scheduleRetry()
            return
        }
        if (bound && service == null) { scheduleRetry(); return }   // a bind is in flight
        if (service != null) { work.execute { register() }; return }
        AppLog.log("shizuku", "binding clip service ($why)")
        bound = true
        runCatching { Shizuku.bindUserService(args(ctx), conn) }.onFailure {
            bound = false
            lastError = "bind failed: ${it.javaClass.simpleName}: ${it.message?.take(80)}"
            AppLog.log("shizuku", lastError!!)
            scheduleRetry()
        }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) { bound = false; scheduleRetry(); return }
            service = IClipService.Stub.asInterface(binder)
            work.execute { register() }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null; bound = false; listening = false
            AppLog.log("shizuku", "clip service disconnected")
            scheduleRetry()
        }
    }

    private fun register() {
        val svc = service ?: return
        try {
            serviceUid = svc.uid()
            if (serviceUid == 0) {
                AppLog.log("shizuku", "warning: Shizuku runs as ROOT (uid 0) — the clipboard only accepts shell (uid 2000)")
            }
            val err = svc.startListening(callback)
            if (err == null) {
                listening = true; lastError = null; retryMs = RETRY_MIN_MS
                AppLog.log("shizuku", "clipboard listener registered (service uid $serviceUid)")
            } else {
                listening = false; lastError = err
                AppLog.log("shizuku", "listener failed: ${err.take(200)}")
                main.post { scheduleRetry() }
            }
        } catch (t: Throwable) {
            listening = false
            lastError = "${t.javaClass.simpleName}: ${t.message?.take(80)}"
            AppLog.log("shizuku", "register failed: $lastError")
            service = null
            main.post { scheduleRetry() }
        }
    }

    private val callback = object : IClipCallback.Stub() {
        override fun onClip(text: String?, textLen: Int, uri: String?, mime: String?, sensitive: Boolean, seq: Long) {
            work.execute { runCatching { handle(text, textLen, uri, mime, sensitive) } }
        }

        override fun onError(msg: String?) {
            lastError = msg
            AppLog.log("shizuku", "service: ${msg?.take(200)}")
        }
    }

    private fun handle(text: String?, textLen: Int, uri: String?, mime: String?, sensitive: Boolean) {
        val ctx = app ?: return
        if (sensitive) { AppLog.log("clip", "skipped a sensitive clip"); return }
        if (!Prefs.clipboard(ctx)) return
        val svc = service ?: return
        if (uri != null) {
            if (Uri.parse(uri).authority == InboundImageProvider.authority(ctx)) return   // our own Mac image
            val isImage = ImgFmt.normFmt(mime) != null || (mime ?: "").startsWith("image/")
            if (isImage) {
                val bytes = readPfd(svc.openClipUri(uri))
                if (bytes == null) AppLog.log("clip", "image clip unreadable or over 8 MiB — skipped")
                else Link.sendImage(bytes, "clip image")
                return
            }
        }
        val full = text ?: if (textLen > 0) readPfd(svc.openClipText(), cap = Msg.MAX_CLIP_CHARS * 4 + 4)
            ?.toString(Charsets.UTF_8) else null
        if (full.isNullOrEmpty()) return
        if (full.length > Msg.MAX_CLIP_CHARS) { AppLog.log("clip", "text over 1,000,000 chars — not sent"); return }
        // A copied absolute path to an image file: send the image, not the path (keyboard behavior).
        if (ImgFmt.looksLikeImagePath(full)) {
            val f = File(full.trim())
            val bytes = runCatching { if (f.isFile && f.canRead()) ImgFmt.readCapped(f.inputStream()) else null }.getOrNull()
            if (bytes != null && ImgFmt.sniff(bytes) != null) { Link.sendImage(bytes, "clip image"); return }
        }
        Link.sendClip(full)
    }

    private fun readPfd(pfd: ParcelFileDescriptor?, cap: Int = ImgFmt.MAX_BYTES): ByteArray? {
        pfd ?: return null
        return ImgFmt.readCapped(ParcelFileDescriptor.AutoCloseInputStream(pfd), cap)
    }

    private const val RETRY_MIN_MS = 5_000L
    private const val RETRY_MAX_MS = 300_000L
}
