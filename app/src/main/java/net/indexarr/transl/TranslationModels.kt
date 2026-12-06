package net.indexarr.transl

enum class Language(val label: String, val localeTag: String, val code: String) {
    GERMAN("German", "de-DE", "de"),
    ENGLISH("English", "en-US", "en");

    fun other(): Language = when (this) {
        GERMAN -> ENGLISH
        ENGLISH -> GERMAN
    }

    companion object {
        fun fromCode(raw: String?): Language? {
            val normalized = raw?.trim()?.lowercase()?.replace('_', '-') ?: return null
            return when {
                normalized == "de" || normalized.startsWith("de-") ||
                    normalized == "german" || normalized == "deutsch" -> GERMAN
                normalized == "en" || normalized.startsWith("en-") ||
                    normalized == "english" || normalized == "englisch" -> ENGLISH
                else -> null
            }
        }
    }
}

data class TranslationDirection(
    val source: Language = Language.GERMAN,
    val target: Language = Language.ENGLISH,
) {
    fun reversed() = TranslationDirection(target, source)
}

/**
 * Cloud preferred sends finished transcripts (or short room audio clips when using an
 * audio-capable OpenRouter model in live mode) to the user's authenticated translation service.
 * Offline only never makes a network request.
 */
enum class ProcessingMode { CLOUD_PREFERRED, OFFLINE_ONLY }

/**
 * Selects how live conversation mode captures speech:
 * - [ROOM_AUDIO]: silent Android AudioRecord + adaptive VAD + OpenRouter native audio (multi-speaker, auto DE ↔ EN).
 * - [SPEECH_RECOGNIZER]: Android SpeechRecognizer turn-by-turn text pipeline (DeepSeek / offline).
 */
enum class LiveCaptureMode { ROOM_AUDIO, SPEECH_RECOGNIZER }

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

data class SpeakerProfile(
    val id: String,
    val displayName: String,
    val voiceSummary: String = "",
    val primaryLanguage: Language? = null,
)

data class AudioTranslationSegment(
    val speakerId: String,
    val speakerLabel: String,
    val voiceSummary: String = "",
    val sourceLanguage: Language,
    val targetLanguage: Language = sourceLanguage.other(),
    val sourceText: String,
    val translatedText: String,
)

sealed interface CloudAudioTranslationResult {
    data class Success(
        val segments: List<AudioTranslationSegment>,
        val updatedSpeakers: List<SpeakerProfile> = emptyList(),
    ) : CloudAudioTranslationResult
    data object NoSpeech : CloudAudioTranslationResult
    data object Timeout : CloudAudioTranslationResult
    data class Unsupported(val message: String) : CloudAudioTranslationResult
    data class Failure(val message: String) : CloudAudioTranslationResult
}

data class TranslationResult(
    val sourceText: String,
    val translatedText: String,
    val direction: TranslationDirection,
    val origin: TranslationOrigin,
    val offlineFallbackReason: String? = null,
    val speakerName: String = direction.source.label,
    val speakerId: String? = null,
)
