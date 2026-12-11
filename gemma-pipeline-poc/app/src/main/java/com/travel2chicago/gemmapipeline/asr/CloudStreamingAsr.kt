package com.travel2chicago.gemmapipeline.asr

import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val TAG = "CloudAsr"

/** One chunk's cloud transcript. [words] are (startMs, endMs) relative to the chunk's first sample. */
data class CloudTranscript(val text: String, val words: List<Pair<Long, Long>>, val waitMs: Long, val turnOrder: Int = -1)

/**
 * AssemblyAI realtime ASR (2026-12-08 experiment; bench: WER 5.3 % vs Moonshine 14.6 % on F0, field 36/40 vs 28/40).
 *
 * The VAD pipeline drives it frame by frame ([onFrame]): a session opens when speech starts (pre-roll first),
 * every frame is streamed while it is open, and each emitted chunk sends `ForceEndpoint` ([endpoint]); the
 * engine then [await]s that chunk's final turn by its PCM key. Audio is buffered while the socket connects,
 * so nothing is lost. No final turn in time, an error or no signal gives `null` and the caller transcribes the
 * chunk with Moonshine. The session closes after [idleCloseMs] without speech (AssemblyAI bills open time and
 * limits concurrent sessions). The API key stays in the relay: [relayBase]`/asr-token` returns a temporary
 * token plus the profile's keyterms.
 */
