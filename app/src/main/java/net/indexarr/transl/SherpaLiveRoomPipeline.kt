package net.indexarr.transl

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

sealed interface SherpaModelStatus {
    data object NotDownloaded : SherpaModelStatus
    data class Downloading(val percent: Int, val stage: String) : SherpaModelStatus
    data object Ready : SherpaModelStatus
    data class Error(val message: String) : SherpaModelStatus
}

data class RoomSpeechSegment(
    val transcript: String,
    val detectedLanguage: Language,
    val speakerId: String,
    val speakerName: String,
    val durationMs: Long,
    val asrLatencyMs: Long,
    val speakerEmbeddingLatencyMs: Long,
    val timestampMs: Long,
    val speakersSnapshot: List<SpeakerProfile>,
    /** Raw 16 kHz mono capture of this segment (after input gain, before ASR normalisation), for recording. */
    val audioSamples: FloatArray? = null,
    val sampleRateHz: Int = 16_000,
)

interface LiveSpeechPipelinePort {
    fun modelStatus(): SherpaModelStatus
    suspend fun ensureModelsReady(onProgress: (SherpaModelStatus) -> Unit): Boolean
    fun start(
        onSegmentReady: (RoomSpeechSegment) -> Unit,
        onSpeechActivity: (isSpeaking: Boolean, level: Float) -> Unit,
        onError: (String) -> Unit,
    )
    fun pause()
    fun resume()
    fun stop()
    fun renameSpeaker(speakerId: String, newName: String)
    fun resetSpeakers()
    /** Sets mic sensitivity (0..1, see [MicSensitivity]); applied live while listening. */
    fun setMicSensitivity(value: Float) = Unit
    fun deleteDownloadedModels() = Unit
    fun destroy() = stop()
}

object NoOpLiveSpeechPipeline : LiveSpeechPipelinePort {
    override fun modelStatus(): SherpaModelStatus = SherpaModelStatus.NotDownloaded
    override suspend fun ensureModelsReady(onProgress: (SherpaModelStatus) -> Unit): Boolean = false
    override fun start(
        onSegmentReady: (RoomSpeechSegment) -> Unit,
        onSpeechActivity: (isSpeaking: Boolean, level: Float) -> Unit,
        onError: (String) -> Unit,
    ) = onError("Local speech pipeline is not configured")
    override fun pause() = Unit
    override fun resume() = Unit
    override fun stop() = Unit
    override fun renameSpeaker(speakerId: String, newName: String) = Unit
    override fun resetSpeakers() = Unit
}

/**
 * Manages the on-device Parakeet-TDT-0.6B-v3-int8 multilingual (DE/EN) ASR model stored in
 * app-internal `filesDir/sherpa-models/`. Silero VAD v5 and 3D-Speaker CAM++ are bundled directly
 * in APK assets so they need no download.
 */
class SherpaModelManager(context: Context) {
    private val modelsRoot = File(context.applicationContext.filesDir, "sherpa-models")
    val asrModelDir: File = File(modelsRoot, PARAKEET_DIR_NAME)

    val encoderFile: File get() = File(asrModelDir, "encoder.int8.onnx")
    val decoderFile: File get() = File(asrModelDir, "decoder.int8.onnx")
    val joinerFile: File get() = File(asrModelDir, "joiner.int8.onnx")
    val tokensFile: File get() = File(asrModelDir, "tokens.txt")

    fun isAsrReady(): Boolean =
        encoderFile.isFile && encoderFile.length() > 10_000_000L &&
            decoderFile.isFile && decoderFile.length() > 1_000_000L &&
            joinerFile.isFile && joinerFile.length() > 1_000_000L &&
            tokensFile.isFile && tokensFile.length() > 1_000L

    fun deleteAll() {
        runCatching { modelsRoot.deleteRecursively() }
    }

