package net.indexarr.transl

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class TranslationProviderPreset(
    val label: String,
    val baseUrl: String,
    val defaultModel: String,
    val helperText: String,
) {
    DEEPSEEK(
        label = "DeepSeek",
        baseUrl = "https://api.deepseek.com/v1",
        defaultModel = "deepseek-chat",
        helperText = "Direct DeepSeek API subscription (deepseek-chat; text-only, uses on-device or phone speech recognition).",
    ),
    OPENROUTER(
        label = "OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "google/gemini-3.1-flash-lite",
        helperText = "OpenRouter gateway (recommended for live multi-speaker rooms). Default: google/gemini-3.1-flash-lite with native audio diarization.",
    ),
    CUSTOM(
        label = "Custom",
        baseUrl = "",
        defaultModel = "",
        helperText = "Any OpenAI-compatible /v1 endpoint and model ID.",
    );

    companion object {
        fun matching(baseUrl: String): TranslationProviderPreset {
            val normalized = normalizeBaseUrl(baseUrl)
            return when {
                normalized.equals(DEEPSEEK.baseUrl, ignoreCase = true) -> DEEPSEEK
                normalized.equals(OPENROUTER.baseUrl, ignoreCase = true) -> OPENROUTER
                else -> CUSTOM
            }
        }
    }
}

fun normalizeBaseUrl(raw: String): String {
    var trimmed = raw.trim().trimEnd('/')
    if (trimmed.endsWith("/chat/completions", ignoreCase = true)) {
        trimmed = trimmed.dropLast("/chat/completions".length).trimEnd('/')
    }
    return trimmed
}

/**
 * Returns true when the configured endpoint and model accept OpenAI-compatible `input_audio`
 * content blocks (e.g., Gemini Flash / Flash Lite or audio-native models via OpenRouter).
 * Direct DeepSeek (`api.deepseek.com`) is text-only and always returns false.
 */
fun supportsNativeAudioInput(baseUrl: String, model: String): Boolean {
    val normalizedBase = normalizeBaseUrl(baseUrl)
    val lowerModel = model.trim().lowercase()
    if (lowerModel.isBlank()) return false
    if (normalizedBase.contains("api.deepseek.com", ignoreCase = true)) return false
    return lowerModel.contains("gemini") ||
        lowerModel.contains("audio") ||
        lowerModel.contains("voxtral") ||
        lowerModel.contains("omni")
}

data class OnlineTranslationSettings(
    val apiKey: String,
    val model: String = DEFAULT_MODEL,
    val speechRate: Float = DEFAULT_SPEECH_RATE,
    val allowDeviceSpeechService: Boolean = false,
    val autoSpeak: Boolean = false,
    val germanSpeakerName: String = "German speaker",
    val englishSpeakerName: String = "English speaker",
    val baseUrl: String = DEFAULT_BASE_URL,
) {
    val normalizedBaseUrl: String get() = normalizeBaseUrl(baseUrl)

    val hasValidBaseUrl: Boolean
        get() = normalizedBaseUrl.startsWith("https://", ignoreCase = true) ||
            normalizedBaseUrl.startsWith("http://", ignoreCase = true)

    val isComplete: Boolean
        get() = hasValidBaseUrl && apiKey.isNotBlank() && model.isNotBlank()

    val supportsNativeAudio: Boolean
        get() = isComplete && supportsNativeAudioInput(normalizedBaseUrl, model)

    companion object {
        val DEFAULT_BASE_URL: String = TranslationProviderPreset.DEEPSEEK.baseUrl
        val DEFAULT_MODEL: String = TranslationProviderPreset.DEEPSEEK.defaultModel
        const val DEFAULT_SPEECH_RATE = 1.0f
    }
}

interface OnlineTranslationSettingsStore {
    fun load(): OnlineTranslationSettings
    fun save(
        apiKey: String,
        model: String,
        speechRate: Float,
        allowDeviceSpeechService: Boolean,
        autoSpeak: Boolean,
        germanSpeakerName: String,
        englishSpeakerName: String,
        baseUrl: String = OnlineTranslationSettings.DEFAULT_BASE_URL,
    )
    fun clear()
}

