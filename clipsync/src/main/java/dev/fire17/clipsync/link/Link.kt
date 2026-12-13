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
import dev.fire17.clipsync.proto.Lanes
import dev.fire17.clipsync.AppLog
import dev.fire17.clipsync.BuildConfig
import dev.fire17.clipsync.Prefs
import dev.fire17.clipsync.proto.Backoff
import dev.fire17.clipsync.proto.Crypto
import dev.fire17.clipsync.proto.ImgFmt
import dev.fire17.clipsync.proto.Msg
import dev.fire17.clipsync.proto.PairQr
import dev.fire17.clipsync.proto.Recompress
import dev.fire17.clipsync.proto.Wire
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * The CC Voice Sync link (notes/ccvoice-protocol.md), phone side. The MAC accepts, WE dial.
 * Ported from the CCVoice keyboard's SyncLink (play-audio) minus calls/OTA/dictation:
 *  - pairing: QR → dial → {v,auth,who,app_version,app_version_code} → verify HMAC proof → pin node+name
 *    (the secret is never stored or logged), session continues on the same stream;
 *  - sessions: dial pinned node → openBi → hello → require ok:true within 10 s;
 *  - heartbeat both ways ({"type":"ping","t"} every 15 s, 60 s screen-off), answer pings with the SAME t;
 *  - 45 s no-frame watchdog (our own in-flight write is credited back), reconnect ladder, no-network pause;
 *  - read loop ignores anything unknown (ota_offer, call_*, play_*, …);
 *  - one write mutex: header+body of a frame are contiguous on the wire;
 *  - dedup: lastClipHash (16 hex for text, 64 hex for images), advanced only after a successful
 *    write and also set from inbound clips, so nothing bounces.
 *
 * 0.2.0 — LANES v1 (macpatch/v3/PROTOCOL-lanes.md), opt-in per connection: the first frame carries
 * caps:["lanes"]; ONLY if the Mac's ok reply grants it does the session switch to
 *  - one control-stream writer (CtlQueue): the read loop only enqueues (pong/ack/prog), it never
 *    waits on a write; urgent frames go before queued text;
 *  - images (both ways) and big text on their own uni streams ("lanes"), priority −1, 64 KiB
 *    write chunks, paced by the receiver's prog frames; Mac→phone lanes get prog + ack;
 *  - latest-wins apply rule by per-connection seq (an older image never overwrites a newer text);
 *  - the Mac's ping/dead terms (≈3 s / 10 s), checked every 0.5 s, QUIC rx counted as life.
 * Otherwise the session is the 0.1.4 wire, byte for byte (old Mac, keyboard-only daemon).
 * For every session: dial / hello write / hello reply have SEPARATE budgets (15 s / 5 s / 20 s);
 * any handshake failure closes the abandoned connection with close(0,"bye") and the supervisor
 * redials at once (ladder 0,1,2,4,8,15 s; reset after a session that lived ≥ 20 s).
 */
object Link {
    private const val TAG = "link"
    private const val K_KEY = "iroh_secret_key"
    private const val K_PEER = "peer_node"
    private const val K_PEER_NAME = "peer_name"

    private const val HEARTBEAT_MS = 15_000L
    private const val HEARTBEAT_IDLE_MS = 60_000L
    private const val NO_FRAME_MS = 45_000L
    private const val TICK_MS = 3_000L
    private const val TICK_IDLE_MS = 12_000L
    private const val PAIR_DIAL_MS = 15_000L
    private const val PAIR_HANDSHAKE_MS = 20_000L
    private const val LANES_TICK_MS = 500L
    private const val LANES_TICK_IDLE_MS = 1_000L
    private const val CTL_SEND_MS = 20_000L
    private val BYE = "bye".toByteArray(Charsets.UTF_8)
    /** Offer lanes on our first frame. Off = exactly the 0.1.4 first frame. */
    @Volatile var wantLanes = true
    private const val ENDPOINT_CLOSE_MS = 3_000L
    private const val NET_WAIT_MS = 300_000L

    enum class State { UNPAIRED, PARKED, PAIRING, CONNECTING, CONNECTED, OFFLINE, REJECTED }

    private val contain = CoroutineExceptionHandler { _, t ->
        AppLog.log(TAG, "coroutine died (contained): ${t.javaClass.simpleName}: ${t.message?.take(120)}")
    }
    private val rootJob = SupervisorJob()
    private val scope = CoroutineScope(rootJob + Dispatchers.IO + contain)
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
    private val sessionLock = Any()
    private val ladder = Lanes.Ladder()
    private val dialGate = HandshakeGate(maxInFlight = 2)
    @Volatile private var wake = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var lastFrameAt = 0L
    @Volatile private var lastPingAt = 0L
    @Volatile private var writeSince = 0L
    @Volatile private var sessionSince = 0L
    @Volatile private var lastSessionLifeMs = -1L
    @Volatile private var lastClipHash: String? = null
    /** What we applied FROM the Mac: never sent back, even if lastClipHash moved on meanwhile. */
    private val applied = EchoGuard()

    @Volatile private var netUp = true
    /** The network was lost or changed since the endpoint was bound: its sockets/relay link are stale. */
    @Volatile private var needRebind = false
    @Volatile private var lastNet: Network? = null
    @Volatile private var lastNetEventAt = 0L
    @Volatile private var lastRebindAt = 0L
    private const val REBIND_DEBOUNCE_MS = 1_000L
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

