package com.travel2chicago.gemmapipeline.ast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Partials below are the real sequences AssemblyAI sent for field phrases (bench 2026-12-10). */
class LiveSegmenterTest {

    private fun feed(seg: LiveSegmenter, turn: Int, partials: List<String>): List<String> =
        partials.mapNotNull { p -> seg.onPartial(turn, p)?.also { seg.commit(it) }?.piece }

    @Test
    fun `comma and sentence end are sent once stable and followed by more words`() {
        val seg = LiveSegmenter()
        val sent = feed(seg, 1, listOf(
            "Y no.",
            "Y normalmente",
            "Y normalmente va a estar en mí.",
            "Y normalmente va a estar en mi hombro, alejado de",
            "Y normalmente va a estar en mi hombro, alejado del micrófono.",
            "Y normalmente va a estar en mi hombro, alejado del micrófono.",
            "Y normalmente va a estar en mi hombro, alejado del micrófono. Entonces eso puede",
            "Y normalmente va a estar en mi hombro, alejado del micrófono. Entonces eso puede ayudar también a eliminar",
        ))
        // The comma after 8 words is stable first; the sentence end once more words follow it.
        assertEquals(listOf("Y normalmente va a estar en mi hombro,", "alejado del micrófono."), sent)
        val (rest, mismatch) = LiveSegmenter.remainder(
            "Y normalmente va a estar en mi hombro, alejado del micrófono. Entonces eso puede ayudar también a eliminar el feedback.",
            seg.committedFor(1),
        )
        assertEquals("Entonces eso puede ayudar también a eliminar el feedback.", rest)
        assertFalse(mismatch)
    }

