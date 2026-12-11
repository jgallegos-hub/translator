package com.travel2chicago.gemmapipeline

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.travel2chicago.gemmapipeline.ast.AstChunkRouter
import com.travel2chicago.gemmapipeline.ast.AstConfig
import com.travel2chicago.gemmapipeline.ast.EchoTextHistory
import com.travel2chicago.gemmapipeline.ast.GemmaAstEngine
import com.travel2chicago.gemmapipeline.ast.LiteRtGemmaAstEngine
import com.travel2chicago.gemmapipeline.audio.Aec3Processor
import com.travel2chicago.gemmapipeline.audio.AudioCaptureManager
import com.travel2chicago.gemmapipeline.audio.AudioDeviceManager
import com.travel2chicago.gemmapipeline.audio.AudioEngineConfig
import com.travel2chicago.gemmapipeline.audio.AudioEvent
import com.travel2chicago.gemmapipeline.audio.AudioEventBus
import com.travel2chicago.gemmapipeline.audio.AudioPlaybackManager
import com.travel2chicago.gemmapipeline.audio.EchoDatasetRecorder
import com.travel2chicago.gemmapipeline.audio.NativeAudioEngine
import com.travel2chicago.gemmapipeline.audio.VadState
import com.travel2chicago.gemmapipeline.chunker.ChunkerConfig
import com.travel2chicago.gemmapipeline.pipeline.VadChunkingPipeline
import com.travel2chicago.gemmapipeline.tts.AndroidTtsEngine
import com.travel2chicago.gemmapipeline.tts.KokoroOnnxEngine
import com.travel2chicago.gemmapipeline.tts.KokoroTtsEngine
import com.travel2chicago.gemmapipeline.tts.TtsAudioPlayer
import com.travel2chicago.gemmapipeline.tts.TtsConfig
import com.travel2chicago.gemmapipeline.tts.TtsRouter
import com.travel2chicago.gemmapipeline.vad.SileroVadModel
import com.travel2chicago.gemmapipeline.vad.SileroVadOnnxModel
import com.travel2chicago.gemmapipeline.vad.VadConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "GemmaPipelineVM"
private const val TRANSLATION_HISTORY_CAP = 50
private const val PREF_CHUNK_DUMP = "chunk_dump"
private const val PREF_PLACE = "place"
/** Profile place layers on the relay (backend/profiles/place). */
val PLACES = listOf("work", "store", "home")

data class GemmaPipelineUiState(
    // Devices + permissions
    val inputDevices: List<AudioDeviceManager.DeviceEntry> = emptyList(),
    val outputDevices: List<AudioDeviceManager.DeviceEntry> = emptyList(),
    val selectedInputId: Int? = null,
    val selectedOutputId: Int? = null,
    val hasRecordPermission: Boolean = false,
    val hasBluetoothPermission: Boolean = false,
    val hasStoragePermission: Boolean = false,

    // Silero model state
    val sileroLoaded: Boolean = false,
    val sileroLoadError: String? = null,

    // Gemma engine state
    val gemmaLoading: Boolean = false,
    val gemmaLoaded: Boolean = false,
    val gemmaBackend: String? = null,
    val gemmaLoadTimeMs: Long = 0,
    val gemmaLoadError: String? = null,
    val gemmaModelPath: String = AstConfig().modelPath,
    val gemmaModelExists: Boolean = false,

    // Pipeline + capture + playback
    val capturing: Boolean = false,
    val playing: Boolean = false,
    val pipelineRunning: Boolean = false,
    val routerRunning: Boolean = false,
    val playbackSinkLabel: String = "—",

    // VAD / chunker live state
    val vadState: VadState = VadState.SILENCE,
    val vadProbability: Float = 0f,
    val collecting: Boolean = false,
    val vadConfig: VadConfig = VadConfig(),
    val chunkerConfig: ChunkerConfig = ChunkerConfig(),

    // Chunk + translation history
    val chunksEmitted: Int = 0,
    val lastChunkDurationMs: Int = 0,
    val lastChunkPeak: Int = 0,
    val lastChunkSamples: ShortArray? = null,

    val totalTranslated: Long = 0,
    val totalDropped: Long = 0,
    val astErrors: Long = 0,
    val astQueueSize: Int = 0,
    val astAvgLatencyMs: Double = 0.0,
    /** Chunks skipped BEFORE Gemma because RMS was under the router threshold. */
    val totalDiscardedLowEnergy: Long = 0,
    /** Replies dropped AFTER Gemma because they matched a meta-text pattern. */
    val totalDiscardedMeta: Long = 0,
    /** Capa 1 anti-eco — replies discarded because Gemma answered `SKIP`. */
    val totalSkippedNonSpanish: Long = 0,
    /** Capa 2 anti-eco — sentences dropped as echo of recent TTS output. */
    val totalEchoDropped: Long = 0,
    /** Mirrors [AstConfig.skipNonSpanish]. Restarts the AST router on flip. */
    val skipNonSpanish: Boolean = false,
    /** Mirrors [AstConfig.echoTextFilterEnabled]. Restarts the AST router on flip. */
    val echoTextFilterEnabled: Boolean = true,
    /** Mirrors [AstConfig.translationEngine] (cascade A/B selector). */
    /** Where the user is: "work", "store" or "home" (profile place layer). */
    val place: String = "work",
    val translationEngine: com.travel2chicago.gemmapipeline.ast.TranslationEngine =
        AstConfig().translationEngine,
    /** Loading / error status of the cascade components (Moonshine, ML Kit). */
    val cascadeStatus: String = "",
    /** Capa 3 — live RMS gate, mirrors [AstConfig.rmsThreshold]. Hot-swapped
     *  into the running router (no restart). */
    val rmsThreshold: Double = AstConfig().rmsThreshold,
    /** Experimento E0/E1 — grabación del dataset de eco (mic + referencia TTS). */
    val echoDatasetRecording: Boolean = false,
    val echoDatasetSeconds: Double = 0.0,
    val echoDatasetPath: String? = null,
    /** True mientras suena la ráfaga de chirps de calibración (E1). */
    val chirpBurstRunning: Boolean = false,
    /** Keep-alive del A2DP (silencio continuo para que el BT no se duerma). */
    val btKeepAlive: Boolean = true,
    /** Fase 6 Stage A — mirrors [AstConfig.streamingEnabled]. Default matches
     *  the config default so first-render UI shows the actual runtime state. */
    val astStreamingEnabled: Boolean = true,
    /** Mirrors [AstConfig.mtpEnabled] — Multi-Token Prediction / speculative
     *  decoding. Default OFF after device testing (see AstConfig for
     *  rationale). Takes effect on next Gemma load. */
    val mtpEnabled: Boolean = false,
    /** Mirrors [AstConfig.audioAfterText] — Google's recommended content
     *  order (text first, audio last) for multimodal AST accuracy. */
    val audioAfterText: Boolean = true,
    /** Mirrors [AstConfig.audioBackendGpu] — Fase 7 GPU audio encoder.
     *  Default OFF post-revert (needs SDK ≥ 0.14 + compatible model).
     *  Takes effect on next Gemma reload. */
    val audioBackendGpu: Boolean = false,
    /** Mirrors [AstConfig.fullDuplexMode] — mic keeps capturing while TTS
     *  speaks. Applied to the pipeline instance on toggle. Default flipped
     *  to `true` post-cierre; the AEC below makes half-duplex the
     *  fallback rather than the safe baseline. */
    val fullDuplexMode: Boolean = true,
    /** Mirrors [AstConfig.aecEnabled] — HAL-level acoustic echo cancellation
     *  on the mic capture path. Requires a capture restart to take effect
     *  (the InputPreset is passed at `openStream` time). Default `true`. */
    val aecEnabled: Boolean = true,
    /** Mirrors [AstConfig.webrtcAecEnabled] — software WebRTC AEC3. Runs on
     *  top of the HAL AEC; needed for external mic + BT speaker combos
     *  where the HAL path doesn't reach. Default `true` (validated 2026-10-08). */
    val webrtcAecEnabled: Boolean = true,
    /** Diagnostic: total 10 ms far-end frames handed to WebRTC AECM since
     *  the processor was initialised. Zero when [webrtcAecEnabled] is
     *  false or the processor hasn't run yet. */
    val webrtcAecFarendFrames: Long = 0,
    /** Diagnostic: total 10 ms near-end frames processed by WebRTC AECM. */
    val webrtcAecNearendFrames: Long = 0,
    /** Mirrors [AstConfig.useOfficialAstPrompt] — Google's transcribe+translate
     *  prompt with `English:` marker extraction. */
    val useOfficialAstPrompt: Boolean = true,
    /** Fallback count — Gemma replies where the `English:` marker was
     *  missing (only meaningful when [useOfficialAstPrompt] is true). */
    val englishMarkerMissing: Long = 0,
    /** Fase 6 Stage A — from `AstChunkRouter.firstTokenLatencyMs`.
     *  Wall-clock ms from `ChunkReady.timestampNs` to Gemma's first output
     *  (first token in streaming, full reply in one-shot). */
    val firstTokenLatencyMs: Long = 0,
    val translations: List<TranslationEntry> = emptyList(),

    val totalSamplesCaptured: Long = 0,
    val overflowCount: Long = 0,

    /** True while `TtsAudioPlayer` is writing to `AudioTrack` — VAD is muted. */
    val ttsPlaying: Boolean = false,
    /** Frames dropped by the pipeline while [ttsPlaying] was true. */
    val mutedMicFrames: Long = 0,

    // Kokoro TTS engine state
    val kokoroLoading: Boolean = false,
    val kokoroLoaded: Boolean = false,
    val kokoroLoadTimeMs: Long = 0,
    val kokoroLoadError: String? = null,
    val kokoroModelExists: Boolean = false,
    val kokoroVoice: String = TtsConfig().voice,
    /**
     * Every voice present in the loaded `voices-v1.0.bin`. Empty until
     * Kokoro finishes loading. The UI voice selector filters its
     * hard-coded catalogue against this set so an entry never appears
     * unless the model can render it (avoids the [KokoroTtsEngine]
     * `IllegalArgumentException("Unknown voice …")` on the next
     * synthesize call).
     */
    val kokoroAvailableVoices: Set<String> = emptySet(),
    /**
     * Current Kokoro synthesis speed multiplier, mirrors [TtsConfig.speed].
     * Applied per-sentence without router restart via
     * [GemmaPipelineViewModel.setTtsSpeed] → [TtsRouter.setSpeed]. Default
     * `1.0f` = no change vs the ONNX baseline. UI slider range
     * `[TtsConfig.MIN_SPEED, TtsConfig.MAX_SPEED]` with step 0.1.
     */
    val ttsSpeed: Float = TtsConfig().speed,

    // TTS pipeline runtime
    val ttsRouterRunning: Boolean = false,
    val ttsQueueSize: Int = 0,
    val totalSynthesized: Long = 0,
    val totalSpoken: Int = 0,
    val ttsDropped: Long = 0,
    val ttsErrors: Long = 0,
    val ttsAvgLatencyMs: Double = 0.0,
    val lastSpokenText: String = "",
    val lastTtsDurationMs: Int = 0,
    /** Fase 6 Stage B — mirrors [TtsConfig.streamingEnabled]. Default matches
     *  the config default so first-render UI shows the actual runtime state. */
    val ttsStreamingEnabled: Boolean = true,
    /** Mirrors [TtsConfig.useFastMode] — Android system TTS instead of Kokoro. */
    val ttsFastMode: Boolean = false,
    /** Whether the Android TTS engine is initialised and ready to speak. */
    val androidTtsReady: Boolean = false,
    /** Any error surfaced during Android TTS init (missing en-US data, etc.). */
    val androidTtsError: String? = null,
    /** Fase 6 Stage B — from `TtsRouter.firstAudioLatencyMs`.
     *  Wall-clock ms from `ChunkReady.timestampNs` to first PCM handed to
     *  the sink / bus. The end-to-end user-facing latency number. */
    val firstAudioLatencyMs: Long = 0,

    val logs: List<String> = emptyList(),
    val error: String? = null,
) {
    val selectedInput get() = inputDevices.firstOrNull { it.id == selectedInputId }
    val selectedOutput get() = outputDevices.firstOrNull { it.id == selectedOutputId }
    val pipelineReady: Boolean
        get() = sileroLoaded && gemmaLoaded && kokoroLoaded && hasRecordPermission && hasStoragePermission
}