    /**
     * Apply-to-phone hooks (set by the service). Called on an IO thread. The last argument says
     * whether the item is STILL the newest one admitted on its connection (LANES §4): the service
     * re-checks it on the main thread right before setPrimaryClip, so an image staged while a newer
     * text arrived can never overwrite that text.
     */
    @Volatile var onRemoteText: ((String, () -> Boolean) -> Unit)? = null
    @Volatile var onRemoteImage: ((ByteArray, String, String, () -> Boolean) -> Unit)? = null

    val paired: Boolean get() = prefs?.getString(K_PEER, null) != null
    val peerName: String get() = prefs?.getString(K_PEER_NAME, null) ?: "computer"
    val connected: Boolean get() = session != null
    /** True while the live session negotiated LANES v1. */
    val lanesOn: Boolean get() = session?.lanes == true

    private class Session(val conn: Connection, val bi: BiStream) {
        val tx: SendStream = bi.send()
        val rx: RecvStream = bi.recv()
        /** The Mac's lanes terms for THIS connection; null = the 0.1.4 wire. Set once, at adopt. */
        @Volatile var terms: Lanes.Terms? = null
        val lanes: Boolean get() = terms != null
        val job: Job = SupervisorJob(rootJob)
        val sc = CoroutineScope(job + Dispatchers.IO + contain)
        val ctl = CtlQueue()
        val gate = Lanes.ApplyGate()
        val txSeq = AtomicInteger(0)
        val window = Lanes.SendWindow()
        @Volatile var since = System.currentTimeMillis()
        @Volatile var lastRx = since          // last inbound frame or lane byte
        @Volatile var lastQuicRx = since      // last time conn.stats().udpRxDatagrams moved
        @Volatile var udpRx = -1L
        @Volatile var lastPing = 0L
        @Volatile var closed = false

        /** Idempotent. Cancels every task of this session and closes the QUIC connection explicitly. */
        fun close(why: String) {
            if (closed) return
            closed = true
            ctl.close()
            job.cancel()
            runCatching { conn.close(0L, BYE) }
            runCatching { conn.close() }
        }
    }

