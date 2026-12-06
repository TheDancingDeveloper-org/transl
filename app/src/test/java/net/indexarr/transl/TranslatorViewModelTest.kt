package net.indexarr.transl

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslatorViewModelTest {
    @Test
    fun cloudPreferredUsesOnlineTranslationBeforeTheLocalEngine() = runTest {
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = SuccessfulCloudService,
        )
        viewModel.updateDraft("Guten Morgen")

        viewModel.translateDraft()

        assertEquals("Good morning", viewModel.result?.translatedText)
        assertEquals(TranslationOrigin.ONLINE, viewModel.result?.origin)
    }

    @Test
    fun onlineFailureUsesTheOfflineBackup() = runTest {
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = FailedCloudService,
        )
        viewModel.updateDraft("Guten Morgen")

        viewModel.translateDraft()

        assertEquals("local: Guten Morgen", viewModel.result?.translatedText)
        assertEquals(TranslationOrigin.OFFLINE_BACKUP, viewModel.result?.origin)
    }

    @Test
    fun offlineOnlyNeverCallsTheOnlineService() = runTest {
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = FailingTestCloudService,
        )
        viewModel.updateDraft("Guten Morgen")
        viewModel.toggleMode()

        viewModel.translateDraft()

        assertEquals("local: Guten Morgen", viewModel.result?.translatedText)
        assertEquals(TranslationOrigin.OFFLINE, viewModel.result?.origin)
    }

    @Test
    fun onlineSettingsArePersistedThroughTheConfiguredStore() {
        val store = InMemorySettingsStore()
        val viewModel = TranslatorViewModel(onlineSettingsStore = store)

        viewModel.saveOnlineSettings(
            "key",
            "google/gemini-3.1-flash-lite",
            1.25f,
            allowDeviceSpeechService = true,
            autoSpeak = true,
            germanSpeakerName = "Anna",
            englishSpeakerName = "Ben",
            baseUrl = "https://openrouter.ai/api/v1/",
        )

        assertEquals(
            OnlineTranslationSettings(
                apiKey = "key",
                model = "google/gemini-3.1-flash-lite",
                speechRate = 1.25f,
                allowDeviceSpeechService = true,
                autoSpeak = true,
                germanSpeakerName = "Anna",
                englishSpeakerName = "Ben",
                baseUrl = "https://openrouter.ai/api/v1",
            ),
            viewModel.onlineSettings,
        )
        assertFalse(viewModel.showSettings)
    }

    @Test
    fun backgroundingStopsLiveConversationAndReleasesMicrophone() {
        val recognizer = FakeSpeechRecognizer()
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = SuccessfulCloudService,
            speechRecognizer = recognizer,
            onlineSettingsStore = InMemorySettingsStore(OnlineTranslationSettings(apiKey = "key")),
        )
        viewModel.onMicrophonePermissionResult(true)

        viewModel.startLiveMode {}
        assertTrue(viewModel.liveMode)

        viewModel.onBackground()

        assertFalse(viewModel.liveMode)
        assertEquals(ConversationState.Ready, viewModel.state)
        assertTrue(recognizer.cancelled)
    }

    @Test
    fun deletingLocalDataClearsCredentialsAndConversationData() = runTest {
        val store = InMemorySettingsStore()
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = SuccessfulCloudService,
            onlineSettingsStore = store,
        )
        viewModel.saveOnlineSettings(
            "key",
            "model-id",
            1.0f,
            allowDeviceSpeechService = false,
            autoSpeak = false,
            germanSpeakerName = "German speaker",
            englishSpeakerName = "English speaker",
        )
        viewModel.updateDraft("Guten Morgen")
        viewModel.translateDraft()
        viewModel.openSettings()

        viewModel.deleteLocalData()

        assertEquals(OnlineTranslationSettings(""), viewModel.onlineSettings)
        assertEquals("", viewModel.draft)
        assertEquals(null, viewModel.result)
        assertTrue(viewModel.history.isEmpty())
        assertFalse(viewModel.showSettings)
    }

    @Test
    fun deniedMicrophonePermissionIsVisibleAsFailure() {
        val viewModel = TranslatorViewModel()

        viewModel.onMicrophonePermissionResult(false)

        assertTrue(viewModel.state is ConversationState.Failure)
    }

    @Test
    fun attemptingToSpeakWithoutPermissionIsVisibleAsFailure() {
        val viewModel = TranslatorViewModel()

        viewModel.beginListening()

        assertEquals(
            ConversationState.Failure("Microphone permission is needed to speak a translation."),
            viewModel.state,
        )
    }

    @Test
    fun finalSpeechTranscriptUpdatesTheDraft() {
        val recognizer = FakeSpeechRecognizer()
        val viewModel = TranslatorViewModel(speechRecognizer = recognizer)
        viewModel.onMicrophonePermissionResult(true)

        viewModel.beginListening()
        recognizer.finish("Guten Morgen")

        assertEquals("Guten Morgen", viewModel.draft)
        assertEquals(ConversationState.Ready, viewModel.state)
    }

    @Test
    fun speechRecognitionFailureIsVisible() {
        val recognizer = FakeSpeechRecognizer()
        val viewModel = TranslatorViewModel(speechRecognizer = recognizer)
        viewModel.onMicrophonePermissionResult(true)

        viewModel.beginListening()
        recognizer.fail("No speech was recognised")

        assertEquals(ConversationState.Failure("No speech was recognised"), viewModel.state)
    }

    @Test
    fun liveModeTranslatesATurnAttributesItAndListensForTheOtherLanguage() = runTest {
        val recognizer = FakeSpeechRecognizer()
        val store = InMemorySettingsStore(
            OnlineTranslationSettings(
                apiKey = "key",
                germanSpeakerName = "Anna",
                englishSpeakerName = "Ben",
            ),
        )
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = SuccessfulCloudService,
            speechRecognizer = recognizer,
            onlineSettingsStore = store,
        )
        viewModel.onMicrophonePermissionResult(true)

        viewModel.startLiveMode {}
        recognizer.finish("Guten Morgen")
        viewModel.translateLiveTranscript()

        assertTrue(viewModel.liveMode)
        assertEquals("Anna", viewModel.history.single().speakerName)
        assertEquals(Language.ENGLISH, viewModel.direction.source)
        assertEquals(listOf(Language.GERMAN, Language.ENGLISH), recognizer.startedLanguages)
        assertEquals(ConversationState.Listening, viewModel.state)
    }

    @Test
    fun autoSpeakFinishesBeforeLiveModeReopensTheMicrophone() = runTest {
        val recognizer = FakeSpeechRecognizer()
        val synthesizer = CompletingSpeechSynthesizer()
        val store = InMemorySettingsStore(OnlineTranslationSettings(apiKey = "key", autoSpeak = true))
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = SuccessfulCloudService,
            speechSynthesizer = synthesizer,
            speechRecognizer = recognizer,
            onlineSettingsStore = store,
        )
        viewModel.onMicrophonePermissionResult(true)

        viewModel.startLiveMode {}
        recognizer.finish("Guten Morgen")
        viewModel.translateLiveTranscript()

        assertEquals(ConversationState.Speaking, viewModel.state)
        assertEquals(1, recognizer.startedLanguages.size)
        assertEquals("Good morning", synthesizer.spokenText)

        synthesizer.finish()

        assertEquals(ConversationState.Listening, viewModel.state)
        assertEquals(listOf(Language.GERMAN, Language.ENGLISH), recognizer.startedLanguages)
    }

    @Test
    fun liveModeListensAgainAfterARecoverableRecognitionFailure() = runTest {
        val recognizer = FakeSpeechRecognizer()
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = SuccessfulCloudService,
            speechRecognizer = recognizer,
            onlineSettingsStore = InMemorySettingsStore(OnlineTranslationSettings(apiKey = "key")),
        )
        viewModel.onMicrophonePermissionResult(true)

        viewModel.startLiveMode {}
        recognizer.fail("The speech recognition service disconnected", recoverable = true)

        assertTrue(viewModel.liveMode)
        assertEquals(ConversationState.Listening, viewModel.state)
        assertEquals(listOf(Language.GERMAN, Language.GERMAN), recognizer.startedLanguages)

        recognizer.finish("Guten Morgen")
        viewModel.translateLiveTranscript()

        assertEquals("Good morning", viewModel.history.single().translatedText)
    }

    @Test
    fun liveModeStopsAfterRepeatedRecoverableFailures() = runTest {
        val recognizer = FakeSpeechRecognizer()
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = SuccessfulCloudService,
            speechRecognizer = recognizer,
            onlineSettingsStore = InMemorySettingsStore(OnlineTranslationSettings(apiKey = "key")),
        )
        viewModel.onMicrophonePermissionResult(true)

        viewModel.startLiveMode {}
        repeat(4) { recognizer.fail("The speech recognition service disconnected", recoverable = true) }

        assertFalse(viewModel.liveMode)
        assertEquals(
            ConversationState.Failure("The speech recognition service disconnected"),
            viewModel.state,
        )
        // Three retries on top of the initial start; the fourth failure ends the conversation.
        assertEquals(4, recognizer.startedLanguages.size)
    }

    @Test
    fun aSuccessfulTurnResetsTheRecoverableFailureBudget() = runTest {
        val recognizer = FakeSpeechRecognizer()
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = SuccessfulCloudService,
            speechRecognizer = recognizer,
            onlineSettingsStore = InMemorySettingsStore(OnlineTranslationSettings(apiKey = "key")),
        )
        viewModel.onMicrophonePermissionResult(true)

        viewModel.startLiveMode {}
        repeat(3) { recognizer.fail("No speech was recognised", recoverable = true) }
        recognizer.finish("Guten Morgen")
        viewModel.translateLiveTranscript()

        repeat(3) { recognizer.fail("No speech was recognised", recoverable = true) }

        assertTrue(viewModel.liveMode)
        assertEquals(ConversationState.Listening, viewModel.state)
    }

    @Test
    fun liveModeEndsOnAFatalRecognitionFailure() = runTest {
        val recognizer = FakeSpeechRecognizer()
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = SuccessfulCloudService,
            speechRecognizer = recognizer,
            onlineSettingsStore = InMemorySettingsStore(OnlineTranslationSettings(apiKey = "key")),
        )
        viewModel.onMicrophonePermissionResult(true)

        viewModel.startLiveMode {}
        recognizer.fail("Microphone audio could not be read")

        assertFalse(viewModel.liveMode)
        assertEquals(ConversationState.Failure("Microphone audio could not be read"), viewModel.state)
        assertEquals(1, recognizer.startedLanguages.size)
    }

    private object FixedLocalEngine : LocalTranslationEngine {
        override suspend fun translate(text: String, direction: TranslationDirection) = "local: $text"
    }

    private object SuccessfulCloudService : CloudTranslationService {
        override suspend fun translate(text: String, direction: TranslationDirection) =
            CloudTranslationResult.Success("Good morning")
    }

    private object FailedCloudService : CloudTranslationService {
        override suspend fun translate(text: String, direction: TranslationDirection) =
            CloudTranslationResult.Timeout
    }

    private object FailingTestCloudService : CloudTranslationService {
        override suspend fun translate(text: String, direction: TranslationDirection): CloudTranslationResult {
            error("The online service must not be called in offline-only mode")
        }
    }

    private class InMemorySettingsStore(
        private var settings: OnlineTranslationSettings = OnlineTranslationSettings(""),
    ) : OnlineTranslationSettingsStore {
        override fun load() = settings
        override fun save(
            apiKey: String,
            model: String,
            speechRate: Float,
            allowDeviceSpeechService: Boolean,
            autoSpeak: Boolean,
            germanSpeakerName: String,
            englishSpeakerName: String,
            baseUrl: String,
        ) {
            settings = OnlineTranslationSettings(
                apiKey = apiKey,
                model = model,
                speechRate = speechRate,
                allowDeviceSpeechService = allowDeviceSpeechService,
                autoSpeak = autoSpeak,
                germanSpeakerName = germanSpeakerName,
                englishSpeakerName = englishSpeakerName,
                baseUrl = normalizeBaseUrl(baseUrl).ifBlank { OnlineTranslationSettings.DEFAULT_BASE_URL },
            )
        }
        override fun clear() { settings = OnlineTranslationSettings("") }
    }

    private class FakeSpeechRecognizer : SpeechRecognizerPort {
        private var onFinalTranscript: ((String) -> Unit)? = null
        private var onError: ((SpeechRecognitionError) -> Unit)? = null
        val startedLanguages = mutableListOf<Language>()
        var cancelled = false

        override fun start(
            language: Language,
            allowDeviceSpeechService: Boolean,
            continuous: Boolean,
            onPartialTranscript: (String) -> Unit,
            onFinalTranscript: (String) -> Unit,
            onError: (SpeechRecognitionError) -> Unit,
        ) {
            startedLanguages += language
            this.onFinalTranscript = onFinalTranscript
            this.onError = onError
        }

        override fun stop() = Unit
        override fun cancel() { cancelled = true }
        fun finish(transcript: String) = requireNotNull(onFinalTranscript).invoke(transcript)

        fun fail(message: String, recoverable: Boolean = false) =
            requireNotNull(onError).invoke(SpeechRecognitionError(message, recoverable))
    }

    private class CompletingSpeechSynthesizer : SpeechSynthesizer {
        var spokenText = ""
        private var onDone: (() -> Unit)? = null

        override fun speak(text: String, language: Language, onDone: () -> Unit) {
            spokenText = text
            this.onDone = onDone
        }

        override fun setSpeechRate(rate: Float) = Unit
        override fun stop() = Unit
        fun finish() = requireNotNull(onDone).invoke()
    }
}
