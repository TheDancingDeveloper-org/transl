package net.indexarr.transl

enum class Language(val label: String, val localeTag: String) {
    GERMAN("German", "de-DE"),
    ENGLISH("English", "en-US"),
}

data class TranslationDirection(
    val source: Language = Language.GERMAN,
    val target: Language = Language.ENGLISH,
) {
    fun reversed() = TranslationDirection(target, source)
}

/**
 * Cloud preferred sends the finished transcript to the user's authenticated translation service.
 * Offline only never makes a network request.
 */
enum class ProcessingMode { CLOUD_PREFERRED, OFFLINE_ONLY }

enum class TranslationOrigin {
    ONLINE,
    OFFLINE,
    OFFLINE_BACKUP,
}

sealed interface ConversationState {
    data object Ready : ConversationState
    data object Listening : ConversationState
    data object Transcribing : ConversationState
    data object Translating : ConversationState
    data object Speaking : ConversationState
    data class Failure(val message: String) : ConversationState
}

sealed interface CloudTranslationResult {
    data class Success(val translatedText: String) : CloudTranslationResult
    data object Timeout : CloudTranslationResult
    data class Failure(val message: String) : CloudTranslationResult
}

data class TranslationResult(
    val sourceText: String,
    val translatedText: String,
    val direction: TranslationDirection,
    val origin: TranslationOrigin,
    val offlineFallbackReason: String? = null,
    val speakerName: String = direction.source.label,
)
