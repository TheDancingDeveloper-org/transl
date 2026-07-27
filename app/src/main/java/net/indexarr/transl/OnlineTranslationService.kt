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

data class OnlineTranslationSettings(
    val apiKey: String,
    val model: String = DEFAULT_MODEL,
    val speechRate: Float = DEFAULT_SPEECH_RATE,
    val allowDeviceSpeechService: Boolean = false,
    val autoSpeak: Boolean = false,
    val germanSpeakerName: String = "German speaker",
    val englishSpeakerName: String = "English speaker",
) {
    val isComplete: Boolean get() = apiKey.isNotBlank() && model.isNotBlank()

    companion object {
        const val DEFAULT_MODEL = "gpt-5.4-mini"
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
    )
    fun clear()
}

/** Stores the provider credential encrypted with an Android Keystore key. */
class EncryptedOnlineTranslationSettingsStore(context: Context) : OnlineTranslationSettingsStore {
    private val preferences = context.applicationContext.getSharedPreferences(
        "online_translation_settings",
        Context.MODE_PRIVATE,
    )

    override fun load() = OnlineTranslationSettings(
        apiKey = preferences.getString(ENCRYPTED_API_KEY, null)?.let(::decrypt).orEmpty(),
        model = preferences.getString(MODEL, OnlineTranslationSettings.DEFAULT_MODEL).orEmpty(),
        speechRate = preferences.getFloat(SPEECH_RATE, OnlineTranslationSettings.DEFAULT_SPEECH_RATE),
        allowDeviceSpeechService = preferences.getBoolean(ALLOW_DEVICE_SPEECH_SERVICE, false),
        autoSpeak = preferences.getBoolean(AUTO_SPEAK, false),
        germanSpeakerName = preferences.getString(GERMAN_SPEAKER_NAME, null)
            ?.takeIf(String::isNotBlank) ?: "German speaker",
        englishSpeakerName = preferences.getString(ENGLISH_SPEAKER_NAME, null)
            ?.takeIf(String::isNotBlank) ?: "English speaker",
    )

    override fun save(
        apiKey: String,
        model: String,
        speechRate: Float,
        allowDeviceSpeechService: Boolean,
        autoSpeak: Boolean,
        germanSpeakerName: String,
        englishSpeakerName: String,
    ) {
        preferences.edit()
            .putString(ENCRYPTED_API_KEY, apiKey.takeIf(String::isNotBlank)?.let(::encrypt))
            .putString(MODEL, model.trim())
            .putFloat(SPEECH_RATE, speechRate.coerceIn(MIN_SPEECH_RATE, MAX_SPEECH_RATE))
            .putBoolean(ALLOW_DEVICE_SPEECH_SERVICE, allowDeviceSpeechService)
            .putBoolean(AUTO_SPEAK, autoSpeak)
            .putString(GERMAN_SPEAKER_NAME, germanSpeakerName.trim().ifBlank { "German speaker" })
            .putString(ENGLISH_SPEAKER_NAME, englishSpeakerName.trim().ifBlank { "English speaker" })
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
 * OpenAI-compatible Chat Completions client for the configured gateway. The gateway URL is not
 * secret; only the user-entered provider credential is stored on the device.
 */
class OpenAiCompatibleTranslationService(
    private val settingsStore: OnlineTranslationSettingsStore,
    private val transport: HttpTransport = UrlConnectionHttpTransport(),
    private val baseUrl: String = DEFAULT_BASE_URL,
) : CloudTranslationService {
    override suspend fun translate(text: String, direction: TranslationDirection): CloudTranslationResult {
        val settings = settingsStore.load()
        if (!settings.isComplete) return CloudTranslationResult.Failure("Online translation needs an API key and model")

        val body = buildRequestBody(settings.model, text, direction)
        return try {
            val response = transport.post(
                url = "${baseUrl.trimEnd('/')}/chat/completions",
                headers = mapOf(
                    "Authorization" to "Bearer ${settings.apiKey}",
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                ),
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
        if (statusCode !in 200..299) return CloudTranslationResult.Failure("Online translation returned HTTP $statusCode")
        val translatedText = responseContent(body)?.trim()
        return if (translatedText.isNullOrEmpty()) {
            CloudTranslationResult.Failure("Online translation returned no text")
        } else {
            CloudTranslationResult.Success(translatedText)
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
                    val hex = this@jsonUnescape.substring(index + 2, index + 6)
                    append(hex.toInt(16).toChar())
                    index += 4
                }
                else -> append(escaped)
            }
            index += 2
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.theclawbay.com/v1"
        val CONTENT_PATTERN = Regex("\\\"content\\\"\\s*:\\s*\\\"((?:\\\\.|[^\\\"\\\\])*)\\\"")
    }
}
