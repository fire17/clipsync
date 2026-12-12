package dev.fire17.clipsync.link

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.os.PowerManager
import android.util.Base64
import computer.iroh.BiStream
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import computer.iroh.EndpointOptions
import computer.iroh.RecvStream
import computer.iroh.SecretKey
import computer.iroh.SendStream
import computer.iroh.presetN0
import dev.fire17.clipsync.AppLog
import dev.fire17.clipsync.BuildConfig
import dev.fire17.clipsync.Prefs
import dev.fire17.clipsync.proto.Backoff
import dev.fire17.clipsync.proto.Crypto
import dev.fire17.clipsync.proto.ImgFmt
import dev.fire17.clipsync.proto.Msg
import dev.fire17.clipsync.proto.PairQr
import dev.fire17.clipsync.proto.Wire
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * The CC Voice Sync link (notes/ccvoice-protocol.md), phone side. The MAC accepts, WE dial.
 * Ported from the CCVoice keyboard's SyncLink (play-audio) minus calls/OTA/dictation:
 *  - pairing: QR → dial → {v,auth,who,app_version,app_version_code} → verify HMAC proof → pin node+name
 *    (the secret is never stored or logged), session continues on the same stream;
 *  - sessions: dial pinned node → openBi → hello → require ok:true within 10 s;
 *  - heartbeat both ways ({"type":"ping","t"} every 15 s, 20 s screen-off — Heartbeat.kt), answer EVERY Mac
 *    ping with the SAME t at once: the read loop never blocks on a write (PongSlot), pongs jump no queue
 *    but the single mutex (a frame in flight cannot be interrupted, see writeLocked);
 *  - 45 s no-frame watchdog (our own in-flight write is credited back, inbound bytes of a big frame count
 *    as life, a tick right after a process freeze never kills), reconnect ladder, no-network pause;
 *  - partial WakeLock only while a session is live or being (re)dialed (KeepAlive.kt);
 *  - read loop ignores anything unknown (ota_offer, call_*, play_*, …);
 *  - one write mutex: header+body of a frame are contiguous on the wire;
 *  - dedup: lastClipHash (16 hex for text, 64 hex for images), advanced only after a successful
 *    write and also set from inbound clips, so nothing bounces.
 */
object Link {
    private const val TAG = "link"
    private const val K_KEY = "iroh_secret_key"
    private const val K_PEER = "peer_node"
    private const val K_PEER_NAME = "peer_name"

    private const val HEARTBEAT_MS = Heartbeat.PING_MS
    private const val NO_FRAME_MS = Heartbeat.NO_FRAME_MS
    /** Frames above this get a ping written right before them (same lock) so the Mac's 45 s clock is fresh. */
    private const val BIG_FRAME_BYTES = 256 * 1024
    /** Inbound bodies are read in slices of this size; each slice counts as life for our watchdog. */
    private const val RX_SLICE = 256 * 1024
    private const val HELLO_MS = 10_000L
    private const val PAIR_DIAL_MS = 15_000L
    private const val PAIR_HANDSHAKE_MS = 20_000L
    private const val ENDPOINT_CLOSE_MS = 3_000L
    private const val NET_WAIT_MS = 300_000L

