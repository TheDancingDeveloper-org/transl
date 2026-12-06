package net.indexarr.transl

sealed interface RecognitionSupportDecision {
    data class Ready(val resolvedLocaleTag: String) : RecognitionSupportDecision
    data class Downloading(val localeTag: String) : RecognitionSupportDecision
    data class DownloadRequired(val localeTag: String) : RecognitionSupportDecision
    data object Unsupported : RecognitionSupportDecision
}

/**
 * Pure-Kotlin locale matching and Android 13+ on-device recognition support decision logic.
 */
object SpeechLocaleMatcher {
    fun normalizeTag(tag: String): String =
        tag.trim().replace('_', '-').lowercase()

    fun primaryLanguage(tag: String): String =
        normalizeTag(tag).substringBefore('-')

    /**
     * Finds the best tag from [availableTags] for [requested]:
     * 1. Exact case-insensitive match after `_` -> `-` normalization (e.g. `de-DE` matches `de_DE`).
     * 2. First available tag sharing the same primary language subtag (e.g. `en-GB` for `en-US`),
     *    preserving the recognizer's reported preference order.
     */
    fun findBestLocaleMatch(requested: Language, availableTags: Collection<String>): String? {
        if (availableTags.isEmpty()) return null
        val requestedNorm = normalizeTag(requested.localeTag)
        val requestedLang = requested.code.lowercase()

        // 1. Exact normalized match
        availableTags.firstOrNull { normalizeTag(it) == requestedNorm }?.let { return it }

        // 2. Bare language code match (e.g. "de" or "en")
        availableTags.firstOrNull { normalizeTag(it) == requestedLang }?.let { return it }

        // 3. Any regional variant of the same language (e.g. "en-GB", "de-AT")
        return availableTags.firstOrNull { primaryLanguage(it) == requestedLang }
    }

    fun decideOnDeviceSupport(
        requested: Language,
        installed: Collection<String>,
        pending: Collection<String>,
        supported: Collection<String>,
    ): RecognitionSupportDecision {
        findBestLocaleMatch(requested, installed)?.let { return RecognitionSupportDecision.Ready(it) }
        findBestLocaleMatch(requested, pending)?.let { return RecognitionSupportDecision.Downloading(it) }
        findBestLocaleMatch(requested, supported)?.let { return RecognitionSupportDecision.DownloadRequired(it) }
        return RecognitionSupportDecision.Unsupported
    }
}

/**
 * Rescues a non-blank partial transcript when Android's SpeechRecognizer ends a turn with a
 * transient/empty error (such as ERROR_NO_MATCH, ERROR_SPEECH_TIMEOUT, or ERROR_CLIENT after
 * stopListening) instead of discarding speech the user already saw on screen.
 */
object PartialTranscriptRescue {
    // Values match android.speech.SpeechRecognizer constants so JVM unit tests run without Robolectric.
    const val ERROR_CLIENT = 5
    const val ERROR_SPEECH_TIMEOUT = 6
    const val ERROR_NO_MATCH = 7
    const val ERROR_SERVER_DISCONNECTED = 11

    private val RESCUABLE_ERRORS = setOf(
        ERROR_CLIENT,
        ERROR_SPEECH_TIMEOUT,
        ERROR_NO_MATCH,
        ERROR_SERVER_DISCONNECTED,
    )

    fun rescue(errorCode: Int, latestPartial: String?): String? {
        val cleaned = latestPartial?.trim()?.takeIf(String::isNotEmpty) ?: return null
        return if (errorCode in RESCUABLE_ERRORS) cleaned else null
    }

    fun rescueFinalResult(finalTranscript: String?, latestPartial: String?): String? =
        finalTranscript?.trim()?.takeIf(String::isNotEmpty)
            ?: latestPartial?.trim()?.takeIf(String::isNotEmpty)
}
