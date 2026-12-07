package net.indexarr.transl

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

class OpenAiCompatibleTranslationServiceTest {
    @Test
    fun defaultsToDirectDeepSeekEndpointAndModel() = runTest {
        val transport = RecordingTransport(
            HttpResponse(200, """{"choices":[{"message":{"content":"Good morning"}}]}"""),
        )
        val service = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(OnlineTranslationSettings("ds-key")),
            transport = transport,
        )

        val result = service.translate("Guten Morgen", TranslationDirection())

        assertEquals(CloudTranslationResult.Success("Good morning"), result)
        assertEquals("https://api.deepseek.com/v1/chat/completions", transport.url)
        assertEquals("Bearer ds-key", transport.headers["Authorization"])
        assertNull(transport.headers["X-Title"])
        assertFalse(JSONObject(transport.body).has("reasoning"))
        assertTrue(transport.body.contains("\"model\":\"deepseek-chat\""))
        assertTrue(transport.body.contains("\"content\":\"Guten Morgen\""))
        assertTrue(transport.body.contains("Translate the user's German text"))
    }

    @Test
    fun supportsOpenRouterPresetAndAddsTitleHeader() = runTest {
        val transport = RecordingTransport(
            HttpResponse(200, """{"choices":[{"message":{"content":"Good morning"}}]}"""),
        )
        val service = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(
                OnlineTranslationSettings(
                    apiKey = "or-key",
                    model = TranslationProviderPreset.OPENROUTER.defaultModel,
                    baseUrl = TranslationProviderPreset.OPENROUTER.baseUrl,
                ),
            ),
            transport = transport,
        )

        val result = service.translate("Guten Morgen", TranslationDirection())

        assertEquals(CloudTranslationResult.Success("Good morning"), result)
        assertEquals("https://openrouter.ai/api/v1/chat/completions", transport.url)
        assertEquals("Bearer or-key", transport.headers["Authorization"])
        assertEquals("Transl", transport.headers["X-Title"])
        assertTrue(transport.body.contains("\"model\":\"google/gemini-3.1-flash-lite\""))
    }

    @Test
    fun normalizesCustomBaseUrlWhenFullCompletionsPathIsPasted() = runTest {
        val transport = RecordingTransport(
            HttpResponse(200, """{"choices":[{"message":{"content":"Hello"}}]}"""),
        )
        val service = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(
                OnlineTranslationSettings(
                    apiKey = "custom-key",
                    model = "my-model",
                    baseUrl = "https://gateway.example.com/v1/chat/completions/",
                ),
            ),
            transport = transport,
        )

        val result = service.translate("Hallo", TranslationDirection())

        assertEquals(CloudTranslationResult.Success("Hello"), result)
        assertEquals("https://gateway.example.com/v1/chat/completions", transport.url)
    }

    @Test
    fun mapsHttpFailureWithApiMessageToRecoverableResult() = runTest {
        val service = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(OnlineTranslationSettings("test-key", "test-model")),
            transport = RecordingTransport(
                HttpResponse(401, """{"error":{"message":"Invalid API key"}}"""),
            ),
        )

        val result = service.translate("Guten Morgen", TranslationDirection())

        assertEquals(
            CloudTranslationResult.Failure("Online translation returned HTTP 401: Invalid API key"),
            result,
        )
    }

    @Test
    fun surfacesHttp200ErrorPayloadCleanly() = runTest {
        val service = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(OnlineTranslationSettings("test-key", "test-model")),
            transport = RecordingTransport(
                HttpResponse(200, """{"error":{"message":"Model not found"}}"""),
            ),
        )

        val result = service.translate("Guten Morgen", TranslationDirection())

        assertEquals(
            CloudTranslationResult.Failure("Online translation error: Model not found"),
            result,
        )
    }

    @Test
    fun handlesUnicodeAndTruncatedEscapesSafely() = runTest {
        val transport = RecordingTransport(
            HttpResponse(200, """{"choices":[{"message":{"content":"Sch\u00f6n \u00df"}}]}"""),
        )
        val service = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(OnlineTranslationSettings("test-key", "test-model")),
            transport = transport,
        )

        val result = service.translate("Nice", TranslationDirection(Language.ENGLISH, Language.GERMAN))

        assertEquals(CloudTranslationResult.Success("Schön ß"), result)
    }

    @Test
    fun refusesRequestsUntilSettingsAreCompleteOrBaseUrlIsValid() = runTest {
        val transport = RecordingTransport(HttpResponse(200, "{}"))
        val missingKey = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(OnlineTranslationSettings("")),
            transport = transport,
        )
        val badUrl = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(OnlineTranslationSettings("k", "m", baseUrl = "not-a-url")),
            transport = transport,
        )

        assertEquals(
            CloudTranslationResult.Failure("Online translation needs an API key and model"),
            missingKey.translate("Guten Morgen", TranslationDirection()),
        )
        assertEquals(
            CloudTranslationResult.Failure("Online translation needs a valid http(s) API base URL"),
            badUrl.translate("Guten Morgen", TranslationDirection()),
        )
        assertTrue(transport.url.isEmpty())
    }

    @Test
    fun testConnectionUsesSuppliedDraftSettingsWithoutSavingFirst() = runTest {
        val transport = RecordingTransport(
            HttpResponse(200, """{"choices":[{"message":{"content":"Hello"}}]}"""),
        )
        val service = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(OnlineTranslationSettings("")),
            transport = transport,
        )

        val result = service.testConnection(
            OnlineTranslationSettings(
                apiKey = "draft-key",
                model = "deepseek/deepseek-v4-flash",
                baseUrl = "https://openrouter.ai/api/v1",
            ),
        )

        assertEquals(CloudTranslationResult.Success("Hello"), result)
        assertEquals("https://openrouter.ai/api/v1/chat/completions", transport.url)
        assertEquals("Bearer draft-key", transport.headers["Authorization"])
    }

    @Test
    fun presetMatchingRecognizesDeepSeekOpenRouterAndCustom() {
        assertEquals(TranslationProviderPreset.DEEPSEEK, TranslationProviderPreset.matching("https://api.deepseek.com/v1/"))
        assertEquals(
            TranslationProviderPreset.OPENROUTER,
            TranslationProviderPreset.matching("https://openrouter.ai/api/v1/chat/completions"),
        )
        assertEquals(
            TranslationProviderPreset.CUSTOM,
            TranslationProviderPreset.matching("https://api.theclawbay.com/v1"),
        )
        assertFalse(OnlineTranslationSettings("", baseUrl = "ftp://example.com").hasValidBaseUrl)
    }

    @Test
    fun nativeAudioCapabilityDetectsAudioCapableOpenRouterModelsAndExcludesDeepSeek() {
        assertTrue(
            supportsNativeAudioInput(
                TranslationProviderPreset.OPENROUTER.baseUrl,
                TranslationProviderPreset.OPENROUTER.defaultModel,
            ),
        )
        assertTrue(supportsNativeAudioInput("https://openrouter.ai/api/v1", "openai/gpt-4o-audio-preview"))
        assertFalse(supportsNativeAudioInput("https://api.deepseek.com/v1", "deepseek-chat"))
        assertFalse(supportsNativeAudioInput("https://api.deepseek.com/v1", "google/gemini-3.1-flash-lite"))
        assertFalse(supportsNativeAudioInput("https://openrouter.ai/api/v1", "deepseek/deepseek-v4-flash"))
        assertFalse(supportsNativeAudioInput("https://openrouter.ai/api/v1", "tencent/hy-mt2-30b-a3b"))
    }

    @Test
    fun translateAudioSendsOpenRouterInputAudioPayloadAndParsesMultiSpeakerSegments() = runTest {
        val wav = WavEncoder.encodePcm16Mono(shortArrayOf(100, -100, 200, -200))
        val innerJson = JSONObject().put(
            "segments",
            org.json.JSONArray()
                .put(
                    JSONObject()
                        .put("speaker_id", "speaker_1")
                        .put("speaker_label", "Speaker 1")
                        .put("voice_summary", "warm mid-pitch female voice, German")
                        .put("source_language", "de")
                        .put("source_text", "Wollen wir gleich essen?")
                        .put("translated_text", "Shall we eat soon?"),
                )
                .put(
                    JSONObject()
                        .put("speaker_id", "speaker_2")
                        .put("speaker_label", "Speaker 2")
                        .put("voice_summary", "deep male voice, German")
                        .put("source_language", "de-DE")
                        .put("source_text", "Ja, ich habe schon Hunger.")
                        .put("translated_text", "Yes, I'm already hungry."),
                )
                .put(
                    JSONObject()
                        .put("speaker_id", "speaker_3")
                        .put("speaker_label", "Speaker 3")
                        .put("voice_summary", "bright English voice")
                        .put("source_language", "en")
                        .put("source_text", "Sounds great to me!")
                        .put("translated_text", "Klingt super für mich!"),
                ),
        ).toString()
        val apiResponse = JSONObject()
            .put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject().put("content", innerJson))))
            .toString()

        val transport = RecordingTransport(HttpResponse(200, apiResponse))
        val service = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(
                OnlineTranslationSettings(
                    apiKey = "or-key",
                    model = TranslationProviderPreset.OPENROUTER.defaultModel,
                    baseUrl = TranslationProviderPreset.OPENROUTER.baseUrl,
                ),
            ),
            transport = transport,
        )

        val knownSpeakers = listOf(
            SpeakerProfile(
                id = "speaker_1",
                displayName = "Anna",
                voiceSummary = "warm female voice",
                primaryLanguage = Language.GERMAN,
            ),
        )
        val recent = listOf(
            TranslationResult(
                sourceText = "Hallo zusammen",
                translatedText = "Hello everyone",
                direction = TranslationDirection(Language.GERMAN, Language.ENGLISH),
                origin = TranslationOrigin.ONLINE,
                speakerName = "Anna",
                speakerId = "speaker_1",
            ),
        )

        assertTrue(service.supportsNativeAudio())
        val result = service.translateAudio(wav, knownSpeakers, recent)

        assertEquals("https://openrouter.ai/api/v1/chat/completions", transport.url)
        assertEquals("Transl", transport.headers["X-Title"])

        // Verify request payload shape
        val sentJson = JSONObject(transport.body)
        assertEquals("google/gemini-3.1-flash-lite", sentJson.getString("model"))
        assertFalse(sentJson.getJSONObject("reasoning").getBoolean("enabled"))
        val userContent = sentJson.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        assertEquals("text", userContent.getJSONObject(0).getString("type"))
        assertTrue(userContent.getJSONObject(0).getString("text").contains("name=\"Anna\""))
        assertTrue(userContent.getJSONObject(0).getString("text").contains("Hallo zusammen"))
        val audioPart = userContent.getJSONObject(1)
        assertEquals("input_audio", audioPart.getString("type"))
        assertEquals("wav", audioPart.getJSONObject("input_audio").getString("format"))
        assertEquals(WavEncoder.encodeBase64(wav), audioPart.getJSONObject("input_audio").getString("data"))

        // Verify parsed multi-speaker result preserves renamed speaker_1 ("Anna")
        val success = result as CloudAudioTranslationResult.Success
        assertEquals(3, success.segments.size)
        assertEquals("Anna", success.segments[0].speakerLabel)
        assertEquals("speaker_1", success.segments[0].speakerId)
        assertEquals(Language.GERMAN, success.segments[0].sourceLanguage)
        assertEquals(Language.ENGLISH, success.segments[0].targetLanguage)

        assertEquals("Speaker 2", success.segments[1].speakerLabel)
        assertEquals(Language.GERMAN, success.segments[1].sourceLanguage)

        assertEquals("Speaker 3", success.segments[2].speakerLabel)
        assertEquals(Language.ENGLISH, success.segments[2].sourceLanguage)
        assertEquals(Language.GERMAN, success.segments[2].targetLanguage)
        assertEquals(3, success.updatedSpeakers.size)
        assertEquals("warm mid-pitch female voice, German", success.updatedSpeakers[0].voiceSummary)
    }

    @Test
    fun parseAudioTranslationHandlesMarkdownFencesNullFieldsAndNoSpeech() {
        val service = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(
                OnlineTranslationSettings(
                    apiKey = "or-key",
                    model = TranslationProviderPreset.OPENROUTER.defaultModel,
                    baseUrl = TranslationProviderPreset.OPENROUTER.baseUrl,
                ),
            ),
        )

        val fenced = """
            ```json
            {"segments":[{"speaker_id":"speaker_2","speaker_label":null,"voice_summary":null,"source_language":"en","source_text":"Hi there","translated_text":"Hallo"}]}
            ```
        """.trimIndent()
        val parsed = service.parseAudioTranslationContent(fenced, emptyList()) as CloudAudioTranslationResult.Success
        assertEquals(1, parsed.segments.size)
        assertEquals("Speaker 2", parsed.segments[0].speakerLabel)
        assertEquals("", parsed.segments[0].voiceSummary)

        val empty = service.parseAudioTranslationContent("""{"segments":[]}""", emptyList())
        assertEquals(CloudAudioTranslationResult.NoSpeech, empty)
    }

    @Test
    fun translateAudioReturnsUnsupportedOnDeepSeekOrUnsupportedHttpErrorAndMapsTimeout() = runTest {
        val wav = WavEncoder.encodePcm16Mono(shortArrayOf(10, 20))

        val deepSeekService = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(OnlineTranslationSettings("ds-key")),
            transport = RecordingTransport(HttpResponse(200, "{}")),
        )
        assertFalse(deepSeekService.supportsNativeAudio())
        assertTrue(deepSeekService.translateAudio(wav, emptyList(), emptyList()) is CloudAudioTranslationResult.Unsupported)

        val rejectedAudio = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(
                OnlineTranslationSettings(
                    apiKey = "or-key",
                    model = TranslationProviderPreset.OPENROUTER.defaultModel,
                    baseUrl = TranslationProviderPreset.OPENROUTER.baseUrl,
                ),
            ),
            transport = RecordingTransport(
                HttpResponse(400, """{"error":{"message":"input_audio modality is unsupported"}}"""),
            ),
        )
        assertTrue(rejectedAudio.translateAudio(wav, emptyList(), emptyList()) is CloudAudioTranslationResult.Unsupported)

        val timeoutService = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(
                OnlineTranslationSettings(
                    apiKey = "or-key",
                    model = TranslationProviderPreset.OPENROUTER.defaultModel,
                    baseUrl = TranslationProviderPreset.OPENROUTER.baseUrl,
                ),
            ),
            transport = object : HttpTransport {
                override suspend fun post(url: String, headers: Map<String, String>, body: String): HttpResponse {
                    throw SocketTimeoutException("read timed out")
                }
            },
        )
        assertEquals(CloudAudioTranslationResult.Timeout, timeoutService.translateAudio(wav, emptyList(), emptyList()))
    }

    @Test
    fun sendsMaxTokensAndSupportsAutoTextTranslationWithLanguageDetection() = runTest {
        val innerJson = JSONObject()
            .put("source_language", "de")
            .put("translated_text", "Welcome to our podcast!")
            .toString()
        val apiResponse = JSONObject()
            .put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject().put("content", innerJson))))
            .toString()
        val transport = RecordingTransport(HttpResponse(200, apiResponse))
        val service = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(
                OnlineTranslationSettings(
                    apiKey = "or-key",
                    model = TranslationProviderPreset.OPENROUTER.defaultModel,
                    baseUrl = TranslationProviderPreset.OPENROUTER.baseUrl,
                ),
            ),
            transport = transport,
        )

        val result = service.translateAutoText(
            text = "Willkommen zu unserem Podcast!",
            suggestedSourceLanguage = Language.ENGLISH,
            recentContext = emptyList(),
        )

        assertEquals(
            CloudAutoTextResult.Success(Language.GERMAN, "Welcome to our podcast!"),
            result,
        )
        val sent = JSONObject(transport.body)
        assertEquals(256, sent.getInt("max_tokens"))
        assertFalse(sent.getJSONObject("reasoning").getBoolean("enabled"))
    }

    @Test
    fun retriesOnceOnOpenRouter402InFlightBudgetExhaustedAndOnMandatoryReasoning400() = runTest {
        val budgetTransport = SequenceTransport(
            ArrayDeque(
                listOf(
                    HttpResponse(
                        402,
                        """{"error":{"message":"in_flight_budget_exhausted: too many concurrent requests"}}""",
                    ),
                    HttpResponse(200, """{"choices":[{"message":{"content":"Good morning"}}]}"""),
                ),
            ),
        )
        val budgetService = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(
                OnlineTranslationSettings(
                    apiKey = "or-key",
                    model = TranslationProviderPreset.OPENROUTER.defaultModel,
                    baseUrl = TranslationProviderPreset.OPENROUTER.baseUrl,
                ),
            ),
            transport = budgetTransport,
        )

        val budgetResult = budgetService.translate("Guten Morgen", TranslationDirection())
        assertEquals(CloudTranslationResult.Success("Good morning"), budgetResult)
        assertEquals(2, budgetTransport.bodies.size)
        assertEquals(512, JSONObject(budgetTransport.bodies[0]).getInt("max_tokens"))

        val reasoningTransport = SequenceTransport(
            ArrayDeque(
                listOf(
                    HttpResponse(400, """{"error":{"message":"Reasoning is mandatory for this model"}}"""),
                    HttpResponse(200, """{"choices":[{"message":{"content":"Good evening"}}]}"""),
                ),
            ),
        )
        val reasoningService = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(
                OnlineTranslationSettings(
                    apiKey = "or-key",
                    model = "google/gemini-3.5-flash-lite",
                    baseUrl = TranslationProviderPreset.OPENROUTER.baseUrl,
                ),
            ),
            transport = reasoningTransport,
        )

        val reasoningResult = reasoningService.translate("Guten Abend", TranslationDirection())
        assertEquals(CloudTranslationResult.Success("Good evening"), reasoningResult)
        assertEquals(2, reasoningTransport.bodies.size)
        assertTrue(JSONObject(reasoningTransport.bodies[0]).has("reasoning"))
        assertFalse(JSONObject(reasoningTransport.bodies[1]).has("reasoning"))
    }

    private class FixedSettingsStore(private val settings: OnlineTranslationSettings) : OnlineTranslationSettingsStore {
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
        ) = Unit
        override fun clear() = Unit
    }

    private class RecordingTransport(private val response: HttpResponse) : HttpTransport {
        var url = ""
        var headers = emptyMap<String, String>()
        var body = ""

        override suspend fun post(url: String, headers: Map<String, String>, body: String): HttpResponse {
            this.url = url
            this.headers = headers
            this.body = body
            return response
        }
    }

    private class SequenceTransport(private val responses: ArrayDeque<HttpResponse>) : HttpTransport {
        val bodies = mutableListOf<String>()

        override suspend fun post(url: String, headers: Map<String, String>, body: String): HttpResponse {
            bodies += body
            return responses.removeFirst()
        }
    }
}
