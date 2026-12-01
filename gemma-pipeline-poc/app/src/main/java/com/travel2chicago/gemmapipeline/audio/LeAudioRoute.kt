package com.travel2chicago.gemmapipeline.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log

private const val TAG = "LeAudioRoute"

/**
 * LE Audio earbuds as the microphone (2026-12-01, Pixel Buds Pro 2 on the Xiaomi 15T Pro).
 *
 * Device tests: recording from the earbuds as a plain mic (LE Audio "Live" context) never streams on this
 * phone - the earbuds stop answering every ~7.5 s. In a call (Conversational context, mono 32 kHz) the
 * stream is stable. So when the selected input is an LE Audio headset, the app enters communication mode
 * (like a VoIP app, not a phone call) and names the earbuds as the communication device; the translated
 * voice is still sent to the speaker through [com.travel2chicago.gemmapipeline.tts.TtsAudioPlayer]'s
 * preferred output. Any other input (the USB headset) leaves the audio mode untouched, exactly as before.
 */
class LeAudioRoute(context: Context) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Volatile var active: Boolean = false
        private set

    /** Enters communication mode for an LE Audio input; returns a one-line description for the session log,
     *  or null when [input] is not an LE Audio headset (nothing changed). */
    fun enterIfLeAudio(input: AudioDeviceInfo?): String? {
        if (input == null || input.type != AudioDeviceInfo.TYPE_BLE_HEADSET) return null
        val prevMode = audioManager.mode
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        val commSet = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // The communication device is chosen among outputs; the earbuds expose a BLE_HEADSET output too.
            val out = audioManager.availableCommunicationDevices
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET && it.address == input.address }
                ?: audioManager.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            out != null && audioManager.setCommunicationDevice(out)
        } else {
            false
        }
        active = true
        val msg = "mode ${modeName(prevMode)}->${modeName(audioManager.mode)} commDevice=$commSet " +
            "(${describe(input)})"
        Log.i(TAG, "enter: $msg")
        return msg
    }

    /** Leaves communication mode if [enterIfLeAudio] entered it. Safe to call repeatedly. */
    fun exit() {
        if (!active) return
        active = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching { audioManager.clearCommunicationDevice() }
        audioManager.mode = AudioManager.MODE_NORMAL
        Log.i(TAG, "exit: mode -> ${modeName(audioManager.mode)}")
    }

    private fun modeName(m: Int) = when (m) {
        AudioManager.MODE_NORMAL -> "NORMAL"
        AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
        AudioManager.MODE_IN_CALL -> "IN_CALL"
        AudioManager.MODE_RINGTONE -> "RINGTONE"
        else -> "MODE_$m"
    }
}
