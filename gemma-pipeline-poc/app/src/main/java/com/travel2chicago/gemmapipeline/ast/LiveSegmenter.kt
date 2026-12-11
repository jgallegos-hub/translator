package com.travel2chicago.gemmapipeline.ast

/**
 * Rule B for translating while Abraham speaks (2026-12-10, bench `tools/asr_turns_bench.ts`, 14 field phrases:
 * 33 % of the words sent ~3.9 s before the end of the turn, 0 wrong pieces).
 *
 * AssemblyAI sends a partial transcript of the open turn about once a second, punctuated, but rewritten each time
 * (early words get corrected, and a period at the very end is often provisional). A piece is safe to send when:
 *  - it ends at a sentence end (. ? !), or at a comma after [MIN_COMMA_HEAD_WORDS]+ words of the turn;
 *  - at least [MIN_TAIL_WORDS] words already follow it (so the punctuation is not the provisional end);
 *  - it extends what was already sent by at least [MIN_PIECE_WORDS] words.
 *
 * 2026-12-11 (live round 2: the piece reached Eric 1.7-3 s after it was said): no longer waits for the piece to
 * repeat in a second partial, and commas count from 4 words. Bench partials (15 turns): 47 % of the words early
 * (was 37 %), first piece ~2.0 s before the end (was 1.6 s), still 0 wrong pieces.
 *
 * Not thread-safe: the engine synchronizes on it.
 */
