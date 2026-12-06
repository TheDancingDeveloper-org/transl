package net.indexarr.transl

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel

class TranslatorViewModel(
    private val localEngine: LocalTranslationEngine = PlaceholderLocalTranslationEngine,
    private val cloudService: CloudTranslationService = UnconfiguredCloudTranslationService,
    private val speechSynthesizer: SpeechSynthesizer = NoOpSpeechSynthesizer,
    private val speechRecognizer: SpeechRecognizerPort = NoOpSpeechRecognizer,
    private val onlineSettingsStore: OnlineTranslationSettingsStore? = null,
) : ViewModel() {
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
    var liveMode by mutableStateOf(false)
        private set

    private var microphonePermissionGranted = false
    private var onLiveTranscript: ((String) -> Unit)? = null
    private var recognitionSessionId = 0L
    private var consecutiveRecoveries = 0

    init {
        speechSynthesizer.setSpeechRate(onlineSettings.speechRate)
    }

    fun updateDraft(value: String) { draft = value }

    fun reverseDirection() {
        if (state == ConversationState.Listening) {
            recognitionSessionId += 1
            speechRecognizer.cancel()
            if (!liveMode) state = ConversationState.Ready
        }
        direction = direction.reversed()
        if (liveMode) beginListeningInternal()
    }

    fun openSettings() { showSettings = true }
    fun closeSettings() { showSettings = false }

    fun saveOnlineSettings(
        apiKey: String,
        model: String,
        speechRate: Float,
        allowDeviceSpeechService: Boolean,
        autoSpeak: Boolean,
        germanSpeakerName: String,
        englishSpeakerName: String,
        baseUrl: String = onlineSettings.baseUrl,
    ) {
        val normalizedBase = normalizeBaseUrl(baseUrl).ifBlank { OnlineTranslationSettings.DEFAULT_BASE_URL }
        onlineSettingsStore?.save(
            apiKey = apiKey,
            model = model,
            speechRate = speechRate,
            allowDeviceSpeechService = allowDeviceSpeechService,
            autoSpeak = autoSpeak,
            germanSpeakerName = germanSpeakerName,
            englishSpeakerName = englishSpeakerName,
            baseUrl = normalizedBase,
        )
        onlineSettings = onlineSettingsStore?.load() ?: onlineSettings.copy(
            apiKey = apiKey.trim(),
            model = model.trim(),
            speechRate = speechRate,
            allowDeviceSpeechService = allowDeviceSpeechService,
            autoSpeak = autoSpeak,
            germanSpeakerName = germanSpeakerName,
            englishSpeakerName = englishSpeakerName,
            baseUrl = normalizedBase,
        )
        speechSynthesizer.setSpeechRate(onlineSettings.speechRate)
        showSettings = false
    }

    suspend fun testOnlineConnection(
        baseUrl: String,
        apiKey: String,
        model: String,
    ): CloudTranslationResult = cloudService.testConnection(
        onlineSettings.copy(
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = model,
        ),
    )

    fun toggleAutoSpeak() {
        val updated = onlineSettings.copy(autoSpeak = !onlineSettings.autoSpeak)
        persistSettings(updated)
        if (!updated.autoSpeak) stopSpeaking()
    }

    fun deleteLocalData() {
        stopLiveMode()
        onlineSettingsStore?.clear()
        onlineSettings = onlineSettingsStore?.load() ?: OnlineTranslationSettings("")
        speechSynthesizer.setSpeechRate(onlineSettings.speechRate)
        draft = ""
        result = null
        history = emptyList()
        showSettings = false
    }

    fun clearConversation() {
        draft = ""
        result = null
        history = emptyList()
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
            liveMode = false
            state = ConversationState.Failure("Microphone permission is needed to speak a translation.")
        } else if (state is ConversationState.Failure) {
            state = ConversationState.Ready
        }
    }

    fun beginListening() {
        if (liveMode) return
        beginListeningInternal()
    }

    fun startLiveMode(onTranscript: (String) -> Unit) {
        if (!microphonePermissionGranted) {
            state = ConversationState.Failure("Microphone permission is needed to start live translation.")
            return
        }
        stopSpeaking()
        liveMode = true
        onLiveTranscript = onTranscript
        consecutiveRecoveries = 0
        draft = ""
        beginListeningInternal()
    }

    fun stopLiveMode() {
        liveMode = false
        onLiveTranscript = null
        recognitionSessionId += 1
        speechRecognizer.cancel()
        speechSynthesizer.stop()
        if (state != ConversationState.Translating) state = ConversationState.Ready
    }

    fun onBackground() {
        if (liveMode) {
            stopLiveMode()
        } else if (state == ConversationState.Listening || state == ConversationState.Transcribing) {
            cancelListening()
        } else if (state == ConversationState.Speaking) {
            stopSpeaking()
        }
    }

    private fun beginListeningInternal() {
        if (!microphonePermissionGranted) {
            liveMode = false
            state = ConversationState.Failure("Microphone permission is needed to speak a translation.")
            return
        }
        result = null
        state = ConversationState.Listening
        val sessionId = ++recognitionSessionId
        speechRecognizer.start(
            language = direction.source,
            allowDeviceSpeechService = onlineSettings.allowDeviceSpeechService,
            continuous = liveMode,
            onPartialTranscript = { transcript ->
                if (sessionId == recognitionSessionId) updateDraft(transcript)
            },
            onFinalTranscript = { transcript ->
                if (sessionId != recognitionSessionId) return@start
                consecutiveRecoveries = 0
                updateDraft(transcript)
                if (liveMode) {
                    state = ConversationState.Translating
                    onLiveTranscript?.invoke(transcript)
                } else {
                    state = ConversationState.Ready
                }
            },
            onError = { error ->
                if (sessionId != recognitionSessionId) return@start
                // A live conversation reopens the microphone between turns, and the recognition
                // service can drop that first attempt. Retry rather than ending the conversation,
                // but give up if nothing is getting through so a failing recognizer cannot spin.
                if (liveMode && error.recoverable && consecutiveRecoveries < MAX_CONSECUTIVE_RECOVERIES) {
                    consecutiveRecoveries += 1
                    beginListeningInternal()
                    return@start
                }
                liveMode = false
                onLiveTranscript = null
                state = ConversationState.Failure(error.message)
            },
        )
    }

    fun stopListening() {
        if (!liveMode && state == ConversationState.Listening) {
            state = ConversationState.Transcribing
            speechRecognizer.stop()
        }
    }

    fun cancelListening() {
        liveMode = false
        onLiveTranscript = null
        recognitionSessionId += 1
        speechRecognizer.cancel()
        state = ConversationState.Ready
    }

    fun speakResult() {
        result?.let { speechSynthesizer.speak(it.translatedText, it.direction.target) }
    }

    fun speakTranslation(translation: TranslationResult) {
        speechSynthesizer.speak(translation.translatedText, translation.direction.target)
    }

    fun stopSpeaking() {
        speechSynthesizer.stop()
        if (state == ConversationState.Speaking) state = ConversationState.Ready
    }

    suspend fun translateDraft() {
        translateCurrentDraft(resumeLiveConversation = false)
    }

    suspend fun translateLiveTranscript() {
        translateCurrentDraft(resumeLiveConversation = true)
    }

    private suspend fun translateCurrentDraft(resumeLiveConversation: Boolean) {
        val sourceText = draft.trim()
        if (sourceText.isBlank()) {
            if (resumeLiveConversation && liveMode) beginListeningInternal()
            return
        }
        val turnDirection = direction
        state = ConversationState.Translating
        runCatching {
            when (mode) {
                ProcessingMode.OFFLINE_ONLY -> offlineResult(sourceText, turnDirection)
                ProcessingMode.CLOUD_PREFERRED -> cloudFirstResult(sourceText, turnDirection)
            }
        }.onSuccess { translated ->
            result = translated
            history = (history + translated).takeLast(MAX_CONVERSATION_ENTRIES)
            draft = ""

            if (resumeLiveConversation && !liveMode) {
                state = ConversationState.Ready
                return@onSuccess
            }

            if (resumeLiveConversation && liveMode) direction = direction.reversed()

            if (onlineSettings.autoSpeak) {
                state = ConversationState.Speaking
                speechSynthesizer.speak(translated.translatedText, translated.direction.target) {
                    if (resumeLiveConversation && liveMode) beginListeningInternal()
                    else if (state == ConversationState.Speaking) state = ConversationState.Ready
                }
            } else if (resumeLiveConversation && liveMode) {
                beginListeningInternal()
            } else {
                state = ConversationState.Ready
            }
        }.onFailure {
            liveMode = false
            onLiveTranscript = null
            state = ConversationState.Failure(it.message ?: "Translation failed")
        }
    }

    private suspend fun cloudFirstResult(
        sourceText: String,
        turnDirection: TranslationDirection,
    ): TranslationResult {
        return when (val cloudResult = cloudService.translate(sourceText, turnDirection)) {
            is CloudTranslationResult.Success -> TranslationResult(
                sourceText = sourceText,
                translatedText = cloudResult.translatedText,
                direction = turnDirection,
                origin = TranslationOrigin.ONLINE,
                speakerName = speakerName(turnDirection.source),
            )
            CloudTranslationResult.Timeout -> offlineResult(sourceText, turnDirection, "Online translation timed out")
            is CloudTranslationResult.Failure -> offlineResult(sourceText, turnDirection, cloudResult.message)
        }
    }

    private suspend fun offlineResult(
        sourceText: String,
        turnDirection: TranslationDirection,
        fallbackReason: String? = null,
    ): TranslationResult = TranslationResult(
        sourceText = sourceText,
        translatedText = localEngine.translate(sourceText, turnDirection),
        direction = turnDirection,
        origin = if (fallbackReason == null) TranslationOrigin.OFFLINE else TranslationOrigin.OFFLINE_BACKUP,
        offlineFallbackReason = fallbackReason,
        speakerName = speakerName(turnDirection.source),
    )

    private fun speakerName(language: Language): String = when (language) {
        Language.GERMAN -> onlineSettings.germanSpeakerName
        Language.ENGLISH -> onlineSettings.englishSpeakerName
    }

    private fun persistSettings(settings: OnlineTranslationSettings) {
        onlineSettingsStore?.save(
            apiKey = settings.apiKey,
            model = settings.model,
            speechRate = settings.speechRate,
            allowDeviceSpeechService = settings.allowDeviceSpeechService,
            autoSpeak = settings.autoSpeak,
            germanSpeakerName = settings.germanSpeakerName,
            englishSpeakerName = settings.englishSpeakerName,
            baseUrl = settings.baseUrl,
        )
        onlineSettings = onlineSettingsStore?.load() ?: settings
    }

    override fun onCleared() {
        speechSynthesizer.shutdown()
        speechRecognizer.destroy()
        localEngine.close()
        super.onCleared()
    }
}

private const val MAX_CONVERSATION_ENTRIES = 100

/** How many times in a row live mode reopens the microphone after a recoverable failure. */
private const val MAX_CONSECUTIVE_RECOVERIES = 3

object NoOpSpeechSynthesizer : SpeechSynthesizer {
    override fun speak(text: String, language: Language, onDone: () -> Unit) = onDone()
    override fun setSpeechRate(rate: Float) = Unit
    override fun stop() = Unit
}

object NoOpSpeechRecognizer : SpeechRecognizerPort {
    override fun start(
        language: Language,
        allowDeviceSpeechService: Boolean,
        continuous: Boolean,
        onPartialTranscript: (String) -> Unit,
        onFinalTranscript: (String) -> Unit,
        onError: (SpeechRecognitionError) -> Unit,
    ) = onError(SpeechRecognitionError("Speech recognition is not configured", recoverable = false))

    override fun stop() = Unit
    override fun cancel() = Unit
}