class CloudStreamingAsr(
    private val relayBase: String,
    private val appToken: String,
    private val placeProvider: () -> String,
    private val idleCloseMs: Long = 15_000,
    private val sampleRate: Int = 16_000,
    /**
     * AssemblyAI turn detection (2026-12-11, step 2a): "manual" = the VAD cuts every chunk (500 ms silence) and
     * sends ForceEndpoint; "balanced" (or another mode) = AssemblyAI ends the turn where the idea ends and the
     * pipeline cuts the chunk there ([takeTurnEnd]); the VAD silence is only a long fallback.
     * Bench (14 field phrases, 7 with a 700 ms mid pause): balanced split 1/7 vs 7/7 for the VAD, p50 ~480 ms.
     */
    val turnMode: String = "manual",
) : AutoCloseable {

    /** True when AssemblyAI decides where turns end (not "manual"). */
    val autoTurns: Boolean get() = turnMode != "manual"

    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // websocket: no read timeout
        .pingInterval(10, TimeUnit.SECONDS)
        .build()
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "cloud-asr").apply { isDaemon = true } }

    private class Pending(val key: Long, val chunkStartSample: Long, val sentAtNs: Long) {
        val result = CompletableDeferred<CloudTranscript?>()
    }

    private class Session(val id: Int) {
        var ws: WebSocket? = null
        var open = false
        /** Frames and control messages queued while connecting, sent in order on open. */
        val backlog = ArrayList<Any>() // ByteString | String
        var samplesSent = 0L
        val pending = ArrayDeque<Pending>()
        var lastTurnOrder = -1
        /** Turns AssemblyAI ended on its own (auto mode) before the pipeline cut their chunk: (message, arrival). */
        val early = ArrayDeque<Pair<JSONObject, Long>>()
    }

    /** Set when an auto turn end arrives; the pipeline polls it each frame and cuts the running chunk. */
    private val turnEndFlag = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The pipeline's poll: true once per auto turn end (then it cuts the chunk or calls [dropEarlyTurns]). */
    fun takeTurnEnd(): Boolean = turnEndFlag.getAndSet(false)

    /** No chunk to cut (the chunker was not collecting): forget those turns so no later chunk gets their text. */
    fun dropEarlyTurns() {
        synchronized(lock) {
            val s = session ?: return
            if (s.early.isNotEmpty()) Log.i(TAG, "dropped ${s.early.size} auto turn(s) with no chunk")
            s.early.clear()
        }
    }

    private val lock = Any()
    private var session: Session? = null
    private var nextId = 1
    private val byKey = HashMap<Long, Pending>()
    private var lastSpeechNs = 0L
    @Volatile private var disabledUntilMs = 0L
    private var consecutiveFailures = 0

    // Prefetched token (single use) + keyterms.
    private data class Token(val token: String, val keyterms: List<String>, val atMs: Long)
    @Volatile private var prefetched: Token? = null

    /**
     * Live text (2026-12-10, step 2b): called with each partial transcript of the turn still open (no endpoint
     * sent yet), its AssemblyAI turn order, and a snapshot of the turn's audio so far. Runs on the socket thread.
     */
    @Volatile var onPartial: ((turnOrder: Int, text: String, audio: () -> ShortArray) -> Unit)? = null

    /** Audio of the chunk being collected (speech since onset), for the speaker check of live segments. */
    private val turnAudio = ArrayList<ShortArray>()
    private var turnAudioSamples = 0

    private fun turnAudioSnapshot(): ShortArray = synchronized(lock) {
        val out = ShortArray(turnAudioSamples)
        var o = 0
        for (f in turnAudio) { System.arraycopy(f, 0, out, o, f.size); o += f.size }
        out
    }

    private fun keepTurnAudio(f: ShortArray) {
        if (turnAudioSamples > sampleRate * 15) return // 15 s is plenty for a voice check
        turnAudio += f; turnAudioSamples += f.size
    }

    /** Dev switch / diagnostics. */
    @Volatile var enabled: Boolean = true
    val isUsable: Boolean get() = enabled && System.currentTimeMillis() >= disabledUntilMs

    fun warmUp() = io.execute { runCatching { prefetched = fetchToken() }.onFailure { Log.w(TAG, "token prefetch failed: ${it.message}") } }

    /**
     * Called by the VAD pipeline for every 16 kHz frame it feeds the chunker. [speechStart] is true on the frame
     * the chunker starts collecting; [preRoll] then holds the chunk's frames so far (pre-roll + this frame).
     */
    fun onFrame(frame: ShortArray, collecting: Boolean, speechStart: Boolean, preRoll: List<ShortArray>?) {
        val now = System.nanoTime()
        synchronized(lock) {
            if (collecting) lastSpeechNs = now
            if (speechStart) { turnAudio.clear(); turnAudioSamples = 0; for (f in preRoll ?: listOf(frame)) keepTurnAudio(f) }
            else if (collecting) keepTurnAudio(frame)
            var s = session
            if (s == null) {
                if (!speechStart || !isUsable) return
                s = openSession()
                for (f in preRoll ?: listOf(frame)) sendAudio(s, f)
                return
            }
            sendAudio(s, frame)
            if (!collecting && s.pending.isEmpty() && (now - lastSpeechNs) / 1_000_000 > idleCloseMs) {
                Log.i(TAG, "session #${s.id} idle ${idleCloseMs / 1000}s -> close")
                closeSession(s, "idle")
            }
        }
    }

    /** The chunker emitted a chunk (all its frames were already passed to [onFrame]). */
    fun endpoint(samples: ShortArray) {
        synchronized(lock) {
            turnAudio.clear(); turnAudioSamples = 0
            val s = session ?: return
            // Chunks the router drops (low RMS) are never awaited: forget their finished turns.
            val stale = System.nanoTime() - 30_000_000_000L
            byKey.values.removeAll { it.result.isCompleted && it.sentAtNs < stale }
            val p = Pending(keyOf(samples), s.samplesSent - samples.size, System.nanoTime())
            byKey[p.key] = p
            // Auto mode: AssemblyAI already ended this turn (that is why the chunk was cut). Stale ones (>10 s)
            // cannot be this chunk's.
            while (s.early.isNotEmpty() && (System.nanoTime() - s.early.first().second) > 10_000_000_000L) {
                Log.w(TAG, "stale auto turn dropped"); s.early.removeFirst()
            }
            val e = s.early.removeFirstOrNull()
            if (e != null) {
                complete(s, p, e.first, "auto age=${(System.nanoTime() - e.second) / 1_000_000}ms")
                return
            }
            s.pending.addLast(p)
            sendText(s, """{"type":"ForceEndpoint"}""")
        }
    }

    /** The chunk's cloud transcript, or null (not streamed, error, timeout) -> caller uses Moonshine. */
    suspend fun await(samples: ShortArray, timeoutMs: Long = 2_500): CloudTranscript? {
        val p = synchronized(lock) { byKey.remove(keyOf(samples)) } ?: return null
        val r = withTimeoutOrNull(timeoutMs) { p.result.await() }
        if (r == null) {
            synchronized(lock) {
                // A missing turn would shift every later chunk onto the wrong text: start over.
                session?.let { if (it.pending.contains(p) || !p.result.isCompleted) closeSession(it, "timeout") }
                failure("no final turn in ${timeoutMs} ms")
            }
        } else synchronized(lock) { consecutiveFailures = 0 }
        return r
    }

    // ── internals (call with lock held) ────────────────────────────────────

    private fun openSession(): Session {
        val s = Session(nextId++)
        session = s
        io.execute { connect(s) }
        return s
    }

    private fun connect(s: Session) {
        val t0 = System.nanoTime()
        val tok = try {
            prefetched?.takeIf { System.currentTimeMillis() - it.atMs < 500_000 }?.also { prefetched = null } ?: fetchToken()
        } catch (t: Throwable) {
            synchronized(lock) { failSession(s, "token: ${t.message}") }
            return
        }
        val q = linkedMapOf(
            "speech_model" to "assemblyai-stt-3-7-realtime-agent",
            "sample_rate" to sampleRate.toString(),
            "encoding" to "pcm_s16le",
            "mode" to turnMode,
            "voice_focus" to "near-field",
            "language_codes" to """["es"]""",
            "token" to tok.token,
        )
        if (tok.keyterms.isNotEmpty()) q["keyterms_prompt"] = JSONArray(tok.keyterms.take(100)).toString()
        val url = "wss://streaming.assemblyai.com/v3/ws?" +
            q.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        val ws = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(lock) {
                    if (session !== s) { webSocket.close(1000, null); return }
                    s.open = true
                    for (m in s.backlog) if (m is ByteString) webSocket.send(m) else webSocket.send(m as String)
                    Log.i(TAG, "session #${s.id} open in ${(System.nanoTime() - t0) / 1_000_000} ms " +
                        "(flushed ${s.backlog.size} msgs, keyterms=${tok.keyterms.size})")
                    s.backlog.clear()
                }
                io.execute { runCatching { prefetched = fetchToken() } } // tokens are single-use
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (m.optString("type")) {
                    "Turn" -> if (m.optBoolean("end_of_turn")) onFinalTurn(s, m) else onPartialTurn(s, m)
                    "Error" -> synchronized(lock) { failSession(s, "error ${m.optInt("error_code")} ${m.optString("error")}") }
                    "Begin" -> Log.i(TAG, "session #${s.id} begin")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                synchronized(lock) { if (session === s) failSession(s, "closed $code $reason") }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                synchronized(lock) { failSession(s, "failure ${response?.code ?: ""} ${t.javaClass.simpleName}: ${t.message}") }
            }
        })
        synchronized(lock) { if (session === s) s.ws = ws else ws.cancel() }
    }

    /** AssemblyAI numbers turns per session; this id is unique across sessions. */
    private fun turnId(s: Session, order: Int) = s.id * 100_000 + order

    private fun onPartialTurn(s: Session, m: JSONObject) {
        val cb = onPartial ?: return
        val text = m.optString("transcript").trim()
        if (text.isEmpty()) return
        // Only while the turn is still open: after ForceEndpoint its text belongs to the final.
        val open = synchronized(lock) { session === s && s.pending.isEmpty() }
        if (open) runCatching { cb(turnId(s, m.optInt("turn_order", -1)), text, ::turnAudioSnapshot) }
            .onFailure { Log.w(TAG, "onPartial failed: ${it.message}") }
    }

    private fun onFinalTurn(s: Session, m: JSONObject) {
        synchronized(lock) {
            val order = m.optInt("turn_order", -1)
            if (order >= 0 && order <= s.lastTurnOrder) return // e.g. a formatted copy of a turn already used
            s.lastTurnOrder = order
            val p = s.pending.removeFirstOrNull()
            if (p == null) {
                // Auto mode: the turn ended before the chunker cut. Empty turns (echo, noise) must not cut a chunk.
                if (autoTurns && m.optString("transcript").isNotBlank()) {
                    s.early.addLast(m to System.nanoTime())
                    turnEndFlag.set(true)
                    Log.i(TAG, "turn #$order auto end (words=${m.optJSONArray("words")?.length() ?: -1}) -> cut chunk")
                }
                return
            }
            complete(s, p, m, "wait=${(System.nanoTime() - p.sentAtNs) / 1_000_000}ms")
        }
    }

    /** Completes [p] with final turn [m]; word times relative to the chunk's first sample. Lock held. */
    private fun complete(s: Session, p: Pending, m: JSONObject, how: String) {
        run {
            val order = m.optInt("turn_order", -1)
            val base = p.chunkStartSample * 1000 / sampleRate
            val words = ArrayList<Pair<Long, Long>>()
            m.optJSONArray("words")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val w = arr.getJSONObject(i)
                    words += (w.optLong("start") - base) to (w.optLong("end") - base)
                }
            }
            val waitMs = (System.nanoTime() - p.sentAtNs) / 1_000_000
            val arr = m.optJSONArray("words")
            Log.i(TAG, "turn #$order $how chunkStartMs=$base words=${arr?.length() ?: -1}" +
                (arr?.takeIf { it.length() > 0 }?.let { " first=${it.getJSONObject(0).optLong("start")} last=${it.getJSONObject(it.length() - 1).optLong("end")}" } ?: ""))
            p.result.complete(CloudTranscript(m.optString("transcript").trim(), words, waitMs, turnId(s, order)))
        }
    }

    private fun sendAudio(s: Session, frame: ShortArray) {
        val b = ByteArray(frame.size * 2)
        for (i in frame.indices) {
            val v = frame[i].toInt()
            b[2 * i] = v.toByte(); b[2 * i + 1] = (v shr 8).toByte()
        }
        s.samplesSent += frame.size
        val bs = b.toByteString()
        val ws = s.ws
        if (s.open && ws != null) ws.send(bs) else s.backlog += bs
    }

    private fun sendText(s: Session, text: String) {
        val ws = s.ws
        if (s.open && ws != null) ws.send(text) else s.backlog += text
    }

    private fun closeSession(s: Session, why: String) {
        if (session === s) session = null
        s.ws?.let { ws -> if (s.open) { ws.send("""{"type":"Terminate"}"""); ws.close(1000, why) } else ws.cancel() }
        for (p in s.pending) p.result.complete(null)
        s.pending.clear()
        s.early.clear()
        s.backlog.clear()
    }

    private fun failSession(s: Session, why: String) {
        if (session !== s) return
        Log.w(TAG, "session #${s.id} failed: $why (pending=${s.pending.size})")
        closeSession(s, "fail")
        failure(why)
    }

    private fun failure(why: String) {
        consecutiveFailures++
        if (consecutiveFailures >= 2) {
            disabledUntilMs = System.currentTimeMillis() + 60_000
            Log.w(TAG, "cloud ASR paused 60 s after $consecutiveFailures failures ($why) -> Moonshine")
            consecutiveFailures = 0
        }
    }

    private fun fetchToken(): Token {
        val body = JSONObject().put("profile", JSONObject().put("place", placeProvider()))
            .toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("$relayBase/asr-token").post(body).header("x-app-token", appToken).build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) error("relay HTTP ${r.code}")
            val j = JSONObject(r.body!!.string())
            val terms = j.optJSONArray("keyterms")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
            return Token(j.getString("token"), terms, System.currentTimeMillis())
        }
    }

    override fun close() {
        synchronized(lock) { session?.let { closeSession(it, "app close") } }
        io.shutdown()
    }

    companion object {
        /** Content key shared by the pipeline (at emit) and the engine (from the WAV). */
        fun keyOf(samples: ShortArray): Long = (samples.size.toLong() shl 32) xor (samples.contentHashCode().toLong() and 0xffffffffL)
    }
}
