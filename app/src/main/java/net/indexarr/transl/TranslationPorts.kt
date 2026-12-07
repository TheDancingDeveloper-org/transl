package net.indexarr.transl

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.annotation.RequiresApi
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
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
    fun close() = Unit
}

/**
 * A server-owned API boundary. Never ship an API key in the Android APK.
 *
 * The cloud service is attempted first when cloud-preferred mode is selected. Implementations
 * must use a user-entered credential stored encrypted on-device, never a bundled key.
 */
interface CloudTranslationService {
    fun supportsNativeAudio(): Boolean = false

    suspend fun translate(text: String, direction: TranslationDirection): CloudTranslationResult

    suspend fun translateAutoText(
        text: String,
        suggestedSourceLanguage: Language,
        recentContext: List<TranslationResult> = emptyList(),
    ): CloudAutoTextResult {
        val dir = TranslationDirection(suggestedSourceLanguage, suggestedSourceLanguage.other())
        return when (val res = translate(text, dir)) {
            is CloudTranslationResult.Success -> CloudAutoTextResult.Success(suggestedSourceLanguage, res.translatedText)
            CloudTranslationResult.Timeout -> CloudAutoTextResult.Timeout
            is CloudTranslationResult.Failure -> CloudAutoTextResult.Failure(res.message)
        }
    }

    suspend fun translateAudio(
        audioWav: ByteArray,
        knownSpeakers: List<SpeakerProfile>,
        recentContext: List<TranslationResult>,
    ): CloudAudioTranslationResult =
        CloudAudioTranslationResult.Unsupported("Direct audio translation is not supported by this provider")

    suspend fun testConnection(settings: OnlineTranslationSettings): CloudTranslationResult =
        translate("Hallo", TranslationDirection(Language.GERMAN, Language.ENGLISH))
}

interface SpeechSynthesizer {
    fun speak(text: String, language: Language, onDone: () -> Unit = {})
    fun setSpeechRate(rate: Float)
    fun stop()
    fun shutdown() = Unit
}

/**
 * A recognition failure. [recoverable] means the recognition service can plausibly serve another
 * attempt straight away (a dropped service connection, a busy recognizer, an utterance with no
 * speech in it), so a live conversation should listen again instead of ending.
 */
data class SpeechRecognitionError(val message: String, val recoverable: Boolean)

interface SpeechRecognizerPort {
    fun start(
        language: Language,
        allowDeviceSpeechService: Boolean,
        continuous: Boolean,
        onPartialTranscript: (String) -> Unit,
        onFinalTranscript: (String) -> Unit,
        onError: (SpeechRecognitionError) -> Unit,
    )
    fun stop()
    fun cancel()
    fun destroy() = Unit
}

/**
 * Uses Android's dedicated on-device recognizer when one is installed. On Android 13+ (API 33+),
 * checks installed/pending/supported on-device languages via `checkRecognitionSupport`, matches
 * regional variants (e.g. `en-GB` for English or `de_DE` for German), triggers offline model
 * downloads via `triggerModelDownload` when available, and rescues partial transcripts if the
 * recognizer ends with a transient empty/timeout error.
 *
 * A caller can explicitly select the phone's regular speech service when on-device recognition
 * fails; that service may send microphone audio to its provider.
 */
class AndroidSpeechRecognizer(context: Context) : SpeechRecognizerPort {
    private val appContext = context.applicationContext
    private var recognizer: SpeechRecognizer? = null
    private var recognizerKind: RecognizerKind? = null
    private val attemptCounter = AtomicLong(0)
    private val resolvedOnDeviceLocales = ConcurrentHashMap<Language, String>()

