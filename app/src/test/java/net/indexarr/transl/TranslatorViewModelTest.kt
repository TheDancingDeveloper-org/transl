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

        viewModel.saveOnlineSettings("key", "model-id", 1.25f, allowDeviceSpeechService = true)

        assertEquals(OnlineTranslationSettings("key", "model-id", 1.25f, true), viewModel.onlineSettings)
        assertFalse(viewModel.showSettings)
    }

    @Test
    fun deletingLocalDataClearsCredentialsAndConversationData() = runTest {
        val store = InMemorySettingsStore()
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = SuccessfulCloudService,
            onlineSettingsStore = store,
        )
        viewModel.saveOnlineSettings("key", "model-id", 1.0f, allowDeviceSpeechService = false)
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

    private class InMemorySettingsStore : OnlineTranslationSettingsStore {
        private var settings = OnlineTranslationSettings("")
        override fun load() = settings
        override fun save(
            apiKey: String,
            model: String,
            speechRate: Float,
            allowDeviceSpeechService: Boolean,
        ) {
            settings = OnlineTranslationSettings(apiKey, model, speechRate, allowDeviceSpeechService)
        }
        override fun clear() { settings = OnlineTranslationSettings("") }
    }

    private class FakeSpeechRecognizer : SpeechRecognizerPort {
        private var onFinalTranscript: ((String) -> Unit)? = null
        private var onError: ((String) -> Unit)? = null

        override fun start(
            language: Language,
            allowDeviceSpeechService: Boolean,
            onPartialTranscript: (String) -> Unit,
            onFinalTranscript: (String) -> Unit,
            onError: (String) -> Unit,
        ) {
            this.onFinalTranscript = onFinalTranscript
            this.onError = onError
        }

        override fun stop() = Unit
        override fun cancel() = Unit
        fun finish(transcript: String) = requireNotNull(onFinalTranscript).invoke(transcript)
        fun fail(message: String) = requireNotNull(onError).invoke(message)
    }
}