/** Stores the provider credential encrypted with an Android Keystore key. */
class EncryptedOnlineTranslationSettingsStore(context: Context) : OnlineTranslationSettingsStore {
    private val preferences = context.applicationContext.getSharedPreferences(
        "online_translation_settings",
        Context.MODE_PRIVATE,
    )

    override fun load(): OnlineTranslationSettings {
        val storedBaseUrl = preferences.getString(BASE_URL, null)?.takeIf(String::isNotBlank)
        val storedModel = preferences.getString(MODEL, null)?.takeIf(String::isNotBlank)
        val migratedModel = if (storedBaseUrl == null && storedModel == LEGACY_DEFAULT_MODEL) {
            OnlineTranslationSettings.DEFAULT_MODEL
        } else {
            storedModel ?: OnlineTranslationSettings.DEFAULT_MODEL
        }
        return OnlineTranslationSettings(
            apiKey = preferences.getString(ENCRYPTED_API_KEY, null)?.let(::decrypt).orEmpty(),
            model = migratedModel,
            speechRate = preferences.getFloat(SPEECH_RATE, OnlineTranslationSettings.DEFAULT_SPEECH_RATE),
            allowDeviceSpeechService = preferences.getBoolean(ALLOW_DEVICE_SPEECH_SERVICE, false),
            autoSpeak = preferences.getBoolean(AUTO_SPEAK, false),
            germanSpeakerName = preferences.getString(GERMAN_SPEAKER_NAME, null)
                ?.takeIf(String::isNotBlank) ?: "German speaker",
            englishSpeakerName = preferences.getString(ENGLISH_SPEAKER_NAME, null)
                ?.takeIf(String::isNotBlank) ?: "English speaker",
            baseUrl = storedBaseUrl ?: OnlineTranslationSettings.DEFAULT_BASE_URL,
        )
    }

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
        preferences.edit()
            .putString(ENCRYPTED_API_KEY, apiKey.trim().takeIf(String::isNotBlank)?.let(::encrypt))
            .putString(MODEL, model.trim())
            .putFloat(SPEECH_RATE, speechRate.coerceIn(MIN_SPEECH_RATE, MAX_SPEECH_RATE))
            .putBoolean(ALLOW_DEVICE_SPEECH_SERVICE, allowDeviceSpeechService)
            .putBoolean(AUTO_SPEAK, autoSpeak)
            .putString(GERMAN_SPEAKER_NAME, germanSpeakerName.trim().ifBlank { "German speaker" })
            .putString(ENGLISH_SPEAKER_NAME, englishSpeakerName.trim().ifBlank { "English speaker" })
            .putString(BASE_URL, normalizeBaseUrl(baseUrl).ifBlank { OnlineTranslationSettings.DEFAULT_BASE_URL })
            .apply()
    }

    override fun clear() {
        preferences.edit().clear().apply()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
        val payload = cipher.iv + cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        return runCatching {
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                encryptionKey(),
                GCMParameterSpec(GCM_TAG_LENGTH_BITS, payload.copyOfRange(0, GCM_IV_LENGTH_BYTES)),
            )
            String(cipher.doFinal(payload.copyOfRange(GCM_IV_LENGTH_BYTES, payload.size)), StandardCharsets.UTF_8)
        }.getOrDefault("")
    }

    private fun encryptionKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE).apply {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
        }.generateKey()
    }

    private companion object {
        const val ENCRYPTED_API_KEY = "encrypted_api_key"
        const val BASE_URL = "base_url"
        const val MODEL = "model"
        const val SPEECH_RATE = "speech_rate"
        const val ALLOW_DEVICE_SPEECH_SERVICE = "allow_device_speech_service"
        const val AUTO_SPEAK = "auto_speak"
        const val GERMAN_SPEAKER_NAME = "german_speaker_name"
        const val ENGLISH_SPEAKER_NAME = "english_speaker_name"
        const val KEY_ALIAS = "transl_online_translation_key"
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_LENGTH_BYTES = 12
        const val GCM_TAG_LENGTH_BITS = 128
        const val MIN_SPEECH_RATE = 0.5f
        const val MAX_SPEECH_RATE = 2.0f
        const val LEGACY_DEFAULT_MODEL = "gpt-5.4-mini"
    }
}