    override fun start(
        language: Language,
        allowDeviceSpeechService: Boolean,
        continuous: Boolean,
        onPartialTranscript: (String) -> Unit,
        onFinalTranscript: (String) -> Unit,
        onError: (SpeechRecognitionError) -> Unit,
    ) {
        val attemptId = attemptCounter.incrementAndGet()
        val activeRecognizer = obtainRecognizer(allowDeviceSpeechService, onError) ?: return
        val kind = recognizerKind ?: return

        if (kind == RecognizerKind.ON_DEVICE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cachedLocale = resolvedOnDeviceLocales[language]
            if (cachedLocale != null) {
                startListeningWithLocale(
                    activeRecognizer = activeRecognizer,
                    attemptId = attemptId,
                    localeTag = cachedLocale,
                    preferOffline = true,
                    continuous = continuous,
                    onPartialTranscript = onPartialTranscript,
                    onFinalTranscript = onFinalTranscript,
                    onError = { err ->
                        // If a previously cached locale suddenly reports unavailable, clear cache.
                        if (!err.recoverable) resolvedOnDeviceLocales.remove(language)
                        onError(err)
                    },
                )
            } else {
                checkAndStartOnDevice(
                    activeRecognizer = activeRecognizer,
                    attemptId = attemptId,
                    language = language,
                    continuous = continuous,
                    onPartialTranscript = onPartialTranscript,
                    onFinalTranscript = onFinalTranscript,
                    onError = onError,
                )
            }
        } else {
            startListeningWithLocale(
                activeRecognizer = activeRecognizer,
                attemptId = attemptId,
                localeTag = language.localeTag,
                preferOffline = kind == RecognizerKind.ON_DEVICE,
                continuous = continuous,
                onPartialTranscript = onPartialTranscript,
                onFinalTranscript = onFinalTranscript,
                onError = onError,
            )
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun checkAndStartOnDevice(
        activeRecognizer: SpeechRecognizer,
        attemptId: Long,
        language: Language,
        continuous: Boolean,
        onPartialTranscript: (String) -> Unit,
        onFinalTranscript: (String) -> Unit,
        onError: (SpeechRecognitionError) -> Unit,
    ) {
        val probeIntent = buildRecognizerIntent(
            localeTag = language.localeTag,
            preferOffline = true,
            continuous = continuous,
        )
        runCatching {
            activeRecognizer.checkRecognitionSupport(
                probeIntent,
                appContext.mainExecutor,
                object : RecognitionSupportCallback {
                    override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                        if (attemptCounter.get() != attemptId) return
                        when (
                            val decision = SpeechLocaleMatcher.decideOnDeviceSupport(
                                requested = language,
                                installed = recognitionSupport.installedOnDeviceLanguages,
                                pending = recognitionSupport.pendingOnDeviceLanguages,
                                supported = recognitionSupport.supportedOnDeviceLanguages,
                            )
                        ) {
                            is RecognitionSupportDecision.Ready -> {
                                resolvedOnDeviceLocales[language] = decision.resolvedLocaleTag
                                startListeningWithLocale(
                                    activeRecognizer = activeRecognizer,
                                    attemptId = attemptId,
                                    localeTag = decision.resolvedLocaleTag,
                                    preferOffline = true,
                                    continuous = continuous,
                                    onPartialTranscript = onPartialTranscript,
                                    onFinalTranscript = onFinalTranscript,
                                    onError = onError,
                                )
                            }
                            is RecognitionSupportDecision.Downloading -> {
                                onError(
                                    SpeechRecognitionError(
                                        "Offline ${language.label} speech model (${decision.localeTag}) is " +
                                            "downloading. Try again shortly, or enable “Use phone speech " +
                                            "service” in Settings.",
                                        recoverable = false,
                                    ),
                                )
                            }
                            is RecognitionSupportDecision.DownloadRequired -> {
                                triggerOfflineModelDownload(
                                    activeRecognizer = activeRecognizer,
                                    localeTag = decision.localeTag,
                                    language = language,
                                    onError = onError,
                                )
                            }
                            RecognitionSupportDecision.Unsupported -> {
                                onError(
                                    SpeechRecognitionError(
                                        "On-device ${language.label} speech recognition is not supported on " +
                                            "this phone. Enable “Use phone speech service” in Settings, or " +
                                            "use OpenRouter for live room audio.",
                                        recoverable = false,
                                    ),
                                )
                            }
                        }
                    }

                    override fun onError(error: Int) {
                        if (attemptCounter.get() != attemptId) return
                        // Some OEM recognizers fail checkRecognitionSupport even when startListening works.
                        startListeningWithLocale(
                            activeRecognizer = activeRecognizer,
                            attemptId = attemptId,
                            localeTag = language.localeTag,
                            preferOffline = true,
                            continuous = continuous,
                            onPartialTranscript = onPartialTranscript,
                            onFinalTranscript = onFinalTranscript,
                            onError = onError,
                        )
                    }
                },
            )
        }.onFailure {
            if (attemptCounter.get() != attemptId) return
            startListeningWithLocale(
                activeRecognizer = activeRecognizer,
                attemptId = attemptId,
                localeTag = language.localeTag,
                preferOffline = true,
                continuous = continuous,
                onPartialTranscript = onPartialTranscript,
                onFinalTranscript = onFinalTranscript,
                onError = onError,
            )
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun triggerOfflineModelDownload(
        activeRecognizer: SpeechRecognizer,
        localeTag: String,
        language: Language,
        onError: (SpeechRecognitionError) -> Unit,
    ) {
        val downloadIntent = buildRecognizerIntent(
            localeTag = localeTag,
            preferOffline = true,
            continuous = false,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                activeRecognizer.triggerModelDownload(
                    downloadIntent,
                    appContext.mainExecutor,
                    object : ModelDownloadListener {
                        override fun onProgress(completedPercent: Int) = Unit
                        override fun onSuccess() {
                            resolvedOnDeviceLocales[language] = localeTag
                        }
                        override fun onScheduled() = Unit
                        override fun onError(error: Int) = Unit
                    },
                )
            }
        } else {
            runCatching { activeRecognizer.triggerModelDownload(downloadIntent) }
        }
        onError(
            SpeechRecognitionError(
                "Requested download of the offline ${language.label} speech model ($localeTag). " +
                    "Try again in a moment, or enable “Use phone speech service” in Settings.",
                recoverable = false,
            ),
        )
    }

    private fun startListeningWithLocale(
        activeRecognizer: SpeechRecognizer,
        attemptId: Long,
        localeTag: String,
        preferOffline: Boolean,
        continuous: Boolean,
        onPartialTranscript: (String) -> Unit,
        onFinalTranscript: (String) -> Unit,
        onError: (SpeechRecognitionError) -> Unit,
    ) {
        var latestPartial: String? = null
        var settled = false

        activeRecognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: android.os.Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: android.os.Bundle?) = Unit

            override fun onError(error: Int) {
                if (settled || attemptCounter.get() != attemptId) return
                settled = true
                val rescued = PartialTranscriptRescue.rescue(error, latestPartial)
                if (rescued != null) {
                    onFinalTranscript(rescued)
                } else {
                    onError(error.asRecognitionError())
                }
            }

            override fun onPartialResults(partialResults: android.os.Bundle?) {
                if (settled || attemptCounter.get() != attemptId) return
                partialResults?.bestTranscript()?.let { transcript ->
                    latestPartial = transcript
                    onPartialTranscript(transcript)
                }
            }

            override fun onResults(results: android.os.Bundle?) {
                if (settled || attemptCounter.get() != attemptId) return
                settled = true
                val finalText = PartialTranscriptRescue.rescueFinalResult(
                    finalTranscript = results?.bestTranscript(),
                    latestPartial = latestPartial,
                )
                if (finalText != null) {
                    onFinalTranscript(finalText)
                } else {
                    onError(SpeechRecognitionError("No speech was recognised", recoverable = true))
                }
            }
        })
        activeRecognizer.startListening(
            buildRecognizerIntent(
                localeTag = localeTag,
                preferOffline = preferOffline,
                continuous = continuous,
            ),
        )
    }

    private fun buildRecognizerIntent(
        localeTag: String,
        preferOffline: Boolean,
        continuous: Boolean,
    ): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, localeTag)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        if (preferOffline) {
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
        if (continuous) {
            // These are hints; the installed recognition service still owns the
            // utterance boundary and may ignore them.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
        }
    }

    /**
     * Returns a recognizer ready to listen, reusing the existing instance whenever it is of the
     * kind the caller asked for. Destroying a recognizer and immediately binding a replacement
     * races the unbind of the outgoing one, and the recognition service answers the new binding
     * with ERROR_SERVER_DISCONNECTED — which is what a live conversation used to hit on its second
     * turn, because every turn tore the recognizer down and built a fresh one.
     */
    private fun obtainRecognizer(
        allowDeviceSpeechService: Boolean,
        onError: (SpeechRecognitionError) -> Unit,
    ): SpeechRecognizer? {
        val kind = resolveKind(allowDeviceSpeechService)
        if (kind == null) {
            onError(
                SpeechRecognitionError(
                    "On-device speech recognition is unavailable. Enable “Use phone speech " +
                        "service” in Settings to use the device service, which may send " +
                        "microphone audio to its provider.",
                    recoverable = false,
                ),
            )
            return null
        }

        recognizer?.let { existing ->
            if (recognizerKind == kind) {
                // Leave any previous session's listener installed while cancelling, so a trailing
                // ERROR_CLIENT lands on the listener that started it rather than the next turn's.
                existing.cancel()
                return existing
            }
            existing.destroy()
            recognizer = null
            recognizerKind = null
            resolvedOnDeviceLocales.clear()
        }

        val created = when (kind) {
            RecognizerKind.DEVICE_SERVICE -> SpeechRecognizer.createSpeechRecognizer(appContext)
            RecognizerKind.ON_DEVICE ->
                runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext) }
                    .getOrElse {
                        onError(
                            SpeechRecognitionError(
                                "The installed on-device speech recognizer could not start",
                                recoverable = false,
                            ),
                        )
                        return null
                    }
        }
        recognizer = created
        recognizerKind = kind
        return created
    }

    private fun resolveKind(allowDeviceSpeechService: Boolean): RecognizerKind? {
        // This is an explicit user choice, not just a last-resort branch. Some devices claim an
        // on-device recognizer is available but reject a language as soon as listening starts.
        if (allowDeviceSpeechService && SpeechRecognizer.isRecognitionAvailable(appContext)) {
            return RecognizerKind.DEVICE_SERVICE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
        ) {
            return RecognizerKind.ON_DEVICE
        }
        return null
    }

    override fun stop() {
        recognizer?.stopListening()
    }

    override fun cancel() {
        attemptCounter.incrementAndGet()
        recognizer?.cancel()
    }

    override fun destroy() {
        attemptCounter.incrementAndGet()
        recognizer?.destroy()
        recognizer = null
        recognizerKind = null
        resolvedOnDeviceLocales.clear()
    }

    private enum class RecognizerKind { DEVICE_SERVICE, ON_DEVICE }

    private fun android.os.Bundle.bestTranscript(): String? =
        getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.takeIf(String::isNotEmpty)

    private fun Int.asRecognitionError(): SpeechRecognitionError = when (this) {
        SpeechRecognizer.ERROR_AUDIO ->
            SpeechRecognitionError("Microphone audio could not be read", recoverable = false)
        SpeechRecognizer.ERROR_CLIENT ->
            SpeechRecognitionError("Speech recognition was cancelled", recoverable = false)
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            SpeechRecognitionError("Microphone permission is needed for speech recognition", recoverable = false)
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            SpeechRecognitionError("Offline speech recognition is unavailable on this device", recoverable = false)
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
            SpeechRecognitionError("No speech was recognised", recoverable = true)
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
            SpeechRecognitionError("Speech recognizer is busy; please try again", recoverable = true)
        SpeechRecognizer.ERROR_SERVER ->
            SpeechRecognitionError("Speech recognition service failed", recoverable = true)
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED ->
            SpeechRecognitionError("The speech recognition service disconnected", recoverable = true)
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS ->
            SpeechRecognitionError("The speech recognition service is rate limiting this app", recoverable = true)
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ->
            SpeechRecognitionError("The selected speech language is not supported on this phone", recoverable = false)
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            SpeechRecognitionError(
                "Download the selected speech language in the phone's speech settings",
                recoverable = false,
            )
        SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT ->
            SpeechRecognitionError("The speech recognizer could not check language support", recoverable = false)
        else -> SpeechRecognitionError("Speech recognition failed (Android error code $this)", recoverable = false)
    }
}

