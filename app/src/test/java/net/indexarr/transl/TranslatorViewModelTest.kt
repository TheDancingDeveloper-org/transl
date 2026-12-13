package net.indexarr.transl

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        assertTrue(viewModel.speakers.isEmpty())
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
        assertEquals(LiveCaptureMode.SPEECH_RECOGNIZER, viewModel.activeLiveCaptureMode)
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
        assertEquals(listOf("Good morning"), synthesizer.spokenTexts)

        synthesizer.finishNext()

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

    @Test
    fun openRouterLiveModeUsesSilentRoomAudioDiarizesMultipleSpeakersAndRenamesRetroactively() = runTest {
        val capture = FakeRoomAudioCapture()
        val recognizer = FakeSpeechRecognizer()
        val audioService = QueueingAudioCloudService(
            ArrayDeque(
                listOf(
                    CloudAudioTranslationResult.Success(
                        segments = listOf(
                            AudioTranslationSegment(
                                speakerId = "speaker_1",
                                speakerLabel = "Speaker 1",
                                voiceSummary = "warm female voice, German",
                                sourceLanguage = Language.GERMAN,
                                sourceText = "Hallo, komm rein!",
                                translatedText = "Hello, come in!",
                            ),
                            AudioTranslationSegment(
                                speakerId = "speaker_2",
                                speakerLabel = "Speaker 2",
                                voiceSummary = "deep male voice, German",
                                sourceLanguage = Language.GERMAN,
                                sourceText = "Danke dir!",
                                translatedText = "Thank you!",
                            ),
                        ),
                        updatedSpeakers = listOf(
                            SpeakerProfile("speaker_1", "Speaker 1", "warm female voice, German", Language.GERMAN),
                            SpeakerProfile("speaker_2", "Speaker 2", "deep male voice, German", Language.GERMAN),
                        ),
                    ),
                    CloudAudioTranslationResult.Success(
                        segments = listOf(
                            AudioTranslationSegment(
                                speakerId = "speaker_1",
                                speakerLabel = "Speaker 1",
                                voiceSummary = "warm female voice, German",
                                sourceLanguage = Language.ENGLISH,
                                sourceText = "Want some coffee?",
                                translatedText = "Möchtest du Kaffee?",
                            ),
                        ),
                        updatedSpeakers = listOf(
                            SpeakerProfile("speaker_1", "Speaker 1", "warm female voice, German", Language.GERMAN),
                        ),
                    ),
                ),
            ),
        )

        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = audioService,
            speechRecognizer = recognizer,
            roomAudioCapture = capture,
            onlineSettingsStore = InMemorySettingsStore(
                OnlineTranslationSettings(
                    apiKey = "or-key",
                    model = TranslationProviderPreset.OPENROUTER.defaultModel,
                    baseUrl = TranslationProviderPreset.OPENROUTER.baseUrl,
                ),
            ),
        )
        viewModel.onMicrophonePermissionResult(true)

        val emittedClips = mutableListOf<CapturedAudioClip>()
        viewModel.startLiveMode(onTranscript = {}, onAudioClip = { emittedClips += it })

        assertTrue(viewModel.liveMode)
        assertEquals(LiveCaptureMode.ROOM_AUDIO, viewModel.activeLiveCaptureMode)
        assertTrue(capture.started)
        assertTrue(recognizer.startedLanguages.isEmpty())

        val clip1 = CapturedAudioClip(WavEncoder.encodePcm16Mono(shortArrayOf(100, -100)), 800, 600)
        capture.emitClip(clip1)
        assertEquals(1, emittedClips.size)
        viewModel.translateLiveAudioClip(clip1)

        assertEquals(2, viewModel.history.size)
        assertEquals("Speaker 1", viewModel.history[0].speakerName)
        assertEquals("Speaker 2", viewModel.history[1].speakerName)
        assertEquals(Language.GERMAN, viewModel.history[0].direction.source)
        assertEquals(Language.GERMAN, viewModel.history[1].direction.source)
        assertEquals(2, viewModel.speakers.size)

        // Tap-to-rename Speaker 1 -> Anna updates chips, past turns, and next request context
        viewModel.renameSpeaker("speaker_1", "Anna")
        assertEquals("Anna", viewModel.speakers[0].displayName)
        assertEquals("Anna", viewModel.history[0].speakerName)
        assertEquals("Speaker 2", viewModel.history[1].speakerName)

        val clip2 = CapturedAudioClip(WavEncoder.encodePcm16Mono(shortArrayOf(200, -200)), 700, 500)
        capture.emitClip(clip2)
        viewModel.translateLiveAudioClip(clip2)

        assertEquals("Anna", audioService.lastSeenSpeakers.first().displayName)
        assertEquals(3, viewModel.history.size)
        assertEquals("Anna", viewModel.history[2].speakerName)
        assertEquals(Language.ENGLISH, viewModel.history[2].direction.source)
        assertEquals(Language.GERMAN, viewModel.history[2].direction.target)
        assertEquals(ConversationState.Listening, viewModel.state)
    }

    @Test
    fun roomAudioAutoSpeakPausesCaptureDuringPlaybackAndResumesAfterAllSegments() = runTest {
        val capture = FakeRoomAudioCapture()
        val synthesizer = CompletingSpeechSynthesizer()
        val audioService = QueueingAudioCloudService(
            ArrayDeque(
                listOf(
                    CloudAudioTranslationResult.Success(
                        segments = listOf(
                            AudioTranslationSegment(
                                speakerId = "speaker_1",
                                speakerLabel = "Speaker 1",
                                sourceLanguage = Language.GERMAN,
                                sourceText = "Guten Tag",
                                translatedText = "Good day",
                            ),
                            AudioTranslationSegment(
                                speakerId = "speaker_2",
                                speakerLabel = "Speaker 2",
                                sourceLanguage = Language.ENGLISH,
                                sourceText = "Hello",
                                translatedText = "Hallo",
                            ),
                        ),
                    ),
                ),
            ),
        )
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = audioService,
            speechSynthesizer = synthesizer,
            roomAudioCapture = capture,
            onlineSettingsStore = InMemorySettingsStore(
                OnlineTranslationSettings(
                    apiKey = "or-key",
                    model = TranslationProviderPreset.OPENROUTER.defaultModel,
                    baseUrl = TranslationProviderPreset.OPENROUTER.baseUrl,
                    autoSpeak = true,
                ),
            ),
        )
        viewModel.onMicrophonePermissionResult(true)

        viewModel.startLiveMode(onTranscript = {}, onAudioClip = {})
        val clip = CapturedAudioClip(WavEncoder.encodePcm16Mono(shortArrayOf(10, 20)), 600, 400)
        capture.emitClip(clip)
        viewModel.translateLiveAudioClip(clip)

        assertTrue(capture.paused)
        assertEquals(ConversationState.Speaking, viewModel.state)
        assertEquals(listOf("Good day"), synthesizer.spokenTexts)

        synthesizer.finishNext()
        assertTrue(capture.paused)
        assertEquals(listOf("Good day", "Hallo"), synthesizer.spokenTexts)

        synthesizer.finishNext()
        assertFalse(capture.paused)
        assertEquals(ConversationState.Listening, viewModel.state)
    }

    @Test
    fun roomAudioHandlesNoSpeechTransientFailuresAndUnsupportedErrorsCleanly() = runTest {
        val capture = FakeRoomAudioCapture()
        val audioService = QueueingAudioCloudService(
            ArrayDeque(
                listOf(
                    CloudAudioTranslationResult.NoSpeech,
                    CloudAudioTranslationResult.Timeout,
                    CloudAudioTranslationResult.Unsupported("Model rejected audio"),
                ),
            ),
        )
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = audioService,
            roomAudioCapture = capture,
            onlineSettingsStore = InMemorySettingsStore(
                OnlineTranslationSettings(
                    apiKey = "or-key",
                    model = TranslationProviderPreset.OPENROUTER.defaultModel,
                    baseUrl = TranslationProviderPreset.OPENROUTER.baseUrl,
                ),
            ),
        )
        viewModel.onMicrophonePermissionResult(true)
        viewModel.startLiveMode(onTranscript = {}, onAudioClip = {})

        val clip = CapturedAudioClip(WavEncoder.encodePcm16Mono(shortArrayOf(10, 20)), 600, 400)

        // 1. NoSpeech -> ignored, still listening
        capture.emitClip(clip)
        viewModel.translateLiveAudioClip(clip)
        assertTrue(viewModel.liveMode)
        assertTrue(viewModel.history.isEmpty())
        assertNull(viewModel.lastLiveNotice)
        assertEquals(ConversationState.Listening, viewModel.state)

        // 2. Transient timeout -> notice shown, still listening
        capture.emitClip(clip)
        viewModel.translateLiveAudioClip(clip)
        assertTrue(viewModel.liveMode)
        assertEquals("Online audio translation timed out", viewModel.lastLiveNotice)
        assertEquals(ConversationState.Listening, viewModel.state)

        // 3. Unsupported model -> stops room capture and surfaces error
        capture.emitClip(clip)
        viewModel.translateLiveAudioClip(clip)
        assertFalse(viewModel.liveMode)
        assertTrue(capture.stopped)
        assertEquals(ConversationState.Failure("Model rejected audio"), viewModel.state)
    }

    @Test
    fun pipelinedRoomAudioRequestsRunConcurrentlyAndCommitInStrictOrder() = runTest {
        val capture = FakeRoomAudioCapture()
        val firstGate = CompletableDeferred<CloudAudioTranslationResult>()
        val secondGate = CompletableDeferred<CloudAudioTranslationResult>()
        val gates = ArrayDeque(listOf(firstGate, secondGate))
        var startedCount = 0

        val concurrentService = object : CloudTranslationService {
            override fun supportsNativeAudio(): Boolean = true
            override suspend fun translate(text: String, direction: TranslationDirection) =
                CloudTranslationResult.Success("ok")
            override suspend fun translateAudio(
                audioWav: ByteArray,
                knownSpeakers: List<SpeakerProfile>,
                recentContext: List<TranslationResult>,
            ): CloudAudioTranslationResult {
                startedCount += 1
                return gates.removeFirst().await()
            }
        }

        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = concurrentService,
            roomAudioCapture = capture,
            onlineSettingsStore = InMemorySettingsStore(
                OnlineTranslationSettings(
                    apiKey = "or-key",
                    model = TranslationProviderPreset.OPENROUTER.defaultModel,
                    baseUrl = TranslationProviderPreset.OPENROUTER.baseUrl,
                ),
            ),
        )
        viewModel.onMicrophonePermissionResult(true)
        viewModel.startLiveMode(onTranscript = {}, onAudioClip = {})

        val clip1 = CapturedAudioClip(WavEncoder.encodePcm16Mono(shortArrayOf(10, 20)), 1_500, 1_200)
        val clip2 = CapturedAudioClip(WavEncoder.encodePcm16Mono(shortArrayOf(30, 40)), 1_500, 1_200)
        capture.emitClip(clip1)
        capture.emitClip(clip2)

        val job1 = launch { viewModel.translateLiveAudioClip(clip1) }
        val job2 = launch { viewModel.translateLiveAudioClip(clip2) }
        advanceUntilIdle()

        // Both HTTP requests must be in flight simultaneously (no serial mutex head-of-line stall)
        assertEquals(2, startedCount)
        assertEquals(2, viewModel.pendingAudioClips)

        // Complete Clip 2 BEFORE Clip 1 -> Clip 2 must wait in reorder buffer until Clip 1 arrives
        secondGate.complete(
            CloudAudioTranslationResult.Success(
                listOf(
                    AudioTranslationSegment(
                        speakerId = "speaker_1",
                        speakerLabel = "Speaker 1",
                        sourceLanguage = Language.GERMAN,
                        sourceText = "Zweiter Satz",
                        translatedText = "Second sentence",
                    ),
                ),
            ),
        )
        advanceUntilIdle()
        assertTrue("Second clip must not commit ahead of first clip", viewModel.history.isEmpty())

        // Now complete Clip 1 -> both commit in strict order [First, Second]
        firstGate.complete(
            CloudAudioTranslationResult.Success(
                listOf(
                    AudioTranslationSegment(
                        speakerId = "speaker_1",
                        speakerLabel = "Speaker 1",
                        sourceLanguage = Language.GERMAN,
                        sourceText = "Erster Satz",
                        translatedText = "First sentence",
                    ),
                ),
            ),
        )
        job1.join()
        job2.join()

        assertEquals(listOf("First sentence", "Second sentence"), viewModel.history.map { it.translatedText })
        assertEquals(0, viewModel.pendingAudioClips)
        assertEquals(ConversationState.Listening, viewModel.state)
    }

    @Test
    fun localSherpaPipelineShowsInstantPendingTranscriptCoalescesSameSpeakerAndTracksMetrics() = runTest {
        val sherpa = FakeLiveSpeechPipeline(initialStatus = SherpaModelStatus.Ready)
        val cloud = QueueingAutoTextCloudService(
            ArrayDeque(
                listOf(
                    CloudAutoTextResult.Success(Language.GERMAN, "I think we should"),
                    CloudAutoTextResult.Success(Language.GERMAN, "go home soon."),
                    CloudAutoTextResult.Success(Language.ENGLISH, "Gute Idee!"),
                ),
            ),
        )
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = cloud,
            liveSpeechPipeline = sherpa,
            onlineSettingsStore = InMemorySettingsStore(OnlineTranslationSettings(apiKey = "ds-key")),
        )
        viewModel.onMicrophonePermissionResult(true)

        val dispatched = mutableListOf<Pair<Long, RoomSpeechSegment>>()
        viewModel.startLiveMode(
            onTranscript = {},
            onAudioClip = {},
            onSpeechSegment = { id, seg -> dispatched += id to seg },
        )

        // Works with DeepSeek (non-audio) when local Sherpa model is ready!
        assertEquals(LiveCaptureMode.LOCAL_SHERPA_ASR, viewModel.activeLiveCaptureMode)
        assertTrue(sherpa.started)

        val seg1 = RoomSpeechSegment(
            transcript = "Ich glaube wir sollten",
            detectedLanguage = Language.GERMAN,
            speakerId = "speaker_1",
            speakerName = "Speaker 1",
            durationMs = 1_600L,
            asrLatencyMs = 310L,
            speakerEmbeddingLatencyMs = 38L,
            timestampMs = 10_000L,
            speakersSnapshot = listOf(SpeakerProfile("speaker_1", "Speaker 1", "On-device neural voice profile (1 clips)")),
        )
        sherpa.emitSegment(seg1)

        // Phase 1: source transcript appears IMMEDIATELY as pending before network returns
        assertEquals(1, viewModel.history.size)
        assertTrue(viewModel.history[0].isPendingTranslation)
        assertEquals("Ich glaube wir sollten", viewModel.history[0].sourceText)
        assertEquals("", viewModel.history[0].translatedText)
        assertEquals(310L, viewModel.lastAsrLatencyMs)
        assertEquals(1, dispatched.size)

        // Phase 2: cloud text translation fills the card in place
        viewModel.translateLiveSpeechSegment(dispatched[0].first, dispatched[0].second)
        assertEquals(1, viewModel.history.size)
        assertFalse(viewModel.history[0].isPendingTranslation)
        assertEquals("I think we should", viewModel.history[0].translatedText)
        assertEquals(Language.GERMAN, viewModel.speakers.single().primaryLanguage)

        // Same-speaker continuation with 2-word overlap -> deduped & coalesced into one growing bubble
        val seg2 = RoomSpeechSegment(
            transcript = "wir sollten bald nach Hause gehen.",
            detectedLanguage = Language.GERMAN,
            speakerId = "speaker_1",
            speakerName = "Speaker 1",
            durationMs = 1_800L,
            asrLatencyMs = 280L,
            speakerEmbeddingLatencyMs = 35L,
            timestampMs = 12_000L,
            speakersSnapshot = listOf(SpeakerProfile("speaker_1", "Speaker 1", "On-device neural voice profile (2 clips)")),
        )
        sherpa.emitSegment(seg2)
        assertEquals("bald nach Hause gehen.", dispatched[1].second.transcript)
        viewModel.translateLiveSpeechSegment(dispatched[1].first, dispatched[1].second)

        assertEquals(1, viewModel.history.size)
        assertEquals("Ich glaube wir sollten bald nach Hause gehen.", viewModel.history[0].sourceText)
        assertEquals("I think we should go home soon.", viewModel.history[0].translatedText)

        // Second speaker speaking English -> starts a new card
        val seg3 = RoomSpeechSegment(
            transcript = "Good idea!",
            detectedLanguage = Language.ENGLISH,
            speakerId = "speaker_2",
            speakerName = "Speaker 2",
            durationMs = 1_500L,
            asrLatencyMs = 190L,
            speakerEmbeddingLatencyMs = 41L,
            timestampMs = 13_200L,
            speakersSnapshot = listOf(
                SpeakerProfile("speaker_1", "Speaker 1"),
                SpeakerProfile("speaker_2", "Speaker 2"),
            ),
        )
        sherpa.emitSegment(seg3)
        viewModel.translateLiveSpeechSegment(dispatched[2].first, dispatched[2].second)

        assertEquals(2, viewModel.history.size)
        assertEquals("Speaker 2", viewModel.history[1].speakerName)
        assertEquals(Language.ENGLISH, viewModel.history[1].direction.source)
        assertEquals("Gute Idee!", viewModel.history[1].translatedText)

        // Renaming propagates to pipeline, speaker chips, and history
        viewModel.renameSpeaker("speaker_2", "Claire")
        assertEquals("Claire", sherpa.renamedSpeakers["speaker_2"])
        assertEquals("Claire", viewModel.history[1].speakerName)
    }

    @Test
    fun localSherpaPipelineFallsBackToOfflineAndPausesDuringAutoSpeakAndDeletesModels() = runTest {
        val sherpa = FakeLiveSpeechPipeline(initialStatus = SherpaModelStatus.Ready)
        val synthesizer = CompletingSpeechSynthesizer()
        val viewModel = TranslatorViewModel(
            localEngine = FixedLocalEngine,
            cloudService = FailedCloudService,
            speechSynthesizer = synthesizer,
            liveSpeechPipeline = sherpa,
            onlineSettingsStore = InMemorySettingsStore(OnlineTranslationSettings(apiKey = "key", autoSpeak = true)),
        )
        viewModel.onMicrophonePermissionResult(true)

        var lastEntryId = 0L
        var lastSegment: RoomSpeechSegment? = null
        viewModel.startLiveMode(
            onTranscript = {},
            onAudioClip = {},
            onSpeechSegment = { id, seg ->
                lastEntryId = id
                lastSegment = seg
            },
        )

        sherpa.emitSegment(
            RoomSpeechSegment(
                transcript = "Guten Abend",
                detectedLanguage = Language.GERMAN,
                speakerId = "speaker_1",
                speakerName = "Speaker 1",
                durationMs = 1_500L,
                asrLatencyMs = 240L,
                speakerEmbeddingLatencyMs = 30L,
                timestampMs = 5_000L,
                speakersSnapshot = listOf(SpeakerProfile("speaker_1", "Speaker 1")),
            ),
        )
        viewModel.translateLiveSpeechSegment(lastEntryId, requireNotNull(lastSegment))

        // Cloud failed -> offline backup fills the card and pauses pipeline during TTS
        assertEquals(TranslationOrigin.OFFLINE_BACKUP, viewModel.history.single().origin)
        assertEquals("local: Guten Abend", viewModel.history.single().translatedText)
        assertTrue(sherpa.paused)
        assertEquals(ConversationState.Speaking, viewModel.state)

        synthesizer.finishNext()
        assertFalse(sherpa.paused)
        assertEquals(ConversationState.Listening, viewModel.state)

        // Deleting local data clears downloaded speech models too
        viewModel.deleteLocalData()
        assertTrue(sherpa.deletedModels)
        assertEquals(SherpaModelStatus.NotDownloaded, viewModel.sherpaModelStatus)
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

    private class QueueingAudioCloudService(
        private val responses: ArrayDeque<CloudAudioTranslationResult>,
    ) : CloudTranslationService {
        var lastSeenSpeakers: List<SpeakerProfile> = emptyList()

        override fun supportsNativeAudio(): Boolean = true

        override suspend fun translate(text: String, direction: TranslationDirection): CloudTranslationResult =
            CloudTranslationResult.Success("ok")

        override suspend fun translateAudio(
            audioWav: ByteArray,
            knownSpeakers: List<SpeakerProfile>,
            recentContext: List<TranslationResult>,
        ): CloudAudioTranslationResult {
            lastSeenSpeakers = knownSpeakers
            return responses.removeFirst()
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

    private class FakeRoomAudioCapture : RoomAudioCapturePort {
        private var onClipReady: ((CapturedAudioClip) -> Unit)? = null
        var started = false
        var paused = false
        var stopped = false

        override fun start(
            onClipReady: (CapturedAudioClip) -> Unit,
            onSpeechActivity: (isSpeaking: Boolean, level: Float) -> Unit,
            onError: (String) -> Unit,
        ) {
            started = true
            stopped = false
            paused = false
            this.onClipReady = onClipReady
        }

        override fun pause() { paused = true }
        override fun resume() { paused = false }
        override fun stop() { stopped = true }
        fun emitClip(clip: CapturedAudioClip) = requireNotNull(onClipReady).invoke(clip)
    }

    private class QueueingAutoTextCloudService(
        private val responses: ArrayDeque<CloudAutoTextResult>,
    ) : CloudTranslationService {
        override suspend fun translate(text: String, direction: TranslationDirection) =
            CloudTranslationResult.Success("ok")

        override suspend fun translateAutoText(
            text: String,
            suggestedSourceLanguage: Language,
            recentContext: List<TranslationResult>,
        ): CloudAutoTextResult = responses.removeFirst()
    }

    @Test
    fun localSherpaSegmentIsRecordedWithAudioAndTranslationMetadata() = runTest {
        val root = java.nio.file.Files.createTempDirectory("transl-vm-rec").toFile()
        try {
            val recorder = DiskConversationRecorder(
                rootDir = root,
                settingsStore = InMemoryRecordingSettingsStore(RecordingSettings(recordingEnabled = true)),
                s3Client = ConversationRecordingTest.FakeS3(),
                ioExecutor = { it.run() },
            )
            val sherpa = FakeLiveSpeechPipeline(initialStatus = SherpaModelStatus.Ready)
            val viewModel = TranslatorViewModel(
                localEngine = FixedLocalEngine,
                cloudService = FailedCloudService,
                liveSpeechPipeline = sherpa,
                onlineSettingsStore = InMemorySettingsStore(OnlineTranslationSettings(apiKey = "key")),
                recorder = recorder,
            )
            viewModel.onMicrophonePermissionResult(true)
            var entryId = 0L
            var dispatched: RoomSpeechSegment? = null
            viewModel.startLiveMode(onTranscript = {}, onAudioClip = {}, onSpeechSegment = { id, seg ->
                entryId = id
                dispatched = seg
            })
            assertTrue(recorder.status.value.activeConversationId != null)

            sherpa.emitSegment(
                RoomSpeechSegment(
                    transcript = "Guten Abend",
                    detectedLanguage = Language.GERMAN,
                    speakerId = "speaker_1",
                    speakerName = "Speaker 1",
                    durationMs = 1_500L,
                    asrLatencyMs = 240L,
                    speakerEmbeddingLatencyMs = 30L,
                    timestampMs = 5_000L,
                    speakersSnapshot = listOf(SpeakerProfile("speaker_1", "Speaker 1")),
                    audioSamples = FloatArray(1_600) { 0.1f },
                ),
            )
            viewModel.translateLiveSpeechSegment(entryId, requireNotNull(dispatched))

            val item = recorder.queuedItems().single()
            assertEquals(44 + 1_600 * 2, item.wav.length().toInt())
            val json = org.json.JSONObject(item.json.readText())
            assertEquals("LOCAL_SHERPA_ASR", json.getString("capture_mode"))
            val turn = json.getJSONObject("translation").getJSONArray("turns").getJSONObject(0)
            assertEquals("local: Guten Abend", turn.getString("translated_text"))
            assertEquals("OFFLINE_BACKUP", turn.getString("origin"))

            viewModel.stopLiveMode()
            assertNull(recorder.status.value.activeConversationId)
        } finally {
            root.deleteRecursively()
        }
    }

    private class FakeLiveSpeechPipeline(
        initialStatus: SherpaModelStatus = SherpaModelStatus.NotDownloaded,
    ) : LiveSpeechPipelinePort {
        private var status: SherpaModelStatus = initialStatus
        private var onSegmentReady: ((RoomSpeechSegment) -> Unit)? = null
        var started = false
        var paused = false
        var stopped = false
        var deletedModels = false
        val renamedSpeakers = mutableMapOf<String, String>()

        override fun modelStatus(): SherpaModelStatus = status

        override suspend fun ensureModelsReady(onProgress: (SherpaModelStatus) -> Unit): Boolean {
            status = SherpaModelStatus.Ready
            onProgress(status)
            return true
        }

        override fun start(
            onSegmentReady: (RoomSpeechSegment) -> Unit,
            onSpeechActivity: (isSpeaking: Boolean, level: Float) -> Unit,
            onError: (String) -> Unit,
        ) {
            started = true
            paused = false
            stopped = false
            this.onSegmentReady = onSegmentReady
        }

        override fun pause() { paused = true }
        override fun resume() { paused = false }
        override fun stop() { stopped = true }
        override fun renameSpeaker(speakerId: String, newName: String) {
            renamedSpeakers[speakerId] = newName
        }
        override fun resetSpeakers() = Unit
        override fun deleteDownloadedModels() {
            deletedModels = true
            status = SherpaModelStatus.NotDownloaded
        }
        fun emitSegment(segment: RoomSpeechSegment) = requireNotNull(onSegmentReady).invoke(segment)
    }

    private class CompletingSpeechSynthesizer : SpeechSynthesizer {
        val spokenTexts = mutableListOf<String>()
        private val pendingCallbacks = ArrayDeque<() -> Unit>()

        override fun speak(text: String, language: Language, onDone: () -> Unit) {
            spokenTexts += text
            pendingCallbacks.addLast(onDone)
        }

        override fun setSpeechRate(rate: Float) = Unit
        override fun stop() { pendingCallbacks.clear() }
        fun finishNext() = pendingCallbacks.removeFirst().invoke()
    }
}
