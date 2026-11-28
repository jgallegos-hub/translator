package com.travel2chicago.gemmapipeline.gate

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Carried in the coroutine context of a translation when the speaker gate confirmed the chunk is
 * Abraham's voice, so [com.travel2chicago.gemmapipeline.mt.ServerVoiceTranslator] can ask the relay for
 * the speaker-verified prompt (no "stay silent when it sounds odd" rules) without changing TextTranslator.
 */
class SpeakerVerified : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SpeakerVerified>
}

/**
 * Carried in the coroutine context of a translation so the relay translator can report which emotion
 * tags the voice acted (ElevenLabs v4 audio tags, 2026-11-28) back to the session record.
 */
class EmotionSink : AbstractCoroutineContextElement(Key) {
    @Volatile var emotion: String = ""
    companion object Key : CoroutineContext.Key<EmotionSink>
}