object PlaceholderLocalTranslationEngine : LocalTranslationEngine {
    override suspend fun translate(text: String, direction: TranslationDirection): String =
        "[Install local translation model] $text"
}

/**
 * Downloads the small language-pair model on first use, then translates entirely on-device.
 * Caches one ML Kit client per direction and closes both in [close].
 */
class MlKitLocalTranslationEngine : LocalTranslationEngine {
    private val clients = ConcurrentHashMap<TranslationDirection, Translator>()

    override suspend fun translate(text: String, direction: TranslationDirection): String {
        val translator = clients.computeIfAbsent(direction) { dir ->
            val options = TranslatorOptions.Builder()
                .setSourceLanguage(dir.source.mlKitCode())
                .setTargetLanguage(dir.target.mlKitCode())
                .build()
            Translation.getClient(options)
        }
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
        return translator.translate(text).await()
    }

    override fun close() {
        clients.values.forEach { runCatching { it.close() } }
        clients.clear()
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

/** Uses the device's configured TextToSpeech engine, preferring installed offline voices. */
class AndroidSpeechSynthesizer(context: Context) : SpeechSynthesizer {
    @Volatile
    private var ready = false
    @Volatile
    private var desiredSpeechRate = OnlineTranslationSettings.DEFAULT_SPEECH_RATE
    private val mainHandler = Handler(Looper.getMainLooper())
    private val utteranceIds = AtomicLong(0)
    private val completionCallbacks = ConcurrentHashMap<String, () -> Unit>()
    private val textToSpeech: TextToSpeech

    init {
        textToSpeech = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) {
                textToSpeech.setSpeechRate(desiredSpeechRate)
            }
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
    }

    override fun speak(text: String, language: Language, onDone: () -> Unit) {
        if (!ready || text.isBlank()) {
            mainHandler.post(onDone)
            return
        }

        val locale = Locale.forLanguageTag(language.localeTag)
        if (textToSpeech.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) {
            val offlineVoice = runCatching {
                textToSpeech.voices
                    ?.filter { !it.isNetworkConnectionRequired && it.locale.language == locale.language }
                    ?.sortedByDescending { it.locale == locale }
                    ?.firstOrNull()
            }.getOrNull()
            if (offlineVoice != null) {
                textToSpeech.voice = offlineVoice
            } else {
                textToSpeech.language = locale
            }
            textToSpeech.setSpeechRate(desiredSpeechRate)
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
        completionCallbacks.clear()
    }

    override fun setSpeechRate(rate: Float) {
        val clamped = rate.coerceIn(MIN_SPEECH_RATE, MAX_SPEECH_RATE)
        desiredSpeechRate = clamped
        if (ready) {
            textToSpeech.setSpeechRate(clamped)
        }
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