data class HttpResponse(val statusCode: Int, val body: String)

interface HttpTransport {
    suspend fun post(url: String, headers: Map<String, String>, body: String): HttpResponse
}

class UrlConnectionHttpTransport(
    private val connectTimeoutMillis: Int = 10_000,
    private val readTimeoutMillis: Int = 30_000,
) : HttpTransport {
    override suspend fun post(url: String, headers: Map<String, String>, body: String): HttpResponse =
        withContext(Dispatchers.IO) {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = connectTimeoutMillis
                readTimeout = readTimeoutMillis
                doOutput = true
                headers.forEach(::setRequestProperty)
            }
            try {
                OutputStreamWriter(connection.outputStream, StandardCharsets.UTF_8).use { it.write(body) }
                val stream = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
                val responseBody = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
                HttpResponse(connection.responseCode, responseBody)
            } catch (ex: Exception) {
                // Only tear down the socket on failure; closing the response stream on success lets
                // Android's HTTP/1.1 keep-alive pool reuse the warm TLS connection for the next clip.
                connection.disconnect()
                throw ex
            }
        }
}

/**
 * OpenAI-compatible Chat Completions client supporting DeepSeek direct, OpenRouter (including
 * native WAV audio multi-speaker diarization & auto DE ↔ EN translation), or any custom
 * OpenAI-compatible gateway. Only the user-entered provider credential is encrypted on the device.
 */
