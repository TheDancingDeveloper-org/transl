package net.indexarr.transl

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

class TranslatorViewModel(
    private val localEngine: LocalTranslationEngine = PlaceholderLocalTranslationEngine,
    private val cloudService: CloudTranslationService = UnconfiguredCloudTranslationService,
    private val speechSynthesizer: SpeechSynthesizer = NoOpSpeechSynthesizer,
    private val speechRecognizer: SpeechRecognizerPort = NoOpSpeechRecognizer,
    private val onlineSettingsStore: OnlineTranslationSettingsStore? = null,
    private val roomAudioCapture: RoomAudioCapturePort = NoOpRoomAudioCapture,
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
    var activeLiveCaptureMode by mutableStateOf<LiveCaptureMode?>(null)
        private set
    var speakers by mutableStateOf(emptyList<SpeakerProfile>())
        private set
    var roomSpeechDetected by mutableStateOf(false)
        private set
    var roomAudioLevel by mutableStateOf(0f)
        private set
    var pendingAudioClips by mutableStateOf(0)
        private set
    var roomClipsSent by mutableStateOf(0)
        private set
    var lastClipLatencyMs by mutableStateOf<Long?>(null)
        private set
    var lastLiveNotice by mutableStateOf<String?>(null)
        private set

    val isNativeAudioLiveAvailable: Boolean
        get() = mode == ProcessingMode.CLOUD_PREFERRED && cloudService.supportsNativeAudio()

    private var microphonePermissionGranted = false
    private var onLiveTranscript: ((String) -> Unit)? = null
    private var onLiveAudioClip: ((CapturedAudioClip) -> Unit)? = null
    private var recognitionSessionId = 0L
    private var roomAudioSessionId = 0L
    private var consecutiveRecoveries = 0
    private val audioInFlightSemaphore = Semaphore(MAX_CONCURRENT_AUDIO_CLIPS)
    private val audioCommitMutex = Mutex()
    private var nextAudioClipSeq = 0L
    private var nextAudioCommitSeq = 1L
    private val completedAudioOutcomes = mutableMapOf<Long, Pair<CloudAudioTranslationResult, Long>>()

    init {
        speechSynthesizer.setSpeechRate(onlineSettings.speechRate)
    }

    fun updateDraft(value: String) { draft = value }

    fun reverseDirection() {
        if (state == ConversationState.Listening && activeLiveCaptureMode != LiveCaptureMode.ROOM_AUDIO) {
            recognitionSessionId += 1
            speechRecognizer.cancel()
            if (!liveMode) state = ConversationState.Ready
        }
        direction = direction.reversed()
        if (liveMode && activeLiveCaptureMode == LiveCaptureMode.SPEECH_RECOGNIZER) {
            beginListeningInternal()
        }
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
        if (liveMode && activeLiveCaptureMode == LiveCaptureMode.ROOM_AUDIO && !isNativeAudioLiveAvailable) {
            stopLiveMode()
        }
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

    fun renameSpeaker(speakerId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        speakers = speakers.map { speaker ->
            if (speaker.id == speakerId) speaker.copy(displayName = trimmed) else speaker
        }
        history = history.map { entry ->
            if (entry.speakerId == speakerId) entry.copy(speakerName = trimmed) else entry
        }
        result = result?.let { current ->
            if (current.speakerId == speakerId) current.copy(speakerName = trimmed) else current
        }
    }

    fun deleteLocalData() {
        stopLiveMode()
        onlineSettingsStore?.clear()
        onlineSettings = onlineSettingsStore?.load() ?: OnlineTranslationSettings("")
        speechSynthesizer.setSpeechRate(onlineSettings.speechRate)
        draft = ""
        result = null
        history = emptyList()
        speakers = emptyList()
        roomClipsSent = 0
        lastLiveNotice = null
        showSettings = false
    }

    fun clearConversation() {
        draft = ""
        result = null
        history = emptyList()
        speakers = emptyList()
        roomClipsSent = 0
        lastLiveNotice = null
    }

    fun toggleMode() {
        mode = if (mode == ProcessingMode.CLOUD_PREFERRED) {
            ProcessingMode.OFFLINE_ONLY
        } else {
            ProcessingMode.CLOUD_PREFERRED
        }
        if (liveMode && activeLiveCaptureMode == LiveCaptureMode.ROOM_AUDIO && !isNativeAudioLiveAvailable) {
            stopLiveMode()
        }
    }

    fun onMicrophonePermissionResult(granted: Boolean) {
        microphonePermissionGranted = granted
        if (!granted) {
            stopLiveMode()
            state = ConversationState.Failure("Microphone permission is needed to speak a translation.")
        } else if (state is ConversationState.Failure) {
            state = ConversationState.Ready
        }
    }

    fun beginListening() {
        if (liveMode) return
        beginListeningInternal()
    }

    fun startLiveMode(onTranscript: (String) -> Unit) =
        startLiveMode(onTranscript = onTranscript, onAudioClip = {})

    fun startLiveMode(
        onTranscript: (String) -> Unit,
        onAudioClip: (CapturedAudioClip) -> Unit,
    ) {
        if (!microphonePermissionGranted) {
            state = ConversationState.Failure("Microphone permission is needed to start live translation.")
            return
        }
        stopSpeaking()
        liveMode = true
        consecutiveRecoveries = 0
        lastLiveNotice = null
        draft = ""
        if (isNativeAudioLiveAvailable) {
            activeLiveCaptureMode = LiveCaptureMode.ROOM_AUDIO
            onLiveTranscript = null
            onLiveAudioClip = onAudioClip
            beginRoomAudioCaptureInternal()
        } else {
            activeLiveCaptureMode = LiveCaptureMode.SPEECH_RECOGNIZER
            onLiveTranscript = onTranscript
            onLiveAudioClip = null
            beginListeningInternal()
        }
    }

    fun stopLiveMode() {
        liveMode = false
        activeLiveCaptureMode = null
        onLiveTranscript = null
        onLiveAudioClip = null
        recognitionSessionId += 1
        roomAudioSessionId += 1
        roomSpeechDetected = false
        roomAudioLevel = 0f
        pendingAudioClips = 0
        roomClipsSent = 0
        lastClipLatencyMs = null
        lastLiveNotice = null
        completedAudioOutcomes.clear()
        speechRecognizer.cancel()
        roomAudioCapture.stop()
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

    private fun beginRoomAudioCaptureInternal() {
        val sessionId = ++roomAudioSessionId
        state = ConversationState.Listening
        roomSpeechDetected = false
        roomAudioLevel = 0f
        roomClipsSent = 0
        lastClipLatencyMs = null
        nextAudioClipSeq = 0L
        nextAudioCommitSeq = 1L
        completedAudioOutcomes.clear()
        roomAudioCapture.start(
            onClipReady = { clip ->
                if (sessionId != roomAudioSessionId || !liveMode) return@start
                roomClipsSent += 1
                pendingAudioClips += 1
                onLiveAudioClip?.invoke(clip)
            },
            onSpeechActivity = { speaking, level ->
                if (sessionId != roomAudioSessionId || !liveMode) return@start
                roomSpeechDetected = speaking
                roomAudioLevel = level
            },
            onError = { message ->
                if (sessionId != roomAudioSessionId) return@start
                liveMode = false
                activeLiveCaptureMode = null
                onLiveAudioClip = null
                roomSpeechDetected = false
                roomAudioLevel = 0f
                pendingAudioClips = 0
                state = ConversationState.Failure(message)
            },
        )
    }

    suspend fun translateLiveAudioClip(clip: CapturedAudioClip) {
        if (!liveMode || activeLiveCaptureMode != LiveCaptureMode.ROOM_AUDIO) {
            pendingAudioClips = (pendingAudioClips - 1).coerceAtLeast(0)
            return
        }
        val sessionId = roomAudioSessionId
        val clipSeq = ++nextAudioClipSeq
        val speakersSnapshot = speakers
        val contextSnapshot = history.takeLast(MAX_AUDIO_CONTEXT_TURNS)
        if (state != ConversationState.Speaking) {
            state = ConversationState.Translating
        }

        val startedAtMs = System.currentTimeMillis()
        val outcome = try {
            audioInFlightSemaphore.withPermit {
                if (!liveMode ||
                    activeLiveCaptureMode != LiveCaptureMode.ROOM_AUDIO ||
                    sessionId != roomAudioSessionId
                ) {
                    CloudAudioTranslationResult.NoSpeech
                } else {
                    runCatching {
                        cloudService.translateAudio(
                            audioWav = clip.wavBytes,
                            knownSpeakers = speakersSnapshot,
                            recentContext = contextSnapshot,
                        )
                    }.getOrElse { err ->
                        CloudAudioTranslationResult.Failure(err.message ?: "Online audio translation failed")
                    }
                }
            }
        } catch (err: Exception) {
            CloudAudioTranslationResult.Failure(err.message ?: "Online audio translation failed")
        }
        val elapsedMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(1L)

        audioCommitMutex.withLock {
            pendingAudioClips = (pendingAudioClips - 1).coerceAtLeast(0)
            if (!liveMode ||
                activeLiveCaptureMode != LiveCaptureMode.ROOM_AUDIO ||
                sessionId != roomAudioSessionId
            ) {
                return
            }
            completedAudioOutcomes[clipSeq] = outcome to elapsedMs
            while (completedAudioOutcomes.containsKey(nextAudioCommitSeq)) {
                val (nextOutcome, latencyMs) = completedAudioOutcomes.remove(nextAudioCommitSeq)!!
                nextAudioCommitSeq += 1
                applyRoomAudioOutcome(nextOutcome, latencyMs, sessionId)
                if (!liveMode ||
                    activeLiveCaptureMode != LiveCaptureMode.ROOM_AUDIO ||
                    sessionId != roomAudioSessionId
                ) {
                    completedAudioOutcomes.clear()
                    return
                }
            }
            if (liveMode && state != ConversationState.Speaking && pendingAudioClips == 0) {
                state = ConversationState.Listening
            }
        }
    }

    private fun applyRoomAudioOutcome(
        outcome: CloudAudioTranslationResult,
        latencyMs: Long,
        sessionId: Long,
    ) {
        when (outcome) {
            is CloudAudioTranslationResult.Success -> {
                consecutiveRecoveries = 0
                lastLiveNotice = null
                lastClipLatencyMs = latencyMs
                val mergedSpeakers = mergeSpeakers(speakers, outcome.updatedSpeakers, outcome.segments)
                speakers = mergedSpeakers
                val displayNameById = mergedSpeakers.associate { it.id to it.displayName }

                val newEntries = outcome.segments.map { seg ->
                    TranslationResult(
                        sourceText = seg.sourceText,
                        translatedText = seg.translatedText,
                        direction = TranslationDirection(seg.sourceLanguage, seg.targetLanguage),
                        origin = TranslationOrigin.ONLINE,
                        speakerName = displayNameById[seg.speakerId] ?: seg.speakerLabel,
                        speakerId = seg.speakerId,
                    )
                }
                if (newEntries.isNotEmpty()) {
                    result = newEntries.last()
                    history = (history + newEntries).takeLast(MAX_CONVERSATION_ENTRIES)
                }
                if (onlineSettings.autoSpeak && newEntries.isNotEmpty()) {
                    speakRoomEntriesSequentially(newEntries, sessionId)
                }
            }
            CloudAudioTranslationResult.NoSpeech -> {
                lastLiveNotice = null
                lastClipLatencyMs = latencyMs
            }
            is CloudAudioTranslationResult.Unsupported -> {
                roomAudioSessionId += 1
                roomAudioCapture.stop()
                liveMode = false
                activeLiveCaptureMode = null
                onLiveAudioClip = null
                roomSpeechDetected = false
                roomAudioLevel = 0f
                lastLiveNotice = null
                state = ConversationState.Failure(outcome.message)
            }
            CloudAudioTranslationResult.Timeout -> {
                handleRoomAudioFailure("Online audio translation timed out")
            }
            is CloudAudioTranslationResult.Failure -> {
                handleRoomAudioFailure(outcome.message)
            }
        }
    }

    private fun handleRoomAudioFailure(message: String) {
        consecutiveRecoveries += 1
        if (consecutiveRecoveries <= MAX_CONSECUTIVE_RECOVERIES && liveMode) {
            lastLiveNotice = message
            if (state != ConversationState.Speaking) {
                state = ConversationState.Listening
            }
        } else {
            roomAudioSessionId += 1
            roomAudioCapture.stop()
            liveMode = false
            activeLiveCaptureMode = null
            onLiveAudioClip = null
            roomSpeechDetected = false
            roomAudioLevel = 0f
            lastLiveNotice = null
            state = ConversationState.Failure(message)
        }
    }

    private fun speakRoomEntriesSequentially(entries: List<TranslationResult>, sessionId: Long) {
        roomAudioCapture.pause()
        state = ConversationState.Speaking

        fun speakAt(index: Int) {
            if (!liveMode ||
                activeLiveCaptureMode != LiveCaptureMode.ROOM_AUDIO ||
                sessionId != roomAudioSessionId ||
                !onlineSettings.autoSpeak
            ) {
                if (state == ConversationState.Speaking) {
                    state = if (liveMode) ConversationState.Listening else ConversationState.Ready
                }
                if (liveMode && activeLiveCaptureMode == LiveCaptureMode.ROOM_AUDIO && sessionId == roomAudioSessionId) {
                    roomAudioCapture.resume()
                }
                return
            }
            if (index >= entries.size) {
                roomAudioCapture.resume()
                state = ConversationState.Listening
                return
            }
            val entry = entries[index]
            speechSynthesizer.speak(entry.translatedText, entry.direction.target) {
                speakAt(index + 1)
            }
        }

        speakAt(0)
    }

    private fun mergeSpeakers(
        current: List<SpeakerProfile>,
        incoming: List<SpeakerProfile>,
        segments: List<AudioTranslationSegment>,
    ): List<SpeakerProfile> {
        val byId = LinkedHashMap<String, SpeakerProfile>()
        current.forEach { byId[it.id] = it }

        for (candidate in incoming) {
            val existing = byId[candidate.id]
            byId[candidate.id] = if (existing != null) {
                existing.copy(
                    // Preserve any custom name the user already assigned (even while clip was in flight).
                    voiceSummary = candidate.voiceSummary.ifBlank { existing.voiceSummary },
                    primaryLanguage = existing.primaryLanguage ?: candidate.primaryLanguage,
                )
            } else {
                candidate
            }
        }
        for (segment in segments) {
            val existing = byId[segment.speakerId]
            if (existing == null) {
                byId[segment.speakerId] = SpeakerProfile(
                    id = segment.speakerId,
                    displayName = segment.speakerLabel,
                    voiceSummary = segment.voiceSummary,
                    primaryLanguage = segment.sourceLanguage,
                )
            } else if (segment.voiceSummary.isNotBlank() && existing.voiceSummary.isBlank()) {
                byId[segment.speakerId] = existing.copy(voiceSummary = segment.voiceSummary)
            }
        }
        return byId.values.toList()
    }

    private fun beginListeningInternal() {
        if (!microphonePermissionGranted) {
            liveMode = false
            activeLiveCaptureMode = null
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
                activeLiveCaptureMode = null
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
        activeLiveCaptureMode = null
        onLiveTranscript = null
        onLiveAudioClip = null
        recognitionSessionId += 1
        roomAudioSessionId += 1
        speechRecognizer.cancel()
        roomAudioCapture.stop()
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
        if (state == ConversationState.Speaking) {
            if (liveMode && activeLiveCaptureMode == LiveCaptureMode.ROOM_AUDIO) {
                roomAudioCapture.resume()
                state = ConversationState.Listening
            } else {
                state = ConversationState.Ready
            }
        }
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
            activeLiveCaptureMode = null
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
        roomAudioCapture.destroy()
        speechSynthesizer.shutdown()
        speechRecognizer.destroy()
        localEngine.close()
        super.onCleared()
    }
}

private const val MAX_CONVERSATION_ENTRIES = 100
private const val MAX_AUDIO_CONTEXT_TURNS = 4
private const val MAX_CONCURRENT_AUDIO_CLIPS = 3

/** How many times in a row live mode retries after a recoverable failure. */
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
