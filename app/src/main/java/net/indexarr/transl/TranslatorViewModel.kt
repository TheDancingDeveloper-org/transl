package net.indexarr.transl

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

class TranslatorViewModel(
    private val localEngine: LocalTranslationEngine = PlaceholderLocalTranslationEngine,
    private val cloudService: CloudTranslationService = UnconfiguredCloudTranslationService,
    private val speechSynthesizer: SpeechSynthesizer = NoOpSpeechSynthesizer,
    private val speechRecognizer: SpeechRecognizerPort = NoOpSpeechRecognizer,
    private val onlineSettingsStore: OnlineTranslationSettingsStore? = null,
) {
    var direction by mutableStateOf(TranslationDirection())
        private set
    var mode by mutableStateOf(ProcessingMode.CLOUD_PREFERRED)
        private set
    var state by mutableStateOf<ConversationState>(ConversationState.Ready)
        private set
    var draft by mutableStateOf("")
        private set
    var result by mutableStateOf<TranslationResult?>(null)
        private set
    var showSettings by mutableStateOf(false)
        private set
    var onlineSettings by mutableStateOf(onlineSettingsStore?.load() ?: OnlineTranslationSettings(""))
        private set
    var history by mutableStateOf(emptyList<TranslationResult>())
        private set
    private var microphonePermissionGranted = false

    fun updateDraft(value: String) { draft = value }
    fun reverseDirection() { direction = direction.reversed() }
    fun openSettings() { showSettings = true }
    fun closeSettings() { showSettings = false }
    fun saveOnlineSettings(
        apiKey: String,
        model: String,
        speechRate: Float,
        allowDeviceSpeechService: Boolean,
    ) {
        onlineSettingsStore?.save(apiKey, model, speechRate, allowDeviceSpeechService)
        onlineSettings = onlineSettingsStore?.load() ?: OnlineTranslationSettings("")
        speechSynthesizer.setSpeechRate(onlineSettings.speechRate)
        showSettings = false
    }
    fun deleteLocalData() {
        stopSpeaking()
        cancelListening()
        onlineSettingsStore?.clear()
        onlineSettings = onlineSettingsStore?.load() ?: OnlineTranslationSettings("")
        draft = ""
        result = null
        history = emptyList()
        showSettings = false
    }
    fun toggleMode() {
        mode = if (mode == ProcessingMode.CLOUD_PREFERRED) {
            ProcessingMode.OFFLINE_ONLY
        } else {
            ProcessingMode.CLOUD_PREFERRED
        }
    }
    fun onMicrophonePermissionResult(granted: Boolean) {
        microphonePermissionGranted = granted
        if (!granted) {
            state = ConversationState.Failure("Microphone permission is needed to speak a translation.")
        } else if (state is ConversationState.Failure) {
            state = ConversationState.Ready
        }
    }

    fun beginListening() {
        if (!microphonePermissionGranted) {
            state = ConversationState.Failure("Microphone permission is needed to speak a translation.")
            return
        }
        result = null
        state = ConversationState.Listening
        speechRecognizer.start(
            language = direction.source,
            allowDeviceSpeechService = onlineSettings.allowDeviceSpeechService,
            onPartialTranscript = ::updateDraft,
            onFinalTranscript = { transcript ->
                updateDraft(transcript)
                state = ConversationState.Ready
            },
            onError = { message -> state = ConversationState.Failure(message) },
        )
    }
    fun stopListening() {
        if (state == ConversationState.Listening) {
            state = ConversationState.Transcribing
            speechRecognizer.stop()
        }
    }
    fun cancelListening() {
        speechRecognizer.cancel()
        state = ConversationState.Ready
    }
    fun speakResult() {
        result?.let { speechSynthesizer.speak(it.translatedText, it.direction.target) }
    }
    fun stopSpeaking() = speechSynthesizer.stop()

    suspend fun translateDraft() {
        if (draft.isBlank()) return
        state = ConversationState.Transcribing
        runCatching {
            when (mode) {
                ProcessingMode.OFFLINE_ONLY -> offlineResult()
                ProcessingMode.CLOUD_PREFERRED -> cloudFirstResult()
            }
        }.onSuccess {
            result = it
            history = (listOf(it) + history).take(MAX_HISTORY_ENTRIES)
            state = ConversationState.Ready
        }.onFailure {
            state = ConversationState.Failure(it.message ?: "Translation failed")
        }
    }

    private suspend fun cloudFirstResult(): TranslationResult {
        return when (val cloudResult = cloudService.translate(draft, direction)) {
            is CloudTranslationResult.Success -> TranslationResult(
                sourceText = draft,
                translatedText = cloudResult.translatedText,
                direction = direction,
                origin = TranslationOrigin.ONLINE,
            )
            CloudTranslationResult.Timeout -> offlineResult("Online translation timed out")
            is CloudTranslationResult.Failure -> offlineResult(cloudResult.message)
        }
    }

    private suspend fun offlineResult(fallbackReason: String? = null): TranslationResult = TranslationResult(
        sourceText = draft,
        translatedText = localEngine.translate(draft, direction),
        direction = direction,
        origin = if (fallbackReason == null) TranslationOrigin.OFFLINE else TranslationOrigin.OFFLINE_BACKUP,
        offlineFallbackReason = fallbackReason,
    )
}

private const val MAX_HISTORY_ENTRIES = 10

object NoOpSpeechSynthesizer : SpeechSynthesizer {
    override fun speak(text: String, language: Language) = Unit
    override fun setSpeechRate(rate: Float) = Unit
    override fun stop() = Unit
}

object NoOpSpeechRecognizer : SpeechRecognizerPort {
    override fun start(
        language: Language,
        allowDeviceSpeechService: Boolean,
        onPartialTranscript: (String) -> Unit,
        onFinalTranscript: (String) -> Unit,
        onError: (String) -> Unit,
    ) = onError("Speech recognition is not configured")

    override fun stop() = Unit
    override fun cancel() = Unit
}
