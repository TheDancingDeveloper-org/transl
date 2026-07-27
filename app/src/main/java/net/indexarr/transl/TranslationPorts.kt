package net.indexarr.transl

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.os.Build
import android.os.Looper
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.nl.translate.Translation
import kotlinx.coroutines.tasks.await
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Device implementations may use sherpa-onnx/Whisper and ML Kit downloaded models.
 * This interface keeps model/runtime selection outside the UI.
 */
interface LocalTranslationEngine {
    suspend fun translate(text: String, direction: TranslationDirection): String
}

/**
 * A server-owned API boundary. Never ship an OpenAI API key in the Android APK.
 *
 * The cloud service is attempted first when cloud-preferred mode is selected. Implementations
 * must use a user or device session obtained outside this interface, never an OpenAI API key.
 */
interface CloudTranslationService {
    suspend fun translate(text: String, direction: TranslationDirection): CloudTranslationResult
}

interface SpeechSynthesizer {
    fun speak(text: String, language: Language, onDone: () -> Unit = {})
    fun setSpeechRate(rate: Float)
    fun stop()
    fun shutdown() = Unit
}

interface SpeechRecognizerPort {
    fun start(
        language: Language,
        allowDeviceSpeechService: Boolean,
        continuous: Boolean,
        onPartialTranscript: (String) -> Unit,
        onFinalTranscript: (String) -> Unit,
        onError: (String) -> Unit,
    )
    fun stop()
    fun cancel()
    fun destroy() = Unit
}

/**
 * Uses Android's dedicated on-device recognizer when one is installed. A caller can explicitly
 * select the phone's regular speech service when on-device recognition fails; that service may
 * send microphone audio to its provider.
 */
class AndroidSpeechRecognizer(context: Context) : SpeechRecognizerPort {
    private val appContext = context.applicationContext
    private var recognizer: SpeechRecognizer? = null

    override fun start(
        language: Language,
        allowDeviceSpeechService: Boolean,
        continuous: Boolean,
        onPartialTranscript: (String) -> Unit,
        onFinalTranscript: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        recognizer?.destroy()
        recognizer = createRecognizer(allowDeviceSpeechService, onError)?.apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: android.os.Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: android.os.Bundle?) = Unit

                override fun onError(error: Int) {
                    onError(error.message())
                }

                override fun onPartialResults(partialResults: android.os.Bundle?) {
                    partialResults?.bestTranscript()?.let(onPartialTranscript)
                }

                override fun onResults(results: android.os.Bundle?) {
                    results?.bestTranscript()?.let(onFinalTranscript)
                        ?: onError("No speech was recognised")
                }
            })
            startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, language.localeTag)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language.localeTag)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    if (continuous) {
                        // These are hints; the installed recognition service still owns the
                        // utterance boundary and may ignore them.
                        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_200L)
                        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
                    }
                },
            )
        }
    }

    private fun createRecognizer(
        allowDeviceSpeechService: Boolean,
        onError: (String) -> Unit,
    ): SpeechRecognizer? {
        // This is an explicit user choice, not just a last-resort branch. Some devices claim an
        // on-device recognizer is available but reject a language as soon as listening starts.
        if (allowDeviceSpeechService && SpeechRecognizer.isRecognitionAvailable(appContext)) {
            return SpeechRecognizer.createSpeechRecognizer(appContext)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
        ) {
            return runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext) }
                .getOrElse {
                    onError("The installed on-device speech recognizer could not start")
                    null
                }
        }
        onError(
            "On-device speech recognition is unavailable. Enable “Use phone speech service” in " +
                "Settings to use the device service, which may send microphone audio to its provider.",
        )
        return null
    }

    override fun stop() {
        recognizer?.stopListening()
    }

    override fun cancel() {
        recognizer?.cancel()
    }

    override fun destroy() {
        recognizer?.destroy()
        recognizer = null
    }

    private fun android.os.Bundle.bestTranscript(): String? =
        getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.takeIf(String::isNotEmpty)

    private fun Int.message(): String = when (this) {
        SpeechRecognizer.ERROR_AUDIO -> "Microphone audio could not be read"
        SpeechRecognizer.ERROR_CLIENT -> "Speech recognition was cancelled"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is needed for speech recognition"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "Offline speech recognition is unavailable on this device"
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech was recognised"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer is busy; please try again"
        SpeechRecognizer.ERROR_SERVER -> "Speech recognition service failed"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "The selected speech language is not supported on this phone"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Download the selected speech language in the phone's speech settings"
        else -> "Speech recognition failed (Android error code $this)"
    }
}