    @Test
    fun `provisional period at the end of a partial is never sent`() {
        val seg = LiveSegmenter()
        val sent = feed(seg, 2, listOf(
            "Oye, no me",
            "Hoy en la mañana fui a otra tienda.",
            "Hoy en la mañana fui a otra tienda.",
        ))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `comma after six words is a cut, corrected words are not`() {
        val seg = LiveSegmenter()
        val sent = feed(seg, 4, listOf(
            "Es decir, no voy",
            "Es decir, no voy a hacer siempre",
            "Es decir, no voy a usar siempre el traductor.",
            "Es decir, no voy a usar siempre el traductor, pero para cosas",
            "Es decir, no voy a usar siempre el traductor, pero para cosas complicadas sí lo voy",
        ))
        assertEquals(listOf("Es decir, no voy a usar siempre el traductor,"), sent)
    }

    @Test
    fun `a new turn starts from scratch`() {
        val seg = LiveSegmenter()
        feed(seg, 1, listOf("Uno dos tres cuatro cinco seis, siete ocho", "Uno dos tres cuatro cinco seis, siete ocho nueve"))
        assertEquals("Uno dos tres cuatro cinco seis,", seg.committedFor(1))
        assertEquals("", seg.committedFor(2))
        assertNull(seg.onPartial(2, "Otra cosa, distinta"))
        // turn 1's final may be processed after turn 2 started: what was sent must not be forgotten
        assertEquals("Uno dos tres cuatro cinco seis,", seg.committedFor(1))
    }

    @Test
    fun `an uncommitted candidate is offered again and a stale one is refused`() {
        val seg = LiveSegmenter()
        seg.onPartial(1, "Uno dos tres cuatro cinco seis, siete ocho")
        val c = seg.onPartial(1, "Uno dos tres cuatro cinco seis, siete ocho nueve")!!
        // speaker check still running: the next partial offers the same piece again
        assertEquals(c.prefix, seg.onPartial(1, "Uno dos tres cuatro cinco seis, siete ocho nueve diez")!!.prefix)
        seg.onPartial(2, "Otra cosa")
        assertFalse(seg.commit(c))
        assertEquals("", seg.committedFor(1))
    }

    @Test
    fun `a sent comma that the next partial drops does not block the rest of the turn`() {
        // Live round 4 (2026-12-11): after the first piece, AssemblyAI rewrote "tal, amigos" as "tal amigos".
        val seg = LiveSegmenter()
        val sent = feed(seg, 8, listOf(
            "Y bueno, ¿qué tal, amigos? ¿Qué tenemos",
            "Y bueno, ¿qué tal amigos? ¿Qué tenemos el día de hoy?",
            "Y bueno, ¿qué tal amigos? ¿Qué tenemos el día de hoy? ¿Algún mantenimiento",
        ))
        assertEquals(listOf("Y bueno, ¿qué tal, amigos?", "¿Qué tenemos el día de hoy?"), sent)
        val (rest, mismatch) = LiveSegmenter.remainder(
            "Y bueno, ¿qué tal amigos? ¿Qué tenemos el día de hoy? ¿Algún mantenimiento interesante?",
            seg.committedFor(8),
        )
        assertEquals("¿Algún mantenimiento interesante?", rest)
        assertFalse(mismatch)
    }

    @Test
    fun `a rewritten start of the turn is not taken as an extension`() {
        val seg = LiveSegmenter()
        feed(seg, 9, listOf("Oye, no me digas eso, porque"))
        assertEquals("", seg.committedFor(9)) // "Oye," is under 4 words: nothing sent
        val sent = feed(seg, 9, listOf(
            "Uno dos tres cuatro, cinco seis",
            "Hoy en la mañana fui, a otra tienda. Y",
        ))
        assertEquals(listOf("Uno dos tres cuatro,"), sent)
    }

    @Test
    fun `a long phrase with no comma is cut by length, never after a function word`() {
        val seg = LiveSegmenter()
        val sent = feed(seg, 10, listOf(
            "Voy a decir una frase que involucra",
            "Voy a decir una frase que involucra los equipos para ver",
            "Voy a decir una frase que involucra los equipos para ver si por lo menos acepta",
            "Voy a decir una frase que involucra los equipos para ver si por lo menos acepta bien o reconoce bien el modo",
        ))
        // 11 words, the last 2 may still change: 9 usable, cut after "equipos". Later 11 more usable words: the cut
        // skips "bien" (function word) and ends on "reconoce".
        assertEquals("Voy a decir una frase que involucra los equipos", sent[0])
        assertEquals("para ver si por lo menos acepta bien o reconoce", sent[1])
        assertEquals(2, sent.size)
    }

    @Test
    fun `the length cut can be switched off`() {
        val seg = LiveSegmenter(maxRunWords = 0)
        assertTrue(feed(seg, 11, listOf("Voy a decir una frase que involucra los equipos para ver si")).isEmpty())
    }

    @Test
    fun `remainder drops the sent words even if one changed`() {
        val (rest, mismatch) = LiveSegmenter.remainder("Hoy fui a la tienda, compré pan y leche.", "Hoy fue a la tienda,")
        assertEquals("compré pan y leche.", rest)
        assertTrue(mismatch)
    }
    @Test
    fun `remainder keeps words the partials had missed before the sent piece and does not repeat it`() {
        // Live round 6: the piece went out without the first 4 words, which the final recovered.
        val (rest, mismatch) = LiveSegmenter.remainder(
            "sí acumule las frases aunque yo continúe hablando, porque ahorita veo que yo sigo hablando.",
            "Aunque yo continúo hablando,",
        )
        assertEquals("sí acumule las frases … porque ahorita veo que yo sigo hablando.", rest)
        assertTrue(mismatch)
    }

    @Test
    fun `remainder ignores words rewritten inside the sent text`() {
        val sent = "Sin embargo, sin diferencia al empezar la traducción. Ahorita estoy hablando de corrido, la verdad,"
        val (rest, _) = LiveSegmenter.remainder(
            "Sin embargo, sin interferencia al empezar la traducción. Ahorita estoy hablando de corrido, " +
                "la verdad casi no estoy haciendo pausas. Son realmente muy largas.", sent,
        )
        assertEquals("casi no estoy haciendo pausas. Son realmente muy largas.", rest)
        val (rest2, _) = LiveSegmenter.remainder(
            "Entonces mi reflexión es como que está bien que empiece a traducir conforme lo diseñaste esta vez " +
                "con sus permisos, pero que tampoco",
            "Entonces mi percepción es como que está bien que empiece a traducir conforme lo diseñaste esta vez " +
                "con tus permisos,",
        )
        assertEquals("pero que tampoco", rest2)
    }

    @Test
    fun `a length cut is not made right before de`() {
        val sent = feed(LiveSegmenter(), 12, listOf(
            "Espero que se encuentren muy bien el día de hoy porque",
        ))
        // "el día | de hoy" is skipped, and "el", "bien", "muy" are function words: the cut lands after "encuentren".
        assertEquals(listOf("Espero que se encuentren"), sent)
    }
}
