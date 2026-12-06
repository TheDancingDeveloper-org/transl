package net.indexarr.transl

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
        helperText = "Direct DeepSeek API subscription (deepseek-chat).",
    ),
    OPENROUTER(
        label = "OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "google/gemini-3.1-flash-lite",
        helperText = "OpenRouter gateway. Fast choices: google/gemini-3.1-flash-lite, deepseek/deepseek-v4-flash, or tencent/hy-mt2-30b-a3b.",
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
    private val readTimeoutMillis: Int = 20_000,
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
            } finally {
                connection.disconnect()
            }
        }
}

/**
 * OpenAI-compatible Chat Completions client supporting DeepSeek direct, OpenRouter, or any custom
 * OpenAI-compatible gateway. Only the user-entered provider credential is encrypted on the device.
 */
class OpenAiCompatibleTranslationService(
    private val settingsStore: OnlineTranslationSettingsStore,
    private val transport: HttpTransport = UrlConnectionHttpTransport(),
    private val baseUrlOverride: String? = null,
) : CloudTranslationService {
    override suspend fun translate(text: String, direction: TranslationDirection): CloudTranslationResult {
        val loaded = settingsStore.load()
        val effective = if (baseUrlOverride != null) loaded.copy(baseUrl = baseUrlOverride) else loaded
        return translateWithSettings(text, direction, effective)
    }

    override suspend fun testConnection(settings: OnlineTranslationSettings): CloudTranslationResult {
        val effective = if (baseUrlOverride != null) settings.copy(baseUrl = baseUrlOverride) else settings
        return translateWithSettings("Hallo", TranslationDirection(Language.GERMAN, Language.ENGLISH), effective)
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
        val body = buildRequestBody(settings.model.trim(), text, direction)
        val headers = buildMap {
            put("Authorization", "Bearer ${settings.apiKey.trim()}")
            put("Content-Type", "application/json")
            put("Accept", "application/json")
            if (normalizedBase.contains("openrouter.ai", ignoreCase = true)) {
                put("X-Title", "Transl")
            }
        }
        return try {
            val response = transport.post(
                url = "$normalizedBase/chat/completions",
                headers = headers,
                body = body,
            )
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

    private fun HttpResponse.toTranslationResult(): CloudTranslationResult {
        val apiError = extractErrorMessage(body)
        if (statusCode !in 200..299) {
            val detail = apiError?.let { ": $it" }.orEmpty()
            return CloudTranslationResult.Failure("Online translation returned HTTP $statusCode$detail")
        }
        val translatedText = responseContent(body)?.trim()
        return when {
            !translatedText.isNullOrEmpty() -> CloudTranslationResult.Success(translatedText)
            apiError != null -> CloudTranslationResult.Failure("Online translation error: $apiError")
            else -> CloudTranslationResult.Failure("Online translation returned no text")
        }
    }

    private fun systemPrompt(direction: TranslationDirection) = """
        Translate the user's ${direction.source.label} text into ${direction.target.label}.
        Return only the translation. Preserve meaning, names, tone, uncertainty, and formatting.
        Do not explain, add context, or answer the text as a question.
    """.trimIndent()

    private fun buildRequestBody(model: String, text: String, direction: TranslationDirection) = """
        {"model":"${model.jsonEscape()}","temperature":0.2,"messages":[
        {"role":"system","content":"${systemPrompt(direction).jsonEscape()}"},
        {"role":"user","content":"${text.jsonEscape()}"}]}
    """.trimIndent()

    /** Extracts the standard `choices[0].message.content` field without an Android-only JSON API. */
    private fun responseContent(response: String): String? {
        val choicesStart = response.indexOf("\"choices\"")
        if (choicesStart < 0) return null
        val choiceContent = CONTENT_PATTERN.find(response.substring(choicesStart))?.groupValues?.get(1) ?: return null
        return choiceContent.jsonUnescape()
    }

    private fun extractErrorMessage(response: String): String? {
        val errorStart = response.indexOf("\"error\"")
        if (errorStart < 0) return null
        val raw = ERROR_MESSAGE_PATTERN.find(response.substring(errorStart))?.groupValues?.get(1) ?: return null
        return raw.jsonUnescape().trim().takeIf(String::isNotEmpty)?.take(120)
    }

    private fun String.jsonEscape(): String = buildString {
        this@jsonEscape.forEach { character ->
            when (character) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (character.code < 0x20) append("\\u%04x".format(character.code)) else append(character)
            }
        }
    }

    private fun String.jsonUnescape(): String = buildString {
        var index = 0
        while (index < this@jsonUnescape.length) {
            val character = this@jsonUnescape[index]
            if (character != '\\' || index == this@jsonUnescape.lastIndex) {
                append(character)
                index += 1
                continue
            }
            when (val escaped = this@jsonUnescape[index + 1]) {
                '"', '\\', '/' -> append(escaped)
                'b' -> append('\b')
                'f' -> append('\u000C')
                'n' -> append('\n')
                'r' -> append('\r')
                't' -> append('\t')
                'u' -> {
                    val codePoint = if (index + 6 <= this@jsonUnescape.length) {
                        this@jsonUnescape.substring(index + 2, index + 6).toIntOrNull(16)
                    } else {
                        null
                    }
                    if (codePoint != null) {
                        append(codePoint.toChar())
                        index += 4
                    } else {
                        append("\\u")
                    }
                }
                else -> append(escaped)
            }
            index += 2
        }
    }

    companion object {
        val DEFAULT_BASE_URL: String = OnlineTranslationSettings.DEFAULT_BASE_URL
        val CONTENT_PATTERN = Regex("\\\"content\\\"\\s*:\\s*\\\"((?:\\\\.|[^\\\"\\\\])*)\\\"")
        val ERROR_MESSAGE_PATTERN = Regex("\\\"message\\\"\\s*:\\s*\\\"((?:\\\\.|[^\\\"\\\\])*)\\\"")
    }
}