    suspend fun downloadAsrModelIfNeeded(
        onProgress: (SherpaModelStatus) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        if (isAsrReady()) {
            onProgress(SherpaModelStatus.Ready)
            return@withContext true
        }
        modelsRoot.mkdirs()
        val archiveFile = File(modelsRoot, "parakeet.tar.bz2.part")
        val stagingDir = File(modelsRoot, "${PARAKEET_DIR_NAME}.staging")
        try {
            onProgress(SherpaModelStatus.Downloading(0, "Downloading Parakeet DE/EN speech model (~464 MB)…"))
            downloadWithProgress(PARAKEET_URL, archiveFile) { pct ->
                onProgress(
                    SherpaModelStatus.Downloading(
                        percent = (pct * 0.80f).toInt().coerceIn(0, 80),
                        stage = "Downloading Parakeet DE/EN speech model ($pct%)…",
                    ),
                )
            }

            onProgress(SherpaModelStatus.Downloading(82, "Extracting speech model…"))
            stagingDir.deleteRecursively()
            stagingDir.mkdirs()
            extractTarBz2(archiveFile, stagingDir)
            archiveFile.delete()

            val extractedRoot = File(stagingDir, PARAKEET_DIR_NAME).takeIf { it.isDirectory } ?: stagingDir
            asrModelDir.deleteRecursively()
            if (!extractedRoot.renameTo(asrModelDir)) {
                extractedRoot.copyRecursively(asrModelDir, overwrite = true)
            }
            stagingDir.deleteRecursively()

            if (!isAsrReady()) {
                onProgress(SherpaModelStatus.Error("Downloaded speech model was incomplete. Please retry."))
                return@withContext false
            }
            onProgress(SherpaModelStatus.Ready)
            true
        } catch (ex: Exception) {
            runCatching { archiveFile.delete() }
            runCatching { stagingDir.deleteRecursively() }
            onProgress(SherpaModelStatus.Error("Speech model download failed: ${ex.message ?: "network error"}"))
            false
        }
    }

