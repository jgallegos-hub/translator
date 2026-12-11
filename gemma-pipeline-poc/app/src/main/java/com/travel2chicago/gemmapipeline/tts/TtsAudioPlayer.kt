package com.travel2chicago.gemmapipeline.tts

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.travel2chicago.gemmapipeline.audio.SoftwareEchoCanceller
import com.travel2chicago.gemmapipeline.audio.EchoDatasetRecorder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "TtsAudioPlayer"
private const val KEEPALIVE_CHUNK_MS = 20
private const val KEEPALIVE_MAX_QUEUED_MS = 40
/** Speaker keep-awake tone (2026-11-11): every 3 min of quiet, 1 s of 20 Hz at -40 dBFS with 100 ms fades
 *  (25 Hz at -30 dBFS was faintly audible, "like a cat purring", device r35). */
private const val SPEAKER_WAKE_EVERY_MS = 180_000L
private const val SPEAKER_WAKE_MS = 1_000
private const val SPEAKER_WAKE_FADE_MS = 100
private const val SPEAKER_WAKE_HZ = 20.0
private const val SPEAKER_WAKE_AMPLITUDE = 330.0
/** Screen off (E013): speech after this much silence starts with a short 20 Hz tone to wake the Bluetooth link. */
private const val WAKE_LEAD_IN_AFTER_IDLE_MS = 1_500L
private const val WAKE_LEAD_IN_MS = 500
/** Screen-off continuous 20 Hz keep-alive amplitude (int16): MIUI counted a peak of 55 as real audio. */
private const val SCREEN_OFF_AMPLITUDE = 80
/** Watchdog 1: the speaker consumed nothing for this long while we had audio for it -> output stuck. */
private const val PLAYBACK_STALL_MS = 3_000L
/** Watchdog 2: "speaking" with no speech written for this long -> bookkeeping stuck (normally off in 1-2 s). */
private const val TTS_STUCK_MS = 30_000L
/** Speaker→mic latency margin after the queue drains. 350 ms (AEC3 pre-delay) was not enough
 *  for the JBL over Bluetooth: device r22 still caught the last words as "¿y algún tipo? Roder.". */
private const val UNMUTE_TAIL_MS = 800L

/**
 * Abstraction over the sink [TtsRouter] writes PCM to. `TtsAudioPlayer` is
 * the production impl (Android `AudioTrack`); tests can swap in a fake to
 * assert call ordering without touching the Android media stack.
 *
 * The `beginUtterance` / `endUtterance` pair exists so a multi-sentence
 * utterance (Fase 6 Stage A splits Gemma's reply into per-sentence
 * `TranslationReady` events; Stage B streams each sentence's PCM as it
 * synthesises) can be treated as ONE mute window from the VAD's point of
 * view — otherwise the `ttsPlaying` flag would flicker `true→false→true`
 * between adjacent `play()` calls and the pipeline's mute-rising-edge
 * handler would fire spurious chunker resets.
 */
interface TtsPlayerSink {
    /** Increment utterance depth. On the 0→1 transition, raise the shared
     *  VAD-mute flag. Safe to call from any thread. Idempotent under
     *  balanced pairing with [endUtterance]. */
    fun beginUtterance()

    /** Decrement utterance depth (clamped at 0). On the 1→0 transition,
     *  lower the VAD-mute flag. Safe to call from any thread. */
    fun endUtterance()

    /** Write [pcm] to the sink, suspending until it's been handed to the
     *  OS audio stack. Concurrent calls are serialised internally. */
    suspend fun play(pcm: ShortArray)
}

/**
 * Dedicated audio sink for TTS PCM at 24 kHz (Kokoro's native rate). Kept
 * deliberately separate from [com.travel2chicago.gemmapipeline.audio.AudioPlaybackManager]
 * — that one is wedded to the 16 kHz capture/chunk rate baked into the Oboe
 * engine config, and re-opening it per playback would risk glitches.
 *
 * Implementation notes:
 *   - `AudioTrack.MODE_STREAM` so we can keep writing samples while playback
 *     drains, no pre-allocation of the full buffer.
 *   - `CONTENT_TYPE_SPEECH` is a hint to the Bluetooth A2DP stack to favour
 *     latency over fidelity — appropriate for spoken translations.
 *   - One [Mutex] serialises [play] calls so two `TtsAudioReady` events
 *     arriving back-to-back are spoken in order, not overlapped.
 *   - Long writes are chunked into ~100 ms windows so a `cancel()` on the
 *     calling coroutine actually stops playback in a bounded time.
 */
