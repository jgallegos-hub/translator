package com.travel2chicago.gemmapipeline.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.util.Log

private const val TAG = "LeAudioRoute"

/**
 * LE Audio earbuds as the microphone - EXPERIMENT (branch experimento/le-audio-2026-12-01).
 *
 * 2026-12-01 (Pixel Buds Pro 2 on the Xiaomi 15T Pro): plain-mic recording (LE "Live" context) never streams;
 * a call (Conversational) is stable; communication mode + Oboe gave all-zero PCM and Android moved the voice
 * to the earbuds. 2026-12-02 experiments, chosen with a file `le_mode.txt` (1/2/3) in the app's external files
 * dir, all capturing with Java AudioRecord ([LeAudioRecorder]):
 *   1 = MODE_IN_COMMUNICATION + setCommunicationDevice(BLE) + VOICE_COMMUNICATION
 *   2 = MODE_NORMAL           + setCommunicationDevice(BLE) + VOICE_COMMUNICATION
 *   3 = MODE_NORMAL, no communication device             + MIC + setPreferredDevice (the official guide)
 *   4 = MODE_NORMAL           + setCommunicationDevice(BLE) + VOICE_RECOGNITION (2026-12-04: the earbuds already
 *       suppress noise; this asks Android not to add its own call-style noise suppression on top)
 * Any other input (the USB headset) leaves the audio mode untouched.
 */
class LeAudioRoute(context: Context) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Volatile var active: Boolean = false
        private set

    /** Audio source the recorder must use for the mode last entered. */
    @Volatile var source: Int = MediaRecorder.AudioSource.VOICE_COMMUNICATION
        private set

    /** Enters [mode] for an LE Audio input; returns a one-line description for the session log, or null when
     *  [input] is not an LE Audio headset (nothing changed). */
    fun enterIfLeAudio(input: AudioDeviceInfo?, mode: Int): String? {
        if (input == null || input.type != AudioDeviceInfo.TYPE_BLE_HEADSET) return null
        val prevMode = audioManager.mode
        if (mode == 1) audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        val commSet = if (mode != 3 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // The communication device is chosen among outputs; the earbuds expose a BLE_HEADSET output too.
            val out = audioManager.availableCommunicationDevices
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET && it.address == input.address }
                ?: audioManager.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            out != null && audioManager.setCommunicationDevice(out)
        } else {
            false
        }
        source = when (mode) {
            3 -> MediaRecorder.AudioSource.MIC
            4 -> MediaRecorder.AudioSource.VOICE_RECOGNITION
            else -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
        }
        active = true
        val msg = "exp_mode=$mode audioMode ${modeName(prevMode)}->${modeName(audioManager.mode)} commDevice=$commSet " +
            "source=${sourceName(source)}"
        Log.i(TAG, "enter: $msg")
        return msg
    }

    /** Leaves whatever [enterIfLeAudio] changed. Safe to call repeatedly. */
    fun exit() {
        if (!active) return
        active = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching { audioManager.clearCommunicationDevice() }
        audioManager.mode = AudioManager.MODE_NORMAL
        Log.i(TAG, "exit: mode -> ${modeName(audioManager.mode)}")
    }

    private fun sourceName(src: Int) = when (src) {
        MediaRecorder.AudioSource.MIC -> "MIC"
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        else -> "SOURCE_$src"
    }

    private fun modeName(m: Int) = when (m) {
        AudioManager.MODE_NORMAL -> "NORMAL"
        AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
        AudioManager.MODE_IN_CALL -> "IN_CALL"
        AudioManager.MODE_RINGTONE -> "RINGTONE"
        else -> "MODE_$m"
    }
}