    private fun downloadWithProgress(url: String, dest: File, onPercent: (Int) -> Unit) {
        var currentUrl = url
        var redirects = 0
        while (redirects < 6) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) error("Redirect without Location header")
                currentUrl = loc
                redirects += 1
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                error("HTTP $code downloading speech model")
            }
            val totalBytes = conn.contentLengthLong.takeIf { it > 0L } ?: EXPECTED_ARCHIVE_BYTES
            var downloaded = 0L
            var lastReported = -1
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                        if (pct != lastReported) {
                            lastReported = pct
                            onPercent(pct)
                        }
                    }
                }
            }
            conn.disconnect()
            return
        }
        error("Too many redirects downloading speech model")
    }

    private fun extractTarBz2(archive: File, destDir: File) {
        val canonicalDest = destDir.canonicalFile
        FileInputStream(archive).use { fis ->
            BufferedInputStream(fis, 64 * 1024).use { bis ->
                BZip2CompressorInputStream(bis).use { bzis ->
                    TarArchiveInputStream(bzis).use { tis ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val entry = tis.nextEntry ?: break
                            val outFile = File(canonicalDest, entry.name).canonicalFile
                            if (!outFile.path.startsWith(canonicalDest.path + File.separator)) continue
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { fos ->
                                    while (true) {
                                        val read = tis.read(buf)
                                        if (read < 0) break
                                        fos.write(buf, 0, read)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val SILERO_VAD_ASSET = "silero_vad_v5.onnx"
        const val SPEAKER_MODEL_ASSET = "3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx"
        const val PARAKEET_DIR_NAME = "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8"
        const val PARAKEET_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8.tar.bz2"
        private const val EXPECTED_ARCHIVE_BYTES = 486_000_000L
    }
}

/**
 * Full on-device Architecture 2 live room front-end powered by `sherpa-onnx`:
 *   Silent AudioRecord (MIC + AGC) → Silero VAD v5 → Peak Normalization
 *     → 3D-Speaker CAM++ neural embedding + SpeakerClusterer
 *     → Parakeet-TDT-0.6B-v3-int8 multilingual DE/EN ASR
 *
 * Emits attributed [RoomSpeechSegment] turns on the main thread so the UI can display live
 * transcripts immediately (~300–500 ms) while lightweight text translation runs in parallel.
 */
class SherpaLiveRoomEngine(
    context: Context,
    private val modelManager: SherpaModelManager = SherpaModelManager(context),
) : LiveSpeechPipelinePort {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionCounter = AtomicLong(0)
    private val clustererLock = Any()
    private val speakerClusterer = SpeakerClusterer()

    @Volatile
    private var running = false

    @Volatile
    private var paused = false

    @Volatile
    private var resetVadRequested = false

    @Volatile
    private var micSensitivity = MicSensitivity.DEFAULT

    private var cachedVadThreshold = Float.NaN

    override fun setMicSensitivity(value: Float) {
        micSensitivity = MicSensitivity.clamp(value)
    }

    private var workerThread: Thread? = null

    @Volatile
    private var cachedVad: Vad? = null

    @Volatile
    private var cachedSpeakerExtractor: SpeakerEmbeddingExtractor? = null

    @Volatile
    private var cachedRecognizer: OfflineRecognizer? = null

    override fun modelStatus(): SherpaModelStatus =
        if (modelManager.isAsrReady()) SherpaModelStatus.Ready else SherpaModelStatus.NotDownloaded

    override suspend fun ensureModelsReady(onProgress: (SherpaModelStatus) -> Unit): Boolean =
        modelManager.downloadAsrModelIfNeeded { status ->
            mainHandler.post { onProgress(status) }
        }

    @SuppressLint("MissingPermission")
    override fun start(
        onSegmentReady: (RoomSpeechSegment) -> Unit,
        onSpeechActivity: (isSpeaking: Boolean, level: Float) -> Unit,
        onError: (String) -> Unit,
    ) {
        stop()
        val sessionId = sessionCounter.incrementAndGet()
        running = true
        paused = false
        resetVadRequested = false

        workerThread = thread(name = "transl-sherpa-live-$sessionId", isDaemon = true) {
            if (!modelManager.isAsrReady()) {
                postIfActive(sessionId) { onError("Offline Parakeet DE/EN speech model is not downloaded yet") }
                return@thread
            }

            var vad: Vad
            val speakerExtractor: SpeakerEmbeddingExtractor
            val recognizer: OfflineRecognizer
            try {
                vad = obtainVad()
                vad.reset()
                speakerExtractor = obtainSpeakerExtractor()
                recognizer = obtainRecognizer()
            } catch (ex: Throwable) {
                postIfActive(sessionId) {
                    onError("Could not initialize local speech engine: ${ex.message ?: ex.javaClass.simpleName}")
                }
                return@thread
            }

            val minBufferBytes = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBufferBytes <= 0) {
                postIfActive(sessionId) { onError("Microphone does not support 16 kHz mono capture") }
                return@thread
            }

            val windowSamples = SILERO_WINDOW_SAMPLES // 512 samples = 32 ms
            val bufferBytes = max(minBufferBytes * 2, windowSamples * 2 * 8)
            val recorder = createAudioRecord(bufferBytes)
            if (recorder == null) {
                postIfActive(sessionId) {
                    onError("Could not open microphone for live speech capture. Check microphone permission.")
                }
                return@thread
            }
            val agc = runCatching {
                if (AutomaticGainControl.isAvailable()) {
                    AutomaticGainControl.create(recorder.audioSessionId)?.apply { enabled = true }
                } else {
                    null
                }
            }.getOrNull()

            val shortBuf = ShortArray(windowSamples)
            val floatBuf = FloatArray(windowSamples)
            var lastUiSpeaking = false
            var lastMeterPostMs = 0L

            try {
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    postIfActive(sessionId) { onError("Microphone could not start recording") }
                    return@thread
                }

                while (running && sessionCounter.get() == sessionId) {
                    val read = readFullWindow(recorder, shortBuf)
                    if (read < 0) {
                        if (running && sessionCounter.get() == sessionId) {
                            postIfActive(sessionId) { onError("Microphone read failed (code $read)") }
                        }
                        break
                    }
                    if (read == 0) continue

                    if (paused) {
                        if (resetVadRequested) {
                            vad.reset()
                            resetVadRequested = false
                        }
                        if (lastUiSpeaking) {
                            lastUiSpeaking = false
                            postIfActive(sessionId) { onSpeechActivity(false, 0f) }
                        }
                        continue
                    }

                    if (resetVadRequested) {
                        vad.reset()
                        resetVadRequested = false
                    }

                    val sensitivity = micSensitivity
                    if (MicSensitivity.vadThreshold(sensitivity) != cachedVadThreshold) {
                        runCatching { vad = obtainVad() }
                    }
                    val inputGain = MicSensitivity.inputGain(sensitivity)
                    for (i in 0 until read) {
                        floatBuf[i] = (shortBuf[i] / 32_768.0f)
                    }
                    MicSensitivity.applyGain(floatBuf, read, inputGain)
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = floatBuf[i].toDouble() * 32_768.0
                        sumSq += s * s
                    }
                    val rms = sqrt(sumSq / read)
                    val level = AdaptiveSpeechSegmenter.normalizedLevel(rms)

                    val input = if (read == floatBuf.size) floatBuf else floatBuf.copyOf(read)
                    vad.acceptWaveform(input)
                    val speaking = vad.isSpeechDetected()
                    val now = System.currentTimeMillis()
                    if (speaking != lastUiSpeaking || now - lastMeterPostMs >= METER_INTERVAL_MS) {
                        lastUiSpeaking = speaking
                        lastMeterPostMs = now
                        postIfActive(sessionId) { onSpeechActivity(speaking, level) }
                    }

                    while (!vad.empty() && running && sessionCounter.get() == sessionId) {
                        val segment = vad.front()
                        vad.pop()
                        val rawSamples = segment.samples
                        val durationMs = (rawSamples.size.toLong() * 1000L) / SAMPLE_RATE
                        if (durationMs < MIN_SEGMENT_MS) continue

                        val normalized = normalizeFloatAudio(rawSamples)

                        // 1. Neural speaker embedding (3D-Speaker CAM++)
                        val tEmb0 = System.currentTimeMillis()
                        val embedding = extractEmbedding(speakerExtractor, normalized)
                        val embMs = (System.currentTimeMillis() - tEmb0).coerceAtLeast(1L)
                        val (match, profiles) = synchronized(clustererLock) {
                            val assigned = speakerClusterer.assign(embedding, durationMs)
                            assigned to speakerClusterer.currentProfiles()
                        }

                        // 2. Multilingual DE/EN ASR (Parakeet-TDT-0.6B-v3-int8)
                        val tAsr0 = System.currentTimeMillis()
                        val transcript = decodeSpeech(recognizer, normalized)
                        val asrMs = (System.currentTimeMillis() - tAsr0).coerceAtLeast(1L)
                        if (transcript.isBlank()) continue

                        val detectedLang = TranscriptStitcher.detectLanguage(transcript)
                        val resultSegment = RoomSpeechSegment(
                            transcript = transcript,
                            detectedLanguage = detectedLang,
                            speakerId = match.speakerId,
                            speakerName = match.displayName,
                            durationMs = durationMs,
                            asrLatencyMs = asrMs,
                            speakerEmbeddingLatencyMs = embMs,
                            timestampMs = System.currentTimeMillis(),
                            speakersSnapshot = profiles,
                            audioSamples = rawSamples,
                            sampleRateHz = SAMPLE_RATE,
                        )
                        postIfActive(sessionId) { onSegmentReady(resultSegment) }
                    }
                }
            } catch (_: SecurityException) {
                postIfActive(sessionId) { onError("Microphone permission is needed for live room capture") }
            } catch (ex: Throwable) {
                if (running && sessionCounter.get() == sessionId) {
                    postIfActive(sessionId) { onError(ex.message ?: "Local speech capture failed") }
                }
            } finally {
                runCatching { agc?.release() }
                runCatching {
                    if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop()
                    }
                }
                runCatching { recorder.release() }
            }
        }
    }

    override fun pause() {
        paused = true
        resetVadRequested = true
    }

    override fun resume() {
        resetVadRequested = true
        paused = false
    }

    override fun stop() {
        running = false
        paused = false
        sessionCounter.incrementAndGet()
        val t = workerThread
        workerThread = null
        t?.interrupt()
    }

    override fun renameSpeaker(speakerId: String, newName: String) {
        synchronized(clustererLock) {
            speakerClusterer.rename(speakerId, newName)
        }
    }

    override fun resetSpeakers() {
        synchronized(clustererLock) {
            speakerClusterer.reset()
        }
    }

    override fun deleteDownloadedModels() {
        stop()
        releaseNativeModels()
        modelManager.deleteAll()
    }

    override fun destroy() {
        stop()
        releaseNativeModels()
    }

    @Synchronized
    private fun obtainVad(): Vad {
        val threshold = MicSensitivity.vadThreshold(micSensitivity)
        cachedVad?.let { existing ->
            if (threshold == cachedVadThreshold) return existing
            runCatching { existing.release() }
            cachedVad = null
        }
        val config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = SherpaModelManager.SILERO_VAD_ASSET,
                threshold = threshold,
                minSilenceDuration = 0.42f,
                minSpeechDuration = 0.30f,
                windowSize = SILERO_WINDOW_SAMPLES,
                maxSpeechDuration = 4.2f,
            ),
            sampleRate = SAMPLE_RATE,
            numThreads = 1,
            provider = "cpu",
        )
        return Vad(assetManager = appContext.assets, config = config).also {
            cachedVad = it
            cachedVadThreshold = threshold
        }
    }

    @Synchronized
    private fun obtainSpeakerExtractor(): SpeakerEmbeddingExtractor {
        cachedSpeakerExtractor?.let { return it }
        val config = SpeakerEmbeddingExtractorConfig(
            model = SherpaModelManager.SPEAKER_MODEL_ASSET,
            numThreads = 2,
            provider = "cpu",
        )
        return SpeakerEmbeddingExtractor(assetManager = appContext.assets, config = config)
            .also { cachedSpeakerExtractor = it }
    }

    @Synchronized
    private fun obtainRecognizer(): OfflineRecognizer {
        cachedRecognizer?.let { return it }
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val config = OfflineRecognizerConfig(
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = modelManager.encoderFile.absolutePath,
                    decoder = modelManager.decoderFile.absolutePath,
                    joiner = modelManager.joinerFile.absolutePath,
                ),
                tokens = modelManager.tokensFile.absolutePath,
                modelType = "nemo_transducer",
                numThreads = threads,
                provider = "cpu",
            ),
        )
        return OfflineRecognizer(assetManager = null, config = config).also { cachedRecognizer = it }
    }

    @Synchronized
    private fun releaseNativeModels() {
        runCatching { cachedVad?.release() }
        cachedVad = null
        runCatching { cachedSpeakerExtractor?.release() }
        cachedSpeakerExtractor = null
        runCatching { cachedRecognizer?.release() }
        cachedRecognizer = null
    }

    private fun extractEmbedding(extractor: SpeakerEmbeddingExtractor, samples: FloatArray): FloatArray? {
        var result: FloatArray? = null
        extractor.createStream().use { stream ->
            stream.acceptWaveform(samples, SAMPLE_RATE)
            stream.inputFinished()
            if (extractor.isReady(stream)) {
                result = extractor.compute(stream)
            }
        }
        return result
    }

    private fun decodeSpeech(recognizer: OfflineRecognizer, samples: FloatArray): String {
        var text = ""
        recognizer.createStream().use { stream ->
            stream.acceptWaveform(samples, SAMPLE_RATE)
            recognizer.decode(stream)
            text = recognizer.getResult(stream).text.trim()
        }
        return text
    }

    private fun normalizeFloatAudio(samples: FloatArray): FloatArray {
        var peak = 0f
        for (s in samples) {
            val mag = abs(s)
            if (mag > peak) peak = mag
        }
        if (peak <= 0.001f || peak >= 0.45f) return samples
        val gain = min(10f, 0.70f / peak)
        if (gain <= 1.1f) return samples
        return FloatArray(samples.size) { i -> (samples[i] * gain).coerceIn(-1f, 1f) }
    }

    private fun readFullWindow(recorder: AudioRecord, target: ShortArray): Int {
        var offset = 0
        while (offset < target.size && running) {
            val read = recorder.read(target, offset, target.size - offset)
            if (read < 0) return read
            if (read == 0) break
            offset += read
        }
        return offset
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(bufferBytes: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
        )
        for (source in sources) {
            val candidate = runCatching {
                AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes,
                )
            }.getOrNull()
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                return candidate
            }
            runCatching { candidate?.release() }
        }
        return null
    }

    private fun postIfActive(sessionId: Long, action: () -> Unit) {
        mainHandler.post {
            if (running && sessionCounter.get() == sessionId) {
                action()
            }
        }
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val SILERO_WINDOW_SAMPLES = 512
        const val MIN_SEGMENT_MS = 280L
        const val METER_INTERVAL_MS = 100L
    }
}
