package net.indexarr.transl

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.sqrt

data class CapturedAudioClip(
    val wavBytes: ByteArray,
    val durationMs: Long,
    val speechDurationMs: Long,
    val sampleRateHz: Int = WavEncoder.DEFAULT_SAMPLE_RATE_HZ,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CapturedAudioClip) return false
        return wavBytes.contentEquals(other.wavBytes) &&
            durationMs == other.durationMs &&
            speechDurationMs == other.speechDurationMs &&
            sampleRateHz == other.sampleRateHz
    }

    override fun hashCode(): Int {
        var result = wavBytes.contentHashCode()
        result = 31 * result + durationMs.hashCode()
        result = 31 * result + speechDurationMs.hashCode()
        result = 31 * result + sampleRateHz
        return result
    }
}

interface RoomAudioCapturePort {
    fun start(
        onClipReady: (CapturedAudioClip) -> Unit,
        onSpeechActivity: (isSpeaking: Boolean, level: Float) -> Unit,
        onError: (String) -> Unit,
    )
    fun pause()
    fun resume()
    fun stop()
    fun destroy() = stop()
}

object NoOpRoomAudioCapture : RoomAudioCapturePort {
    override fun start(
        onClipReady: (CapturedAudioClip) -> Unit,
        onSpeechActivity: (isSpeaking: Boolean, level: Float) -> Unit,
        onError: (String) -> Unit,
    ) = onError("Room audio capture is not configured")

    override fun pause() = Unit
    override fun resume() = Unit
    override fun stop() = Unit
}

/** Encodes 16-bit mono PCM samples into standard RIFF/WAVE bytes and Base64 strings. */
object WavEncoder {
    const val DEFAULT_SAMPLE_RATE_HZ = 16_000
    const val HEADER_SIZE_BYTES = 44
    private const val CHANNELS = 1
    private const val BITS_PER_SAMPLE = 16

    fun encodePcm16Mono(
        samples: ShortArray,
        sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
    ): ByteArray = encodePcm16Mono(listOf(samples), sampleRateHz)

    fun encodePcm16Mono(
        chunks: List<ShortArray>,
        sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
    ): ByteArray {
        val totalSamples = chunks.sumOf { it.size }
        val dataBytes = totalSamples * 2
        val byteRate = sampleRateHz * CHANNELS * (BITS_PER_SAMPLE / 8)
        val blockAlign = CHANNELS * (BITS_PER_SAMPLE / 8)
        val output = ByteArrayOutputStream(HEADER_SIZE_BYTES + dataBytes)

        output.writeAscii("RIFF")
        output.writeIntLe(36 + dataBytes)
        output.writeAscii("WAVE")
        output.writeAscii("fmt ")
        output.writeIntLe(16) // PCM fmt chunk size
        output.writeShortLe(1) // PCM linear quantization
        output.writeShortLe(CHANNELS)
        output.writeIntLe(sampleRateHz)
        output.writeIntLe(byteRate)
        output.writeShortLe(blockAlign)
        output.writeShortLe(BITS_PER_SAMPLE)
        output.writeAscii("data")
        output.writeIntLe(dataBytes)

        for (chunk in chunks) {
            for (sample in chunk) {
                val value = sample.toInt()
                output.write(value and 0xFF)
                output.write((value ushr 8) and 0xFF)
            }
        }
        return output.toByteArray()
    }

    fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun ByteArrayOutputStream.writeAscii(text: String) {
        for (ch in text) write(ch.code)
    }

