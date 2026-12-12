package dev.fire17.clipsync.shizuku

import android.content.ClipData
import android.content.Context
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.annotation.Keep
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

/**
 * Shizuku UserService — instantiated by Shizuku in its own process, running as the SHELL uid (2000)
 * when Shizuku was started over adb / wireless debugging. Shell holds READ_CLIPBOARD_IN_BACKGROUND,
 * so a primary-clip listener registered here as "com.android.shell" is called back even while the
 * ClipSync app is in the background (AOSP ClipboardService.clipboardAccessAllowed).
 *
 * READ-ONLY BY CONSTRUCTION (hard safety rule): this class can listen to the clipboard, read the
 * current clip's text, and read the bytes of the URI that is CURRENTLY on the clipboard. It has no
 * exec/shell verb, no clipboard write, no settings write, and no arbitrary path/URI read.
 *
 * Mechanism notes (independent implementation; the hidden-API shapes are documented in ArgFill):
 *  - IClipboard comes from ServiceManager.getService("clipboard") via reflection.
 *  - The listener is a plain Binder that answers transaction 1 (dispatchPrimaryClipChanged) with
 *    the AOSP descriptor; it is wrapped by the framework's own IOnPrimaryClipChangedListener.Stub
 *    .asInterface() so the reflective call receives the exact parameter type it declares.
 */
@Keep
class ClipService() : IClipService.Stub() {

    /** Shizuku 13+ prefers this constructor and hands us a Context for our package. */
    @Keep
    constructor(context: Context) : this() {
        appCtx = context
    }

    private var appCtx: Context? = null

    /** A context for the SHELL package: uid 2000 owns it, so content providers accept the caller
     *  identity, and the clipboard's URI grant (made to com.android.shell on getPrimaryClip)
     *  applies to it. */
    private val shellCtx: Context? by lazy {
        runCatching { appCtx?.createPackageContext(ArgFill.SHELL_PKG, 0) }.getOrNull() ?: appCtx
    }

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "clipsync-clip").apply { isDaemon = true } }
    private val seq = AtomicLong(0)

    @Volatile private var callback: IClipCallback? = null
    @Volatile private var clipboard: Any? = null
    @Volatile private var listenerProxy: Any? = null
    @Volatile private var listenerType: Class<*>? = null
    @Volatile private var lastUri: String? = null
    @Volatile private var lastText: String? = null

    private val userId: Int get() = Process.myUid() / 100_000

    private val listenerBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == IBinder.FIRST_CALL_TRANSACTION) {
                runCatching { data.enforceInterface(LISTENER_DESCRIPTOR) }
                worker.execute { runCatching { onChanged() } }
                return true
            }
            if (code == IBinder.INTERFACE_TRANSACTION) {
                reply?.writeString(LISTENER_DESCRIPTOR); return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    override fun uid(): Int = Process.myUid()

    override fun startListening(cb: IClipCallback?): String? {
        if (cb == null) return "null callback"
        callback = cb
        return try {
            val cbBinder: IBinder = cb.asBinder()
            runCatching { cbBinder.linkToDeath({ callback = null; unregister() }, 0) }
            register()
        } catch (t: Throwable) {
            "${t.javaClass.simpleName}: ${t.message}"
        }
    }

    override fun stopListening() {
        callback = null
        unregister()
    }

    private fun clip(): Any {
        clipboard?.let { return it }
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "clipboard") as IBinder
        val stub = Class.forName("android.content.IClipboard\$Stub")
        val c = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            ?: error("IClipboard unavailable")
        clipboard = c
        return c
    }

    /** @return null on success, else the reason. */
    @Synchronized
    private fun register(): String? {
        if (listenerProxy != null) return null
        val type = Class.forName(LISTENER_DESCRIPTOR)
        val proxy = Class.forName("$LISTENER_DESCRIPTOR\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, listenerBinder)
            ?: return "listener proxy unavailable"
        val r = ArgFill.invokeBest(clip(), "addPrimaryClipChangedListener", type, proxy, ArgFill.SHELL_PKG, userId)
        if (!r.ok) return "addPrimaryClipChangedListener failed: ${r.error}"
        listenerType = type
        listenerProxy = proxy
        return null
    }

    @Synchronized
    private fun unregister() {
        val proxy = listenerProxy ?: return
        listenerProxy = null
        runCatching {
            ArgFill.invokeBest(clip(), "removePrimaryClipChangedListener", listenerType, proxy, ArgFill.SHELL_PKG, userId)
        }
    }

    /** One clip change: read it as shell and forward a compact description to the app. */
    private fun onChanged() {
        val cb = callback ?: return
        val r = ArgFill.invokeBest(clip(), "getPrimaryClip", null, null, ArgFill.SHELL_PKG, userId)
        if (!r.ok) { runCatching { cb.onError("getPrimaryClip: ${r.error}") }; return }
        val data = r.value as? ClipData ?: return          // null = locked device or cleared clip
        val sensitive = runCatching {
            data.description?.extras?.getBoolean(EXTRA_IS_SENSITIVE, false) == true
        }.getOrDefault(false)
        if (data.itemCount < 1) return
        val item = data.getItemAt(0)
        val uri = item.uri
        val text = item.text?.toString()
        val mime = if (uri != null) runCatching {
            shellCtx?.contentResolver?.getType(uri)
        }.getOrNull() ?: data.description?.let { d -> if (d.mimeTypeCount > 0) d.getMimeType(0) else null }
        else null
        if (sensitive) {
            // Nothing about the content crosses the process boundary for a sensitive clip.
            lastText = null; lastUri = null
            runCatching { cb.onClip(null, 0, null, null, true, seq.incrementAndGet()) }
            return
        }
        lastText = text
        lastUri = uri?.toString()
        val inline = if (text != null && text.length <= INLINE_CHARS) text else null
        runCatching {
            cb.onClip(inline, text?.length ?: 0, uri?.toString(), mime, false, seq.incrementAndGet())
        }
    }

    override fun openClipUri(uri: String?): ParcelFileDescriptor? {
        if (uri == null || uri != lastUri) return null          // only the clip we just saw
        val ctx = shellCtx ?: return null
        val input: InputStream = runCatching { ctx.contentResolver.openInputStream(Uri.parse(uri)) }
            .getOrNull() ?: return null
        return pipeOut { out ->
            input.use { s ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    total += n
                    if (total > CAP) break                      // reader sees > cap and refuses
                }
            }
        }
    }

    override fun openClipText(): ParcelFileDescriptor? {
        val t = lastText ?: return null
        return pipeOut { out -> out.write(t.toByteArray(Charsets.UTF_8)) }
    }

    /** Stream [body] into a pipe on the worker-independent thread; return the read end. */
    private fun pipeOut(body: (java.io.OutputStream) -> Unit): ParcelFileDescriptor? {
        val pair = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: return null
        Thread({
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(pair[1]).use { body(it) }
            }
        }, "clipsync-pipe").apply { isDaemon = true }.start()
        return pair[0]
    }

    override fun destroy() {
        runCatching { stopListening() }
        exitProcess(0)
    }

    private companion object {
        const val LISTENER_DESCRIPTOR = "android.content.IOnPrimaryClipChangedListener"
        const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"
        /** Texts longer than this are pulled through a pipe instead of a oneway binder call
         *  (the async binder buffer is ~0.5 MB shared; 64K chars is 128 KB of UTF-16). */
        const val INLINE_CHARS = 64_000
        const val CAP = 8L * 1024 * 1024
    }
}