object PlaceholderLocalTranslationEngine : LocalTranslationEngine {
    override suspend fun translate(text: String, direction: TranslationDirection): String =
        "[Install local translation model] $text"
}

/**
 * Downloads the small language-pair model on first use, then translates entirely on-device.
 * If the model is not already downloaded, this can only become the offline backup after that
 * first download has completed.
 */
class MlKitLocalTranslationEngine : LocalTranslationEngine {
    override suspend fun translate(text: String, direction: TranslationDirection): String {
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(direction.source.mlKitCode())
            .setTargetLanguage(direction.target.mlKitCode())
            .build()
        val translator = Translation.getClient(options)
        return try {
            translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            translator.translate(text).await()
        } finally {
            translator.close()
        }
    }

    private fun Language.mlKitCode(): String = when (this) {
        Language.GERMAN -> TranslateLanguage.GERMAN
        Language.ENGLISH -> TranslateLanguage.ENGLISH
    }
}

object UnconfiguredCloudTranslationService : CloudTranslationService {
    override suspend fun translate(
        text: String,
        direction: TranslationDirection,
    ): CloudTranslationResult = CloudTranslationResult.Failure("Online translation is not configured")
}

/** Uses the device's configured TextToSpeech engine; no speech leaves the app by design. */
class AndroidSpeechSynthesizer(context: Context) : SpeechSynthesizer {
    private var ready = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val utteranceIds = AtomicLong(0)
    private val completionCallbacks = ConcurrentHashMap<String, () -> Unit>()
    private val textToSpeech = TextToSpeech(context.applicationContext) { status ->
        ready = status == TextToSpeech.SUCCESS
    }.apply {
        setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = complete(utteranceId)
            @Deprecated("Deprecated in Android")
            override fun onError(utteranceId: String?) = complete(utteranceId)
            override fun onError(utteranceId: String?, errorCode: Int) = complete(utteranceId)
            override fun onStop(utteranceId: String?, interrupted: Boolean) = complete(utteranceId)
        })
    }

    override fun speak(text: String, language: Language, onDone: () -> Unit) {
        if (!ready || text.isBlank()) {
            mainHandler.post(onDone)
            return
        }

        val locale = Locale.forLanguageTag(language.localeTag)
        if (textToSpeech.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) {
            textToSpeech.language = locale
            val utteranceId = "translation-${utteranceIds.incrementAndGet()}"
            completionCallbacks[utteranceId] = onDone
            if (textToSpeech.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId) == TextToSpeech.ERROR) {
                complete(utteranceId)
            }
        } else {
            mainHandler.post(onDone)
        }
    }

    override fun stop() {
        textToSpeech.stop()
    }

    override fun setSpeechRate(rate: Float) {
        textToSpeech.setSpeechRate(rate.coerceIn(MIN_SPEECH_RATE, MAX_SPEECH_RATE))
    }

    override fun shutdown() {
        textToSpeech.stop()
        textToSpeech.shutdown()
        completionCallbacks.values.forEach { mainHandler.post(it) }
        completionCallbacks.clear()
    }

    private fun complete(utteranceId: String?) {
        utteranceId?.let(completionCallbacks::remove)?.let { mainHandler.post(it) }
    }

    private companion object {
        const val MIN_SPEECH_RATE = 0.5f
        const val MAX_SPEECH_RATE = 2.0f
    }
}