    private fun ByteArrayOutputStream.writeIntLe(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
        write((value ushr 16) and 0xFF)
        write((value ushr 24) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeShortLe(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
    }
}

data class SegmenterStep(
    val isSpeaking: Boolean,
    val level: Float,
    val completedClip: CapturedAudioClip? = null,
)

/**
 * Pure-Kotlin adaptive Voice Activity Detector (VAD) and utterance segmenter.
 *
 * Tracks a slow EMA ambient noise floor, buffers a pre-roll window so initial syllables are not
 * clipped, uses hysteresis to avoid chopping soft endings, and splits long monologues cleanly on
 * short pauses or at a hard ceiling so live translations stay responsive.
 */
class AdaptiveSpeechSegmenter(
    private val config: Config = Config(),
) {
    data class Config(
        val sampleRateHz: Int = WavEncoder.DEFAULT_SAMPLE_RATE_HZ,
        val preRollMs: Long = 320L,
        val minSpeechOnsetMs: Long = 120L,
        val minClipSpeechMs: Long = 350L,
        val endSilenceMs: Long = 850L,
        val trailingSilenceKeepMs: Long = 200L,
        val softMaxSpeechMs: Long = 10_000L,
        val softSplitSilenceMs: Long = 300L,
        val maxClipDurationMs: Long = 15_000L,
        val initialNoiseFloorRms: Double = 220.0,
        val minNoiseFloorRms: Double = 100.0,
        val maxNoiseFloorRms: Double = 1_200.0,
        val minSpeechRms: Double = 450.0,
        val minContinueRms: Double = 300.0,
        val speechThresholdMultiplier: Double = 2.5,
        val continueThresholdMultiplier: Double = 1.7,
        val noiseFloorAlpha: Double = 0.08,
    )

    private class TimedFrame(val samples: ShortArray, val durationMs: Long)

    private val preRollFrames = ArrayDeque<TimedFrame>()
    private var preRollDurationMs = 0L

    private val onsetFrames = mutableListOf<TimedFrame>()
    private var onsetDurationMs = 0L

    private val activeFrames = mutableListOf<TimedFrame>()
    private var activeDurationMs = 0L
    private var activeSpeechMs = 0L
    private var trailingSilenceMs = 0L
    private var inSpeech = false

    var noiseFloorRms: Double = config.initialNoiseFloorRms
        private set

    fun processFrame(frame: ShortArray, count: Int = frame.size): SegmenterStep {
        if (count <= 0) return SegmenterStep(inSpeech, 0f, null)
        val copied = frame.copyOf(count)
        val durationMs = max(1L, (count.toLong() * 1000L) / config.sampleRateHz)
        val rms = computeRms(copied)
        val level = normalizedLevel(rms)
        val timed = TimedFrame(copied, durationMs)

        if (!inSpeech) {
            val startThreshold = max(config.minSpeechRms, noiseFloorRms * config.speechThresholdMultiplier)
            if (rms >= startThreshold) {
                // If the energy is still within plausible ambient-noise bounds, let the floor track
                // upward gently so a noisy room (fan/café hum) calibrates without false triggers.
                if (rms <= config.maxNoiseFloorRms) {
                    updateNoiseFloor(rms, config.noiseFloorAlpha)
                }
                onsetFrames.add(timed)
                onsetDurationMs += durationMs
                if (onsetDurationMs >= config.minSpeechOnsetMs) {
                    inSpeech = true
                    activeFrames.clear()
                    activeDurationMs = 0L
                    for (pre in preRollFrames) {
                        activeFrames.add(pre)
                        activeDurationMs += pre.durationMs
                    }
                    preRollFrames.clear()
                    preRollDurationMs = 0L
                    for (onset in onsetFrames) {
                        activeFrames.add(onset)
                        activeDurationMs += onset.durationMs
                    }
                    activeSpeechMs = onsetDurationMs
                    trailingSilenceMs = 0L
                    onsetFrames.clear()
                    onsetDurationMs = 0L
                }
            } else {
                if (onsetFrames.isNotEmpty()) {
                    for (onset in onsetFrames) {
                        pushPreRoll(onset)
                    }
                    onsetFrames.clear()
                    onsetDurationMs = 0L
                }
                updateNoiseFloor(rms, config.noiseFloorAlpha)
                pushPreRoll(timed)
            }
            return SegmenterStep(isSpeaking = inSpeech, level = level, completedClip = null)
        }

        // Currently in speech.
        activeFrames.add(timed)
        activeDurationMs += durationMs
        val continueThreshold = max(config.minContinueRms, noiseFloorRms * config.continueThresholdMultiplier)
        if (rms >= continueThreshold) {
            activeSpeechMs += durationMs
            trailingSilenceMs = 0L
            if (rms <= config.maxNoiseFloorRms) {
                updateNoiseFloor(rms, config.noiseFloorAlpha * 0.25)
            }
        } else {
            trailingSilenceMs += durationMs
            if (trailingSilenceMs >= 200L) {
                updateNoiseFloor(rms, config.noiseFloorAlpha * 0.5)
            }
        }

        val hitHardMax = activeDurationMs >= config.maxClipDurationMs
        val hitSoftSplit = activeDurationMs >= config.softMaxSpeechMs &&
            trailingSilenceMs >= config.softSplitSilenceMs
        val hitEndSilence = trailingSilenceMs >= config.endSilenceMs

        if (hitHardMax || hitSoftSplit || hitEndSilence) {
            val clip = buildAndResetActiveClip(preserveTailForPreRoll = hitHardMax)
            return SegmenterStep(isSpeaking = false, level = level, completedClip = clip)
        }

        return SegmenterStep(isSpeaking = true, level = level, completedClip = null)
    }

    fun flush(): CapturedAudioClip? {
        val clip = if (inSpeech) buildAndResetActiveClip(preserveTailForPreRoll = false) else null
        reset(preserveNoiseFloor = true)
        return clip
    }

    fun reset(preserveNoiseFloor: Boolean = true) {
        preRollFrames.clear()
        preRollDurationMs = 0L
        onsetFrames.clear()
        onsetDurationMs = 0L
        activeFrames.clear()
        activeDurationMs = 0L
        activeSpeechMs = 0L
        trailingSilenceMs = 0L
        inSpeech = false
        if (!preserveNoiseFloor) {
            noiseFloorRms = config.initialNoiseFloorRms
        }
    }

    private fun buildAndResetActiveClip(preserveTailForPreRoll: Boolean): CapturedAudioClip? {
        val speechMs = activeSpeechMs
        val excessSilenceMs = (trailingSilenceMs - config.trailingSilenceKeepMs).coerceAtLeast(0L)
        var droppedMs = 0L
        var endIndex = activeFrames.size
        while (endIndex > 1 && droppedMs + activeFrames[endIndex - 1].durationMs <= excessSilenceMs) {
            endIndex -= 1
            droppedMs += activeFrames[endIndex].durationMs
        }

        val clip = if (speechMs >= config.minClipSpeechMs && endIndex > 0) {
            val keptFrames = activeFrames.subList(0, endIndex)
            val keptDurationMs = keptFrames.sumOf { it.durationMs }
            val wav = WavEncoder.encodePcm16Mono(keptFrames.map { it.samples }, config.sampleRateHz)
            CapturedAudioClip(
                wavBytes = wav,
                durationMs = keptDurationMs,
                speechDurationMs = speechMs,
                sampleRateHz = config.sampleRateHz,
            )
        } else {
            null
        }

        val tailToKeep = if (preserveTailForPreRoll) {
            val collected = mutableListOf<TimedFrame>()
            var kept = 0L
            for (i in activeFrames.lastIndex downTo 0) {
                val f = activeFrames[i]
                if (kept + f.durationMs > 120L && collected.isNotEmpty()) break
                collected.add(f)
                kept += f.durationMs
            }
            collected.asReversed()
        } else {
            emptyList()
        }

        activeFrames.clear()
        activeDurationMs = 0L
        activeSpeechMs = 0L
        trailingSilenceMs = 0L
        inSpeech = false
        preRollFrames.clear()
        preRollDurationMs = 0L
        for (f in tailToKeep) {
            pushPreRoll(f)
        }
        return clip
    }

    private fun pushPreRoll(frame: TimedFrame) {
        preRollFrames.addLast(frame)
        preRollDurationMs += frame.durationMs
        while (preRollDurationMs > config.preRollMs && preRollFrames.size > 1) {
            val removed = preRollFrames.removeFirst()
            preRollDurationMs -= removed.durationMs
        }
    }

    private fun updateNoiseFloor(rms: Double, alpha: Double) {
        noiseFloorRms = ((1.0 - alpha) * noiseFloorRms + alpha * rms)
            .coerceIn(config.minNoiseFloorRms, config.maxNoiseFloorRms)
    }

    companion object {
        fun computeRms(samples: ShortArray, count: Int = samples.size): Double {
            if (count <= 0) return 0.0
            var sumSquares = 0.0
            for (i in 0 until count) {
                val s = samples[i].toDouble()
                sumSquares += s * s
            }
            return sqrt(sumSquares / count)
        }

        fun normalizedLevel(rms: Double): Float {
            if (rms <= 0.0) return 0f
            return sqrt((rms / 6_000.0).coerceIn(0.0, 1.0)).toFloat()
        }
    }
}

/**
 * Silent room microphone capture backed by Android [AudioRecord]. Produces zero system chimes or
 * beeps, runs VAD off the main thread, and delivers completed WAV clips on the main looper.
 */
class AndroidRoomAudioCapture(
    private val segmenterConfig: AdaptiveSpeechSegmenter.Config = AdaptiveSpeechSegmenter.Config(),
) : RoomAudioCapturePort {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionCounter = AtomicLong(0)

    @Volatile
    private var running = false

    @Volatile
    private var paused = false

    @Volatile
    private var resetRequested = false

    private var workerThread: Thread? = null

    @SuppressLint("MissingPermission")
    override fun start(
        onClipReady: (CapturedAudioClip) -> Unit,
        onSpeechActivity: (isSpeaking: Boolean, level: Float) -> Unit,
        onError: (String) -> Unit,
    ) {
        stop()
        val sessionId = sessionCounter.incrementAndGet()
        running = true
        paused = false
        resetRequested = false

        workerThread = thread(name = "transl-room-audio-$sessionId", isDaemon = true) {
            val sampleRate = segmenterConfig.sampleRateHz
            val minBufferBytes = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBufferBytes <= 0) {
                postIfActive(sessionId) { onError("Microphone does not support 16 kHz mono audio capture") }
                return@thread
            }

            val frameSamples = sampleRate / 50 // 20 ms = 320 samples
            val bufferBytes = max(minBufferBytes * 2, frameSamples * 2 * 8)
            val recorder = createAudioRecord(sampleRate, bufferBytes)
            if (recorder == null) {
                postIfActive(sessionId) {
                    onError("Could not open the microphone for silent room capture. Check microphone permission.")
                }
                return@thread
            }

            val segmenter = AdaptiveSpeechSegmenter(segmenterConfig)
            val readBuffer = ShortArray(frameSamples)
            var lastUiSpeaking = false
            var lastMeterPostMs = 0L

            try {
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    postIfActive(sessionId) { onError("Microphone could not start recording") }
                    return@thread
                }

                while (running && sessionCounter.get() == sessionId) {
                    val read = recorder.read(readBuffer, 0, readBuffer.size)
                    if (read < 0) {
                        if (running && sessionCounter.get() == sessionId) {
                            postIfActive(sessionId) { onError("Microphone read failed (code $read)") }
                        }
                        break
                    }
                    if (read == 0) continue

                    if (paused) {
                        if (resetRequested) {
                            segmenter.reset(preserveNoiseFloor = true)
                            resetRequested = false
                        }
                        if (lastUiSpeaking) {
                            lastUiSpeaking = false
                            postIfActive(sessionId) { onSpeechActivity(false, 0f) }
                        }
                        continue
                    }

                    if (resetRequested) {
                        segmenter.reset(preserveNoiseFloor = true)
                        resetRequested = false
                    }

                    val step = segmenter.processFrame(readBuffer, read)
                    val now = System.currentTimeMillis()
                    if (step.isSpeaking != lastUiSpeaking || now - lastMeterPostMs >= METER_INTERVAL_MS) {
                        lastUiSpeaking = step.isSpeaking
                        lastMeterPostMs = now
                        postIfActive(sessionId) { onSpeechActivity(step.isSpeaking, step.level) }
                    }
                    step.completedClip?.let { clip ->
                        postIfActive(sessionId) { onClipReady(clip) }
                    }
                }
            } catch (_: SecurityException) {
                postIfActive(sessionId) { onError("Microphone permission is needed for live room capture") }
            } catch (ex: Exception) {
                if (running && sessionCounter.get() == sessionId) {
                    postIfActive(sessionId) { onError(ex.message ?: "Room audio capture failed") }
                }
            } finally {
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
        resetRequested = true
    }

    override fun resume() {
        resetRequested = true
        paused = false
    }

    override fun stop() {
        running = false
        paused = false
        sessionCounter.incrementAndGet()
        val thread = workerThread
        workerThread = null
        thread?.interrupt()
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(sampleRate: Int, bufferBytes: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        for (source in sources) {
            val candidate = runCatching {
                AudioRecord(
                    source,
                    sampleRate,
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
        const val METER_INTERVAL_MS = 100L
    }
}