    /** Close a connection we are abandoning so the Mac sees it end (zombie fix, LANES §6). */
    private fun bye(c: Connection?) {
        c ?: return
        runCatching { c.close(0L, BYE) }
        runCatching { c.close() }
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

    /** A detached endpoint nobody references any more: bounded shutdown, then close. Never holds a lock. */
    private suspend fun disposeEndpoint(ep: Endpoint) {
        runCatching { withTimeoutOrNull(ENDPOINT_CLOSE_MS) { ep.shutdown() } }
        runCatching { ep.close() }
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
        writeMutex.withLock { writeLocked(s, payload) }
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

    private suspend fun readFrame(s: Session): ByteArray = Wire.readFrame { n -> s.rx.readExact(n.toUInt()) }

    private fun json(o: JSONObject): ByteArray = o.toString().toByteArray(Charsets.UTF_8)

    /** The supervisor's ping never waits behind a big frame: skipped if the stream is busy. */
    private suspend fun pingNow(s: Session, now: Long): Boolean {
        if (!writeMutex.tryLock()) return false
        return try { writeLocked(s, json(Msg.ping(now))); true } catch (_: Throwable) { false } finally { writeMutex.unlock() }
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
            bye(dialed?.conn)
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
                writeFrame(s, json(Msg.auth(qr.secret, own, appVersion, caps())))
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
            connMutex.withLock { closeSessionLocked(); adoptLocked(s, name, Lanes.terms(reply, wantLanes)) }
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

    private fun caps(): List<String> = if (wantLanes) listOf(Lanes.CAP) else emptyList()

    /**
     * Hello write / reply (on a connection we own; offline() closes it, which also unblocks the call).
     * A handshake step with a budget that HOLDS even if the FFI call ignores cancellation (seen on
     * the emulator: a cold Endpoint.bind + connect took 20.5 s under a 15 s withTimeoutOrNull). The
     * step runs in its own async; on timeout we stop waiting at once, and a result that still arrives
     * later is handed to [onLate] (a late connection is closed, never leaked). Exceptions propagate.
     */
    private suspend fun <T : Any> bounded(ms: Long, onLate: (T) -> Unit = {}, step: suspend () -> T): T? {
        val d = scope.async { step() }
        val r = withTimeoutOrNull(ms) { d.await() }
        if (r == null) {
            d.invokeOnCompletion { e -> if (e == null) runCatching { onLate(d.getCompleted()) } }
            d.cancel()
        }
        return r
    }

    private suspend fun dial(node: String): Session {
        val ep = ensureEndpoint()
        val conn = ep.connect(EndpointAddr(EndpointId.fromString(node), null, listOf()), Wire.ALPN)
        val bi = try { conn.openBi() } catch (t: Throwable) { bye(conn); throw t }
        return try { Session(conn, bi) } catch (t: Throwable) { bye(conn); throw t }
    }

    private fun closeSessionLocked() {
        val s = synchronized(sessionLock) { session.also { session = null } }
        s?.close("replaced")
    }

    /** Caller holds connMutex. [terms] non-null = LANES v1 granted for this connection. */
    private fun adoptLocked(s: Session, name: String, terms: Lanes.Terms?) {
        s.terms = terms
        synchronized(sessionLock) { session = s }
        lastFrameAt = System.currentTimeMillis()
        sessionSince = lastFrameAt
        s.since = lastFrameAt; s.lastRx = lastFrameAt; s.lastQuicRx = lastFrameAt
        lastPingAt = 0L
        setState(State.CONNECTED, if (terms != null) "connected as $name · lanes" else "connected as $name")
        if (terms != null) {
            s.sc.launch { ctlWriter(s) }
            startReadLoop(s)
            s.sc.launch { laneAcceptor(s) }
            s.sc.launch { lanesWatchdog(s) }
        } else {
            startReadLoop(s)
        }
        s.sc.launch { logPath(s) }
    }

    /**
     * Caller holds connMutex. Bounded dial + hello with SEPARATE budgets (LANES §6, the emulator
     * zombie fix): dial ≤ 15 s, hello write ≤ 5 s, reply ≤ 20 s (the Mac's HANDSHAKE_TIMEOUT).
     * Every failure closes what it dialed with close(0,"bye"), so the Mac never keeps a session
     * the phone abandoned; the caller redials at once.
     */
    private suspend fun connectPinned(): Session? {
        session?.let { return it }
        if (!linkWanted) return null
        val node = prefs?.getString(K_PEER, null) ?: return null
        var dialed: Session? = null
        val t0 = System.currentTimeMillis()
        fun offline(why: String): Session? {
            bye(dialed?.conn)
            AppLog.log(TAG, "handshake failed after ${System.currentTimeMillis() - t0} ms: $why — closed it")
            setState(State.OFFLINE, "offline — $peerName not reachable")
            return null
        }
        return try {
            // Dial: detached + generation-guarded (a late connection is closed, never adopted), ≤ 2 in flight.
            val s = when (val r = dialGate.run(scope, Lanes.DIAL_MS, onLate = { late: Session ->
                AppLog.log(TAG, "an abandoned dial completed late — closed it"); bye(late.conn) }) { dial(node) }) {
                is HandshakeGate.R.Ok -> r.value
                HandshakeGate.R.Timeout -> return offline("dial timeout")
                HandshakeGate.R.Busy -> return offline("2 abandoned dials still pending — not starting a third")
                HandshakeGate.R.Stale -> return offline("dial superseded")
            }
            dialed = s
            val tDial = System.currentTimeMillis() - t0
            bounded(Lanes.HELLO_WRITE_MS) { writeFrame(s, json(Msg.hello(ownNodeId(), appVersion, caps()))); true }
                ?: return offline("hello write timeout")
            val reply = bounded(Lanes.HELLO_REPLY_MS) { Msg.parse(readFrame(s)) ?: JSONObject() }
                ?: return offline("hello reply timeout (dial took $tDial ms)")
            if (!reply.optBoolean("ok")) {
                bye(s.conn)
                setState(State.REJECTED, "rejected by $peerName (${reply.optString("error", "auth")}) — re-pair")
                return null
            }
            val name = reply.optString("name", peerName)
            val terms = Lanes.terms(reply, wantLanes)
            adoptLocked(s, name, terms)
            AppLog.log(TAG, "connected to $name in ${System.currentTimeMillis() - t0} ms (dial $tDial ms)" +
                if (terms != null) " · LANES ping ${terms.pingMs / 1000.0}s dead ${terms.deadMs / 1000.0}s" else " · legacy wire")
            s
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) { bye(dialed?.conn); throw t }
            offline("${t.javaClass.simpleName}: ${t.message?.take(80)}")
        }
    }

    private fun startReadLoop(s: Session) {
        val lanes = s.lanes
        (if (lanes) s.sc else scope).launch {
            try {
                while (true) {
                    val raw = readFrame(s)
                    val now = System.currentTimeMillis()
                    lastFrameAt = now
                    s.lastRx = now
                    val msg = Msg.parse(raw) ?: continue
                    if (lanes) { lanesFrame(s, msg); continue }
                    val type = msg.optString("type", "")
                    if (type.isNotEmpty()) {
                        when (type) {
                            "ping" -> writeFrame(s, json(Msg.pong(msg.opt("t"))))
                            "clip_img" -> handleInboundImg(msg, null, s)
                            else -> {}   // pong, ota_offer, ota_*, call_*, play_*, unknown: ignore silently
                        }
                        continue
                    }
                    when (msg.optString("t", "")) {
                        "clip" -> handleInboundText(msg.optString("text", ""), null, s)
                        "ping" -> writeFrame(s, json(Msg.legacyPong()))
                        else -> {}       // legacy pong, dict, unknown: ignore
                    }
                }
            } catch (t: Throwable) {
                if (s.closed && t is kotlinx.coroutines.CancellationException) return@launch
                endSession(s, "read: ${t.javaClass.simpleName}: ${t.message?.take(100)}")
            }
        }
    }

    /**
     * One control frame of a LANES session. NEVER suspends on a write: every reply is enqueued
     * (urgent) for the single writer, so a slow or blocked send can't park this loop.
     */
    private fun lanesFrame(s: Session, msg: JSONObject) {
        val type = msg.optString("type", "")
        if (type.isNotEmpty()) {
            when (type) {
                "ping" -> s.ctl.offer(Wire.encode(json(Msg.pong(msg.opt("t")))), urgent = true)
                "pong" -> {}
                "prog" -> {
                    val sq = msg.opt("seq"); val got = msg.opt("got")
                    if (sq is Number && got is Number) s.window.onProg(sq.toInt(), got.toLong(), System.currentTimeMillis())
                }
                "ack" -> AppLog.log(TAG, "mac acked seq ${msg.opt("seq")}")
                // legacy single-frame image from a lanes Mac (spec §8: tolerate it) — decode off the reader
                "clip_img" -> s.sc.launch { handleInboundImg(msg, seqOf(msg), s) }
                else -> {}       // ota_*, call_*, play_*, unknown: ignore
            }
            return
        }
        when (msg.optString("t", "")) {
            "clip" -> handleInboundText(msg.optString("text", ""), seqOf(msg), s)
            "ping" -> s.ctl.offer(Wire.encode(json(Msg.legacyPong())), urgent = true)
            else -> {}
        }
    }

    private fun seqOf(m: JSONObject): Int? = (m.opt("seq") as? Number)?.toInt()

    /** The single control-stream writer of a LANES session (CtlQueue). Write failure = link gone. */
    private suspend fun ctlWriter(s: Session) {
        try {
            s.ctl.run { bytes -> writeChunked(s.tx, bytes) }
        } catch (t: Throwable) {
            if (s.closed && t is kotlinx.coroutines.CancellationException) return
            endSession(s, "write: ${t.javaClass.simpleName}: ${t.message?.take(100)}")
        }
    }

    /** 64 KiB chunks with write(), never one writeAll() on a big buffer (LANES §2). */
    private suspend fun writeChunked(tx: SendStream, b: ByteArray) {
        var off = 0
        while (off < b.size) {
            val end = minOf(off + Lanes.CHUNK, b.size)
            val n = tx.write(if (off == 0 && end == b.size) b else b.copyOfRange(off, end)).toLong()
            if (n <= 0L) { delay(10); continue }
            off += n.toInt()
        }
    }

    /**
     * LANES liveness (§6): ping every terms.ping s (15 s screen-off); dead after terms.dead s with
     * no inbound frame / lane byte AND no QUIC datagram (relay included); 3 × dead if only QUIC moves.
     */
    private suspend fun lanesWatchdog(s: Session) {
        val t = s.terms ?: return
        while (!s.closed) {
            delay(if (screenOn) LANES_TICK_MS else LANES_TICK_IDLE_MS)
            if (s.closed || session !== s) return
            val now = System.currentTimeMillis()
            runCatching { s.conn.stats().udpRxDatagrams }.getOrNull()?.let { rx ->
                if (rx != s.udpRx) { s.udpRx = rx; s.lastQuicRx = now }
            }
            if (Lanes.dead(now, s.lastRx, s.lastQuicRx, t.deadMs)) {
                AppLog.log(TAG, "watchdog: no frames for ${(now - s.lastRx) / 1000.0}s, no QUIC rx for ${(now - s.lastQuicRx) / 1000.0}s (dead ${t.deadMs / 1000.0}s)")
                endSession(s, "watchdog")
                return
            }
            val every = if (screenOn) t.pingMs else maxOf(t.pingMs, Lanes.SCREEN_OFF_PING_MS)
            if (now - s.lastPing >= every) {
                s.lastPing = now
                s.ctl.offer(Wire.encode(json(Msg.ping(now))), urgent = true)
            }
            if (now - s.since >= Lanes.HEALTHY_SESSION_MS) ladder.onHealthy()
        }
    }

    /** Observability: direct vs relay + rtt of the selected path, logged at connect and on change. */
    private suspend fun logPath(s: Session) {
        var last: String? = null
        var waitMs = 2_000L
        while (!s.closed && session === s) {
            delay(waitMs)
            waitMs = 30_000L
            val sel = runCatching { s.conn.paths().filter { it.isSelected } }.getOrNull() ?: continue
            val p = sel.firstOrNull() ?: continue
            val kind = if (p.isRelay) "relay" else "direct"
            if (kind != last) {
                last = kind
                AppLog.log(TAG, "path $kind, rtt ${p.rttMs} ms")
            }
        }
    }

    // ---------- LANES: Mac → phone lanes ----------

    private suspend fun laneAcceptor(s: Session) {
        while (!s.closed) {
            val rs = try { s.conn.acceptUni() } catch (t: Throwable) {
                if (!s.closed && t !is kotlinx.coroutines.CancellationException) AppLog.log(TAG, "lane acceptor ended: ${t.javaClass.simpleName}")
                return
            }
            s.sc.launch { laneIn(s, rs) }
        }
    }

    private suspend fun laneIn(s: Session, rs: RecvStream) {
        val t = s.terms ?: return
        val prog = Lanes.ProgClock()
        val t0 = System.currentTimeMillis()
        try {
            val stall = Lanes.LANE_STALL_MS
            val r = Lanes.receive(
                t,
                readExact = { n -> withTimeout(stall) { rs.readExact(n.toUInt()) } },
                read = { n -> withTimeout(stall) { rs.read(n.toUInt()) } },
                onBytes = { hdr, got, total ->
                    val now = System.currentTimeMillis()
                    s.lastRx = now; lastFrameAt = now          // lane bytes are proof of life
                    val sq = hdr.seq
                    if (sq != null && prog.due(got, total)) s.ctl.offer(Wire.encode(json(Lanes.prog(sq, got))), urgent = true)
                },
            )
            when (r) {
                is Lanes.Rx.Refused -> {
                    AppLog.log(TAG, "lane refused (${r.why}) — stop(2), link kept")
                    runCatching { rs.stop(Lanes.RESET_STALLED.toULong()) }
                }
                is Lanes.Rx.Broken -> AppLog.log(TAG, "lane discarded (${r.why}), link kept")
                is Lanes.Rx.Item -> {
                    val h = r.header
                    AppLog.log(TAG, "lane ${h.type} seq ${h.seq} ${r.payload.size} B in ${System.currentTimeMillis() - t0} ms" +
                        (if (h.origSha != null) " (recompressed by the Mac)" else ""))
                    if (h.type == "img") inboundImage(r.payload, h.fmt!!, h.sha, h.origSha, h.seq, s)
                    else handleInboundText(String(r.payload, Charsets.UTF_8), h.seq, s)
                }
            }
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException && s.closed) return
            // a reset lane (code 1 = superseded by a newer Mac image), a stall or a closed link: discard
            AppLog.log(TAG, "lane aborted (${e.javaClass.simpleName}) — discarded, link kept")
            if (e is kotlinx.coroutines.TimeoutCancellationException) runCatching { rs.stop(Lanes.RESET_STALLED.toULong()) }
        }
    }

    private fun ackLater(s: Session, seq: Int?) {
        if (s.lanes && seq != null) s.ctl.offer(Wire.encode(json(Lanes.ack(seq))), urgent = true)
    }

    /** Session over (read/write error, watchdog). Idempotent; wakes the supervisor to redial. */
    private fun endSession(s: Session, why: String) {
        val mine = synchronized(sessionLock) {
            if (session === s) {
                session = null
                lastSessionLifeMs = System.currentTimeMillis() - s.since
                true
            } else false
        }
        s.close(why)
        if (mine) {
            AppLog.log(TAG, "link lost after ${(System.currentTimeMillis() - s.since) / 1000.0}s: $why")
            if (linkWanted && paired) setState(State.CONNECTING, "reconnecting — $peerName")
            wake.trySend(Unit)
        }
    }

    private fun handleInboundText(txt: String, seq: Int?, s: Session) {
        if (txt.length > Msg.MAX_CLIP_CHARS) { AppLog.log(TAG, "inbound clip over the text cap — ignored"); ackLater(s, seq); return }
        if (txt.isEmpty()) { ackLater(s, seq); return }
        val admitted = s.gate.admit(seq)
        if (seq != null) AppLog.log(TAG, "inbound text seq $seq (${txt.length} chars) ${if (admitted) "applied" else "older than seq ${s.gate.highest()} — not applied"}")
        if (admitted) {
            // Already-synced: this is what stops it bouncing straight back out (protocol §6.2).
            val h = Crypto.clipKey(txt)
            applied.markApplied(h, System.currentTimeMillis())
            lastClipHash = h
            lastInbound = "text, ${txt.length} chars · ${now()}"
            if (Prefs.applyMac(appCtx ?: return)) {
                val fresh = freshness(s, seq)
                runCatching { onRemoteText?.invoke(txt, fresh) }
            }
        }
        ackLater(s, seq)
    }

    /** Still the newest admitted item of a live connection? (legacy items: always). */
    private fun freshness(s: Session, seq: Int?): () -> Boolean =
        if (seq == null) ({ true }) else ({ s.gate.highest() == seq })

    /** Legacy base64 clip_img (0.1.4 path; also tolerated from a lanes Mac). */
    private fun handleInboundImg(msg: JSONObject, seq: Int?, s: Session) {
        val fmt = ImgFmt.normFmt(msg.optString("fmt"))
        val declared = msg.optString("sha256").lowercase()
        val data = msg.optString("data")
        if (fmt == null || declared.isEmpty() || data.isEmpty()) return
        if (data.length.toLong() / 4L * 3L > ImgFmt.MAX_BYTES) { AppLog.log(TAG, "inbound image over cap — ignored"); return }
        val bytes = runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull() ?: return
        if (bytes.isEmpty() || bytes.size > ImgFmt.MAX_BYTES) return
        val real = Crypto.sha256Hex(bytes)
        if (real != declared) { AppLog.log(TAG, "inbound image sha mismatch — dropped"); return }
        inboundImage(bytes, fmt, real, null, seq, s)
    }

    /** A verified Mac image. Echo guard records BOTH the payload sha and the Mac original (§5). */
    private fun inboundImage(bytes: ByteArray, fmt: String, sha: String, origSha: String?, seq: Int?, s: Session) {
        val admitted = s.gate.admit(seq)
        val now = System.currentTimeMillis()
        applied.markApplied(sha, now)
        if (origSha != null) applied.markApplied(origSha, now)
        if (seq != null) AppLog.log(TAG, "inbound image seq $seq $fmt ${bytes.size} B ${if (admitted) "applied" else "older than seq ${s.gate.highest()} — not applied"}")
        if (admitted) {
            lastClipHash = sha
            lastInbound = "image $fmt, ${bytes.size / 1024} KB · ${now()}"
        }
        // Always STAGED (served by InboundImageProvider = "history", spec §4); the clipboard is set only
        // while it is still the newest item — the service re-checks fresh() right before setPrimaryClip.
        val ctx = appCtx
        if (ctx != null && Prefs.applyMac(ctx)) runCatching { onRemoteImage?.invoke(bytes, fmt, sha, freshness(s, seq)) }
        ackLater(s, seq)
    }

    private suspend fun dropSession(reason: String) {
        val s = connMutex.withLock {
            synchronized(sessionLock) {
                val cur = session
                session = null
                if (cur != null) lastSessionLifeMs = System.currentTimeMillis() - cur.since
                cur
            }
        }
        s?.close(reason)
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
        dialGate.invalidate()
        linkGen.incrementAndGet()
        supervising = false          // the retired loop's finally will not clear it (generation moved)
        wake.trySend(Unit)
        scope.launch {
            var retired: Retired? = null
            connMutex.withLock { closeSessionLocked(); retired = detachEndpoint() }
            closeEndpointDetached(retired)
        }
        stopNetWatch(); stopScreenWatch()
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
                var seenSince = 0L
                while (linkGen.get() == gen && linkWanted && paired) {
                    if (!netUp) {
                        setState(State.OFFLINE, "offline — no network")
                        withTimeoutOrNull(NET_WAIT_MS) { myWake.receive() }
                        netUp = currentNetUp()
                        continue
                    }
                    if (session == null && state != State.OFFLINE && state != State.REJECTED) {
                        setState(State.CONNECTING, "connecting to $peerName…")
                    }
                    if (session == null && needRebind) {
                        // Emulator, relay, 20 s cut: the first dial after the network came back hung its
                        // whole 15 s on the old endpoint (dead sockets + relay link). A fresh bind dials at
                        // once. Same node key (ownKey() from prefs): the Mac still knows this phone.
                        // Debounced: wait until the callbacks are quiet ≥ 1 s, and never rebind twice in 1 s.
                        val quietFor = System.currentTimeMillis() - lastNetEventAt
                        if (quietFor < REBIND_DEBOUNCE_MS) delay(REBIND_DEBOUNCE_MS - quietFor)
                        if (System.currentTimeMillis() - lastRebindAt >= REBIND_DEBOUNCE_MS) {
                            needRebind = false
                            lastRebindAt = System.currentTimeMillis()
                            var retired: Retired? = null
                            connMutex.withLock { if (session == null) retired = detachEndpoint() }
                            if (retired != null) {
                                AppLog.log(TAG, "network changed — rebinding the endpoint (same key)")
                                // The old endpoint is shut on its own coroutine: a blocking FFI shutdown
                                // can never stall the supervisor or the next dial (no epMutex held).
                                scope.launch { disposeEndpoint(retired!!.ep) }
                            }
                        }
                    }
                    val live = try { connMutex.withLock { connectPinned() } } catch (_: Throwable) { null }
                    if (live == null) {
                        // first failure redials at once, then 1, 2, 4, 8, 15 s (LANES §6). Dialing pauses
                        // while there is no network at all; onAvailable wakes us at once (the same branch
                        // at the top of the loop), so a restored network never waits out a backoff.
                        if (!currentNetUp()) { netUp = false; continue }
                        val b = ladder.onDialFailed(screenOn)
                        val n = ladder.fails
                        if (n <= 3 || n % 10 == 0) AppLog.log(TAG, "dial attempt $n failed — retry in ${b / 1000.0}s")
                        if (b > 0) withTimeoutOrNull(b) { myWake.receive() }
                        continue
                    }
                    // A session that just ended: its lifetime decides the wait (0 s after a healthy one).
                    if (sessionSince != seenSince) {
                        seenSince = sessionSince
                        lastSessionLifeMs = -1L
                    }

                    if (!live.lanes) {
                        // ---- the 0.1.4 wire: 15 s ping / 45 s watchdog, on this supervisor's tick ----
                        val now = System.currentTimeMillis()
                        val hb = if (screenOn) HEARTBEAT_MS else HEARTBEAT_IDLE_MS
                        if (now - lastPingAt >= hb && pingNow(live, now)) lastPingAt = now
                        val inFlight = writeSince
                        val writing = inFlight != 0L && now - inFlight < NO_FRAME_MS
                        if (lastFrameAt > 0L && now - lastFrameAt > NO_FRAME_MS && !writing) {
                            AppLog.log(TAG, "watchdog: no frames for ${(now - lastFrameAt) / 1000}s")
                            dropSession("watchdog")
                            continue
                        }
                        if (now - live.since >= Lanes.HEALTHY_SESSION_MS) ladder.onHealthy()
                    }
                    // LANES sessions run their own 0.5 s watchdog/pinger; here we only wait for the end.
                    withTimeoutOrNull(if (screenOn) TICK_MS else TICK_IDLE_MS) { myWake.receive() }
                    if (session == null) {
                        val lived = System.currentTimeMillis() - live.since
                        val b = ladder.onSessionEnded(lived, screenOn)
                        AppLog.log(TAG, "session ended after ${lived / 1000.0}s — redial ${if (b == 0L) "now" else "in ${b / 1000.0}s"}")
                        if (b > 0) withTimeoutOrNull(b) { myWake.receive() }
                    }
                }
            } finally {
                if (linkGen.get() == gen) {
                    supervising = false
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
        val mine = synchronized(sessionLock) {
            if (session === s) {
                session = null
                lastSessionLifeMs = System.currentTimeMillis() - s.since
                true
            } else false
        }
        s.close("write failed")
        if (mine) wake.trySend(Unit)
    }

    /** Write one control frame. LANES: through the single writer (bounded wait); legacy: under writeMutex. */
    private suspend fun writeCtl(s: Session, payload: ByteArray): Boolean {
        if (s.lanes) {
            if (payload.size > Wire.MAX_FRAME_BYTES) return false
            return s.ctl.send(Wire.encode(payload), CTL_SEND_MS)
        }
        writeFrame(s, payload)
        return true
    }

    /** Write one frame, healing a dead link once. Never dials while parked. */
    private suspend fun sendFrame(build: (Session) -> ByteArray): Boolean {
        val s = resolve() ?: return false
        try { if (writeCtl(s, build(s))) return true } catch (_: Throwable) {}
        if (s.lanes && !s.closed && session === s) return false   // lanes: the watchdog decides death, not a write
        dropIfCurrent(s)
        val s2 = resolve() ?: return false
        return try { writeCtl(s2, build(s2)) } catch (_: Throwable) { false }
    }

    /** Phone text clip → Mac. Dedup by the first 16 hex of sha256; the hash advances only on success. */
    fun sendClip(text: String) {
        if (!paired || !Msg.textSendable(text, sensitive = false)) return
        scope.launch {
            clipMutex.withLock {
                val h = Crypto.clipKey(text)
                if (h == lastClipHash) return@withLock
                if (applied.isEcho(h, System.currentTimeMillis())) { lastClipHash = h; return@withLock }   // our own Mac apply
                val ok = try {
                    val s = resolve()
                    val utf8 = text.toByteArray(Charsets.UTF_8)
                    val t = s?.terms
                    if (s != null && t != null && utf8.size >= t.textLaneMin && utf8.size <= t.textMax) {
                        // big text rides a lane of its own (LANES §3), never the control stream
                        val seq = s.txSeq.incrementAndGet()
                        laneOut(s, Lanes.textHeader(seq, Crypto.sha256Hex(utf8), utf8.size), utf8, seq) ||
                            sendFrame { ss -> json(Msg.clip(text, if (ss.lanes) ss.txSeq.incrementAndGet() else null)) }
                    } else {
                        sendFrame { ss -> json(Msg.clip(text, if (ss.lanes) ss.txSeq.incrementAndGet() else null)) }
                    }
                } catch (_: Throwable) { false }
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

    /** One outbound image at a time (lanes); text never waits for it (it holds no clipMutex). */
    private val imgMutex = Mutex()

    /**
     * Phone image (clip or screenshot) → Mac. Dedup by full sha256.
     * LANES: the ORIGINAL bytes, raw (no base64, −25%), on their own uni stream (priority −1,
     * 64 KiB chunks, paced by the Mac's prog frames). 0.2.1: on a lanes session an opaque PNG
     * ≥ 512 KiB goes as JPEG q85 when that saves ≥ 20% — the Mac's own §7 rule mirrored
     * (proto/Recompress.kt), decoded off the main thread, one image at a time, heap-guarded. The
     * header then carries `orig` (the PNG's sha); phone-side dedup stays on the ORIGINAL sha.
     * Legacy: one base64 clip_img frame on the control stream (0.1.4), original bytes always.
     */
    fun sendImage(bytes: ByteArray, origin: String) {
        if (!paired || bytes.isEmpty()) return
        if (bytes.size > ImgFmt.MAX_BYTES) { AppLog.log(TAG, "$origin skipped — over the 8 MiB cap"); return }
        ImgFmt.sniff(bytes) ?: run { AppLog.log(TAG, "$origin skipped — not png/jpeg/gif/webp"); return }
        scope.launch {
            val origSha = Crypto.sha256Hex(bytes)
            // dedup on the ORIGINAL (what the phone clipboard / MediaStore holds)
            val skip = clipMutex.withLock {
                when {
                    origSha == lastClipHash -> true
                    applied.isEcho(origSha, System.currentTimeMillis()) -> { lastClipHash = origSha; true }
                    else -> false
                }
            }
            if (skip) return@launch
            imgMutex.withLock {
                val s0 = resolve()
                val lanes = s0?.lanes == true
                val payload = if (lanes) shrink(bytes, origin) else bytes
                val fmt = ImgFmt.sniff(payload) ?: return@withLock
                val sha = if (payload === bytes) origSha else Crypto.sha256Hex(payload)
                val orig = if (payload === bytes) null else Triple(ImgFmt.sniff(bytes) ?: "png", origSha, bytes.size)
                val (w, h) = dims(payload)
                val t0 = System.currentTimeMillis()
                val ok = try {
                    if (s0 != null && lanes && payload.size <= (s0.terms?.imgMax ?: ImgFmt.MAX_BYTES)) {
                        val seq = s0.txSeq.incrementAndGet()
                        laneOut(s0, Lanes.imgHeader(seq, fmt, sha, w, h, payload.size, orig), payload, seq) ||
                            sendFrame { Msg.clipImgFrame(payload, fmt, w, h, sha) }   // spec §8: openUni failed → legacy frame
                    } else {
                        sendFrame { Msg.clipImgFrame(payload, fmt, w, h, sha) }
                    }
                } catch (t: Throwable) {
                    AppLog.log(TAG, "$origin send failed: ${t.javaClass.simpleName}"); false
                }
                if (ok) {
                    clipMutex.withLock { lastClipHash = origSha }
                    val line = "$fmt ${w}x$h, ${payload.size / 1024} KB · ${now()}"
                    if (origin == "screenshot") lastShotSent = line else lastClipSent = "image $line"
                    AppLog.log(TAG, "$origin sent ($fmt ${w}x$h, ${payload.size} B, " +
                        "sha ${sha.take(8)}, ${System.currentTimeMillis() - t0} ms${if (lanes) ", lane" else ""}" +
                        "${if (orig != null) ", orig png ${orig.third} B sha ${origSha.take(8)}" else ""})")
                } else {
                    AppLog.log(TAG, "$origin NOT sent — link down")
                }
                runCatching { onStateChanged?.invoke() }
            }
        }
    }

    /**
     * The 0.2.1 recompress step: CPU work on Dispatchers.Default (never the main thread), called
     * under imgMutex so at most one decoded bitmap exists. Any failure → the original bytes.
     */
    private suspend fun shrink(bytes: ByteArray, origin: String): ByteArray {
        if (bytes.size < Recompress.MIN_BYTES) return bytes
        val t0 = System.currentTimeMillis()
        val out = withContext(Dispatchers.Default) {
            runCatching { Recompress.maybe(bytes, BitmapCodec, BitmapCodec.freeHeap()) }
                .getOrElse { Recompress.Out(bytes, false, "error ${it.javaClass.simpleName}") }
        }
        AppLog.log(TAG, "$origin recompress: ${if (out.recompressed) "yes" else "no"} — ${out.why} " +
            "(${System.currentTimeMillis() - t0} ms)")
        return out.payload
    }

    /**
     * Phone → Mac lane (LANES §3, §3.1): openUni, priority −1, header, then the payload in
     * ≤ 64 KiB writes kept inside the Mac's prog window. Returns false only if the lane could not
     * be opened (the caller falls back to the legacy frame); a lane that breaks midway is reset
     * and reported as not sent.
     */
    private suspend fun laneOut(s: Session, hdr: JSONObject, payload: ByteArray, seq: Int): Boolean {
        val us = try { s.conn.openUni() } catch (t: Throwable) {
            AppLog.log(TAG, "openUni failed (${t.javaClass.simpleName}) — legacy frame instead"); return false
        }
        try {
            runCatching { us.setPriority(-1) }
            writeChunked(us, Lanes.encodeHead(hdr))
            var off = 0
            var lastMove = System.currentTimeMillis()
            val start = lastMove
            var unpaced = false
            while (off < payload.size) {
                if (s.closed) throw IllegalStateException("session closed")
                val now = System.currentTimeMillis()
                if (!unpaced && !s.window.sawProg(seq) && off > 0 && now - start > Lanes.NO_PROG_UNPACED_MS) {
                    unpaced = true
                    AppLog.log(TAG, "lane seq $seq: no prog from the Mac in ${Lanes.NO_PROG_UNPACED_MS / 1000}s — unpaced")
                }
                val room = if (unpaced) Lanes.CHUNK.toLong() else s.window.room(seq, off.toLong())
                if (room <= 0L) {
                    if (now - lastMove > Lanes.LANE_STALL_MS) throw IllegalStateException("lane stalled")
                    delay(20)
                    continue
                }
                val end = minOf(payload.size, off + minOf(Lanes.CHUNK.toLong(), room).toInt())
                val n = us.write(payload.copyOfRange(off, end)).toLong()
                if (n <= 0L) { delay(10); continue }
                off += n.toInt()
                lastMove = System.currentTimeMillis()
            }
            us.finish()
            return true
        } catch (t: Throwable) {
            runCatching { us.reset(Lanes.RESET_STALLED.toULong()) }
            s.window.forget(seq)
            if (t is kotlinx.coroutines.CancellationException) throw t
            throw IllegalStateException("lane failed: ${t.javaClass.simpleName}: ${t.message?.take(60)}")
        } finally {
            s.window.forget(seq)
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
        lastNet = runCatching { cm.activeNetwork }.getOrNull()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (lastNet != null && lastNet != network) needRebind = true
                lastNet = network
                lastNetEventAt = System.currentTimeMillis()
                AppLog.log(TAG, "network available")
                netUp = true; wake.trySend(Unit)
            }
            override fun onLost(network: Network) {
                needRebind = true
                lastNetEventAt = System.currentTimeMillis()
                AppLog.log(TAG, "network lost")
                netUp = runCatching { cm.activeNetwork != null }.getOrDefault(false)
            }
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
