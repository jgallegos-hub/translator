package com.travel2chicago.gemmapipeline.ast

import android.util.Log
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import com.travel2chicago.gemmapipeline.asr.AsrLine
import com.travel2chicago.gemmapipeline.asr.MoonshineAsr
import com.travel2chicago.gemmapipeline.mt.TextTranslator
import kotlinx.coroutines.async
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val TAG = "CascadeAstEngine"

/**
 * ASR -> MT cascade behind the [GemmaAstEngine] interface, so [AstChunkRouter]
 * (queue, RMS gate, sentence streaming, meta/echo filters) and the TTS path
 * stay unchanged. The router's Gemma prompt is ignored.
 *
 * Per chunk: Moonshine transcribes the PCM, lines under [lineRmsThreshold]
 * (echo residue) are dropped, and the remaining Spanish text goes to
 * [translator]. An empty transcript yields an empty reply, which the router
 * treats as "nothing to say" - silence is never sent to the translator.
 */
class CascadeAstEngine(
    private val asr: MoonshineAsr,
    private val translator: TextTranslator,
    private val lineRmsThreshold: Double,
    /** Auto mode: transcripts with >= [longPhraseWords] words go here instead
     *  (Gemma text: better meaning on long conversational speech, and its
     *  punctuation lets Kokoro start on the first sentence). */
    private val longTranslator: TextTranslator? = null,
    private val longPhraseWords: Int = 10,
    /** Stricter residue gate while our own TTS is playing (validation round
     *  2026-10-14: residue lines reached RMS 1850-2200 during playback). */
    private val strictLineRmsThreshold: Double = lineRmsThreshold,
    /** Was our own TTS audible during the last `chunkMs` (the chunk being transcribed)? */
    private val isTtsActive: (chunkMs: Long) -> Boolean = { false },
    /** Gate over our own TTS while AEC3 is still learning the speaker (see [isEchoConverging]). */
    private val convergingLineRmsThreshold: Double = strictLineRmsThreshold,
    /** Device r25: echo lines reached RMS 4020 and 3195 in the first seconds of speech, then
     *  stayed <= 2453 once the canceller had heard ~6 s of it. */
    private val isEchoConverging: () -> Boolean = { false },
    /** Diagnostics: saves each chunk with its outcome (see [ChunkDump]). */
    /** Read per chunk, so turning the dump on or off needs no router restart. */
    private val chunkDump: () -> ChunkDump? = { null },
    /** Speaker gate in shadow mode: scored in parallel with ASR, logged, never blocks (2026-11-10). */
    private val speakerShadow: () -> com.travel2chicago.gemmapipeline.gate.SpeakerShadow? = { null },
    /** Cloud realtime ASR (2026-12-08): its final turn for the chunk replaces Moonshine; none -> Moonshine. */
    private val cloudAsr: () -> com.travel2chicago.gemmapipeline.asr.CloudStreamingAsr? = { null },
    /** Live text (2026-12-10, step 2b): the server voice, used directly for pieces sent while Abraham is still
     *  speaking (rule B, [LiveSegmenter]); null = off. A failed piece is simply left for the final turn. */
    private val liveTranslator: TextTranslator? = null,
    /** See [LiveSegmenter.maxRunWords]. */
    liveRunWords: Int = 8,
) : GemmaAstEngine {

    private val liveScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    /** One request at a time to the voice: live pieces and final turns must be spoken in order, never mixed. */
    private val speakLock = kotlinx.coroutines.sync.Mutex()
    private val segmenter = LiveSegmenter(liveRunWords)
    @Volatile private var liveJob: kotlinx.coroutines.Job? = null
    private val liveAsr = if (liveTranslator != null) cloudAsr() else null

    private val partialListener: (Int, String, () -> ShortArray) -> Unit = ::onPartial

    init {
        liveAsr?.onPartial = partialListener
        if (liveAsr != null) Log.i(TAG, "LIVE text on (rule B, long-run=$liveRunWords words, voice=${liveTranslator?.name})")
    }

    private fun onPartial(turnOrder: Int, text: String, audio: () -> ShortArray) {
        val live = liveTranslator ?: return
        val cand = synchronized(segmenter) { segmenter.onPartial(turnOrder, text) }
        // Timing only (partials are not speaker-checked yet: no words in the log). Marks: word index + punct.
        val ws = text.split(Regex("\\s+"))
        val marks = ws.withIndex().filter { it.value.lastOrNull() in setOf(',', '.', '?', '!') }
            .joinToString(" ") { "${it.index + 1}${it.value.last()}" }
        Log.i(TAG, "LIVE partial turn=$turnOrder words=${ws.size} marks=[$marks] cand=${cand?.let { LiveSegmenter.norm(it.piece).split(' ').size } ?: 0}")
        if (cand == null) return
        if (liveJob?.isActive == true) return // a piece is being checked/sent; the next partial offers it again
        liveJob = liveScope.launch {
            val t0 = System.nanoTime()
            val samples = audio()
            val durMs = samples.size * 1000L / 16_000
            val shadow = speakerShadow()
            val v = if (durMs >= 1_500) shadow?.observe(samples, isTtsActive(durMs)) else null
            if (shadow == null || !shadow.enforce || v == null || v.wouldBlock) {
                Log.i(TAG, "LIVE hold turn=$turnOrder sim=${v?.similarity?.let { "%.2f".format(it) }} durMs=$durMs (voice not verified) — left for the final")
                return@launch
            }
            if (!synchronized(segmenter) { segmenter.commit(cand) }) return@launch
            Log.i(TAG, "LIVE send turn=$turnOrder sim=${"%.2f".format(v.similarity)} checkMs=${(System.nanoTime() - t0) / 1_000_000} es='${cand.piece}'")
            speakLock.withLock {
                val (en, first) = runCatching {
                    kotlinx.coroutines.withContext(com.travel2chicago.gemmapipeline.gate.SpeakerVerified()) { live.translate(cand.piece) {} }
                }.getOrElse { Log.w(TAG, "LIVE piece failed (${it.message}) — already marked sent"); "" to -1L }
                Log.i(TAG, "LIVE spoken turn=$turnOrder firstAudioMs=$first totalMs=${(System.nanoTime() - t0) / 1_000_000} en='$en'")
            }
        }
    }

    override val isLoaded: Boolean = true
    override val backendUsed: String =
        "Moonshine+${translator.name}" + (longTranslator?.let { "/${it.name} (≥$longPhraseWords words)" } ?: "")
    override val loadTimeMs: Long = 0

    override fun translate(wavBytes: ByteArray, prompt: String, audioAfterText: Boolean): AstResult =
        kotlinx.coroutines.runBlocking { translateStreaming(wavBytes, prompt, audioAfterText) {} }

    override suspend fun translateStreaming(
        wavBytes: ByteArray,
        prompt: String,
        audioAfterText: Boolean,
        onToken: suspend (token: String) -> Unit,
    ): AstResult = kotlinx.coroutines.coroutineScope {
        val t0 = System.nanoTime()
        val samples = pcmFromWav(wavBytes)
        val ttsActive = isTtsActive(samples.size * 1000L / 16_000)
        val shadow = speakerShadow()
        val speaker = shadow?.let { sh ->
            async(kotlinx.coroutines.Dispatchers.Default) { sh.observe(samples, ttsActive) }
        }
        val cloud = cloudAsr()
        val ct = cloud?.await(samples)
        val asrSource: String
        val lines = if (ct != null) {
            asrSource = "cloud(wait=${ct.waitMs})"
            if (ct.text.isEmpty()) emptyList()
            else listOf(AsrLine(ct.text, 0f, samples.size / 16_000f, spanRms(samples, ct.words)))
        } else {
            asrSource = if (cloud != null) "moonshine-fallback" else "moonshine"
            asr.transcribe(samples)
        }
        val asrMs = (System.nanoTime() - t0) / 1_000_000
        val verdict = speaker?.await()
        val enforce = shadow?.enforce == true
        val blockTag = if (enforce) " BLOCKED" else " WOULD_BLOCK"
        val spk = verdict?.let { "sim=${"%.2f".format(it.similarity)}${if (it.wouldBlock) blockTag else ""} spkMs=${it.ms}" } ?: ""
        if (verdict != null) {
            // Privacy: a chunk the gate rejects is someone else (or echo): never write its words to the log.
            val asrText = if (verdict.wouldBlock) "(oculto)" else lines.joinToString(" | ") { it.text }
            Log.i("SpeakerGate", "GATE $spk durMs=${samples.size * 1000L / 16_000} ttsActive=$ttsActive asr='$asrText'")
        }
        // Enforced gate (2026-11-10): not Abraham's voice -> nothing reaches the translator. Fails open:
        // no profile / no model / an error gives no verdict, and the chunk goes on as before.
        if (enforce && verdict != null && verdict.wouldBlock) {
            chunkDump()?.record(wavBytes, samples.size * 1000L / 16_000, ttsActive, lineRmsThreshold,
                emptyList(), "", "", "speaker_blocked", verdict.similarity, ChunkDump.Timing(asrMs))
            return@coroutineScope AstResult("", asrMs, backendUsed)
        }
        val verified = enforce && verdict != null
        val verifiedVoice = verified && cloud != null
        val gate = when {
            // 2026-12-11 live round 1: the line gate was tuned for Moonshine, which turned Eric's echo into text.
            // AssemblyAI (voice focus near-field) returned 0 words for every echo-only chunk, while the gate
            // dropped 3 real quiet phrases (rms 1290-1461). Cloud text + verified voice: keep it (the router's
            // chunk gate of 800 still applies). The Moonshine fallback keeps the gates below.
            verified && ct != null -> 0.0
            !ttsActive -> lineRmsThreshold
            // 2026-12-08 round asr2: with the earbuds mic and the voice on the phone speaker, the strict gates
            // (tuned for Moonshine + JBL echo) dropped two real phrases (rms 2981 / 2658 < 3000) that the
            // speaker gate had already verified as Abraham. Echo is Eric's voice, which that gate rejects.
            verifiedVoice -> lineRmsThreshold
            isEchoConverging() -> convergingLineRmsThreshold
            else -> strictLineRmsThreshold
        }
        val kept = lines.filter { it.rms >= gate }
        for (l in lines - kept.toSet()) {
            Log.i(TAG, "CASCADE drop echo-residue line rms=${"%.0f".format(l.rms)} gate=${"%.0f".format(gate)} ttsActive=$ttsActive text='${l.text}'")
        }
        var spanish = collapseDuplicatedSentence(
            kept.joinToString(" ") { it.text }.trim(),
            samples.size * 1000L / 16_000,
        )
        val chunkMs = samples.size * 1000L / 16_000
        val lineInfo = lines.map { "${"%.0f".format(it.rms)}:${it.text}" }
        if (spanish.isEmpty()) {
            Log.i(TAG, "CASCADE asr=$asrSource asrMs=$asrMs empty transcript (lines=${lines.size}) — nothing to translate $spk")
            chunkDump()?.record(wavBytes, chunkMs, ttsActive, gate, lineInfo, "", "",
                if (lines.isEmpty()) "no_speech" else "below_gate", verdict?.similarity, ChunkDump.Timing(asrMs))
            return@coroutineScope AstResult("", asrMs, backendUsed)
        }
        if (liveAsr != null && ct != null) {
            liveJob?.join() // a piece of this turn may still be checking: it must count as sent (or not) first
            val sent = synchronized(segmenter) { segmenter.committedFor(ct.turnOrder) }
            if (sent.isNotEmpty()) {
                val (rest, mismatch) = LiveSegmenter.remainder(spanish, sent)
                Log.i(TAG, "LIVE final turn=${ct.turnOrder} sentWords=${sent.split(WHITESPACE).size} mismatch=$mismatch rest='$rest'")
                if (rest.isBlank()) {
                    chunkDump()?.record(wavBytes, chunkMs, ttsActive, gate, lineInfo, spanish, "", "live_only",
                        verdict?.similarity, ChunkDump.Timing(asrMs))
                    return@coroutineScope AstResult("", asrMs, backendUsed)
                }
                spanish = rest
            }
        }
        val words = spanish.split(WHITESPACE).size
        val mt = if (longTranslator != null && words >= longPhraseWords) longTranslator else translator
        // Kokoro needs a closing terminator: unpunctuated ASR text produced a
        // trailing "ahhh" on device (validation 2026-10-14), and the router
        // only splits sentences at . ! ? — so make sure the reply ends with one.
        var english: String
        val mtFirstMs: Long
        val emotionSink = com.travel2chicago.gemmapipeline.gate.EmotionSink()
        if (mt is com.travel2chicago.gemmapipeline.mt.MlKitTranslator) {
            val (raw, first) = mt.translate(finishSentence(spanish)) {}
            english = finishSentence(raw)
            mtFirstMs = first
            if (english.isNotEmpty()) onToken(english)
        } else {
            val (raw, first) = speakLock.withLock { kotlinx.coroutines.withContext(emotionSink) {
                if (verified) {
                    kotlinx.coroutines.withContext(com.travel2chicago.gemmapipeline.gate.SpeakerVerified()) { mt.translate(spanish, onToken) }
                } else {
                    mt.translate(spanish, onToken)
                }
            } }
            english = raw
            mtFirstMs = first
            if (english.isNotEmpty() && english.last() !in TERMINATORS) { onToken("."); english += "." }
        }
        val totalMs = (System.nanoTime() - t0) / 1_000_000
        val mtUsed = (mt as? com.travel2chicago.gemmapipeline.mt.FallbackTranslator)?.lastUsed ?: mt.name
        Log.i(
            TAG,
            "CASCADE asr=$asrSource mt=$mtUsed words=$words asrMs=$asrMs mtFirstMs=$mtFirstMs totalMs=$totalMs " +
                "lineRms=${kept.joinToString(",") { "%.0f".format(it.rms) }} $spk verified=$verified es='$spanish' en='$english'",
        )
        chunkDump()?.record(wavBytes, chunkMs, ttsActive, gate, lineInfo, spanish, english,
            if (english.isBlank()) "silenced" else "spoken", verdict?.similarity,
            ChunkDump.Timing(asrMs, mtFirstMs, totalMs, mtUsed, verified, emotionSink.emotion))
        AstResult(english, totalMs, backendUsed)
    }

    companion object {
        private val TERMINATORS = setOf('.', '!', '?')
        private val WHITESPACE = Regex("""\s+""")
        private val SENTENCE = Regex("""[^.!?]+[.!?]*""")
        private const val DUPLICATE_MAX_CHUNK_MS = 2_500L
        private const val DUPLICATE_MIN_WORDS = 3

        /**
         * Moonshine sometimes doubles a short chunk ("Hola, buenos días. Hola, buenos días." in a
         * 1.8 s chunk, device 2026-11-05), so it was translated and spoken twice. Two identical
         * sentences of 3+ words in under 2.5 s become one; anything else is left untouched.
         */
        fun collapseDuplicatedSentence(text: String, chunkMs: Long): String {
            if (chunkMs >= DUPLICATE_MAX_CHUNK_MS) return text
            val parts = SENTENCE.findAll(text).map { it.value.trim() }.filter { it.isNotEmpty() }.toList()
            if (parts.size != 2) return text
            val key = { s: String -> s.lowercase().filter { it.isLetterOrDigit() || it.isWhitespace() }.trim() }
            val same = key(parts[0]) == key(parts[1])
            return if (same && parts[0].split(WHITESPACE).size >= DUPLICATE_MIN_WORDS) parts[0] else text
        }

        /** Capitalise and make sure [text] ends with . ! or ? (quotes allowed after it). */
        fun finishSentence(text: String): String {
            val t = text.trim()
            if (t.isEmpty()) return t
            val cap = t.replaceFirstChar { it.uppercaseChar() }
            val core = cap.trimEnd('"', '\'', '»', ')')
            return if (core.isNotEmpty() && core.last() in TERMINATORS) cap else "$cap."
        }
    }

    /** RMS over the spoken span (first word start .. last word end), like Moonshine's per-line RMS that the
     *  echo-residue gate was tuned on; the whole chunk if the word times don't fit it. */
    private fun spanRms(samples: ShortArray, words: List<Pair<Long, Long>>): Double {
        var a = 0; var b = samples.size
        if (words.isNotEmpty()) {
            val s0 = (words.first().first * 16).toInt()
            val s1 = (words.last().second * 16).toInt()
            if (s0 >= 0 && s1 > s0 && s1 <= samples.size + 8_000) { a = s0; b = minOf(s1, samples.size) }
        }
        if (b <= a) return 0.0
        var sum = 0.0
        for (i in a until b) { val v = samples[i].toDouble(); sum += v * v }
        return kotlin.math.sqrt(sum / (b - a))
    }

    /** ASR and translator are owned by the ViewModel (reused across router restarts). */
    override fun close() {
        // A newer engine (router restart) may already have registered its own listener: only remove ours.
        liveAsr?.let { if (it.onPartial === partialListener) it.onPartial = null }
        liveScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    private fun pcmFromWav(wav: ByteArray): ShortArray {
        // WavBuilder writes a canonical 44-byte header; find "data" to be safe.
        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        while (pos + 8 <= wav.size) {
            val id = String(wav, pos, 4, Charsets.US_ASCII)
            val size = bb.getInt(pos + 4)
            if (id == "data") {
                val n = minOf(size, wav.size - pos - 8) / 2
                return ShortArray(n) { bb.getShort(pos + 8 + it * 2) }
            }
            pos += 8 + size
        }
        error("no data chunk in WAV")
    }
}
