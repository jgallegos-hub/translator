package com.travel2chicago.gemmapipeline.audio

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.util.Log
import kotlin.math.abs

private const val TAG = "LeAudioRecorder"

/**
 * Experiment 2026-12-02: capture from LE Audio earbuds with a plain Java [AudioRecord] instead of Oboe/AAudio
 * (the AAudio stream delivered all-zero PCM at ~1/16 rate in communication mode, a known MMAP failure pattern).
 * Feeds the same [AudioEventBus] as [AudioCaptureManager], 16 kHz mono int16, and reports per-5 s stats
 * (samples received, peak) through [onStats] so a session shows whether real audio arrived.
 */
class LeAudioRecorder(
    private val bus: AudioEventBus,
    private val sampleRate: Int = 16_000,
) {
    @Volatile private var record: AudioRecord? = null
    @Volatile private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile var onStats: ((String) -> Unit)? = null

    val isRunning: Boolean get() = running

    /** @return a description of how the stream actually opened, or null on failure. */
    @SuppressLint("MissingPermission")
    fun start(source: Int, device: AudioDeviceInfo?): String? {
        if (running) return "already running"
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = try {
            AudioRecord(source, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                (minBuf * 4).coerceAtLeast(sampleRate))
        } catch (t: Throwable) {
            Log.e(TAG, "AudioRecord ctor failed", t); return null
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord not initialized (state=${r.state})"); r.release(); return null
        }
        val pref = device?.let { r.setPreferredDevice(it) }
        r.startRecording()
        record = r
        running = true
        thread = Thread({ loop(r) }, "LeAudioRecorder").apply { start() }
        val desc = "source=$source pref=$pref routed=${r.routedDevice?.let { describe(it) }} sr=${r.sampleRate} " +
            "recState=${r.recordingState} fx=[${preProcessings(r)}]"
        Log.i(TAG, "start: $desc")
        return desc
    }

    /** Android's own pre-processing on this recording: NS/AEC/AGC, "on" when the platform already enabled it. */
    private fun preProcessings(r: AudioRecord): String {
        val id = r.audioSessionId
        fun probe(name: String, avail: Boolean, make: () -> android.media.audiofx.AudioEffect?): String {
            if (!avail) return "$name=n/a"
            val fx = runCatching { make() }.getOrNull() ?: return "$name=?"
            val on = runCatching { fx.enabled }.getOrDefault(false)
            fx.release()
            return "$name=${if (on) "on" else "off"}"
        }
        return listOf(
            probe("NS", android.media.audiofx.NoiseSuppressor.isAvailable()) { android.media.audiofx.NoiseSuppressor.create(id) },
            probe("AEC", android.media.audiofx.AcousticEchoCanceler.isAvailable()) { android.media.audiofx.AcousticEchoCanceler.create(id) },
            probe("AGC", android.media.audiofx.AutomaticGainControl.isAvailable()) { android.media.audiofx.AutomaticGainControl.create(id) },
        ).joinToString(" ")
    }

    private fun loop(r: AudioRecord) {
        val buf = ShortArray(sampleRate / 50) // 20 ms
        var winSamples = 0L
        var winPeak = 0
        var winStart = System.nanoTime()
        while (running) {
            val n = r.read(buf, 0, buf.size)
            if (n < 0) {
                Log.w(TAG, "read error $n"); Thread.sleep(20); continue
            }
            if (n == 0) continue
            for (i in 0 until n) { val v = abs(buf[i].toInt()); if (v > winPeak) winPeak = v }
            winSamples += n
            bus.emit(AudioEvent.AudioData(samples = buf.copyOf(n), frameCount = n, timestampNs = System.nanoTime()))
            val now = System.nanoTime()
            if (now - winStart >= 5_000_000_000L) {
                val secs = (now - winStart) / 1e9
                val msg = "samples=$winSamples (${"%.1f".format(winSamples / secs / 1000)} kHz real) peak=$winPeak " +
                    "routed=${r.routedDevice?.type}"
                Log.i(TAG, "stats: $msg")
                onStats?.invoke(msg)
                winSamples = 0; winPeak = 0; winStart = now
            }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        runCatching { thread?.join(500) }
        thread = null
        record?.let { runCatching { it.stop() }; it.release() }
        record = null
        Log.i(TAG, "stopped")
    }
}