data class TranslationEntry(
    val index: Int,
    val text: String,
    val latencyMs: Long,
    val sourceDurationMs: Int,
    val sourcePeak: Int,
    val timestampNs: Long,
)

class GemmaPipelineViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(GemmaPipelineUiState())
    val state: StateFlow<GemmaPipelineUiState> = _state.asStateFlow()

    private val audioConfig = AudioEngineConfig()
    /**
     * Mutable so the UI toggle for Fase 6 Stage A streaming can flip
     * `streamingEnabled` at runtime. Any downstream `AstChunkRouter` built
     * off this reference reads it at construction — flipping the flag
     * requires reconstructing the router, which
     * [setAstStreamingEnabled] does.
     */
    @Volatile private var astConfig = AstConfig()
    /** Same mutability + restart contract as [astConfig] but for Fase 6
     *  Stage B streaming. See [setTtsStreamingEnabled]. */
    @Volatile private var ttsConfig = TtsConfig()
    private val bus = AudioEventBus(bufferCapacity = 128)
    private val nativeEngine: NativeAudioEngine = NativeAudioEngine.create(audioConfig)
    private val deviceManager = AudioDeviceManager(app, bus)
    /** Communication mode for the LE Audio earbuds mic (2026-12-01); a no-op for the USB headset. */
    private val leAudioRoute = com.travel2chicago.gemmapipeline.audio.LeAudioRoute(app)
    /** Java AudioRecord capture for the LE Audio experiments (2026-12-02). */
    private val leRecorder = com.travel2chicago.gemmapipeline.audio.LeAudioRecorder(bus)
    private val captureManager = AudioCaptureManager(nativeEngine, bus, audioConfig, viewModelScope)
    private val playbackManager = AudioPlaybackManager(app, nativeEngine, audioConfig, viewModelScope)
    /**
     * Shared VAD-mute flag. `TtsAudioPlayer` raises it while writing samples
     * to `AudioTrack`; the VAD pipeline reads it via `setTtsPlayingRef` and
     * drops mic frames while it's `true`. Prevents the speaker output from
     * being re-captured and re-translated.
     */
    private val ttsPlaying = AtomicBoolean(false)

    private val ttsPlayer = TtsAudioPlayer(
        sampleRate = ttsConfig.sampleRate,
        ttsPlaying = ttsPlaying,
    )

    @Volatile private var sileroModel: SileroVadModel? = null
    @Volatile private var pipeline: VadChunkingPipeline? = null

    @Volatile private var gemmaEngine: GemmaAstEngine? = null
    /** Cascade components, loaded on first selection of a cascade engine. */
    @Volatile private var moonshineAsr: com.travel2chicago.gemmapipeline.asr.MoonshineAsr? = null
    @Volatile private var mlKitTranslator: com.travel2chicago.gemmapipeline.mt.MlKitTranslator? = null
    @Volatile private var onlineTranslator: com.travel2chicago.gemmapipeline.mt.OnlineTranslator? = null
    @Volatile private var serverVoice: com.travel2chicago.gemmapipeline.mt.ServerVoiceTranslator? = null
    @Volatile private var router: AstChunkRouter? = null

    @Volatile private var kokoroEngine: KokoroTtsEngine? = null
    @Volatile private var androidTtsEngine: AndroidTtsEngine? = null
    @Volatile private var ttsRouter: TtsRouter? = null

    /**
     * Software WebRTC AECM. Lazily constructed on the first flag flip to
     * ON so the AECM native library (`libAEC.so`) doesn't load until the
     * user opts in. When the flag is ON both the player (far-end pump)
     * and the VAD pipeline (near-end filter) hold a reference; the
     * processor synchronises internally.
     */
    @Volatile private var aecProcessor: Aec3Processor? = null

    /**
     * Capa 2 anti-eco — sentences the TTS has spoken, fed from every
     * `TtsAudioReady` in [handleEvent]. Lives here (not in the router) so it
     * survives router restarts caused by UI toggles.
     */
    private val echoHistory = EchoTextHistory()

    /** Experimento E0/E1 — grabador activo del dataset de eco, o null. */
    @Volatile private var datasetRecorder: EchoDatasetRecorder? = null

    /**
     * Re-entry guard for [loadGemmaEngine]. Must be set atomically before any
     * other check so two concurrent callers can't both reach `LiteRtGemmaAstEngine.load()`
     * — LiteRT-LM is not thread-safe during init and a double-call would crash
     * with undefined native behavior after ~30s of work.
     */
    private val gemmaLoadInFlight = AtomicBoolean(false)

    /** Same CAS-latch pattern as [gemmaLoadInFlight] — ORT session creation
     *  is not safe to call concurrently from two coroutines. */
    private val kokoroLoadInFlight = AtomicBoolean(false)

    init {
        deviceManager.register()
        refreshDevices()
        checkModelFileExists()
        // Screen on/off -> player (E013: no near-silent stream with the screen off) and the session record.
        registerScreenReceiver()
        // (place) the server translator reads the current place at each request; see setPlace().
        // Player watchdogs and keep-awake tones -> session record (events.tsv).
        ttsPlayer.onEvent = { kind, detail -> chunkDump?.event(kind, detail) }
        // Speaker gate (shadow): on whenever the CAM++ model is on the phone, so a process restart keeps it.
        viewModelScope.launch(Dispatchers.IO) { ensureSpeakerShadow() }
        if (diagPrefs().getBoolean(PREF_CHUNK_DUMP, false)) openChunkDump(true)
        diagPrefs().getString(PREF_PLACE, null)?.takeIf { it in PLACES }?.let { p -> _state.update { it.copy(place = p) } }

        viewModelScope.launch(Dispatchers.Default) {
            bus.events.collect { event -> handleEvent(event) }
        }

        loadSileroModel()
        // Android system TTS has no permission gate — we can kick it off
        // right away so it's ready by the time the user toggles Fast mode.
        loadAndroidTtsEngine()
        // Gemma + Kokoro loads are gated by storage permission — we kick
        // them off in onPermissionsUpdated once storage is granted.
    }

    override fun onCleared() {
        super.onCleared()
        ListeningService.stop(getApplication())
        if (::screenReceiver.isInitialized) runCatching { getApplication<Application>().unregisterReceiver(screenReceiver) }
        // onCleared is not suspendable — use the synchronous hard cancel.
        // Any chunks in flight at this moment (rotation / process death)
        // are lost; that's an accepted trade-off here.
        ttsRouter?.cancel()
        router?.cancel()
        cloudAsr?.close()
        stopEchoDataset()
        pipeline?.stop()
        captureManager.stop()
        leRecorder.stop()
        if (leAudioRoute.active) {
            leAudioRoute.exit()
            ttsPlayer.setPreferredOutput(null)
            chunkDump?.event("le_audio_exit")
        }
        playbackManager.stop()
        ttsPlayer.close()
        deviceManager.unregister()
        nativeEngine.close()
        sileroModel?.close()
        gemmaEngine?.close()
        runCatching { moonshineAsr?.close() }
        runCatching { mlKitTranslator?.close() }
        runCatching { serverVoice?.close() }
        kokoroEngine?.close()
        androidTtsEngine?.close()
        aecProcessor?.close()
    }

    /** Lazily construct + initialise the software AEC processor. Called from
     *  [startPipeline] and [setWebrtcAecEnabled] when the flag flips ON.
     *  Idempotent: a second call returns the existing processor. */
    private fun ensureAecProcessor(): Aec3Processor {
        val existing = aecProcessor
        if (existing != null) return existing
        val fresh = Aec3Processor().also { it.initialize() }
        aecProcessor = fresh
        return fresh
    }

    // ── Permissions ─────────────────────────────────────────────────────────

    fun onPermissionsUpdated(record: Boolean, bluetooth: Boolean, storage: Boolean) {
        val prev = _state.value
        _state.update {
            it.copy(
                hasRecordPermission = record,
                hasBluetoothPermission = bluetooth,
                hasStoragePermission = storage,
            )
        }
        log("Permissions: RECORD=$record, BT=$bluetooth, STORAGE=$storage")
        refreshDevices()
        checkModelFileExists()

        // Kick off Gemma + Kokoro loads when storage permission first becomes
        // available. Each runs in its own coroutine; ORT and LiteRT both
        // initialise on separate threads so they don't block each other.
        if (storage && !prev.hasStoragePermission) {
            if (gemmaEngine == null && !_state.value.gemmaLoading) loadGemmaEngine()
            if (kokoroEngine == null && !_state.value.kokoroLoading) loadKokoroEngine()
            viewModelScope.launch(Dispatchers.IO) { loadCascade(astConfig.translationEngine) }
        }
    }

    private fun checkModelFileExists() {
        val gemmaExists = try { File(astConfig.modelPath).isFile } catch (_: Throwable) { false }
        val kokoroExists = try {
            File(ttsConfig.modelPath).isFile && File(ttsConfig.voicesPath).isFile
        } catch (_: Throwable) { false }
        _state.update { it.copy(gemmaModelExists = gemmaExists, kokoroModelExists = kokoroExists) }
    }

    // ── Device selection ────────────────────────────────────────────────────

    fun refreshDevices() {
        val inputs = deviceManager.listInputs()
        val outputs = deviceManager.listOutputs()
        val prevIn = _state.value.selectedInputId
        val prevOut = _state.value.selectedOutputId

        val selectedIn = inputs.firstOrNull { it.id == prevIn }?.id
            ?: inputs.firstOrNull { it.isPreferred }?.id
            ?: inputs.firstOrNull()?.id

        val selectedOut = outputs.firstOrNull { it.id == prevOut }?.id
            ?: outputs.firstOrNull { it.isPreferred }?.id
            ?: deviceManager.preferredOutput()?.id
            ?: outputs.firstOrNull()?.id

        _state.update {
            it.copy(
                inputDevices = inputs,
                outputDevices = outputs,
                selectedInputId = selectedIn,
                selectedOutputId = selectedOut,
            )
        }
    }

    fun selectInput(deviceId: Int) { _state.update { it.copy(selectedInputId = deviceId) } }
    fun selectOutput(deviceId: Int) { _state.update { it.copy(selectedOutputId = deviceId) } }

    // ── Model loading ───────────────────────────────────────────────────────

    private fun loadSileroModel() {
        viewModelScope.launch(Dispatchers.IO) {
            log("Silero VAD load STARTED (assets/silero_vad.onnx)")
            val started = System.currentTimeMillis()
            try {
                val loaded = SileroVadOnnxModel.loadFromAssets(getApplication())
                sileroModel = loaded
                pipeline = VadChunkingPipeline(
                    bus = bus,
                    format = audioConfig.format,
                    model = loaded,
                    initialVadConfig = _state.value.vadConfig,
                    initialChunkerConfig = _state.value.chunkerConfig,
                )
                val elapsed = System.currentTimeMillis() - started
                _state.update { it.copy(sileroLoaded = true) }
                log("Silero LOADED ✓ in ${elapsed}ms")
            } catch (t: Throwable) {
                val msg = "Silero load FAILED: ${t.javaClass.simpleName}: ${t.message}"
                Log.e(TAG, msg, t)
                _state.update { it.copy(sileroLoadError = msg) }
                log("[ERROR] $msg")
            }
        }
    }

    fun loadGemmaEngine() {
        if (gemmaEngine != null) return
        // Atomic latch — only the FIRST caller proceeds. Subsequent calls
        // bounce until the in-flight load completes (success or failure).
        if (!gemmaLoadInFlight.compareAndSet(false, true)) return

        // Pre-flight checks — release the latch on early returns.
        if (!_state.value.hasStoragePermission) {
            log("[ERROR] Cannot load Gemma: storage permission not granted")
            gemmaLoadInFlight.set(false)
            return
        }
        if (!File(astConfig.modelPath).isFile) {
            val msg = "Gemma model not found at ${astConfig.modelPath} — copy from gemma-ast-poc"
            log("[ERROR] $msg")
            _state.update { it.copy(gemmaLoadError = msg) }
            gemmaLoadInFlight.set(false)
            return
        }

        _state.update { it.copy(gemmaLoading = true, gemmaLoadError = null) }
        viewModelScope.launch(Dispatchers.IO) {
            log("Gemma load STARTED (this takes ~10-30s on first run)")
            val cacheDir = getApplication<Application>().getExternalFilesDir(null)?.absolutePath
                ?: getApplication<Application>().cacheDir.absolutePath
            try {
                val loaded = LiteRtGemmaAstEngine.load(astConfig, cacheDir)
                gemmaEngine = loaded
                _state.update {
                    it.copy(
                        gemmaLoading = false,
                        gemmaLoaded = true,
                        gemmaBackend = loaded.backendUsed,
                        gemmaLoadTimeMs = loaded.loadTimeMs,
                    )
                }
                log("Gemma LOADED ✓ in ${loaded.loadTimeMs}ms (backend=${loaded.backendUsed})")
            } catch (t: Throwable) {
                val msg = "Gemma load FAILED: ${t.javaClass.simpleName}: ${t.message}"
                Log.e(TAG, msg, t)
                _state.update { it.copy(gemmaLoading = false, gemmaLoadError = msg) }
                log("[ERROR] $msg")
            } finally {
                gemmaLoadInFlight.set(false)
            }
        }
    }

    fun loadKokoroEngine() {
        if (kokoroEngine != null) return
        if (!kokoroLoadInFlight.compareAndSet(false, true)) return

        if (!_state.value.hasStoragePermission) {
            log("[ERROR] Cannot load Kokoro: storage permission not granted")
            kokoroLoadInFlight.set(false)
            return
        }
        if (!File(ttsConfig.modelPath).isFile) {
            val msg = "Kokoro model not found at ${ttsConfig.modelPath} — " +
                "download kokoro-v1.0.onnx + voices-v1.0.bin from HuggingFace"
            log("[ERROR] $msg")
            _state.update { it.copy(kokoroLoadError = msg) }
            kokoroLoadInFlight.set(false)
            return
        }
        if (!File(ttsConfig.voicesPath).isFile) {
            val msg = "Kokoro voices file not found at ${ttsConfig.voicesPath}"
            log("[ERROR] $msg")
            _state.update { it.copy(kokoroLoadError = msg) }
            kokoroLoadInFlight.set(false)
            return
        }

        _state.update { it.copy(kokoroLoading = true, kokoroLoadError = null) }
        viewModelScope.launch(Dispatchers.IO) {
            log("Kokoro load STARTED (this takes ~5-15s)")
            try {
                val loaded = KokoroOnnxEngine.load(getApplication(), ttsConfig)
                kokoroEngine = loaded
                _state.update {
                    it.copy(
                        kokoroLoading = false,
                        kokoroLoaded = true,
                        kokoroLoadTimeMs = loaded.loadTimeMs,
                        kokoroAvailableVoices = loaded.availableVoices,
                    )
                }
                log("Kokoro LOADED ✓ in ${loaded.loadTimeMs}ms (voices=${loaded.availableVoices.size})")
            } catch (t: Throwable) {
                val msg = "Kokoro load FAILED: ${t.javaClass.simpleName}: ${t.message}"
                Log.e(TAG, msg, t)
                _state.update { it.copy(kokoroLoading = false, kokoroLoadError = msg) }
                log("[ERROR] $msg")
            } finally {
                kokoroLoadInFlight.set(false)
            }
        }
    }

    /**
     * Bring up Android's system `TextToSpeech` engine for the Fast-mode
     * path. No permission gate — safe to run at ViewModel init. Idempotent.
     * Failure just leaves [androidTtsEngine] null and surfaces the error in
     * state; the Kokoro path stays fully usable.
     */
    fun loadAndroidTtsEngine() {
        if (androidTtsEngine != null) return
        viewModelScope.launch(Dispatchers.IO) {
            log("Android TTS init STARTED")
            try {
                val e = AndroidTtsEngine.load(getApplication())
                androidTtsEngine = e
                _state.update {
                    it.copy(androidTtsReady = true, androidTtsError = null)
                }
                log("Android TTS READY ✓ in ${e.loadTimeMs}ms")
            } catch (t: Throwable) {
                val msg = "Android TTS init failed: ${t.javaClass.simpleName}: ${t.message}"
                Log.e(TAG, msg, t)
                _state.update { it.copy(androidTtsReady = false, androidTtsError = msg) }
                log("[ERROR] $msg")
            }
        }
    }

    // ── Pipeline ────────────────────────────────────────────────────────────

    fun startPipeline() {
        val p = pipeline ?: run { log("[ERROR] Silero not loaded yet"); return }
        val g = gemmaEngine ?: run { log("[ERROR] Gemma not loaded yet"); return }
        if (!_state.value.hasRecordPermission) {
            log("[ERROR] RECORD_AUDIO not granted")
            return
        }
        val deviceId = _state.value.selectedInputId ?: 0
        // LE Audio earbuds: only the Conversational context streams on this phone, which needs communication
        // mode and the VoiceCommunication preset; the voice is pinned to the selected speaker (JBL).
        val leMode = runCatching {
            java.io.File(getApplication<Application>().getExternalFilesDir(null), "le_mode.txt").readText().trim().toInt()
        }.getOrDefault(1)
        val leRoute = leAudioRoute.enterIfLeAudio(_state.value.selectedInput?.info, leMode)
        val actualSr: Int
        if (leRoute != null) {
            // 2026-12-04: the JBL cannot play while LE Audio streams (AOSP "LEA is active"), so the voice goes to
            // the phone's own loudspeaker, never the earpiece or the earbuds.
            val am = getApplication<Application>().getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
            val speaker = am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            ttsPlayer.setPreferredOutput(speaker ?: _state.value.selectedOutput?.info)
            val vol = "${am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)}"
            log("LE Audio input: $leRoute; voice pinned to ${speaker?.productName ?: _state.value.selectedOutput?.displayName} (built-in speaker), media volume $vol")
            chunkDump?.event("voice_pin", "speaker=${speaker != null} media_volume=$vol")
            leRecorder.onStats = { msg -> log("LE rec $msg"); chunkDump?.event("rec_stats", msg) }
            val rec = leRecorder.start(leAudioRoute.source, _state.value.selectedInput?.info)
            if (rec == null) {
                log("[ERROR] LE AudioRecord start failed")
                leAudioRoute.exit()
                return
            }
            actualSr = 16_000
            chunkDump?.event("input", "${_state.value.selectedInput?.displayName} le=[$leRoute] rec=[$rec]")
        } else {
            // 2026-12-11: after a reconnect the earbuds can come back with Android's per-device "LE Audio" switch
            // off; they then show up as a classic SCO mic. The app cannot turn it on, so tell Abraham.
            val inInfo = _state.value.selectedInput?.info
            if (inInfo?.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                val msg = "LE Audio apagado en los audífonos: actívalo en Ajustes > Bluetooth > audífonos > LE Audio"
                log("[WARN] $msg")
                chunkDump?.event("le_audio_off", "input_type=SCO")
                viewModelScope.launch(Dispatchers.Main) {
                    android.widget.Toast.makeText(getApplication(), msg, android.widget.Toast.LENGTH_LONG).show()
                }
            }
            if (!captureManager.start(deviceId, aecEnabled = astConfig.aecEnabled)) {
                log("[ERROR] captureManager.start failed")
                return
            }
            actualSr = nativeEngine.actualSampleRateCapture()
            chunkDump?.event(
                "input",
                "${_state.value.selectedInput?.displayName ?: "default"} routed=${nativeEngine.captureRoutedDeviceId()} " +
                    "sr=$actualSr preset=${if (astConfig.aecEnabled) "voice_comm" else "unprocessed"}",
            )
        }
        log("Capture actual sample rate: $actualSr Hz")
        p.setCaptureSampleRate(actualSr)
        p.setTtsPlayingRef(ttsPlaying)
        // Apply current full-duplex flag before start so the first audio
        // frames after startPipeline honour the toggle state.
        p.setFullDuplexMode(astConfig.fullDuplexMode)
        // Software WebRTC AECM: build/init on demand, wire into both the
        // player (far-end pump) and the pipeline (near-end filter). See
        // AstConfig.webrtcAecEnabled for scope and caveats (AEC3, needs BT keep-alive).
        if (astConfig.webrtcAecEnabled) {
            ensureAecProcessor().let { proc ->
                ttsPlayer.setAecProcessor(proc)
                p.setAecProcessor(proc)
                log("WebRTC AEC attached to player + pipeline")
            }
        }
        p.setCloudAsr(ensureCloudAsr())
        p.start(viewModelScope)

        val r = buildAstRouter(g)
        r.start(viewModelScope)
        router = r

        val k = kokoroEngine ?: run { log("[ERROR] Kokoro not loaded yet"); return }
        // Init the TTS player lazily here so a missing audio output device
        // surfaces at start-pipeline time, not at app launch.
        // Where the voice actually comes out, so a session shows when the speaker lost it (2026-12-01).
        ttsPlayer.onRouteChanged = { d -> log("Voice output routed to $d"); chunkDump?.event("voice_route", d) }
        runCatching { ttsPlayer.init() }
            .onFailure { log("[ERROR] TTS player init failed: ${it.message}") }
        // Pass the player as a TtsPlayerSink so the router can drive
        // beginUtterance/play/endUtterance directly when streaming is on.
        // With streaming off, the router falls back to bus-emit and the
        // ViewModel plays TtsAudioReady as before — no double-play.
        val ttsR = TtsRouter(
            bus, k, ttsConfig,
            player = ttsPlayer,
            androidEngine = androidTtsEngine,
        )
        ttsR.start(viewModelScope)
        ttsRouter = ttsR

        _state.update {
            it.copy(
                capturing = true,
                pipelineRunning = true,
                routerRunning = true,
                ttsRouterRunning = true,
                chunksEmitted = 0,
                lastChunkSamples = null,
                totalTranslated = 0,
                totalDropped = 0,
                astErrors = 0,
                totalDiscardedLowEnergy = 0,
                totalDiscardedMeta = 0,
                totalSkippedNonSpanish = 0,
                totalEchoDropped = 0,
                englishMarkerMissing = 0,
                translations = emptyList(),
                ttsPlaying = false,
                mutedMicFrames = 0,
                totalSynthesized = 0,
                totalSpoken = 0,
                ttsDropped = 0,
                ttsErrors = 0,
                ttsAvgLatencyMs = 0.0,
                lastSpokenText = "",
                lastTtsDurationMs = 0,
                firstTokenLatencyMs = 0,
                firstAudioLatencyMs = 0,
                totalSamplesCaptured = 0,
                overflowCount = 0,
                error = null,
            )
        }
        log("Pipeline + AST router + TTS router started")
        chunkDump?.event("start", "engine=${astConfig.translationEngine}")
        ListeningService.start(getApplication())
    }

    fun stopPipeline() {
        // Capture the router instances, then null them out so a quick re-start
        // can't reach the old ones. Both drains run in the background — the
        // user-facing stop reports "stopped" immediately while pending
        // translations + their TTS audio keep landing until done.
        val r = router
        router = null
        if (r != null) {
            viewModelScope.launch {
                val drained = r.stopGracefully()
                log("AST router drained $drained pending chunks before stop")
            }
        }
        val ttsR = ttsRouter
        ttsRouter = null
        if (ttsR != null) {
            viewModelScope.launch {
                val drained = ttsR.stopGracefully()
                log("TTS router drained $drained pending translations before stop")
            }
        }
        stopEchoDataset()
        pipeline?.stop()
        captureManager.stop()
        leRecorder.stop()
        if (leAudioRoute.active) {
            leAudioRoute.exit()
            ttsPlayer.setPreferredOutput(null)
            chunkDump?.event("le_audio_exit")
        }
        _state.update {
            it.copy(
                capturing = false,
                pipelineRunning = false,
                routerRunning = false,
                ttsRouterRunning = false,
                vadState = VadState.SILENCE,
                vadProbability = 0f,
                collecting = false,
            )
        }
        log("Pipeline + AST router + TTS router stopped (drain in progress)")
        chunkDump?.event("stop")
        ListeningService.stop(getApplication())
    }

    fun startPlayback() {
        if (_state.value.playing) return
        val out = _state.value.selectedOutput
        if (!playbackManager.start(out)) {
            log("[ERROR] playbackManager.start failed")
            return
        }
        _state.update {
            it.copy(
                playing = true,
                playbackSinkLabel = playbackManager.activeSinkLabel ?: "?",
            )
        }
        log("Playback started (sink=${playbackManager.activeSinkLabel}, device=${out?.displayName ?: "default"})")
    }

    fun stopPlayback() {
        if (!_state.value.playing) return
        playbackManager.stop()
        _state.update { it.copy(playing = false) }
        log("Playback stopped")
    }

    fun replayLastChunk() {
        val samples = _state.value.lastChunkSamples
        if (samples == null) {
            log("No chunk to replay yet")
            return
        }
        if (!_state.value.playing) startPlayback()
        playbackManager.play(samples)
        log("Replaying last chunk (${samples.size} samples)")
    }

    // ── Slider callbacks ────────────────────────────────────────────────────

    fun setVadThreshold(value: Float) {
        val cfg = _state.value.vadConfig.copy(threshold = value.coerceIn(0.05f, 0.95f))
        _state.update { it.copy(vadConfig = cfg) }
        pipeline?.updateVadConfig(cfg)
    }
    fun setVadMinSpeechMs(value: Int) {
        val cfg = _state.value.vadConfig.copy(minSpeechMs = value.coerceIn(0, 1000))
        _state.update { it.copy(vadConfig = cfg) }
        pipeline?.updateVadConfig(cfg)
    }
    fun setVadMinSilenceMs(value: Int) {
        val cfg = _state.value.vadConfig.copy(minSilenceMs = value.coerceIn(0, 2000))
        _state.update { it.copy(vadConfig = cfg) }
        pipeline?.updateVadConfig(cfg)
    }
    fun setChunkerMinMs(value: Int) {
        val current = _state.value.chunkerConfig
        val cfg = current.copy(minChunkMs = value.coerceIn(200, current.maxChunkMs))
        _state.update { it.copy(chunkerConfig = cfg) }
        pipeline?.updateChunkerConfig(cfg)
    }
    fun setChunkerMaxMs(value: Int) {
        val current = _state.value.chunkerConfig
        val cfg = current.copy(maxChunkMs = value.coerceAtLeast(current.minChunkMs).coerceAtMost(15_000))
        _state.update { it.copy(chunkerConfig = cfg) }
        pipeline?.updateChunkerConfig(cfg)
    }
    fun setChunkerSilenceEndMs(value: Int) {
        val cfg = _state.value.chunkerConfig.copy(silenceEndMs = value.coerceIn(50, 3000))
        _state.update { it.copy(chunkerConfig = cfg) }
        pipeline?.updateChunkerConfig(cfg)
    }
    fun setChunkerPreRollMs(value: Int) {
        val cfg = _state.value.chunkerConfig.copy(preRollMs = value.coerceIn(0, 1000))
        _state.update { it.copy(chunkerConfig = cfg) }
        pipeline?.updateChunkerConfig(cfg)
    }

    // ── Fase 6 streaming toggles ─────────────────────────────────────────────

    /**
     * Flip the Stage A (Gemma token streaming) flag. Updates the mutable
     * config + UI state, then — if the AST router is currently running —
     * tears it down and reconstructs with the new config so the branch in
     * `AstChunkRouter.processChunk` picks up the change on the very next
     * `ChunkReady`. Pipeline itself + capture + TTS all stay running.
     *
     * If the pipeline is stopped, only the config/state are updated; the
     * next `startPipeline` will use the new value.
     */
    fun setAstStreamingEnabled(enabled: Boolean) {
        if (astConfig.streamingEnabled == enabled) return
        astConfig = astConfig.copy(streamingEnabled = enabled)
        _state.update { it.copy(astStreamingEnabled = enabled) }
        log("AST streaming toggled → $enabled")
        restartAstRouter("streamingEnabled=$enabled")
    }

    /**
     * Full-duplex (barge-in) toggle. When ON, the pipeline stops muting
     * the mic while TTS speaks — the chunker keeps collecting new audio
     * and Gemma keeps producing translations while the previous one is
     * still playing. See [AstConfig.fullDuplexMode] for the physical
     * caveats.
     *
     * Applied to the live pipeline instance immediately — no restart
     * needed since the pipeline reads `fullDuplexMode` on every audio
     * frame. If the pipeline is not started yet, the value is stashed in
     * config + state and picked up on the next `startPipeline`.
     */
    fun setFullDuplexMode(enabled: Boolean) {
        if (astConfig.fullDuplexMode == enabled) return
        astConfig = astConfig.copy(fullDuplexMode = enabled)
        _state.update { it.copy(fullDuplexMode = enabled) }
        val p = pipeline
        if (p != null) {
            p.setFullDuplexMode(enabled)
            log("Full-duplex mode toggled → $enabled (applied to live pipeline)")
        } else {
            log("Full-duplex mode toggled → $enabled (pipeline not created yet; " +
                "startPipeline will apply on start)")
        }
    }

    /**
     * HAL-level acoustic echo cancellation toggle.
     *
     * Unlike [setFullDuplexMode], AEC cannot be flipped on a live capture
     * stream — the Oboe `InputPreset` is bound at `openStream` time. When
     * capture is running, we restart it so the change takes effect
     * immediately; when it's not, the new value lands on the next
     * `startPipeline`. Restart preserves the deviceId + drain loop; only
     * the Oboe stream + the audiofx `AcousticEchoCanceler` handle are
     * torn down and rebuilt.
     */
    fun setAecEnabled(enabled: Boolean) {
        if (astConfig.aecEnabled == enabled) return
        astConfig = astConfig.copy(aecEnabled = enabled)
        _state.update { it.copy(aecEnabled = enabled) }
        if (captureManager.isRunning) {
            val deviceId = _state.value.selectedInputId ?: 0
            captureManager.stop()
            if (!captureManager.start(deviceId, aecEnabled = enabled)) {
                log("[ERROR] AEC toggle → captureManager.start failed after stop")
                return
            }
            log("AEC toggled → $enabled (capture restarted, deviceId=$deviceId)")
        } else {
            log("AEC toggled → $enabled (capture not running; startPipeline will apply)")
        }
    }

    /**
     * Software WebRTC AECM toggle. Hot-swap: no capture restart needed
     * because the pipeline reads the AEC processor reference through a
     * `@Volatile` — flipping it live just changes which frames get the
     * AEC pass. When flipping ON, lazily builds the processor if it
     * doesn't exist and attaches it to both the player + pipeline; when
     * flipping OFF, detaches (the processor instance is kept for a fast
     * re-attach on the next ON, closed only in `onCleared`).
     */
    fun setWebrtcAecEnabled(enabled: Boolean) {
        if (astConfig.webrtcAecEnabled == enabled) return
        astConfig = astConfig.copy(webrtcAecEnabled = enabled)
        _state.update { it.copy(webrtcAecEnabled = enabled) }
        val p = pipeline
        if (enabled) {
            val proc = ensureAecProcessor()
            ttsPlayer.setAecProcessor(proc)
            p?.setAecProcessor(proc)
            log("WebRTC AEC toggled → ON " +
                "(attached to player${if (p != null) " + pipeline" else "; pipeline will pick up on start"})")
        } else {
            ttsPlayer.setAecProcessor(null)
            p?.setAecProcessor(null)
            // Reset internal buffers so a re-enable starts from a clean
            // state (avoids stale farend/nearend causing bogus first
            // cancellation attempts).
            aecProcessor?.reset()
            log("WebRTC AEC toggled → OFF (detached from player + pipeline)")
        }
    }

    /**
     * Fase 7 GPU audio encoder toggle. Unlike the router flags, this one
     * ONLY takes effect on the next Gemma load — the `audioBackend` is
     * bound at `Engine.initialize()`. Kept as a runtime toggle for the
     * same kill-switch reason as MTP.
     */
    fun setAudioBackendGpu(enabled: Boolean) {
        if (astConfig.audioBackendGpu == enabled) return
        astConfig = astConfig.copy(audioBackendGpu = enabled)
        _state.update { it.copy(audioBackendGpu = enabled) }
        log("Audio backend GPU toggled → $enabled (takes effect on next Gemma reload)")
    }

    /**
     * Google's multimodal-content-order recommendation (text first, audio
     * last). See [AstConfig.audioAfterText]. Restart the router so the flag
     * flip lands on the next chunk without a full pipeline stop/start.
     */
    fun setAudioAfterText(enabled: Boolean) {
        if (astConfig.audioAfterText == enabled) return
        astConfig = astConfig.copy(audioAfterText = enabled)
        _state.update { it.copy(audioAfterText = enabled) }
        log("Audio-after-text toggled → $enabled")
        restartAstRouter("audioAfterText=$enabled")
    }

    /**
     * Toggles between Google's official AST prompt (transcribe + translate
     * with `English:` marker) and the legacy Fase 4 English-only prompt.
     * The router's English-marker extraction is gated on the same flag, so
     * flipping it here rewires both the prompt sent to Gemma and the way
     * the router parses the reply.
     */
    fun setUseOfficialAstPrompt(enabled: Boolean) {
        if (astConfig.useOfficialAstPrompt == enabled) return
        astConfig = astConfig.copy(useOfficialAstPrompt = enabled)
        _state.update { it.copy(useOfficialAstPrompt = enabled) }
        log("Official AST prompt toggled → $enabled")
        restartAstRouter("useOfficialAstPrompt=$enabled")
    }

    /**
     * Capa 1 anti-eco toggle. Changes the prompt (SKIP instruction), so the
     * router is rebuilt like the other prompt-affecting flags.
     */
    fun setSkipNonSpanish(enabled: Boolean) {
        if (astConfig.skipNonSpanish == enabled) return
        astConfig = astConfig.copy(skipNonSpanish = enabled)
        _state.update { it.copy(skipNonSpanish = enabled) }
        log("Skip non-Spanish toggled → $enabled")
        restartAstRouter("skipNonSpanish=$enabled")
    }

    /** Capa 2 anti-eco toggle. The router reads the flag from its config. */
    fun setEchoTextFilterEnabled(enabled: Boolean) {
        if (astConfig.echoTextFilterEnabled == enabled) return
        astConfig = astConfig.copy(echoTextFilterEnabled = enabled)
        _state.update { it.copy(echoTextFilterEnabled = enabled) }
        log("Echo text filter toggled → $enabled")
        restartAstRouter("echoTextFilterEnabled=$enabled")
    }

    /**
     * Capa 3 — RMS gate slider. Hot-swap into the live router (a restart on
     * every slider drag would cancel the in-flight chunk). Quantised to 50
     * to keep the log readable while dragging.
     */
    fun setRmsThreshold(value: Double) {
        val clamped = value.coerceIn(AstConfig.RMS_SLIDER_MIN, AstConfig.RMS_SLIDER_MAX)
        val quantised = Math.round(clamped / 50.0) * 50.0
        if (astConfig.rmsThreshold == quantised) return
        astConfig = astConfig.copy(rmsThreshold = quantised)
        router?.setRmsThreshold(quantised)
        _state.update { it.copy(rmsThreshold = quantised) }
        log("RMS threshold → ${quantised.toInt()}")
    }

    // ── Experimento E0/E1: dataset de eco + chirps de calibración ──────────

    /**
     * Empieza a grabar `mic.wav` + `ref.wav` + `events.csv` en
     * `<externalFiles>/echo_dataset/<timestamp>/`. Requiere el pipeline
     * corriendo (el mic sólo llega con la captura activa). Ver
     * [EchoDatasetRecorder] para la alineación de la referencia.
     */
    fun startEchoDataset() {
        if (datasetRecorder != null) return
        val p = pipeline
        if (p == null || !_state.value.pipelineRunning) {
            log("[WARN] Echo dataset: inicia el pipeline primero")
            return
        }
        val base = getApplication<Application>().getExternalFilesDir(null)
            ?: getApplication<Application>().filesDir
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val dir = File(base, "echo_dataset/$stamp").apply { mkdirs() }
        val rec = try {
            EchoDatasetRecorder(dir)
        } catch (t: Throwable) {
            log("[ERROR] Echo dataset: no se pudo crear ${dir.absolutePath}: ${t.message}")
            return
        }
        datasetRecorder = rec
        p.setDatasetRecorder(rec)
        ttsPlayer.setDatasetRecorder(rec)
        _state.update {
            it.copy(echoDatasetRecording = true, echoDatasetSeconds = 0.0, echoDatasetPath = dir.absolutePath)
        }
        log("Echo dataset recording → ${dir.absolutePath}")
    }

    fun stopEchoDataset() {
        val rec = datasetRecorder ?: return
        datasetRecorder = null
        pipeline?.setDatasetRecorder(null)
        ttsPlayer.setDatasetRecorder(null)
        rec.close()
        _state.update { it.copy(echoDatasetRecording = false, echoDatasetSeconds = rec.micSeconds) }
        log("Echo dataset saved (${"%.1f".format(rec.micSeconds)} s) → ${rec.dir.absolutePath}")
    }

    /**
     * E1 — reproduce [count] chirps de 300 ms separados [intervalMs] por el
     * mismo AudioTrack que Kokoro, marcando cada uno en `events.csv`. Offline,
     * GCC-PHAT entre `ref.wav` y `mic.wav` da el delay altavoz→mic real.
     */
    fun playCalibrationChirps(count: Int = 10, intervalMs: Long = 2_000L) {
        if (_state.value.chirpBurstRunning) return
        if (!ttsPlayer.isInitialized) {
            log("[WARN] Chirps: el player TTS no está inicializado (inicia el pipeline)")
            return
        }
        _state.update { it.copy(chirpBurstRunning = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val chirp = EchoDatasetRecorder.chirp(ttsConfig.sampleRate)
            try {
                repeat(count) { i ->
                    datasetRecorder?.mark("chirp_${i + 1}")
                    ttsPlayer.play(chirp)
                    delay(intervalMs)
                }
                log("Calibration chirps done ($count)")
            } catch (t: Throwable) {
                log("[ERROR] Chirps: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                _state.update { it.copy(chirpBurstRunning = false) }
            }
        }
    }

    /** Hot-swap: el hilo de keep-alive lee el flag en cada tick. */
    fun setBtKeepAlive(enabled: Boolean) {
        ttsPlayer.setKeepAlive(enabled)
        _state.update { it.copy(btKeepAlive = enabled) }
        log("BT keep-alive toggled → $enabled")
    }

    /**
     * On-device Kokoro speed benchmark (see [com.travel2chicago.gemmapipeline.tts.KokoroBench]).
     * Waits for Gemma + Kokoro to finish loading so the measurement runs under
     * the same memory/thermal conditions as a real session (Gemma idle).
     */
    fun runKokoroBench(live: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) {
            var waited = 0
            while (!(_state.value.gemmaLoaded && _state.value.kokoroLoaded) && waited < 180) {
                delay(1_000); waited++
            }
            val bench = com.travel2chicago.gemmapipeline.tts.KokoroBench
            val variants = if (live) bench.liveVariants(ttsConfig) else bench.variants(ttsConfig)
            Log.i(TAG, "Kokoro bench live=$live pipelineRunning=${_state.value.pipelineRunning}")
            bench.run(getApplication(), ttsConfig, variants) { log(it) }
        }
    }

    /**
     * On-device Moonshine ASR spike (see [com.travel2chicago.gemmapipeline.asr.MoonshineBench]).
     * Also waits for Gemma + Kokoro so it runs under real-session memory pressure
     * and proves Moonshine coexists with the shared onnxruntime.
     */
    fun runMoonshineBench() {
        viewModelScope.launch(Dispatchers.IO) {
            var waited = 0
            while (!(_state.value.gemmaLoaded && _state.value.kokoroLoaded) && waited < 180) {
                delay(1_000); waited++
            }
            com.travel2chicago.gemmapipeline.asr.MoonshineBench.run { log(it) }
        }
    }

    /** Gemma as text MT (see [com.travel2chicago.gemmapipeline.mt.GemmaTextBench]). */
    fun runGemmaTextBench() {
        viewModelScope.launch(Dispatchers.IO) {
            var waited = 0
            while (gemmaEngine == null && waited < 180) { delay(1_000); waited++ }
            val g = gemmaEngine as? com.travel2chicago.gemmapipeline.ast.LiteRtGemmaAstEngine
                ?: run { log("[ERROR] Gemma not loaded"); return@launch }
            com.travel2chicago.gemmapipeline.mt.GemmaTextBench.run(g) { log(it) }
        }
    }

    /** On-device ML Kit Translate spike (see [com.travel2chicago.gemmapipeline.mt.MlKitBench]). */
    fun runMlKitBench() {
        viewModelScope.launch(Dispatchers.IO) {
            com.travel2chicago.gemmapipeline.mt.MlKitBench.run { log(it) }
        }
    }

    /**
     * Router for the selected [com.travel2chicago.gemmapipeline.ast.TranslationEngine].
     * Cascade modes wrap Moonshine + a text translator as the router's engine
     * and turn off the Gemma-audio prompt features (English: marker, SKIP)
     * that do not apply to them. Falls back to Gemma audio if the cascade
     * components are not loaded yet.
     */
    private fun buildAstRouter(g: GemmaAstEngine): AstChunkRouter {
        val mode = astConfig.translationEngine
        val asr = moonshineAsr
        val translator: com.travel2chicago.gemmapipeline.mt.TextTranslator? = when (mode) {
            com.travel2chicago.gemmapipeline.ast.TranslationEngine.GEMMA_AUDIO -> null
            com.travel2chicago.gemmapipeline.ast.TranslationEngine.CASCADE_MLKIT,
            com.travel2chicago.gemmapipeline.ast.TranslationEngine.CASCADE_AUTO -> mlKitTranslator
            com.travel2chicago.gemmapipeline.ast.TranslationEngine.CASCADE_GEMMA_TEXT ->
                (g as? LiteRtGemmaAstEngine)?.let { com.travel2chicago.gemmapipeline.mt.GemmaTextTranslator(it) }
            com.travel2chicago.gemmapipeline.ast.TranslationEngine.SERVER_VOICE -> {
                val server = serverVoice
                val mlKit = mlKitTranslator
                if (server == null || mlKit == null) null else {
                    viewModelScope.launch(Dispatchers.IO) { server.warmUp() }
                    val gemmaText = (g as? LiteRtGemmaAstEngine)?.let { com.travel2chicago.gemmapipeline.mt.GemmaTextTranslator(it) }
                    val longWords = astConfig.autoLongPhraseWords
                    com.travel2chicago.gemmapipeline.mt.FallbackTranslator(server, local = { es ->
                        if (gemmaText != null && es.trim().split(Regex("""\s+""")).size >= longWords) gemmaText else mlKit
                    })
                }
            }
            com.travel2chicago.gemmapipeline.ast.TranslationEngine.CASCADE_ONLINE -> {
                val online = onlineTranslator
                val mlKit = mlKitTranslator
                if (online == null || mlKit == null) null else {
                    viewModelScope.launch(Dispatchers.IO) { online.warmUp() }
                    val gemmaText = (g as? LiteRtGemmaAstEngine)?.let { com.travel2chicago.gemmapipeline.mt.GemmaTextTranslator(it) }
                    val longWords = astConfig.autoLongPhraseWords
                    com.travel2chicago.gemmapipeline.mt.FallbackTranslator(online, local = { es ->
                        if (gemmaText != null && es.trim().split(Regex("""\s+""")).size >= longWords) gemmaText else mlKit
                    })
                }
            }
        }
        if (mode != com.travel2chicago.gemmapipeline.ast.TranslationEngine.GEMMA_AUDIO && (asr == null || translator == null)) {
            log("[WARN] $mode not ready (asr=${asr != null}, mt=${translator != null}) — using Gemma audio")
        }
        val engine: GemmaAstEngine
        val cfg: AstConfig
        if (asr != null && translator != null) {
            val longT = if (mode == com.travel2chicago.gemmapipeline.ast.TranslationEngine.CASCADE_AUTO)
                (g as? LiteRtGemmaAstEngine)?.let { com.travel2chicago.gemmapipeline.mt.GemmaTextTranslator(it) } else null
            engine = com.travel2chicago.gemmapipeline.ast.CascadeAstEngine(
                asr, translator, astConfig.asrLineRmsThreshold,
                longTranslator = longT,
                longPhraseWords = astConfig.autoLongPhraseWords,
                strictLineRmsThreshold = astConfig.asrLineRmsThresholdDuringTts,
                isTtsActive = { chunkMs -> ttsPlayer.playedWithinMs(chunkMs + 300) },
                convergingLineRmsThreshold = astConfig.asrLineRmsThresholdEchoConverging,
                isEchoConverging = { ttsPlayer.spokenMs < astConfig.echoConvergedAfterSpeechMs },
                chunkDump = { chunkDump },
                speakerShadow = { speakerShadow },
                cloudAsr = { cloudAsr },
                liveTranslator = liveVoice(),
                liveRunWords = liveRunWords,
            )
            cfg = astConfig.copy(useOfficialAstPrompt = false, skipNonSpanish = false, eagerSentenceEmit = true)
        } else {
            engine = g
            cfg = astConfig
        }
        log("AST engine: ${engine.backendUsed}")
        return AstChunkRouter(
            bus, engine, cfg, sampleRate = audioConfig.format.sampleRate,
            echoHistory = echoHistory,
        )
    }

    /**
     * Cascade A/B selector. Loads Moonshine (and ML Kit's es->en model, a
     * one-time ~30 MB download) on first use, then rebuilds the router.
     */
    /** Live text (step 2b, 2026-12-10): the server voice when the cloud ASR is on, unless
     *  `<externalFiles>/live_mode.txt` says "off" (read when the router is built, i.e. at Start). */
    private var liveRunWords = 8

    private fun liveVoice(): com.travel2chicago.gemmapipeline.mt.TextTranslator? {
        if (cloudAsr == null || astConfig.translationEngine != com.travel2chicago.gemmapipeline.ast.TranslationEngine.SERVER_VOICE) return null
        // live_mode.txt: "off" = no live text; "puntuacion" = cut only at punctuation; else also long phrases (8 words).
        val mode = runCatching {
            File(getApplication<Application>().getExternalFilesDir(null), "live_mode.txt").readText().trim().lowercase()
        }.getOrDefault("")
        val off = mode == "off"
        liveRunWords = if (mode == "puntuacion") 0 else 8
        log("Live text: ${if (off) "OFF (live_mode.txt)" else "ON (rule B, long-run=$liveRunWords)"}")
        chunkDump?.event("live", if (off) "off" else "on run=$liveRunWords")
        return if (off) null else serverVoice
    }

    /** Cloud realtime ASR (AssemblyAI via the relay's /asr-token, 2026-12-08 experiment). */
    @Volatile private var cloudAsr: com.travel2chicago.gemmapipeline.asr.CloudStreamingAsr? = null

    /** On for the online modes unless `<externalFiles>/asr_mode.txt` says "moonshine" (A/B switch, read at Start).
     *  Uses the relay url + app token from server.json (pushed by adb, never in the APK). */
    private fun ensureCloudAsr(): com.travel2chicago.gemmapipeline.asr.CloudStreamingAsr? {
        val mode = astConfig.translationEngine
        val online = mode == com.travel2chicago.gemmapipeline.ast.TranslationEngine.SERVER_VOICE ||
            mode == com.travel2chicago.gemmapipeline.ast.TranslationEngine.CASCADE_ONLINE
        val choice = runCatching {
            File(getApplication<Application>().getExternalFilesDir(null), "asr_mode.txt").readText().trim().lowercase()
        }.getOrDefault("cloud")
        if (!online || choice == "moonshine") {
            cloudAsr?.close(); cloudAsr = null
            log("ASR: Moonshine (on device)${if (online) " — asr_mode.txt=moonshine" else ""}")
            chunkDump?.event("asr", "moonshine")
            return null
        }
        // Step 2a (2026-12-11): AssemblyAI decides where turns end ("balanced"); turn_mode.txt = "manual" goes back
        // to the VAD 500 ms cut. Read at Start.
        val turnMode = runCatching {
            File(getApplication<Application>().getExternalFilesDir(null), "turn_mode.txt").readText().trim().lowercase()
        }.getOrNull()?.takeIf { it in setOf("manual", "balanced", "min_latency", "max_accuracy") } ?: "balanced"
        cloudAsr?.let { if (it.turnMode == turnMode) return it else { it.close(); cloudAsr = null } }
        return runCatching {
            val json = org.json.JSONObject(File(com.travel2chicago.gemmapipeline.mt.ServerVoiceTranslator.CONFIG_PATH).readText())
            com.travel2chicago.gemmapipeline.asr.CloudStreamingAsr(
                json.getString("url").trimEnd('/'), json.getString("token"), placeProvider = { _state.value.place },
                turnMode = turnMode,
            ).also {
                it.warmUp()
                cloudAsr = it
                log("ASR: AssemblyAI cloud (Moonshine fallback), turns=$turnMode")
                chunkDump?.event("asr", "cloud turns=$turnMode")
            }
        }.onFailure { log("[WARN] cloud ASR unavailable (${it.message}) — Moonshine") }.getOrNull()
    }

    /** Diagnostics (see [com.travel2chicago.gemmapipeline.ast.ChunkDump]); off unless enabled by adb. */
    @Volatile private var chunkDump: com.travel2chicago.gemmapipeline.ast.ChunkDump? = null

    /** Dev hook: `am start ... --ez dump_chunks true|false`. Saves every cascade chunk + outcome to
     *  `<externalFiles>/chunk_dump/<timestamp>/` from the next router (re)start. */
    fun setChunkDump(enabled: Boolean) {
        // Persisted (2026-11-11): MIUI's swipe-clean kills the process mid-round and the dump was lost
        // twice (r30, r31). The engine reads it per chunk, so no router restart (that lost a phrase in r29).
        diagPrefs().edit().putBoolean(PREF_CHUNK_DUMP, enabled).apply()
        openChunkDump(enabled)
    }

    // A function, not a property: it is used from init, which runs before later property initialisers.
    private fun diagPrefs() =
        getApplication<Application>().getSharedPreferences("diagnostics", android.content.Context.MODE_PRIVATE)

    private fun openChunkDump(enabled: Boolean) {
        chunkDump?.close()
        chunkDump = if (!enabled) null else {
            val base = getApplication<Application>().getExternalFilesDir(null) ?: return
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
            com.travel2chicago.gemmapipeline.ast.ChunkDump(File(base, "chunk_dump/$stamp"))
        }
        log("Chunk dump ${if (enabled) "ON (persists across restarts)" else "OFF"}")
    }

    /** Speaker gate, shadow mode (see [com.travel2chicago.gemmapipeline.gate.SpeakerShadow]). Loaded on
     *  first use when the CAM++ model is on the phone; the engine reads it per chunk, so no restart. */
    @Volatile private var speakerShadow: com.travel2chicago.gemmapipeline.gate.SpeakerShadow? = null

    private fun ensureSpeakerShadow(): com.travel2chicago.gemmapipeline.gate.SpeakerShadow? {
        speakerShadow?.let { return it }
        val model = File(com.travel2chicago.gemmapipeline.gate.SpeakerGate.MODEL_PATH)
        if (!model.isFile) { log("[WARN] speaker gate: model missing at $model"); return null }
        val base = getApplication<Application>().getExternalFilesDir(null) ?: return null
        val profile = File(base, "speaker_profile.json")
        // A profile built on the PC from the labelled set can be pushed to /sdcard/Download/gate/.
        val seed = File(model.parentFile, "speaker_profile.json")
        if (!profile.isFile && seed.isFile) runCatching { seed.copyTo(profile) }
        return runCatching {
            val t = System.nanoTime()
            com.travel2chicago.gemmapipeline.gate.SpeakerShadow(
                com.travel2chicago.gemmapipeline.gate.SpeakerGate.load(profile),
            ).also {
                log("Speaker gate (shadow) loaded in ${(System.nanoTime() - t) / 1_000_000} ms")
            }
        }.onFailure { log("[WARN] speaker gate load failed: ${it.message}") }.getOrNull()
            ?.also { speakerShadow = it }
    }

    /** Dev hooks: `--ez speaker_shadow true|false`, `--ez enroll_speaker true|false` (+ `--ez enroll_reset true`). */
    fun setSpeakerShadow(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            if (enabled) ensureSpeakerShadow() else speakerShadow = null
            log("Speaker gate shadow ${if (enabled && speakerShadow != null) "ON" else "OFF"}")
        }
    }

    // lateinit, created in registerScreenReceiver(): it is called from init, which runs before any initialiser
    // written down here (a val or a `by lazy` here would still be null then).
    private lateinit var screenReceiver: android.content.BroadcastReceiver

    private fun newScreenReceiver() = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            val on = intent?.action == android.content.Intent.ACTION_SCREEN_ON
            ttsPlayer.screenOn = on
            chunkDump?.event(if (on) "screen_on" else "screen_off")
            log("Screen ${if (on) "ON" else "OFF"}")
        }
    }

    private fun registerScreenReceiver() {
        val app = getApplication<Application>()
        ttsPlayer.screenOn = (app.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager).isInteractive
        val filter = android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_SCREEN_ON)
            addAction(android.content.Intent.ACTION_SCREEN_OFF)
        }
        screenReceiver = newScreenReceiver()
        androidx.core.content.ContextCompat.registerReceiver(app, screenReceiver, filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /** Place layer of the profile (work / store / home): remembered, sent to the server with each phrase. */
    fun setPlace(place: String) {
        if (place !in PLACES) return
        diagPrefs().edit().putString(PREF_PLACE, place).apply()
        serverVoice?.place = place
        _state.update { it.copy(place = place) }
        chunkDump?.event("place", place)
        log("Place -> $place")
    }

    /** "✗ esa no" (field use): marks the last spoken translation as wrong in the session record. */
    fun flagLastTranslation() {
        val d = chunkDump
        if (d == null) { log("[WARN] flag: session record is off"); return }
        log("FLAG ✗ ${d.flagLast()}")
    }

    /** Speaker keep-awake tone; adb `--ez speaker_wake false`, `--ei speaker_wake_every_s 30` for a test. */
    fun setScreenOffAmplitude(amp: Int) {
        ttsPlayer.screenOffAmplitude = amp.coerceIn(0, 2000)
        log("Screen-off keep-alive amplitude = ${ttsPlayer.screenOffAmplitude}")
    }

    fun setSpeakerWake(enabled: Boolean, everySeconds: Int = 0) {
        ttsPlayer.speakerWakeEnabled = enabled
        if (everySeconds > 0) ttsPlayer.speakerWakeEveryMs = everySeconds * 1000L
        log("Speaker keep-awake ${if (enabled) "ON" else "OFF"} every ${ttsPlayer.speakerWakeEveryMs / 1000} s")
    }

    fun setSpeakerEnforce(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val sh = ensureSpeakerShadow() ?: return@launch
            sh.enforce = enabled
            log("Speaker gate ${if (enabled) "ENFORCED (blocks other voices)" else "SHADOW (logs only)"}")
        }
    }

    fun setSpeakerEnrolment(enabled: Boolean, reset: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val sh = ensureSpeakerShadow() ?: return@launch
            if (enabled) sh.startEnrolment(reset) else sh.stopEnrolment()
            log("Speaker enrolment ${if (enabled) "START (reset=$reset)" else "STOP"}")
        }
    }

    fun setTranslationEngine(mode: com.travel2chicago.gemmapipeline.ast.TranslationEngine) {
        if (astConfig.translationEngine == mode) return
        astConfig = astConfig.copy(translationEngine = mode)
        _state.update { it.copy(translationEngine = mode) }
        log("Translation engine → $mode")
        viewModelScope.launch(Dispatchers.IO) {
            loadCascade(mode)
            restartAstRouter("translationEngine=$mode")
        }
    }

    /** Loads what [mode] needs (Moonshine; ML Kit model on first use). Idempotent. */
    @Synchronized
    private fun loadCascade(mode: com.travel2chicago.gemmapipeline.ast.TranslationEngine) {
        if (mode == com.travel2chicago.gemmapipeline.ast.TranslationEngine.GEMMA_AUDIO) return
        try {
            if (moonshineAsr == null) {
                _state.update { it.copy(cascadeStatus = "Cargando Moonshine…") }
                moonshineAsr = com.travel2chicago.gemmapipeline.asr.MoonshineAsr.load()
            }
            if ((mode == com.travel2chicago.gemmapipeline.ast.TranslationEngine.CASCADE_MLKIT ||
                    mode == com.travel2chicago.gemmapipeline.ast.TranslationEngine.CASCADE_AUTO ||
                    mode == com.travel2chicago.gemmapipeline.ast.TranslationEngine.CASCADE_ONLINE ||
                    mode == com.travel2chicago.gemmapipeline.ast.TranslationEngine.SERVER_VOICE) && mlKitTranslator == null) {
                _state.update { it.copy(cascadeStatus = "Cargando ML Kit es→en…") }
                mlKitTranslator = com.travel2chicago.gemmapipeline.mt.MlKitTranslator.load()
            }
            if (mode == com.travel2chicago.gemmapipeline.ast.TranslationEngine.SERVER_VOICE && serverVoice == null) {
                // The server speaks through the same sink as Kokoro (VAD mute + AEC reference);
                // the text goes to the echo-text history and the UI via TtsAudioReady.
                serverVoice = com.travel2chicago.gemmapipeline.mt.ServerVoiceTranslator.fromConfigFile(ttsPlayer, onSpoken = { en: String ->
                    val now = System.nanoTime()
                    // The router emits no TranslationReady in this mode (it would make Kokoro
                    // speak too), so list the server's translation here (device r20).
                    _state.update {
                        val entry = TranslationEntry(
                            index = it.translations.size, text = en, latencyMs = 0L,
                            sourceDurationMs = 0, sourcePeak = 0, timestampNs = now,
                        )
                        it.copy(translations = (listOf(entry) + it.translations).take(TRANSLATION_HISTORY_CAP))
                    }
                    bus.emit(AudioEvent.TtsAudioReady(
                        samples = ShortArray(0), sampleRate = 0, sourceText = en,
                        sourceTranslationTimestampNs = now, latencyMs = 0L, timestampNs = now,
                    ))
                })
            }
            // Profile place: read at each request, so a change applies to the next phrase.
            serverVoice?.placeProvider = { _state.value.place }
            if (mode == com.travel2chicago.gemmapipeline.ast.TranslationEngine.CASCADE_ONLINE && onlineTranslator == null) {
                onlineTranslator = com.travel2chicago.gemmapipeline.mt.OnlineTranslator.fromConfigFile()
            }
            _state.update { it.copy(cascadeStatus = "") }
            log("Cascade ready for $mode")
        } catch (t: Throwable) {
            Log.e(TAG, "Cascade load failed", t)
            _state.update { it.copy(cascadeStatus = "Error: ${t.message}") }
            log("[ERROR] Cascade load failed: ${t.message}")
        }
    }

    private fun restartAstRouter(reason: String) {
        val g = gemmaEngine
        val oldRouter = router
        if (g != null && oldRouter != null) {
            oldRouter.cancel()
            val newRouter = buildAstRouter(g)
            newRouter.start(viewModelScope)
            router = newRouter
            log("AST router restarted ($reason)")
        }
    }

    /**
     * Multi-Token Prediction / speculative decoding toggle. Unlike the two
     * streaming toggles above, MTP is bound at `Engine.initialize()` time —
     * flipping it here updates [AstConfig.mtpEnabled] and the UI state
     * immediately, and pushes the change to `ExperimentalFlags` right away,
     * but the effective decode path only switches on the **next Gemma load**.
     *
     * Kept as a runtime toggle anyway because a Gemma reload is cheap on
     * subsequent app launches (~5–10 s with the xnnpack cache warm) and MTP
     * being a kill-switch is the whole reason for the flag.
     */
    @OptIn(com.google.ai.edge.litertlm.ExperimentalApi::class)
    fun setMtpEnabled(enabled: Boolean) {
        if (astConfig.mtpEnabled == enabled) return
        astConfig = astConfig.copy(mtpEnabled = enabled)
        _state.update { it.copy(mtpEnabled = enabled) }
        // Push to the SDK-level flag on the fly so a follow-up reload picks it
        // up without another code path. When disabling we clear the override so
        // the SDK falls back to its default (no speculation).
        com.google.ai.edge.litertlm.ExperimentalFlags.enableSpeculativeDecoding =
            if (enabled) true else null
        log("MTP toggled → $enabled (takes effect on next Gemma reload)")
    }

    /**
     * Same restart pattern as [setAstStreamingEnabled] but for Stage B
     * (Kokoro per-sentence streaming). Rebuilds only the TTS router.
     * The player is preserved across restarts — it holds AudioTrack state.
     */
    fun setTtsStreamingEnabled(enabled: Boolean) {
        if (ttsConfig.streamingEnabled == enabled) return
        ttsConfig = ttsConfig.copy(streamingEnabled = enabled)
        _state.update { it.copy(ttsStreamingEnabled = enabled) }
        log("TTS streaming toggled → $enabled")
        restartTtsRouter("streamingEnabled=$enabled")
    }

    /**
     * Fast/Quality TTS toggle. Fast mode routes through
     * [AndroidTtsEngine.speak] (system TTS, ~100–300 ms/utterance);
     * Quality mode uses [KokoroTtsEngine] (~1500–2500 ms/sentence with
     * higher voice quality). Restarts the TTS router so the change lands
     * on the next translation without needing to stop/start the pipeline.
     *
     * No-op if [androidTtsEngine] is not ready and the caller tries to
     * flip fast mode on — we log a warning and keep the config off. The
     * user retries after the Android TTS engine finishes initialising.
     */
    /**
     * Kokoro voice selection. Router reads `config.voice` per call, but its
     * config field is captured at construction — same restart-on-flag-flip
     * pattern as [setTtsStreamingEnabled] applies here.
     *
     * No-op if the target voice isn't in the loaded engine's `availableVoices`
     * — we log the mismatch and keep the current voice rather than passing an
     * invalid string that would crash the ONNX session.
     */
    fun setTtsVoice(voice: String) {
        if (ttsConfig.voice == voice) return
        val available = kokoroEngine?.availableVoices
        if (available != null && voice !in available) {
            log("[WARN] TTS voice '$voice' not in engine's ${available.size} available voices — ignoring")
            return
        }
        ttsConfig = ttsConfig.copy(voice = voice)
        _state.update { it.copy(kokoroVoice = voice) }
        log("TTS voice changed → $voice")
        restartTtsRouter("voice=$voice")
    }

    /**
     * Kokoro synthesis speed multiplier — hot-swap; NO router restart. The
     * router reads its `currentSpeed` field on every synthesize call, so the
     * change lands on the NEXT sentence (mid-utterance speed changes are
     * intentionally left to complete at the previous speed to avoid audible
     * discontinuities in the same sentence). Value is clamped to
     * `[TtsConfig.MIN_SPEED, TtsConfig.MAX_SPEED]` in both the config and
     * the router setter — either clamp alone is sufficient; both is
     * defence-in-depth.
     */
    fun setTtsSpeed(speed: Float) {
        val clamped = speed.coerceIn(TtsConfig.MIN_SPEED, TtsConfig.MAX_SPEED)
        // Round to the nearest 0.1 step to match the slider granularity.
        // Prevents drift like 1.1000001 from repeated slider drags.
        val quantised = (Math.round(clamped * 10f) / 10f).coerceIn(TtsConfig.MIN_SPEED, TtsConfig.MAX_SPEED)
        if (ttsConfig.speed == quantised) return
        ttsConfig = ttsConfig.copy(speed = quantised)
        ttsRouter?.setSpeed(quantised)
        _state.update { it.copy(ttsSpeed = quantised) }
        // Verbose enough for the log to be useful in device inspection but
        // not so noisy that dragging the slider spams — the guard above
        // filters duplicate values, and the slider step is 0.1.
        log("TTS speed changed → ${"%.1f".format(quantised)}x")
    }

    fun setTtsFastMode(enabled: Boolean) {
        if (ttsConfig.useFastMode == enabled) return
        if (enabled && androidTtsEngine == null) {
            log("[WARN] Cannot enable Fast TTS: Android TTS engine not ready")
            return
        }
        ttsConfig = ttsConfig.copy(useFastMode = enabled)
        _state.update { it.copy(ttsFastMode = enabled) }
        log("TTS Fast mode toggled → $enabled")
        restartTtsRouter("useFastMode=$enabled")
    }

    private fun restartTtsRouter(reason: String) {
        val k = kokoroEngine
        val oldRouter = ttsRouter
        if (k != null && oldRouter != null) {
            oldRouter.cancel()
            val newRouter = TtsRouter(
                bus, k, ttsConfig,
                player = ttsPlayer,
                androidEngine = androidTtsEngine,
            )
            newRouter.start(viewModelScope)
            ttsRouter = newRouter
            log("TTS router restarted ($reason)")
        }
    }

    // ── Event handling ──────────────────────────────────────────────────────

    private fun handleEvent(event: AudioEvent) {
        when (event) {
            is AudioEvent.AudioData -> {
                val p = pipeline
                val aec = aecProcessor
                _state.update {
                    it.copy(
                        totalSamplesCaptured = it.totalSamplesCaptured + event.samples.size,
                        vadState = p?.vadState ?: it.vadState,
                        vadProbability = p?.lastProbability ?: it.vadProbability,
                        collecting = p?.isCollecting ?: it.collecting,
                        astQueueSize = router?.queueSize ?: 0,
                        ttsPlaying = ttsPlaying.get(),
                        mutedMicFrames = p?.totalMutedFrames ?: it.mutedMicFrames,
                        webrtcAecFarendFrames = aec?.totalFarendFrames ?: 0L,
                        webrtcAecNearendFrames = aec?.totalNearendFrames ?: 0L,
                        echoDatasetSeconds = datasetRecorder?.micSeconds ?: it.echoDatasetSeconds,
                    )
                }
            }
            is AudioEvent.VadTransition -> {
                _state.update {
                    it.copy(vadState = event.state, vadProbability = event.probability)
                }
                log("VAD → ${event.state} (p=${"%.3f".format(event.probability)})")
                // E017: he started talking after a while -> warm the server path while he speaks.
                if (event.state == com.travel2chicago.gemmapipeline.audio.VadState.SPEECH &&
                    astConfig.translationEngine == com.travel2chicago.gemmapipeline.ast.TranslationEngine.SERVER_VOICE
                ) serverVoice?.prewarmIfIdle()
            }
            is AudioEvent.ChunkReady -> {
                val r = router
                _state.update {
                    it.copy(
                        chunksEmitted = it.chunksEmitted + 1,
                        lastChunkDurationMs = event.durationMs,
                        lastChunkPeak = event.peak,
                        lastChunkSamples = event.samples,
                        astQueueSize = r?.queueSize ?: 0,
                    )
                }
                log("Chunk #${_state.value.chunksEmitted}: ${event.durationMs}ms peak=${event.peak}")
            }
            is AudioEvent.TranslationReady -> {
                // Empty final event = utterance-closing marker (eager mode), not a translation.
                if (event.text.isBlank()) return
                val r = router
                val nextIdx = (r?.totalTranslated ?: 0L).toInt()
                val entry = TranslationEntry(
                    index = nextIdx,
                    text = event.text,
                    latencyMs = event.latencyMs,
                    sourceDurationMs = event.sourceDurationMs,
                    sourcePeak = event.sourcePeak,
                    timestampNs = event.timestampNs,
                )
                _state.update {
                    it.copy(
                        translations = (listOf(entry) + it.translations).take(TRANSLATION_HISTORY_CAP),
                        totalTranslated = r?.totalTranslated ?: it.totalTranslated,
                        astAvgLatencyMs = r?.averageLatencyMs ?: it.astAvgLatencyMs,
                        astQueueSize = r?.queueSize ?: 0,
                        totalDiscardedLowEnergy = r?.totalDiscardedLowEnergy ?: it.totalDiscardedLowEnergy,
                        totalDiscardedMeta = r?.totalDiscardedMeta ?: it.totalDiscardedMeta,
                        totalSkippedNonSpanish = r?.totalSkippedNonSpanish ?: it.totalSkippedNonSpanish,
                        totalEchoDropped = r?.totalEchoDropped ?: it.totalEchoDropped,
                        englishMarkerMissing = r?.totalEnglishMarkerMissing ?: it.englishMarkerMissing,
                        firstTokenLatencyMs = r?.firstTokenLatencyMs ?: it.firstTokenLatencyMs,
                    )
                }
                log("Translation #$nextIdx (${event.latencyMs}ms, firstToken=${r?.firstTokenLatencyMs ?: 0}ms): ${event.text.take(80)}")
            }
            is AudioEvent.AstError -> {
                val r = router
                _state.update {
                    it.copy(
                        astErrors = r?.totalErrors ?: (it.astErrors + 1),
                        totalDropped = r?.totalDropped ?: it.totalDropped,
                        totalDiscardedLowEnergy = r?.totalDiscardedLowEnergy ?: it.totalDiscardedLowEnergy,
                        totalDiscardedMeta = r?.totalDiscardedMeta ?: it.totalDiscardedMeta,
                        englishMarkerMissing = r?.totalEnglishMarkerMissing ?: it.englishMarkerMissing,
                    )
                }
                log("[ERROR] AST: ${event.message}")
            }
            is AudioEvent.TtsAudioReady -> {
                // Capa 2: remember what reached the speaker so the AST router
                // can recognise it if the mic re-captures it.
                echoHistory.record(event.sourceText)
                val tr = ttsRouter
                val durationMs = if (event.sampleRate > 0)
                    event.samples.size * 1000 / event.sampleRate else 0
                _state.update {
                    it.copy(
                        totalSynthesized = tr?.totalSynthesized ?: it.totalSynthesized,
                        ttsAvgLatencyMs = tr?.averageLatencyMs ?: it.ttsAvgLatencyMs,
                        ttsQueueSize = tr?.queueSize ?: 0,
                        ttsDropped = tr?.totalDropped ?: it.ttsDropped,
                        lastSpokenText = event.sourceText,
                        lastTtsDurationMs = durationMs,
                        firstAudioLatencyMs = tr?.firstAudioLatencyMs ?: it.firstAudioLatencyMs,
                    )
                }
                log("TTS ready (${event.latencyMs}ms, firstAudio=${tr?.firstAudioLatencyMs ?: 0}ms, ${event.samples.size} samp @${event.sampleRate}Hz): " +
                    event.sourceText.take(60))
                // When Stage B streaming is on, the router already handed
                // the samples to the sink (`beginUtterance` / `play` /
                // `endUtterance` in TtsRouter.processTranslationStreaming),
                // so this event is metrics-only — playing again would
                // duplicate the audio. When streaming is off, the router
                // never touched the player and it's up to us to play.
                if (!ttsConfig.streamingEnabled) {
                    // Fire-and-forget playback. TtsAudioPlayer's internal
                    // Mutex serialises overlapping play() calls, so two
                    // TtsAudioReady events arriving back-to-back are spoken
                    // in order.
                    viewModelScope.launch(Dispatchers.IO) {
                        try {
                            ttsPlayer.play(event.samples)
                            _state.update { it.copy(totalSpoken = it.totalSpoken + 1) }
                        } catch (t: Throwable) {
                            log("[ERROR] TTS playback failed: ${t.javaClass.simpleName}: ${t.message}")
                        }
                    }
                } else {
                    // Router already played. Just tick the spoken counter.
                    _state.update { it.copy(totalSpoken = it.totalSpoken + 1) }
                }
            }
            is AudioEvent.TtsError -> {
                val tr = ttsRouter
                _state.update {
                    it.copy(
                        ttsErrors = tr?.totalErrors ?: (it.ttsErrors + 1),
                        ttsDropped = tr?.totalDropped ?: it.ttsDropped,
                    )
                }
                log("[ERROR] TTS: ${event.message}")
            }
            is AudioEvent.BufferOverflow -> {
                _state.update { it.copy(overflowCount = it.overflowCount + event.droppedSamples) }
                log("OVERFLOW: dropped ${event.droppedSamples} samples")
            }
            is AudioEvent.DeviceConnected -> {
                log("Device connected: ${event.info.productName} (id=${event.info.id}, input=${event.isInput})")
                if (!event.isInput) chunkDump?.event("output_connected", "${event.info.productName} (id=${event.info.id})")
                refreshDevices()
            }
            is AudioEvent.DeviceDisconnected -> {
                log("Device disconnected: ${event.description} (id=${event.deviceId})")
                chunkDump?.event("device_disconnected", "${event.description} (id=${event.deviceId})")
                refreshDevices()
            }
            is AudioEvent.EngineStatus -> {
                // Router filters (low RMS, SKIP, echo, meta) drop chunks without
                // a TranslationReady, so refresh the discard counters here too.
                val r = router
                if (r != null) {
                    _state.update {
                        it.copy(
                            totalDiscardedLowEnergy = r.totalDiscardedLowEnergy,
                            totalDiscardedMeta = r.totalDiscardedMeta,
                            totalSkippedNonSpanish = r.totalSkippedNonSpanish,
                            totalEchoDropped = r.totalEchoDropped,
                        )
                    }
                }
                log(event.message)
            }
        }
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        _state.update {
            it.copy(logs = (it.logs + "[${System.currentTimeMillis() % 100_000}] $msg").takeLast(400))
        }
    }
}