class TtsAudioPlayer(
    private val sampleRate: Int = 24_000,
    /**
     * Shared flag toggled while [play] is actively writing samples to the
     * `AudioTrack`. The VAD/chunker pipeline reads this to short-circuit
     * incoming mic frames during playback — otherwise the mic picks up
     * the speaker output and feeds it back into Gemma as new "speech".
     *
     * Owned by the ViewModel; the player only sets it. Default is an
     * unshared instance so tests and standalone uses work without any
     * wiring.
     */
    private val ttsPlaying: AtomicBoolean = AtomicBoolean(false),
    /**
     * Optional software echo canceller. When non-null AND initialised,
     * [play] pipes each PCM buffer into [AecProcessor.bufferFarend] BEFORE
     * writing to the `AudioTrack` — the timestamp of that call is the
     * anchor for the delay estimate the near-end path uses. When null
     * (or when [AecProcessor.isInitialized] is false), the pump is a
     * no-op and playback path is unchanged.
     */
    @Volatile private var aecProcessor: SoftwareEchoCanceller? = null,
) : TtsPlayerSink, AutoCloseable {

    /** Attach an [AecProcessor] after construction. Used by the ViewModel
     *  when the software AEC toggle flips ON — avoids re-creating the
     *  player (which owns the `AudioTrack` handle) just to bind the
     *  processor. Passing `null` detaches. */
    fun setAecProcessor(processor: SoftwareEchoCanceller?) {
        aecProcessor = processor
    }

    /** Experimento E0/E1: cuando no es null, cada buffer reproducido se copia
     *  como referencia al dataset de eco. */
    @Volatile private var datasetRecorder: EchoDatasetRecorder? = null

    fun setDatasetRecorder(recorder: EchoDatasetRecorder?) {
        datasetRecorder = recorder
    }

    private var track: AudioTrack? = null
    private val mutex = Mutex()

    /**
     * Output the voice must use even when Android would send media elsewhere (2026-12-01: with the LE Audio
     * earbuds as the mic the app is in communication mode, and the translation must still come out of the
     * speaker). Null = the system's default route, as before.
     */
    @Volatile private var preferredOutput: AudioDeviceInfo? = null

    /** Called with a device description whenever the voice's actual output changes (or "none"). */
    @Volatile var onRouteChanged: ((String) -> Unit)? = null

    fun setPreferredOutput(device: AudioDeviceInfo?) {
        preferredOutput = device
        track?.let { t ->
            val ok = t.setPreferredDevice(device)
            Log.i(TAG, "setPreferredDevice(${device?.productName}/${device?.type}) -> $ok")
        }
    }

    /**
     * Bluetooth keep-alive. El A2DP se "duerme" tras unos segundos de
     * silencio y, al despertar, recorta o retrasa el inicio del audio
     * (device test 2026-10-08: sólo 2 de 10 chirps sonaron; el delay
     * altavoz→mic saltaba de ~0.5 s a ~1.5 s). Con esto ON, un hilo escribe
     * silencio a ritmo real mientras no hay TTS, manteniendo la ocupación
     * del buffer bajo [KEEPALIVE_MAX_QUEUED_MS] para no añadir latencia.
     */
    @Volatile private var keepAliveEnabled: Boolean = true
    @Volatile private var keepAliveThread: Thread? = null

    /** Frames entregados al AudioTrack (voz + silencio). Sólo se toca con
     *  [mutex] tomado. Junto con `playbackHeadPosition` da la ocupación. */
    @Volatile private var framesWritten: Long = 0L

    /** Speech handed to the speaker since this player started (no keep-alive dither). */
    @Volatile private var speechFrames: Long = 0L

    /** Milliseconds of our own speech so far: how much the echo canceller has had to learn from. */
    val spokenMs: Long get() = speechFrames * 1000 / sampleRate

    /** When the speaker last went quiet (after the un-mute tail). */
    @Volatile private var lastPlaybackEndNs: Long = 0L

    /** True if our TTS was audible at any point in the last [windowMs] — i.e. during a chunk of
     *  that length that just ended (device r24: a chunk recorded mostly over Eric ended 0.4 s
     *  after playback and was judged with the normal gate, so the echo got translated). */
    fun playedWithinMs(windowMs: Long): Boolean =
        ttsPlaying.get() || (System.nanoTime() - lastPlaybackEndNs) / 1_000_000 < windowMs

    /** Pending delayed un-mute (see [endUtterance]); bumped to cancel it. */
    private val unmuteGeneration = java.util.concurrent.atomic.AtomicLong(0)
    private val unmuteScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tts-unmute").apply { isDaemon = true }
    }

    /** Speaker keep-awake tone (see [startKeepAlive]); adb: --ez speaker_wake false to turn it off. */
    @Volatile var speakerWakeEnabled: Boolean = true
    @Volatile var speakerWakeEveryMs: Long = SPEAKER_WAKE_EVERY_MS
    @Volatile private var lastWakeNs: Long = System.nanoTime()

    /**
     * Screen state, set by the ViewModel (2026-11-12, E013). With the screen off, MIUI's PowerKeeper mutes an
     * app that writes near-silent audio for 60 s ("isLongTimeZeroData ... noteMuteAudioInNeed"): it cut Eric AND
     * the microphone ~1 min after locking, in Walmart, IKEA and the lock test. So with the screen off the dither
     * stream stops; only the 20 Hz keep-awake tone is written, and speech after a pause starts with
     * [WAKE_LEAD_IN_MS] of that tone to wake the Bluetooth link instead.
     */
    @Volatile var screenOn: Boolean = true
    @Volatile private var lastWriteNs: Long = 0L

    /**
     * Screen-off keep-alive (2026-11-12, lock test r37): with nothing written the output went to standby
     * ("disabled due to previous underrun"), the Bluetooth link slept and the first phrase after the lock was
     * lost. MIUI labels each second of audio zero / small / fine and only mutes long zero/small runs; a window
     * peaking at 55 was already "fine". So with the screen off we stream a continuous 20 Hz sine at this
     * amplitude (about -52 dBFS, far below the 25 Hz / 1000 "purr" Abraham heard). adb: --ei screen_off_amp N.
     */
    @Volatile var screenOffAmplitude: Int = SCREEN_OFF_AMPLITUDE

    /** Session-record hook (events.tsv): speaker_wake, playback_stall, tts_reset. Set by the ViewModel. */
    @Volatile var onEvent: ((kind: String, detail: String) -> Unit)? = null

    /** Last write of real speech (not keep-alive), for the stuck-state watchdog. */
    @Volatile private var lastSpeechWriteNs: Long = 0L

    /** Fade-in 20 Hz tone, the length of [WAKE_LEAD_IN_MS]: wakes the A2DP link before speech, inaudible. */
    private val wakeLeadIn: ShortArray by lazy {
        val n = sampleRate * WAKE_LEAD_IN_MS / 1000
        val fade = sampleRate * SPEAKER_WAKE_FADE_MS / 1000
        ShortArray(n) { k ->
            val env = if (k >= fade) 1.0 else 0.5 - 0.5 * kotlin.math.cos(Math.PI * k / fade)
            (SPEAKER_WAKE_AMPLITUDE * env * kotlin.math.sin(2 * Math.PI * SPEAKER_WAKE_HZ * k / sampleRate)).toInt().toShort()
        }
    }

    /** Voice pinned to the phone's built-in speaker (LE Audio earbuds): the JBL wake tones are not needed there. */
    private fun onPhoneSpeaker() = preferredOutput?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER

    fun setKeepAlive(enabled: Boolean) {
        keepAliveEnabled = enabled
        Log.i(TAG, "BT keep-alive → $enabled")
    }

    /** Utterance-bookend depth. `beginUtterance` increments, `endUtterance`
     *  decrements (clamped at 0). While `> 0`, per-call `play()` DOES NOT
     *  touch [ttsPlaying] — the bookends own the flag for the entire
     *  utterance so adjacent sentences don't produce false un-mute edges. */
    private val utteranceDepth = AtomicInteger(0)

    @Volatile var isInitialized: Boolean = false
        private set

    fun init() {
        if (track != null) return
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(sampleRate * 2)  // floor: at least 1 s of audio buffered
        Log.i(TAG, "init: sampleRate=$sampleRate minBuf=$minBuf bytes")
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        preferredOutput?.let { Log.i(TAG, "init: setPreferredDevice(${it.productName}) -> ${t.setPreferredDevice(it)}") }
        t.addOnRoutingChangedListener({ r ->
            val d = r.routedDevice
            onRouteChanged?.invoke(if (d == null) "none" else "${d.productName} [type ${d.type}] (id=${d.id})")
            // Experiment 2026-12-04: with the LE Audio earbuds as the mic Android moves the voice to the earbuds
            // ~1.6 s after each start (type 26). Re-apply the pinned output when it drifts.
            val want = preferredOutput
            if (want != null && d != null && d.id != want.id) {
                val ok = (r as AudioTrack).setPreferredDevice(want)
                onRouteChanged?.invoke("re-pin -> ${want.productName} [type ${want.type}] ok=$ok")
            }
        }, null)
        t.play()
        track = t
        framesWritten = 0L
        speechFrames = 0L
        isInitialized = true
        startKeepAlive()
        Log.i(TAG, "AudioTrack started (state=${t.state}, playState=${t.playState})")
    }

    /**
     * Write [pcm] to the AudioTrack. Suspends until the entire buffer is
     * handed off to the OS audio stack. Concurrent calls are serialised via
     * the internal Mutex — the second caller waits until the first finishes
     * speaking.
     */
    override fun beginUtterance() {
        lastSpeechWriteNs = System.nanoTime()
        unmuteGeneration.incrementAndGet() // cancel a pending delayed un-mute
        val newDepth = utteranceDepth.incrementAndGet()
        if (newDepth == 1) {
            ttsPlaying.set(true)
            Log.i(TAG, "beginUtterance: VAD mute ON (depth=$newDepth)")
        }
    }

    override fun endUtterance() {
        // Clamp at 0 defensively — unbalanced calls (e.g. router bug or
        // DROP_OLDEST removing the isFinal event) must not drive the depth
        // negative and stick the VAD in a permanently-muted state.
        val newDepth = utteranceDepth.updateAndGet { d -> maxOf(0, d - 1) }
        if (newDepth == 0) {
            // endUtterance fires when the last PCM was *handed* to the AudioTrack, not when it
            // was heard. With the server voice (faster than real time) up to ~1.3 s was still
            // queued, so the mic re-opened while the speaker talked and the echo got translated
            // ("How are you all doing?" -> "o a john", device r21). Keep the mute until the queue
            // drains plus the Bluetooth/speaker latency.
            val t = track
            val queuedMs = if (t == null) 0L else
                ((framesWritten - (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL)) * 1000 / sampleRate).coerceAtLeast(0)
            val delayMs = queuedMs + UNMUTE_TAIL_MS
            val gen = unmuteGeneration.incrementAndGet()
            unmuteScheduler.schedule({
                if (unmuteGeneration.get() == gen && utteranceDepth.get() == 0) {
                    ttsPlaying.set(false)
                    lastPlaybackEndNs = System.nanoTime()
                    Log.i(TAG, "endUtterance: VAD mute OFF (after ${delayMs} ms: queued $queuedMs + tail $UNMUTE_TAIL_MS)")
                }
            }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    override suspend fun play(pcm: ShortArray) = mutex.withLock {
        val t = track ?: error("TtsAudioPlayer not initialised — call init() first")
        if (pcm.isEmpty()) return@withLock
        // Pump the whole sentence as far-end reference BEFORE the first
        // AudioTrack.write() — the delay estimate the near-end path uses
        // is measured from here to when the mic re-hears the echo. Doing
        // it once per play() (not per 100 ms chunk) keeps the reference
        // stream causally simple; AECM buffers internally so it can
        // consume the whole utterance in one go even though it processes
        // in 10 ms frames. No-op when AEC isn't wired in.
        aecProcessor?.let { proc ->
            if (proc.isInitialized) proc.bufferFarend(pcm, sampleRate)
        }
        datasetRecorder?.onRef(pcm, sampleRate)
        // Latency instrumentation: audio still queued in the AudioTrack when
        // this piece arrives. ~0 (only keep-alive dither, ≤40 ms) means the
        // speaker already went silent → audible gap before this piece.
        val queuedMs = (framesWritten - (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL)) * 1000 / sampleRate
        Log.i(TAG, "TTSDIAG play: queuedBeforeMs=$queuedMs pieceMs=${pcm.size * 1000L / sampleRate}")
        // If we're INSIDE a beginUtterance/endUtterance bookend, the flag
        // is owned by that pair for the entire utterance — do not touch
        // it here or adjacent per-sentence play() calls would drop the
        // flag between sentences and give VAD a spurious un-mute edge.
        // Legacy (non-streaming) callers hit the standalone branch and
        // manage the flag per call, exactly like Fase 5.
        val standalone = utteranceDepth.get() == 0
        if (standalone) ttsPlaying.set(true)
        // Screen off and nothing written for a while: the Bluetooth link may be asleep (no dither stream then).
        // 2026-12-11: not on the phone's own speaker (earbuds + LE Audio): it plays this 20 Hz as an audible buzz
        // and there is no Bluetooth speaker link to wake.
        if (!screenOn && !onPhoneSpeaker() && (System.nanoTime() - lastWriteNs) / 1_000_000 > WAKE_LEAD_IN_AFTER_IDLE_MS) {
            Log.i(TAG, "screen off: ${WAKE_LEAD_IN_MS} ms wake lead-in before speech")
            if (!writeWatched(t, wakeLeadIn, speech = false)) return@withLock
        }
        try {
            // Write in ~100 ms chunks so a cancellation lands within ~100 ms.
            val chunkSize = (sampleRate / 10).coerceAtLeast(256)
            var off = 0
            while (off < pcm.size) {
                if (!currentCoroutineContext().isActive) {
                    Log.i(TAG, "play: cancelled at offset $off / ${pcm.size}")
                    return@withLock
                }
                val n = minOf(chunkSize, pcm.size - off)
                val written = t.write(pcm, off, n, AudioTrack.WRITE_NON_BLOCKING)
                if (written < 0) {
                    Log.e(TAG, "AudioTrack.write returned $written — aborting")
                    return@withLock
                }
                if (written == 0) {
                    // Buffer full: wait for the speaker to consume. Watchdog 1 (2026-11-14): if it consumes
                    // nothing for PLAYBACK_STALL_MS, the output is stuck (the night of 13-nov the app stayed
                    // "speaking" for 1.5 h, mic muted and no keep-awake tone) -> drop the rest and restart it.
                    if (stalledSince(t) > PLAYBACK_STALL_MS) {
                        recoverStall(t, "speech $off/${pcm.size}")
                        return@withLock
                    }
                    kotlinx.coroutines.delay(10)
                    continue
                }
                off += written
                framesWritten += written
                speechFrames += written
                val now = System.nanoTime()
                lastWriteNs = now
                lastSpeechWriteNs = now
            }
        } finally {
            if (standalone) { ttsPlaying.set(false); lastPlaybackEndNs = System.nanoTime() }
        }
    }

    /** Playback-head progress, for watchdog 1 (head frozen while we still have audio queued). */
    @Volatile private var watchHead = -1L
    @Volatile private var watchHeadMoveNs = 0L

    /** ms the playback head has not moved (0 right after it moved). */
    private fun stalledSince(t: AudioTrack): Long {
        val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val now = System.nanoTime()
        if (head != watchHead || watchHeadMoveNs == 0L) {
            watchHead = head
            watchHeadMoveNs = now
        }
        return (now - watchHeadMoveNs) / 1_000_000
    }

    /** Non-blocking write of [buf] that gives up (and recovers) if the output stalls. False = stalled. */
    private suspend fun writeWatched(t: AudioTrack, buf: ShortArray, speech: Boolean): Boolean {
        var off = 0
        while (off < buf.size) {
            val w = t.write(buf, off, buf.size - off, AudioTrack.WRITE_NON_BLOCKING)
            if (w < 0) return false
            if (w == 0) {
                if (stalledSince(t) > PLAYBACK_STALL_MS) {
                    recoverStall(t, "lead-in")
                    return false
                }
                kotlinx.coroutines.delay(10)
                continue
            }
            off += w
            framesWritten += w
            if (speech) speechFrames += w
            lastWriteNs = System.nanoTime()
        }
        return true
    }

    /** Watchdog 1 recovery: flush and restart the output; called with [mutex] held. */
    private fun recoverStall(t: AudioTrack, where: String) {
        Log.w(TAG, "PLAYBACK STALL: speaker consumed nothing for $PLAYBACK_STALL_MS ms ($where), restarting output")
        onEvent?.invoke("playback_stall", where)
        runCatching { t.pause(); t.flush(); t.play() }
        framesWritten = 0L
        watchHead = -1L
        watchHeadMoveNs = 0L
    }

    private fun startKeepAlive() {
        if (keepAliveThread != null) return
        // Inaudible dither (±2 LSB ≈ -84 dBFS) instead of digital zeros: some BT
        // stacks treat an all-zero stream as idle and suspend A2DP anyway
        // (device test 2026-10-08: with zeros, the first TTS after Start was
        // lost and the next one arrived 1.2 s late instead of ~0.5 s).
        val rnd = java.util.Random(1)
        val silence = ShortArray(sampleRate * KEEPALIVE_CHUNK_MS / 1000) { (rnd.nextInt(5) - 2).toShort() }
        // Speaker keep-awake (2026-11-11): the JBL powers itself off after a long silence even with the
        // dither above (first phrase after ~22 min was lost, device r33). Every SPEAKER_WAKE_EVERY_MS without
        // speech, play SPEAKER_WAKE_MS of a 25 Hz tone instead: far below what a small speaker reproduces
        // (inaudible) but a clear signal for its silence detector. Not speech: no VAD mute, no AEC reference.
        // Generated per chunk with a running sample index, so the sine stays continuous across chunks (a tone
        // restarted every 20 ms would be a 50 Hz buzz) and fades in/out over SPEAKER_WAKE_FADE_MS (no clicks).
        val wakeTone = ShortArray(silence.size)
        val toneTotal = sampleRate * SPEAKER_WAKE_MS / 1000
        val fade = sampleRate * SPEAKER_WAKE_FADE_MS / 1000
        var toneIndex = toneTotal // >= toneTotal: no tone in progress
        val lowTone = ShortArray(silence.size)
        val lowPeriod = (sampleRate / SPEAKER_WAKE_HZ).toInt()
        var lowIndex = 0
        var lastHead = -1L
        var lastHeadMoveNs = System.nanoTime()
        val noiseRnd = java.util.Random(7)
        fun fillLow() {
            val a = screenOffAmplitude.toDouble()
            // Experiment 2026-12-04: the phone's own speaker cannot play 20 Hz cleanly and turns this tone into an
            // audible buzz. With the voice pinned to the built-in speaker, write soft noise of the same peak
            // instead (MIUI only needs a non-tiny peak, E013).
            if (preferredOutput?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                val amp = a.toInt().coerceAtLeast(1)
                for (i in lowTone.indices) lowTone[i] = (noiseRnd.nextInt(2 * amp + 1) - amp).toShort()
                return
            }
            for (i in lowTone.indices) {
                lowTone[i] = (a * kotlin.math.sin(2 * Math.PI * ((lowIndex + i) % lowPeriod) / lowPeriod)).toInt().toShort()
            }
        }
        fun fillTone(): Boolean {
            if (toneIndex >= toneTotal) return false
            for (i in wakeTone.indices) {
                val k = toneIndex + i
                if (k >= toneTotal) { wakeTone[i] = 0; continue }
                val edge = minOf(k, toneTotal - 1 - k)
                val env = if (edge >= fade) 1.0 else 0.5 - 0.5 * kotlin.math.cos(Math.PI * edge / fade)
                wakeTone[i] = (SPEAKER_WAKE_AMPLITUDE * env * kotlin.math.sin(2 * Math.PI * SPEAKER_WAKE_HZ * k / sampleRate)).toInt().toShort()
            }
            return true
        }
        val maxQueued = sampleRate.toLong() * KEEPALIVE_MAX_QUEUED_MS / 1000
        keepAliveThread = Thread({
            while (!Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(KEEPALIVE_CHUNK_MS.toLong() / 2)
                } catch (_: InterruptedException) {
                    break
                }
                val t = track ?: continue
                // Watchdog 2 (2026-11-14): "Eric is speaking" with no speech written for TTS_STUCK_MS means the
                // utterance bookkeeping got stuck; that keeps the mic muted and blocks the keep-awake tone.
                if (ttsPlaying.get() && lastSpeechWriteNs != 0L &&
                    (System.nanoTime() - lastSpeechWriteNs) / 1_000_000 > TTS_STUCK_MS
                ) {
                    Log.w(TAG, "TTS STUCK: speaking state on with no speech for $TTS_STUCK_MS ms, resetting (depth=${utteranceDepth.get()})")
                    onEvent?.invoke("tts_reset", "depth=${utteranceDepth.get()}")
                    utteranceDepth.set(0)
                    unmuteGeneration.incrementAndGet()
                    ttsPlaying.set(false)
                    lastPlaybackEndNs = System.nanoTime()
                    lastSpeechWriteNs = 0L
                }
                if (!keepAliveEnabled) continue
                // Never block a real play(): skip this tick if it holds the lock.
                if (!mutex.tryLock()) continue
                try {
                    val played = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    val nowNs = System.nanoTime()
                    if (played != lastHead) { lastHead = played; lastHeadMoveNs = nowNs }
                    // Keep the queue short (speech must not wait behind keep-alive audio). Exception: with the
                    // screen off a head that has not moved for 300 ms means the output stalled ("disabled due to
                    // previous underrun", r37) - one write restarts it.
                    val stalled = !screenOn && (nowNs - lastHeadMoveNs) > 300_000_000L
                    if (framesWritten - played < maxQueued || stalled) {
                        val sinceSpeechMs = (System.nanoTime() - maxOf(lastPlaybackEndNs, lastWakeNs)) / 1_000_000
                        if (toneIndex >= toneTotal && speakerWakeEnabled && !onPhoneSpeaker() && !ttsPlaying.get() && sinceSpeechMs > speakerWakeEveryMs) {
                            toneIndex = 0
                            Log.i(TAG, "speaker keep-awake: ${SPEAKER_WAKE_MS} ms of ${SPEAKER_WAKE_HZ} Hz after ${sinceSpeechMs / 1000} s quiet")
                            onEvent?.invoke("speaker_wake", "after ${sinceSpeechMs / 1000} s quiet")
                        }
                        val tone = fillTone()
                        // Screen off: never the near-silent dither (MIUI PowerKeeper mutes it after 60 s, E013);
                        // the continuous low 20 Hz sine instead, which MIUI counts as real audio.
                        val low = !tone && !screenOn
                        if (low) fillLow()
                        val buf = if (tone) wakeTone else if (low) lowTone else silence
                        val n = t.write(buf, 0, buf.size, AudioTrack.WRITE_NON_BLOCKING)
                        if (n > 0) { framesWritten += n; lastWriteNs = System.nanoTime() }
                        if (low && n > 0) lowIndex = (lowIndex + n) % lowPeriod
                        if (tone && n > 0) {
                            toneIndex += n
                            if (toneIndex >= toneTotal) lastWakeNs = System.nanoTime()
                        }
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "keep-alive write failed: ${e.message}")
                } finally {
                    mutex.unlock()
                }
            }
        }, "tts-bt-keepalive").apply { isDaemon = true; start() }
    }

    override fun close() {
        unmuteScheduler.shutdownNow()
        keepAliveThread?.interrupt()
        keepAliveThread = null
        runCatching { track?.stop() }
        runCatching { track?.release() }
        track = null
        isInitialized = false
        Log.i(TAG, "AudioTrack released")
    }
}