class LiveSegmenter(
    /**
     * Long phrases (2026-12-11, live round 5: Eric started 3.6-7.6 s into long phrases, 10.7 s with no comma): once
     * this many words past what was sent carry no punctuation (with [MIN_TAIL_WORDS] after them), send them anyway,
     * cut so the piece does not end on a function word ("que", "en", "una"...). 0 = punctuation only. Bench
     * partials: 60 % of the words early (was 47 %), first piece ~2.4 s after the first partial (was 3.1 s).
     */
    private val maxRunWords: Int = 8,
) {
    private var turn = Int.MIN_VALUE
    private var committed = ""

    /** What was sent for recent turns: the router may reach turn n's final after turn n+1 already started. */
    private val sentByTurn = LinkedHashMap<Int, String>()

    /** Spanish already sent for [turnOrder] ("" if none). */
    fun committedFor(turnOrder: Int): String = if (turnOrder == turn) committed else sentByTurn[turnOrder] ?: ""

    /** A piece that is safe to send: [prefix] is everything sent for the turn once [piece] is committed. */
    data class Candidate(val turnOrder: Int, val prefix: String, val piece: String)

    /** Marks [c] as sent (after the speaker check passed). Ignored if the turn moved on or it no longer extends. */
    fun commit(c: Candidate): Boolean {
        if (c.turnOrder != turn || sentWordsIn(c.prefix, committed) == null) return false
        committed = c.prefix
        return true
    }

    /** Feeds one partial; returns a piece that may be sent now (call [commit] once it is), or null. */
    fun onPartial(turnOrder: Int, text: String): Candidate? {
        val t = norm(text)
        if (turnOrder != turn) {
            if (committed.isNotEmpty()) sentByTurn[turn] = committed
            while (sentByTurn.size > 8) sentByTurn.remove(sentByTurn.keys.first())
            turn = turnOrder; committed = ""
        }
        var best: Candidate? = null
        for (c in cutPoints(t)) {
            val seg = t.substring(0, c)
            val n = sentWordsIn(seg, committed) ?: continue
            val segWords = seg.split(' ')
            if (segWords.size - n < MIN_PIECE_WORDS) continue
            best = Candidate(turnOrder, seg, segWords.drop(n).joinToString(" "))
        }
        return best ?: longRun(turnOrder, t)
    }

    /** A cut by length in a long phrase with no usable punctuation yet (see [maxRunWords]), or null. */
    private fun longRun(turnOrder: Int, t: String): Candidate? {
        if (maxRunWords <= 0) return null
        val w = t.split(' ')
        val end = w.size - MIN_TAIL_WORDS // the last words may still change
        // Already-sent words: a prefix of this partial (by words) or nothing to extend.
        val n = if (committed.isEmpty()) 0 else sentWordsIn(w.take(end).joinToString(" "), committed) ?: return null
        if (end - n < maxRunWords) return null
        for (k in end downTo n + MIN_PIECE_WORDS + 1) {
            if (key(w[k - 1]) in FUNCTION_WORDS) continue
            // "el día | de hoy" (live round 7): Haiku completed the phrase and then said it again.
            if (key(w[k]) in ATTACHED_NEXT) continue
            val seg = w.take(k).joinToString(" ")
            return Candidate(turnOrder, seg, w.subList(n, k).joinToString(" "))
        }
        return null
    }

    /**
     * How many leading words of [seg] were already sent as [sent], or null if [seg] does not extend it. Compared
     * word by word ignoring case and punctuation, with at most one word changed: live round 4 (2026-12-11) lost
     * a whole long turn because the partial dropped a comma that was already sent ("tal, amigos" -> "tal amigos").
     */
    private fun sentWordsIn(seg: String, sent: String): Int? {
        if (sent.isEmpty()) return 0
        val sw = seg.split(' ')
        val cw = sent.split(' ')
        if (sw.size <= cw.size) return null
        val changed = cw.indices.count { key(cw[it]) != key(sw[it]) }
        return if (changed <= 1) cw.size else null
    }

    companion object {
        const val MIN_TAIL_WORDS = 2
        const val MIN_COMMA_HEAD_WORDS = 4
        const val MIN_PIECE_WORDS = 3

        /** A length cut is never made right before these: they complete the phrase before them. */
        private val ATTACHED_NEXT = setOf("de", "del")

        /** A length cut never leaves a piece ending on one of these: it would be translated as a broken phrase. */
        private val FUNCTION_WORDS = setOf(
            "el", "la", "los", "las", "lo", "un", "una", "unos", "unas", "al", "del", "de", "a", "en", "con", "por",
            "para", "sin", "sobre", "entre", "hasta", "desde", "hacia", "que", "y", "e", "o", "u", "ni", "pero", "si",
            "sino", "porque", "como", "cuando", "donde", "aunque", "mientras", "pues", "entonces", "no", "se", "me",
            "te", "le", "les", "nos", "mi", "mis", "tu", "tus", "su", "sus", "este", "esta", "estos", "estas", "ese",
            "esa", "esos", "esas", "muy", "más", "menos", "tan", "es", "son", "está", "están", "estoy", "estaba",
            "fue", "era", "ser", "estar", "hay", "ha", "he", "han", "has", "va", "voy", "vas", "vamos", "van",
            "yo", "tú", "él", "ella", "ellos", "ellas", "usted", "ustedes", "qué", "cómo", "cual", "cuál", "todo",
            "toda", "todos", "todas", "otro", "otra", "cada", "mucho", "mucha", "poco", "bien", "ya",
        )
        private val WS = Regex("""\s+""")
        private val CUT = Regex("""[.?!,]""")

        fun norm(s: String) = s.trim().replace(WS, " ")
        private fun words(s: String) = s.trim().split(WS).count { it.isNotEmpty() }

        /** Indexes just after a safe punctuation mark (see class doc). */
        fun cutPoints(t: String): List<Int> = CUT.findAll(t).mapNotNull { m ->
            val end = m.range.last + 1
            val head = t.substring(0, end)
            val tail = t.substring(end)
            when {
                words(tail) < MIN_TAIL_WORDS -> null
                m.value == "," && words(head) < MIN_COMMA_HEAD_WORDS -> null
                else -> end
            }
        }.toList()

        internal fun key(w: String) = w.lowercase().filter { it.isLetterOrDigit() }

        /**
         * What still has to be translated from the turn's [final] text after [committed] was sent. Normally the
         * final starts with it (a word or two rewritten in place is fine: that content was already spoken). Otherwise
         * (live round 6, 2026-12-11: the partials had missed "sí acumule las frases" before "Aunque yo continúo
         * hablando," and the final recovered it; dropping the sent word count threw it away and repeated the piece)
         * the sent words are found in the final by alignment: final words before them were never spoken and go first,
         * then the words after them. [mismatch] is set whenever it was not a plain extension.
         */
        fun remainder(final: String, committed: String): Pair<String, Boolean> {
            val f = norm(final)
            val c = norm(committed)
            if (c.isEmpty()) return f to false
            if (f.startsWith(c)) return f.substring(c.length).trim() to false
            val fw = f.split(' ')
            val cw = c.split(' ')
            if (cw.size < fw.size && cw.indices.count { key(cw[it]) != key(fw[it]) } <= 1) {
                return fw.drop(cw.size).joinToString(" ") to true
            }
            // Longest common subsequence of word keys, committed vs final.
            val fk = fw.map(::key); val ck = cw.map(::key)
            val dp = Array(ck.size + 1) { IntArray(fk.size + 1) }
            for (i in ck.indices.reversed()) for (j in fk.indices.reversed()) {
                dp[i][j] = if (ck[i].isNotEmpty() && ck[i] == fk[j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
            }
            val pairs = ArrayList<Pair<Int, Int>>()
            var i = 0; var j = 0
            while (i < ck.size && j < fk.size) {
                when {
                    ck[i].isNotEmpty() && ck[i] == fk[j] -> { pairs += i to j; i++; j++ }
                    dp[i + 1][j] >= dp[i][j + 1] -> i++
                    else -> j++
                }
            }
            // Too little of what was sent is in the final: old behaviour (drop as many words as were sent).
            if (pairs.size * 2 < cw.size) {
                return (if (cw.size >= fw.size) "" else fw.drop(cw.size).joinToString(" ")) to true
            }
            val (firstC, firstF) = pairs.first()
            val (lastC, lastF) = pairs.last()
            val lead = if (firstC == 0 && firstF > 0) fw.subList(0, firstF).joinToString(" ") else ""
            val endF = minOf(fw.size, lastF + 1 + (cw.size - 1 - lastC))
            val tail = fw.drop(endF).joinToString(" ")
            val rest = listOf(lead, tail).filter { it.isNotEmpty() }.joinToString(" … ")
            return rest to true
        }
    }
}