class OpenAiCompatibleTranslationService(
    private val settingsStore: OnlineTranslationSettingsStore,
    private val transport: HttpTransport = UrlConnectionHttpTransport(),
    private val baseUrlOverride: String? = null,
) : CloudTranslationService {
    override fun supportsNativeAudio(): Boolean {
        val loaded = settingsStore.load()
        val effective = if (baseUrlOverride != null) loaded.copy(baseUrl = baseUrlOverride) else loaded
        return effective.supportsNativeAudio
    }

    override suspend fun translate(text: String, direction: TranslationDirection): CloudTranslationResult {
        val loaded = settingsStore.load()
        val effective = if (baseUrlOverride != null) loaded.copy(baseUrl = baseUrlOverride) else loaded
        return translateWithSettings(text, direction, effective)
    }

    override suspend fun testConnection(settings: OnlineTranslationSettings): CloudTranslationResult {
        val effective = if (baseUrlOverride != null) settings.copy(baseUrl = baseUrlOverride) else settings
        return translateWithSettings("Hallo", TranslationDirection(Language.GERMAN, Language.ENGLISH), effective)
    }

    override suspend fun translateAutoText(
        text: String,
        suggestedSourceLanguage: Language,
        recentContext: List<TranslationResult>,
    ): CloudAutoTextResult {
        val loaded = settingsStore.load()
        val effective = if (baseUrlOverride != null) loaded.copy(baseUrl = baseUrlOverride) else loaded
        if (!effective.hasValidBaseUrl) {
            return CloudAutoTextResult.Failure("Online translation needs a valid http(s) API base URL")
        }
        if (effective.apiKey.isBlank() || effective.model.isBlank()) {
            return CloudAutoTextResult.Failure("Online translation needs an API key and model")
        }
        val normalizedBase = effective.normalizedBaseUrl
        val isOpenRouter = normalizedBase.contains("openrouter.ai", ignoreCase = true)
        val headers = requestHeaders(normalizedBase, effective.apiKey)
        val url = "$normalizedBase/chat/completions"

        return try {
            val response = postWithResilience(url, headers, isOpenRouter) { allowDisableReasoning ->
                buildAutoTextRequestBody(
                    model = effective.model.trim(),
                    text = text,
                    suggestedSourceLanguage = suggestedSourceLanguage,
                    recentContext = recentContext,
                    disableOpenRouterReasoning = isOpenRouter && allowDisableReasoning,
                )
            }
            response.toAutoTextResult(suggestedSourceLanguage)
        } catch (_: SocketTimeoutException) {
            CloudAutoTextResult.Timeout
        } catch (_: java.net.SocketException) {
            CloudAutoTextResult.Failure("Online translation is unavailable")
        } catch (_: java.net.UnknownHostException) {
            CloudAutoTextResult.Failure("Online translation is unavailable")
        } catch (_: Exception) {
            CloudAutoTextResult.Failure("Online translation failed")
        }
    }

    override suspend fun translateAudio(
        audioWav: ByteArray,
        knownSpeakers: List<SpeakerProfile>,
        recentContext: List<TranslationResult>,
    ): CloudAudioTranslationResult {
        val loaded = settingsStore.load()
        val effective = if (baseUrlOverride != null) loaded.copy(baseUrl = baseUrlOverride) else loaded
        if (!effective.hasValidBaseUrl) {
            return CloudAudioTranslationResult.Failure("Online translation needs a valid http(s) API base URL")
        }
        if (effective.apiKey.isBlank() || effective.model.isBlank()) {
            return CloudAudioTranslationResult.Failure("Online translation needs an API key and model")
        }
        if (!supportsNativeAudioInput(effective.normalizedBaseUrl, effective.model)) {
            return CloudAudioTranslationResult.Unsupported(
                "Model ${effective.model.trim()} does not support direct audio input",
            )
        }
        if (audioWav.isEmpty()) {
            return CloudAudioTranslationResult.NoSpeech
        }

        val normalizedBase = effective.normalizedBaseUrl
        val isOpenRouter = normalizedBase.contains("openrouter.ai", ignoreCase = true)
        val headers = requestHeaders(normalizedBase, effective.apiKey)
        val url = "$normalizedBase/chat/completions"
        return try {
            val response = postWithResilience(url, headers, isOpenRouter) { allowDisableReasoning ->
                buildAudioRequestBody(
                    model = effective.model.trim(),
                    audioWav = audioWav,
                    knownSpeakers = knownSpeakers,
                    recentContext = recentContext,
                    disableOpenRouterReasoning = isOpenRouter && allowDisableReasoning,
                )
            }
            response.toAudioTranslationResult(knownSpeakers)
        } catch (_: SocketTimeoutException) {
            CloudAudioTranslationResult.Timeout
        } catch (_: java.net.SocketException) {
            CloudAudioTranslationResult.Failure("Online translation is unavailable")
        } catch (_: java.net.UnknownHostException) {
            CloudAudioTranslationResult.Failure("Online translation is unavailable")
        } catch (_: Exception) {
            CloudAudioTranslationResult.Failure("Online audio translation failed")
        }
    }

    private suspend fun translateWithSettings(
        text: String,
        direction: TranslationDirection,
        settings: OnlineTranslationSettings,
    ): CloudTranslationResult {
        if (!settings.hasValidBaseUrl) {
            return CloudTranslationResult.Failure("Online translation needs a valid http(s) API base URL")
        }
        if (settings.apiKey.isBlank() || settings.model.isBlank()) {
            return CloudTranslationResult.Failure("Online translation needs an API key and model")
        }

        val normalizedBase = settings.normalizedBaseUrl
        val isOpenRouter = normalizedBase.contains("openrouter.ai", ignoreCase = true)
        val headers = requestHeaders(normalizedBase, settings.apiKey)
        val url = "$normalizedBase/chat/completions"
        return try {
            val response = postWithResilience(url, headers, isOpenRouter) { allowDisableReasoning ->
                buildTextRequestBody(
                    model = settings.model.trim(),
                    text = text,
                    direction = direction,
                    disableOpenRouterReasoning = isOpenRouter && allowDisableReasoning,
                )
            }
            response.toTranslationResult()
        } catch (_: SocketTimeoutException) {
            CloudTranslationResult.Timeout
        } catch (_: java.net.SocketException) {
            CloudTranslationResult.Failure("Online translation is unavailable")
        } catch (_: java.net.UnknownHostException) {
            CloudTranslationResult.Failure("Online translation is unavailable")
        } catch (_: Exception) {
            CloudTranslationResult.Failure("Online translation failed")
        }
    }

    /**
     * Posts the request and handles two recoverable OpenRouter edge cases cleanly:
     * 1. HTTP 400 when a user-chosen model mandates reasoning -> retry once without `reasoning`.
     * 2. HTTP 402 `in_flight_budget_exhausted` or HTTP 429 -> wait 450 ms for in-flight requests to settle and retry once.
     */
    private suspend fun postWithResilience(
        url: String,
        headers: Map<String, String>,
        isOpenRouter: Boolean,
        buildBody: (allowDisableReasoning: Boolean) -> String,
    ): HttpResponse {
        val first = transport.post(url = url, headers = headers, body = buildBody(true))
        if (first.statusCode in 200..299) return first
        if (isOpenRouter && first.statusCode == 400 &&
            first.body.contains("reasoning", ignoreCase = true) &&
            first.body.contains("mandatory", ignoreCase = true)
        ) {
            return transport.post(url = url, headers = headers, body = buildBody(false))
        }
        if (first.statusCode == 429 ||
            (first.statusCode == 402 && first.body.contains("in_flight", ignoreCase = true))
        ) {
            delay(TRANSIENT_RETRY_DELAY_MS)
            return transport.post(url = url, headers = headers, body = buildBody(true))
        }
        return first
    }

    private fun requestHeaders(normalizedBase: String, apiKey: String): Map<String, String> = buildMap {
        put("Authorization", "Bearer ${apiKey.trim()}")
        put("Content-Type", "application/json")
        put("Accept", "application/json")
        if (normalizedBase.contains("openrouter.ai", ignoreCase = true)) {
            put("X-Title", "Transl")
        }
    }

    private fun HttpResponse.toTranslationResult(): CloudTranslationResult {
        val apiError = extractErrorMessage(body)
        if (statusCode !in 200..299) {
            val detail = apiError?.let { ": $it" }.orEmpty()
            return CloudTranslationResult.Failure("Online translation returned HTTP $statusCode$detail")
        }
        val translatedText = extractChoiceContent(body)?.trim()
        return when {
            !translatedText.isNullOrEmpty() -> CloudTranslationResult.Success(translatedText)
            apiError != null -> CloudTranslationResult.Failure("Online translation error: $apiError")
            else -> CloudTranslationResult.Failure("Online translation returned no text")
        }
    }

    private fun HttpResponse.toAutoTextResult(fallbackSourceLanguage: Language): CloudAutoTextResult {
        val apiError = extractErrorMessage(body)
        if (statusCode !in 200..299) {
            val detail = apiError?.let { ": $it" }.orEmpty()
            return CloudAutoTextResult.Failure("Online translation returned HTTP $statusCode$detail")
        }
        val content = extractChoiceContent(body)?.trim()
        if (content.isNullOrEmpty()) {
            return if (apiError != null) {
                CloudAutoTextResult.Failure("Online translation error: $apiError")
            } else {
                CloudAutoTextResult.Failure("Online translation returned no text")
            }
        }
        val jsonObj = extractJsonObject(content)?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (jsonObj != null) {
            val translated = firstNonBlank(
                jsonObj.optCleanString("translated_text"),
                jsonObj.optCleanString("translation"),
                jsonObj.optCleanString("t"),
            )
            val sourceLang = Language.fromCode(
                jsonObj.optCleanString("source_language").ifBlank { jsonObj.optCleanString("src_lang") },
            ) ?: fallbackSourceLanguage
            if (!translated.isNullOrEmpty()) {
                return CloudAutoTextResult.Success(sourceLang, translated)
            }
        }
        // Tolerant fallback if a custom model returns plain translated text instead of JSON.
        return CloudAutoTextResult.Success(fallbackSourceLanguage, content)
    }

    private fun HttpResponse.toAudioTranslationResult(
        knownSpeakers: List<SpeakerProfile>,
    ): CloudAudioTranslationResult {
        val apiError = extractErrorMessage(body)
        if (statusCode !in 200..299) {
            val detail = apiError?.let { ": $it" }.orEmpty()
            if (isAudioUnsupportedError(statusCode, apiError)) {
                return CloudAudioTranslationResult.Unsupported(
                    "Model rejected native audio input (HTTP $statusCode$detail)",
                )
            }
            return CloudAudioTranslationResult.Failure("Online translation returned HTTP $statusCode$detail")
        }
        val content = extractChoiceContent(body)?.trim()
        if (content.isNullOrEmpty()) {
            return if (apiError != null) {
                CloudAudioTranslationResult.Failure("Online translation error: $apiError")
            } else {
                CloudAudioTranslationResult.NoSpeech
            }
        }
        return parseAudioTranslationContent(content, knownSpeakers)
    }

    private fun isAudioUnsupportedError(statusCode: Int, errorMessage: String?): Boolean {
        if (statusCode !in setOf(400, 404, 415, 422)) return false
        val lower = errorMessage?.lowercase() ?: return false
        return lower.contains("input_audio") ||
            lower.contains("audio") ||
            lower.contains("modality") ||
            lower.contains("unsupported")
    }

    private fun systemPrompt(direction: TranslationDirection) = """
        Translate the user's ${direction.source.label} text into ${direction.target.label}.
        Return only the translation. Preserve meaning, names, tone, uncertainty, and formatting.
        Do not explain, add context, or answer the text as a question.
    """.trimIndent()

    private fun audioSystemPrompt() = """
        Live German ↔ English room transcriber, diarizer, and translator.
        Input: a short rolling WAV clip (1-4s). It may have 0, 1, or multiple speakers in German ("de") or English ("en").
        For each intelligible utterance in chronological order:
        - Detect "source_language" ("de" or "en"), transcribe faithfully in "source_text", translate idiomatically into the other language in "translated_text".
        - Skip already-translated overlap words from the end of the last recent turn. Never answer questions or add commentary.
        - Reuse a known "speaker_id" if the voice matches; otherwise create "speaker_1", "speaker_2", ... with "speaker_label" ("Speaker N") and a 3-6 word "voice_summary" (omit or leave empty for already-known speakers).
        If only silence, music, or noise, return {"segments":[]}.
        Return ONLY compact JSON: {"segments":[{"speaker_id":"speaker_1","speaker_label":"Speaker 1","voice_summary":"","source_language":"de","source_text":"...","translated_text":"..."}]}
    """.trimIndent()

    private fun autoTextSystemPrompt() = """
        Live German ↔ English conversation translator.
        Detect whether the user's utterance is German ("de") or English ("en") and translate it naturally and idiomatically into the other language.
        Preserve meaning, names, tone, and uncertainty. Never explain or answer as a question.
        Return ONLY compact JSON: {"source_language":"de","translated_text":"..."}
    """.trimIndent()

    private fun buildAutoTextRequestBody(
        model: String,
        text: String,
        suggestedSourceLanguage: Language,
        recentContext: List<TranslationResult>,
        disableOpenRouterReasoning: Boolean = false,
    ): String {
        val userPrompt = buildString {
            if (recentContext.isNotEmpty()) {
                appendLine("Recent context:")
                for (turn in recentContext.takeLast(4)) {
                    appendLine("- [${turn.speakerName}] \"${turn.sourceText}\" => \"${turn.translatedText}\"")
                }
            }
            append("Translate (likely ${suggestedSourceLanguage.code}): $text")
        }
        val root = JSONObject()
            .put("model", model)
            .put("temperature", 0.1)
            .put("max_tokens", AUTO_TEXT_MAX_TOKENS)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", autoTextSystemPrompt()))
                    .put(JSONObject().put("role", "user").put("content", userPrompt)),
            )
        if (disableOpenRouterReasoning) {
            root.put("reasoning", JSONObject().put("enabled", false))
        }
        return root.toString()
    }

    private fun buildTextRequestBody(
        model: String,
        text: String,
        direction: TranslationDirection,
        disableOpenRouterReasoning: Boolean = false,
    ): String {
        val root = JSONObject()
            .put("model", model)
            .put("temperature", 0.2)
            .put("max_tokens", DEFAULT_MAX_TOKENS)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", systemPrompt(direction)))
                    .put(JSONObject().put("role", "user").put("content", text)),
            )
        if (disableOpenRouterReasoning) {
            root.put("reasoning", JSONObject().put("enabled", false))
        }
        return root.toString()
    }

    internal fun buildAudioRequestBody(
        model: String,
        audioWav: ByteArray,
        knownSpeakers: List<SpeakerProfile>,
        recentContext: List<TranslationResult>,
        disableOpenRouterReasoning: Boolean = false,
    ): String {
        val contextPrompt = buildString {
            if (knownSpeakers.isNotEmpty()) {
                appendLine("Known speakers:")
                for (speaker in knownSpeakers) {
                    val voicePart = speaker.voiceSummary.takeIf { it.isNotBlank() }?.let { " | voice=\"$it\"" }.orEmpty()
                    val langPart = speaker.primaryLanguage?.let { " | lang=${it.code}" }.orEmpty()
                    appendLine("- ${speaker.id} | name=\"${speaker.displayName}\"$voicePart$langPart")
                }
            }
            if (recentContext.isNotEmpty()) {
                appendLine("Recent turns:")
                for (turn in recentContext.takeLast(MAX_CONTEXT_TURNS)) {
                    val speakerTag = turn.speakerId?.let { "$it (${turn.speakerName})" } ?: turn.speakerName
                    appendLine("- [$speakerTag] \"${turn.sourceText}\" => \"${turn.translatedText}\"")
                }
            }
            append("Transcribe, diarize, and translate this WAV clip to JSON.")
        }

        val userParts = JSONArray()
            .put(JSONObject().put("type", "text").put("text", contextPrompt))
            .put(
                JSONObject()
                    .put("type", "input_audio")
                    .put(
                        "input_audio",
                        JSONObject()
                            .put("data", WavEncoder.encodeBase64(audioWav))
                            .put("format", "wav"),
                    ),
            )

        val root = JSONObject()
            .put("model", model)
            .put("temperature", 0.1)
            .put("max_tokens", DEFAULT_MAX_TOKENS)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", audioSystemPrompt()))
                    .put(JSONObject().put("role", "user").put("content", userParts)),
            )
        if (disableOpenRouterReasoning) {
            root.put("reasoning", JSONObject().put("enabled", false))
        }
        return root.toString()
    }

    internal fun parseAudioTranslationContent(
        rawContent: String,
        knownSpeakers: List<SpeakerProfile>,
    ): CloudAudioTranslationResult {
        val jsonPayload = extractJsonObject(rawContent)
            ?: return CloudAudioTranslationResult.Failure("Online audio translation returned malformed JSON")
        val root = runCatching { JSONObject(jsonPayload) }.getOrElse {
            return CloudAudioTranslationResult.Failure("Online audio translation returned malformed JSON")
        }
        val segmentsArray = root.optJSONArray("segments")
            ?: return CloudAudioTranslationResult.NoSpeech

        val knownById = knownSpeakers.associateBy { normalizeSpeakerId(it.id) }
        val updatedSpeakers = LinkedHashMap<String, SpeakerProfile>()
        knownSpeakers.forEach { speaker ->
            updatedSpeakers[normalizeSpeakerId(speaker.id)] = speaker.copy(id = normalizeSpeakerId(speaker.id))
        }

        val parsedSegments = mutableListOf<AudioTranslationSegment>()
        for (i in 0 until segmentsArray.length()) {
            val item = segmentsArray.optJSONObject(i) ?: continue
            val sourceText = firstNonBlank(
                item.optCleanString("source_text"),
                item.optCleanString("transcript"),
                item.optCleanString("original_text"),
            ) ?: continue
            val translatedText = firstNonBlank(
                item.optCleanString("translated_text"),
                item.optCleanString("translation"),
            ) ?: continue

            val rawSourceLang = item.optCleanString("source_language").ifBlank { item.optCleanString("language") }
            val rawTargetLang = item.optCleanString("target_language")
            val sourceLanguage = Language.fromCode(rawSourceLang)
                ?: Language.fromCode(rawTargetLang)?.other()
                ?: Language.GERMAN
            val targetLanguage = sourceLanguage.other()

            val rawSpeakerId = item.optCleanString("speaker_id")
            val speakerId = normalizeSpeakerId(rawSpeakerId.ifBlank { "speaker_1" })
            val rawSpeakerLabel = item.optCleanString("speaker_label")
            val voiceSummary = item.optCleanString("voice_summary").take(120)

            val existingSpeaker = knownById[speakerId] ?: updatedSpeakers[speakerId]
            val resolvedLabel = existingSpeaker?.displayName?.takeIf { it.isNotBlank() }
                ?: rawSpeakerLabel.ifBlank { defaultLabelForSpeakerId(speakerId) }
            val resolvedVoice = voiceSummary.ifBlank { existingSpeaker?.voiceSummary.orEmpty() }

            updatedSpeakers[speakerId] = SpeakerProfile(
                id = speakerId,
                displayName = resolvedLabel,
                voiceSummary = resolvedVoice,
                primaryLanguage = existingSpeaker?.primaryLanguage ?: sourceLanguage,
            )

            parsedSegments.add(
                AudioTranslationSegment(
                    speakerId = speakerId,
                    speakerLabel = resolvedLabel,
                    voiceSummary = resolvedVoice,
                    sourceLanguage = sourceLanguage,
                    targetLanguage = targetLanguage,
                    sourceText = sourceText,
                    translatedText = translatedText,
                ),
            )
        }

        if (parsedSegments.isEmpty()) {
            return CloudAudioTranslationResult.NoSpeech
        }
        return CloudAudioTranslationResult.Success(
            segments = parsedSegments,
            updatedSpeakers = updatedSpeakers.values.toList(),
        )
    }

    private fun extractChoiceContent(response: String): String? {
        val root = runCatching { JSONObject(response) }.getOrNull() ?: return null
        val choices = root.optJSONArray("choices") ?: return null
        if (choices.length() == 0) return null
        val message = choices.optJSONObject(0)?.optJSONObject("message") ?: return null
        val contentValue = message.opt("content") ?: return null
        return when (contentValue) {
            is String -> contentValue
            is JSONArray -> buildString {
                for (i in 0 until contentValue.length()) {
                    val part = contentValue.optJSONObject(i) ?: continue
                    val text = part.optString("text", "")
                    if (text.isNotEmpty()) append(text)
                }
            }.takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    private fun extractErrorMessage(response: String): String? {
        val root = runCatching { JSONObject(response) }.getOrNull() ?: return null
        val errorObj = root.optJSONObject("error") ?: return null
        val raw = errorObj.optCleanString("message")
        return raw.takeIf(String::isNotEmpty)?.take(120)
    }

    private fun JSONObject.optCleanString(key: String): String =
        if (isNull(key)) "" else optString(key, "").trim()

    private fun extractJsonObject(raw: String): String? {
        var cleaned = raw.trim()
        if (cleaned.startsWith("```")) {
            cleaned = cleaned.removePrefix("```json").removePrefix("```JSON").removePrefix("```").trim()
            if (cleaned.endsWith("```")) {
                cleaned = cleaned.removeSuffix("```").trim()
            }
        }
        val firstBrace = cleaned.indexOf('{')
        val lastBrace = cleaned.lastIndexOf('}')
        if (firstBrace < 0 || lastBrace <= firstBrace) return null
        return cleaned.substring(firstBrace, lastBrace + 1)
    }

    private fun normalizeSpeakerId(raw: String): String {
        val cleaned = raw.trim().lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
        return cleaned.ifBlank { "speaker_1" }
    }

    private fun defaultLabelForSpeakerId(speakerId: String): String {
        val number = Regex("(\\d+)$").find(speakerId)?.groupValues?.get(1)
        return if (number != null) "Speaker $number" else speakerId.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    private fun firstNonBlank(vararg values: String): String? =
        values.map(String::trim).firstOrNull(String::isNotEmpty)

    companion object {
        val DEFAULT_BASE_URL: String = OnlineTranslationSettings.DEFAULT_BASE_URL
        private const val MAX_CONTEXT_TURNS = 4
        private const val DEFAULT_MAX_TOKENS = 512
        private const val AUTO_TEXT_MAX_TOKENS = 256
        private const val TRANSIENT_RETRY_DELAY_MS = 450L
    }
}
