package net.indexarr.transl

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
