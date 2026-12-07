package net.indexarr.transl

/**
 * Pure-Kotlin local German ↔ English language detector plus transcript overlap deduplication
 * and live growing-bubble coalescing.
 */
object TranscriptStitcher {
    private val WORD_REGEX = Regex("[\\p{L}\\p{N}]+")

    private val GERMAN_MARKERS = setOf(
        "ich", "und", "wir", "das", "die", "der", "den", "dem", "des", "ein", "eine", "einen",
        "einem", "einer", "nicht", "ist", "sind", "war", "haben", "hat", "hatten", "mit", "für",
        "auf", "auch", "noch", "aber", "oder", "wenn", "weil", "dass", "hier", "jetzt", "heute",
        "sehr", "gut", "danke", "dankeschön", "hallo", "bitte", "genau", "ja", "nein", "doch",
        "euch", "uns", "ihr", "sie", "er", "es", "was", "wie", "wo", "wer", "zum", "zur", "schon",
        "immer", "wieder", "mehr", "vielleicht", "wirklich", "etwas", "nichts", "alles", "alle",
        "machen", "gehen", "kommen", "sagen", "sprechen", "wissen", "können", "wollen", "müssen",
    )

    private val ENGLISH_MARKERS = setOf(
        "the", "and", "that", "have", "for", "not", "with", "you", "this", "but", "his", "from",
        "they", "say", "her", "she", "will", "one", "all", "would", "there", "their", "what",
        "about", "which", "when", "make", "can", "like", "time", "just", "know", "take", "into",
        "your", "good", "some", "could", "them", "than", "then", "now", "look", "only", "come",
        "over", "think", "also", "back", "after", "work", "well", "even", "want", "because",
        "these", "give", "most", "really", "actually", "thanks", "thank", "hello", "please",
        "yes", "yeah", "okay", "right", "here", "today", "we", "are", "were", "was", "is", "it",
    )

    /** Fast local heuristic to classify a German/English transcript before cloud translation arrives. */
    fun detectLanguage(text: String, fallback: Language = Language.GERMAN): Language {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return fallback

        var germanScore = 0
        var englishScore = 0

        // German-specific characters are strong signals.
        for (ch in trimmed) {
            if (ch in "äöüÄÖÜß") germanScore += 3
        }

        val words = WORD_REGEX.findAll(trimmed.lowercase()).map { it.value }.toList()
        for (word in words) {
            if (word in GERMAN_MARKERS) germanScore += 2
            if (word in ENGLISH_MARKERS) englishScore += 2
        }

        return when {
            germanScore > englishScore -> Language.GERMAN
            englishScore > germanScore -> Language.ENGLISH
            else -> fallback
        }
    }

    /**
     * Strips 1..4 repeated boundary words when [next] begins with the tail of [previous]
     * (case- and punctuation-insensitive). Returns empty string if [next] is completely redundant.
     */
    fun deduplicateOverlap(previous: String, next: String, maxOverlapWords: Int = 4): String {
        val prevTokens = tokenizeWithRanges(previous)
        val nextTokens = tokenizeWithRanges(next)
        if (prevTokens.isEmpty() || nextTokens.isEmpty()) return next.trim()

        val maxCheck = minOf(maxOverlapWords, prevTokens.size, nextTokens.size)
        for (k in maxCheck downTo 1) {
            var allMatch = true
            for (i in 0 until k) {
                if (prevTokens[prevTokens.size - k + i].normalized != nextTokens[i].normalized) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) {
                if (k == nextTokens.size) return ""
                val cutIndex = nextTokens[k].startIndex
                return next.substring(cutIndex).trimStart(' ', ',', ';', ':', '-', '—').trim()
            }
        }
        return next.trim()
    }

    /**
     * Returns true when a newly arrived segment should coalesce into [previous] as a single
     * growing conversation card instead of creating a choppy fragment bubble.
     */
    fun shouldCoalesce(
        previous: TranslationResult,
        nextSpeakerId: String?,
        nextSourceLanguage: Language,
        gapMs: Long,
        maxCombinedChars: Int = 240,
    ): Boolean {
        if (previous.speakerId == null || nextSpeakerId == null) return false
        if (previous.speakerId != nextSpeakerId) return false
        if (previous.direction.source != nextSourceLanguage) return false
        if (gapMs > 4_000L) return false
        if (previous.sourceText.length >= maxCombinedChars) return false

        val trimmedPrev = previous.sourceText.trimEnd()
        val endsSentence = trimmedPrev.endsWith('.') || trimmedPrev.endsWith('?') || trimmedPrev.endsWith('!')
        // Always coalesce unfinished clauses; also coalesce brief consecutive sentences within 2.5s.
        return !endsSentence || (gapMs <= 2_500L && trimmedPrev.length < 140)
    }

    fun joinText(first: String, second: String): String {
        val a = first.trimEnd()
        val b = second.trimStart()
        if (a.isEmpty()) return b
        if (b.isEmpty()) return a
        return if (a.endsWith("...")) {
            "${a.removeSuffix("...").trimEnd()} $b"
        } else {
            "$a $b"
        }
    }

    private data class TokenSpan(val normalized: String, val startIndex: Int)

    private fun tokenizeWithRanges(text: String): List<TokenSpan> =
        WORD_REGEX.findAll(text).map { match ->
            TokenSpan(match.value.lowercase(), match.range.first)
        }.toList()
}