    enum class State { UNPAIRED, PARKED, PAIRING, CONNECTING, CONNECTED, OFFLINE, REJECTED }

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t ->
            AppLog.log(TAG, "coroutine died (contained): ${t.javaClass.simpleName}: ${t.message?.take(120)}")
        },
    )
    private val connMutex = Mutex()   // session lifecycle
    private val writeMutex = Mutex()  // raw frame writes
    private val clipMutex = Mutex()   // dedup check + send
    private val epMutex = Mutex()     // endpoint bind / shutdown

    private var prefs: SharedPreferences? = null
    private var appCtx: Context? = null

    @Volatile private var endpoint: Endpoint? = null
    @Volatile private var session: Session? = null
    @Volatile private var linkWanted = false
    @Volatile private var supervising = false
    private val linkGen = AtomicInteger(0)
    @Volatile private var wake = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var lastFrameAt = 0L
    @Volatile private var lastPingAt = 0L
    @Volatile private var writeSince = 0L
    @Volatile private var sessionSince = 0L
    @Volatile private var lastSessionLifeMs = -1L
    @Volatile private var lastClipHash: String? = null
    @Volatile private var lastRxAt = 0L          // last inbound bytes (also mid-frame)
    @Volatile private var waitStart = 0L          // when the supervisor's last tick wait began
    @Volatile private var thawGraceUsed = false
    /** What we applied FROM the Mac: never sent back, even if lastClipHash moved on meanwhile. */
    private val applied = EchoGuard()

    @Volatile private var netUp = true
    private var netCb: ConnectivityManager.NetworkCallback? = null
    @Volatile private var screenOn = true
    private var screenCb: BroadcastReceiver? = null

    // ---- observable state for the UI / notification ----
    @Volatile var state: State = State.UNPAIRED; private set
    @Volatile var detail: String = "not paired"; private set
    @Volatile var lastClipSent: String = "—"; private set
    @Volatile var lastShotSent: String = "—"; private set
    @Volatile var lastInbound: String = "—"; private set
    @Volatile var onStateChanged: (() -> Unit)? = null

    /** Apply-to-phone hooks (set by the service). Called on an IO thread. */
    @Volatile var onRemoteText: ((String) -> Unit)? = null
    @Volatile var onRemoteImage: ((ByteArray, String, String) -> Unit)? = null

    val paired: Boolean get() = prefs?.getString(K_PEER, null) != null
    val peerName: String get() = prefs?.getString(K_PEER_NAME, null) ?: "computer"
    val connected: Boolean get() = session != null

    private class Session(val conn: Connection, val bi: BiStream) {
        val tx: SendStream = bi.send()
        val rx: RecvStream = bi.recv()
    }

    private class Retired(val ep: Endpoint)

    fun init(ctx: Context) {
        if (prefs != null) return
        appCtx = ctx.applicationContext
        prefs = Prefs.of(ctx)
        setState(if (paired) State.PARKED else State.UNPAIRED, if (paired) "paired with $peerName" else "not paired")
    }

    private fun setState(s: State, d: String) {
        val changed = s != state || d != detail
        state = s; detail = d
        if (changed) runCatching { onStateChanged?.invoke() }
    }

    private val appVersion: String get() = "clipsync-${BuildConfig.VERSION_NAME}"

    // ---------- identity ----------

    /** Own persistent iroh key, base64 NO_WRAP in app-private prefs (allowBackup=false). */
    @Synchronized
    private fun ownKey(): SecretKey {
        val p = prefs!!
        p.getString(K_KEY, null)?.let { stored ->
            runCatching { return SecretKey.fromBytes(Base64.decode(stored, Base64.NO_WRAP)) }
        }
        val fresh = SecretKey.generate()
        p.edit().putString(K_KEY, Base64.encodeToString(fresh.toBytes(), Base64.NO_WRAP)).commit()
        return fresh
    }

    fun ownNodeId(): String = ownKey().public().toString()

    private suspend fun ensureEndpoint(): Endpoint {
        endpoint?.let { return it }
        return epMutex.withLock {
            endpoint ?: Endpoint.bind(
                EndpointOptions(preset = presetN0(), secretKey = ownKey().toBytes(), alpns = listOf(Wire.ALPN)),
            ).also {
                endpoint = it
                AppLog.log(TAG, "endpoint bound, node=" + ownNodeId().take(12))
            }
        }
    }

    /** Caller holds connMutex. */
    private fun detachEndpoint(): Retired? {
        val ep = endpoint ?: return null
        endpoint = null
        return Retired(ep)
    }

    /** Never under connMutex: a blocking FFI shutdown must not wedge every later dial. */
    private suspend fun closeEndpointDetached(r: Retired?) {
        r ?: return
        epMutex.withLock {
            if (endpoint === r.ep) return@withLock
            runCatching { withTimeoutOrNull(ENDPOINT_CLOSE_MS) { r.ep.shutdown() } }
            runCatching { r.ep.close() }
        }
    }

    // ---------- framing ----------

    private suspend fun writeFrame(s: Session, payload: ByteArray) {
        writeMutex.withLock {
            // A frame is atomic on the wire: nothing (not even a pong) can go out while its body uploads,
            // and the Mac only counts COMPLETE frames. Refresh the Mac's 45 s clock right before a big one.
            if (payload.size > BIG_FRAME_BYTES) {
                runCatching { writeLocked(s, json(Msg.ping(System.currentTimeMillis()))) }
            }
            val t0 = System.currentTimeMillis()
            writeLocked(s, payload)
            val ms = System.currentTimeMillis() - t0
            if (payload.size > BIG_FRAME_BYTES && ms > 10_000L) {
                AppLog.log(TAG, "slow upload: ${payload.size / 1024} KB took ${ms / 1000}s (Mac watchdog is 45 s)")
            }
        }
    }

    /** Caller holds writeMutex. Credits our own write time back to the watchdog clock. */
    private suspend fun writeLocked(s: Session, payload: ByteArray) {
        if (payload.size > Wire.MAX_FRAME_BYTES) throw Wire.FrameTooLarge(payload.size.toLong())
        val started = System.currentTimeMillis()
        writeSince = started
        try {
            s.tx.writeAll(Wire.header(payload.size))
            s.tx.writeAll(payload)
        } finally {
            val done = System.currentTimeMillis()
            writeSince = 0L
            val held = done - started
            val f = lastFrameAt
            if (held > 0L && f > 0L) lastFrameAt = minOf(done, f + held)
        }
    }

    /** Bodies are read in [RX_SLICE] pieces: a slow multi-MB image from the Mac keeps the link alive. */
    private suspend fun readFrame(s: Session): ByteArray =
        Wire.readFrame({ n -> s.rx.readExact(n.toUInt()).also { lastRxAt = System.currentTimeMillis() } }, RX_SLICE)

    private fun json(o: JSONObject): ByteArray = o.toString().toByteArray(Charsets.UTF_8)

    /** The supervisor's ping never waits behind a big frame: skipped if the stream is busy. */
    private suspend fun pingNow(s: Session, now: Long): Boolean {
        if (!writeMutex.tryLock()) return false
        return try { writeLocked(s, json(Msg.ping(now))); true } catch (_: Throwable) { false } finally { writeMutex.unlock() }
    }

    /**
     * Answer a Mac ping WITHOUT blocking the read loop. If a pong is already queued (a big frame holds the
     * mutex), the newer t just replaces it: one pong goes out the instant the stream is free.
     */
    private fun queuePong(s: Session, slot: PongSlot, t: Any?) {
        if (!slot.offer(t)) return
        scope.launch {
            writeMutex.withLock {
                val pt = slot.take() ?: return@withLock
                if (session !== s) return@withLock
                runCatching { writeLocked(s, json(Msg.pong(pt))) }
                    .onFailure { AppLog.log(TAG, "pong write failed: ${it.javaClass.simpleName}") }
            }
        }
    }

    // ---------- pairing ----------

    /** Pair from the QR text (scanned or pasted). [onDone] runs on an IO thread. */
    fun pair(qrText: String, onDone: (ok: Boolean, err: String?) -> Unit) {
        val qr = PairQr.parse(qrText)
        if (qr == null) { onDone(false, "not a CC Voice Sync pairing QR"); return }
        scope.launch { pairTo(qr, onDone) }
    }

    private suspend fun pairTo(qr: PairQr, onDone: (Boolean, String?) -> Unit) {
        var dialed: Session? = null
        val before = state to detail
        fun fail(why: String) {
            runCatching { dialed?.conn?.close() }
            AppLog.log(TAG, "pairing failed: $why")
            setState(before.first, before.second)
            onDone(false, why)
        }
        try {
            setState(State.PAIRING, "pairing…")
            val s = withTimeoutOrNull(PAIR_DIAL_MS) { dial(qr.node).also { dialed = it } }
                ?: return fail("the computer did not answer (dial timeout)")
            val own = ownNodeId()
            val reply = withTimeoutOrNull(PAIR_HANDSHAKE_MS) {
                writeFrame(s, json(Msg.auth(qr.secret, own, appVersion)))
                Msg.parse(readFrame(s))
            } ?: return fail("the computer did not answer (handshake timeout)")
            if (!reply.optBoolean("ok")) return fail("rejected: " + reply.optString("error", "auth"))
            if (!Crypto.proofOk(qr.secret, own, reply.optString("proof", ""))) {
                return fail("the computer failed the pairing proof")
            }
            val name = reply.optString("name", "computer")
            prefs!!.edit().putString(K_PEER, qr.node).putString(K_PEER_NAME, name).commit()
            lastClipHash = null
            applied.clear()
            lastSessionLifeMs = -1L
            AppLog.log(TAG, "paired with $name (node ${qr.node.take(8)}…)")
            // Proven: swap in. The Mac continues on this same stream (no re-hello).
            linkWanted = true
            connMutex.withLock { closeSessionLocked(); adoptLocked(s, name) }
            startSupervisor()
            onDone(true, null)
        } catch (t: Throwable) {
            fail("pairing failed: ${t.javaClass.simpleName}: ${t.message?.take(80)}")
        }
    }

    fun unpair() {
        prefs?.edit()?.remove(K_PEER)?.remove(K_PEER_NAME)?.commit()
        lastClipHash = null
        park()
        setState(State.UNPAIRED, "not paired")
        AppLog.log(TAG, "unpaired")
    }

    // ---------- session ----------

    private suspend fun dial(node: String): Session {
        val ep = ensureEndpoint()
        val conn = ep.connect(EndpointAddr(EndpointId.fromString(node), null, listOf()), Wire.ALPN)
        val bi = try { conn.openBi() } catch (t: Throwable) { runCatching { conn.close() }; throw t }
        return try { Session(conn, bi) } catch (t: Throwable) { runCatching { conn.close() }; throw t }
    }

    private fun closeSessionLocked() {
        runCatching { session?.conn?.close() }
        session = null
    }

    /** Caller holds connMutex. */
    private fun adoptLocked(s: Session, name: String) {
        session = s
        lastFrameAt = System.currentTimeMillis()
        lastRxAt = lastFrameAt
        sessionSince = lastFrameAt
        lastPingAt = 0L
        KeepAlive.hold(appCtx, true)
        setState(State.CONNECTED, "connected as $name")
        startReadLoop(s)
    }

    /** Caller holds connMutex. Bounded dial + hello; closes what it dialed on every failure. */
    private suspend fun connectPinned(): Session? {
        session?.let { return it }
        if (!linkWanted) return null
        val node = prefs?.getString(K_PEER, null) ?: return null
        var dialed: Session? = null
        return try {
            val reply = withTimeoutOrNull(HELLO_MS) {
                val s = dial(node)
                dialed = s
                writeFrame(s, json(Msg.hello(ownNodeId(), appVersion)))
                Msg.parse(readFrame(s))
            }
            val s: Session? = dialed
            if (reply == null || s == null) {
                runCatching { dialed?.conn?.close() }
                setState(State.OFFLINE, "offline — $peerName not reachable")
                return null
            }
            if (!reply.optBoolean("ok")) {
                runCatching { s.conn.close() }
                setState(State.REJECTED, "rejected by $peerName (${reply.optString("error", "auth")}) — re-pair")
                return null
            }
            val name = reply.optString("name", peerName)
            adoptLocked(s, name)
            AppLog.log(TAG, "connected to $name")
            s
        } catch (t: Throwable) {
            runCatching { dialed?.conn?.close() }
            setState(State.OFFLINE, "offline — ${t.javaClass.simpleName}")
            null
        }
    }

    private fun startReadLoop(s: Session) {
        val pongs = PongSlot()
        scope.launch {
            try {
                while (true) {
                    val raw = readFrame(s)
                    lastFrameAt = System.currentTimeMillis()
                    val msg = Msg.parse(raw) ?: continue
                    val type = msg.optString("type", "")
                    if (type.isNotEmpty()) {
                        when (type) {
                            "ping" -> queuePong(s, pongs, msg.opt("t"))   // never blocks this loop
                            "clip_img" -> handleInboundImg(msg)
                            else -> {}   // pong, ota_offer, ota_*, call_*, play_*, unknown: ignore silently
                        }
                        continue
                    }
                    when (msg.optString("t", "")) {
                        "clip" -> handleInboundText(msg.optString("text", ""))
                        "ping" -> scope.launch { runCatching { writeFrame(s, json(Msg.legacyPong())) } }
                        else -> {}       // legacy pong, dict, unknown: ignore
                    }
                }
            } catch (t: Throwable) {
                val mine = connMutex.withLock {
                    if (session === s) {
                        session = null
                        lastSessionLifeMs = System.currentTimeMillis() - sessionSince
                        true
                    } else false
                }
                runCatching { s.conn.close() }
                if (mine) {
                    if (!linkWanted) KeepAlive.hold(appCtx, false)
                    AppLog.log(TAG, "link lost: ${t.javaClass.simpleName}: ${t.message?.take(100)}")
                    if (linkWanted && paired) setState(State.CONNECTING, "reconnecting — $peerName")
                    wake.trySend(Unit)
                }
            }
        }
    }

    private fun handleInboundText(txt: String) {
        if (txt.length > Msg.MAX_CLIP_CHARS) { AppLog.log(TAG, "inbound clip over the text cap — ignored"); return }
        if (txt.isEmpty()) return
        // Already-synced: this is what stops it bouncing straight back out (protocol §6.2).
        val h = Crypto.clipKey(txt)
        applied.markApplied(h, System.currentTimeMillis())
        lastClipHash = h
        lastInbound = "text, ${txt.length} chars · ${now()}"
        if (Prefs.applyMac(appCtx ?: return)) runCatching { onRemoteText?.invoke(txt) }
    }

    private fun handleInboundImg(msg: JSONObject) {
        val fmt = ImgFmt.normFmt(msg.optString("fmt"))
        val declared = msg.optString("sha256").lowercase()
        val data = msg.optString("data")
        if (fmt == null || declared.isEmpty() || data.isEmpty()) return
        if (data.length.toLong() / 4L * 3L > ImgFmt.MAX_BYTES) { AppLog.log(TAG, "inbound image over cap — ignored"); return }
        val bytes = runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull() ?: return
        if (bytes.isEmpty() || bytes.size > ImgFmt.MAX_BYTES) return
        val real = Crypto.sha256Hex(bytes)
        if (real != declared) { AppLog.log(TAG, "inbound image sha mismatch — dropped"); return }
        applied.markApplied(real, System.currentTimeMillis())
        lastClipHash = real
        lastInbound = "image $fmt, ${bytes.size / 1024} KB · ${now()}"
        if (Prefs.applyMac(appCtx ?: return)) runCatching { onRemoteImage?.invoke(bytes, fmt, real) }
    }

    private suspend fun dropSession(reason: String) {
        connMutex.withLock {
            val s = session
            runCatching { s?.conn?.close() }
            session = null
            if (s != null) lastSessionLifeMs = System.currentTimeMillis() - sessionSince
        }
        if (paired && linkWanted) setState(State.CONNECTING, "reconnecting — $peerName")
        AppLog.log(TAG, "link dropped ($reason)")
    }

    // ---------- hosting: arm / park ----------

    /** A host (the foreground service) wants the link. Idempotent. */
    fun arm() {
        if (!paired) { setState(State.UNPAIRED, "not paired"); return }
        linkWanted = true
        if (supervising) { wake.trySend(Unit); return }
        startSupervisor()
    }

    /** No host: close the session and the endpoint. Idempotent. */
    fun park() {
        linkWanted = false
        linkGen.incrementAndGet()
        supervising = false          // the retired loop's finally will not clear it (generation moved)
        wake.trySend(Unit)
        scope.launch {
            var retired: Retired? = null
            connMutex.withLock { closeSessionLocked(); retired = detachEndpoint() }
            closeEndpointDetached(retired)
        }
        stopNetWatch(); stopScreenWatch()
        KeepAlive.hold(appCtx, false)
        if (paired) setState(State.PARKED, "paused — paired with $peerName")
    }

    /** User presence (UI resumed): cut any backoff wait short. */
    fun nudge() { wake.trySend(Unit) }

    private fun startSupervisor() {
        linkWanted = true
        ensureNetWatch(); ensureScreenWatch()
        val gen = linkGen.incrementAndGet()
        val myWake = Channel<Unit>(Channel.CONFLATED)
        wake = myWake
        supervising = true
        scope.launch {
            try {
                var attempts = 0
                var seenSince = 0L
                while (linkGen.get() == gen && linkWanted && paired) {
                    // CPU stays up while live and during the fast part of the redial ladder (~90 s), never longer.
                    KeepAlive.hold(appCtx, session != null || attempts < Backoff.SLOW_AFTER)
                    if (!netUp) {
                        KeepAlive.hold(appCtx, false)
                        setState(State.OFFLINE, "offline — no network")
                        withTimeoutOrNull(NET_WAIT_MS) { myWake.receive() }
                        netUp = currentNetUp()
                        continue
                    }
                    if (session == null && state != State.OFFLINE && state != State.REJECTED) {
                        setState(State.CONNECTING, "connecting to $peerName…")
                    }
                    val live = try { connMutex.withLock { connectPinned() } } catch (_: Throwable) { null }
                    if (live == null) {
                        attempts++
                        val b = Backoff.forAttempt(attempts, screenOn)
                        if (attempts <= 3 || attempts % 10 == 0) AppLog.log(TAG, "dial attempt $attempts failed — retry in ${b / 1000}s")
                        withTimeoutOrNull(b) { myWake.receive() }
                        continue
                    }
                    // A handshake is not health: a session that died within one heartbeat counts as a failure.
                    if (sessionSince != seenSince) {
                        seenSince = sessionSince
                        val prev = lastSessionLifeMs
                        lastSessionLifeMs = -1L
                        if (prev in 0 until HEARTBEAT_MS) {
                            attempts++
                            withTimeoutOrNull(Backoff.forAttempt(attempts, screenOn)) { myWake.receive() }
                        }
                    }
                    if (attempts > 0 && System.currentTimeMillis() - sessionSince >= HEARTBEAT_MS) attempts = 0

                    val now = System.currentTimeMillis()
                    val tick = Heartbeat.tick(screenOn)
                    val grace = Heartbeat.thawed(waitStart, now, tick) && !thawGraceUsed
                    if (Heartbeat.pingDue(now, lastPingAt, screenOn) && pingNow(live, now)) lastPingAt = now
                    val alive = maxOf(lastFrameAt, lastRxAt)
                    val silent = now - alive > NO_FRAME_MS
                    if (Heartbeat.shouldDrop(now, alive, writeSince, grace)) {
                        AppLog.log(TAG, "watchdog: no frames for ${(now - alive) / 1000}s")
                        waitStart = 0L; thawGraceUsed = false
                        dropSession("watchdog")
                        continue
                    }
                    if (grace && silent) AppLog.log(TAG, "thawed after ${(now - waitStart) / 1000}s — probing before the watchdog")
                    thawGraceUsed = grace && silent
                    waitStart = System.currentTimeMillis()
                    withTimeoutOrNull(tick) { myWake.receive() }
                }
            } finally {
                if (linkGen.get() == gen) {
                    supervising = false
                    KeepAlive.hold(appCtx, false)
                    stopNetWatch(); stopScreenWatch()
                }
            }
        }
    }

    // ---------- outbound ----------

    private suspend fun resolve(): Session? {
        if (!linkWanted) return null
        session?.let { return it }
        return connMutex.withLock { connectPinned() }
    }

    private suspend fun dropIfCurrent(s: Session) {
        connMutex.withLock {
            if (session === s) {
                session = null
                lastSessionLifeMs = System.currentTimeMillis() - sessionSince
            }
        }
        runCatching { s.conn.close() }
    }

    /** Write one frame, healing a dead link once. Never dials while parked. */
    private suspend fun sendFrame(payload: ByteArray): Boolean {
        val s = resolve() ?: return false
        try { writeFrame(s, payload); return true } catch (_: Throwable) {}
        dropIfCurrent(s)
        val s2 = resolve() ?: return false
        return try { writeFrame(s2, payload); true } catch (_: Throwable) { false }
    }

    /** Phone text clip → Mac. Dedup by the first 16 hex of sha256; the hash advances only on success. */
    fun sendClip(text: String) {
        if (!paired || !Msg.textSendable(text, sensitive = false)) return
        scope.launch {
            clipMutex.withLock {
                val h = Crypto.clipKey(text)
                if (h == lastClipHash) return@withLock
                if (applied.isEcho(h, System.currentTimeMillis())) { lastClipHash = h; return@withLock }   // our own Mac apply
                val ok = try { sendFrame(json(Msg.clip(text))) } catch (_: Throwable) { false }
                if (ok) {
                    lastClipHash = h
                    lastClipSent = "text, ${text.length} chars · ${now()}"
                    AppLog.log(TAG, "clip sent (${text.length} chars, ${h.take(6)})")
                } else {
                    AppLog.log(TAG, "clip NOT sent — link down (will retry on the next copy)")
                }
                runCatching { onStateChanged?.invoke() }
            }
        }
    }

    /** Phone image (clip or screenshot) → Mac as one clip_img frame. Dedup by full sha256. */
    fun sendImage(bytes: ByteArray, origin: String) {
        if (!paired || bytes.isEmpty()) return
        if (bytes.size > ImgFmt.MAX_BYTES) { AppLog.log(TAG, "$origin skipped — over the 8 MiB cap"); return }
        val fmt = ImgFmt.sniff(bytes) ?: run { AppLog.log(TAG, "$origin skipped — not png/jpeg/gif/webp"); return }
        scope.launch {
            clipMutex.withLock {
                val sha = Crypto.sha256Hex(bytes)
                if (sha == lastClipHash) return@withLock
                if (applied.isEcho(sha, System.currentTimeMillis())) { lastClipHash = sha; return@withLock }
                val (w, h) = dims(bytes)
                val ok = try { sendFrame(Msg.clipImgFrame(bytes, fmt, w, h, sha)) } catch (t: Throwable) {
                    AppLog.log(TAG, "$origin frame failed: ${t.javaClass.simpleName}"); false
                }
                if (ok) {
                    lastClipHash = sha
                    val line = "$fmt ${w}x$h, ${bytes.size / 1024} KB · ${now()}"
                    if (origin == "screenshot") lastShotSent = line else lastClipSent = "image $line"
                    AppLog.log(TAG, "$origin sent ($fmt ${w}x$h, sha ${sha.take(8)})")
                } else {
                    AppLog.log(TAG, "$origin NOT sent — link down")
                }
                runCatching { onStateChanged?.invoke() }
            }
        }
    }

    /** Mark something we just wrote to the phone clipboard as already-synced (echo guard). */
    fun markSynced(hash: String) { applied.markApplied(hash, System.currentTimeMillis()); lastClipHash = hash }

    private fun dims(b: ByteArray): Pair<Int, Int> = runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(b, 0, b.size, o)
        maxOf(o.outWidth, 0) to maxOf(o.outHeight, 0)
    }.getOrDefault(0 to 0)

    private fun now(): String = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())

    // ---------- connectivity + screen (push, registered only while supervised) ----------

    private fun currentNetUp(): Boolean {
        val cm = appCtx?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        return runCatching { cm.activeNetwork != null }.getOrDefault(true)
    }

    @Synchronized
    private fun ensureNetWatch() {
        if (netCb != null) return
        val cm = appCtx?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        netUp = runCatching { cm.activeNetwork != null }.getOrDefault(true)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { netUp = true; wake.trySend(Unit) }
            override fun onLost(network: Network) { netUp = runCatching { cm.activeNetwork != null }.getOrDefault(false) }
        }
        val ok = runCatching { cm.registerDefaultNetworkCallback(cb); netCb = cb }.isSuccess
        if (!ok) netUp = true
    }

    @Synchronized
    private fun stopNetWatch() {
        val cb = netCb ?: return
        netCb = null
        val cm = appCtx?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        runCatching { cm?.unregisterNetworkCallback(cb) }
    }

    @Synchronized
    private fun ensureScreenWatch() {
        if (screenCb != null) return
        val c = appCtx ?: return
        screenOn = runCatching { (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive }.getOrDefault(true)
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, i: Intent?) {
                val on = i?.action == Intent.ACTION_SCREEN_ON
                screenOn = on
                if (on) wake.trySend(Unit)
            }
        }
        val f = IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) }
        val ok = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 33) c.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED)
            else c.registerReceiver(r, f)
            screenCb = r
        }.isSuccess
        if (!ok) screenOn = true
    }

    @Synchronized
    private fun stopScreenWatch() {
        val r = screenCb ?: return
        screenCb = null
        screenOn = true
        runCatching { appCtx?.unregisterReceiver(r) }
    }
}
