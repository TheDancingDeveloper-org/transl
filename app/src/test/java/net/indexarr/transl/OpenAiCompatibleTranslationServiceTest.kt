package net.indexarr.transl

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiCompatibleTranslationServiceTest {
    @Test
    fun makesAnOpenAiCompatibleTranslationRequest() = runTest {
        val transport = RecordingTransport(
            HttpResponse(200, """{"choices":[{"message":{"content":"Good morning"}}]}"""),
        )
        val service = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(OnlineTranslationSettings("test-key", "test-model")),
            transport = transport,
        )

        val result = service.translate("Guten Morgen", TranslationDirection())

        assertEquals(CloudTranslationResult.Success("Good morning"), result)
        assertEquals("https://api.theclawbay.com/v1/chat/completions", transport.url)
        assertEquals("Bearer test-key", transport.headers["Authorization"])
        assertTrue(transport.body.contains("\"model\":\"test-model\""))
        assertTrue(transport.body.contains("\"content\":\"Guten Morgen\""))
        assertTrue(transport.body.contains("Translate the user's German text"))
    }

    @Test
    fun mapsHttpFailureToARecoverableResult() = runTest {
        val service = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(OnlineTranslationSettings("test-key", "test-model")),
            transport = RecordingTransport(HttpResponse(401, "{}")),
        )

        val result = service.translate("Guten Morgen", TranslationDirection())

        assertEquals(CloudTranslationResult.Failure("Online translation returned HTTP 401"), result)
    }

    @Test
    fun refusesRequestsUntilSettingsAreComplete() = runTest {
        val transport = RecordingTransport(HttpResponse(200, "{}"))
        val service = OpenAiCompatibleTranslationService(
            settingsStore = FixedSettingsStore(OnlineTranslationSettings("")),
            transport = transport,
        )

        val result = service.translate("Guten Morgen", TranslationDirection())

        assertEquals(CloudTranslationResult.Failure("Online translation needs an API key and model"), result)
        assertTrue(transport.url.isEmpty())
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
