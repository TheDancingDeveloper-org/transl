package net.indexarr.transl

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

class RoomAudioCaptureTest {
    @Test
    fun wavEncoderWritesValidRiffPcm16MonoHeaderAndSamples() {
        val samples = shortArrayOf(0, 1000, -1000, Short.MAX_VALUE, Short.MIN_VALUE)
        val wav = WavEncoder.encodePcm16Mono(samples, sampleRateHz = 16_000)

        assertEquals(WavEncoder.HEADER_SIZE_BYTES + samples.size * 2, wav.size)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals("WAVE", String(wav, 8, 4))
        assertEquals("fmt ", String(wav, 12, 4))
        assertEquals("data", String(wav, 36, 4))

        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + samples.size * 2, buf.getInt(4))
        assertEquals(16, buf.getInt(16)) // PCM fmt chunk size
        assertEquals(1.toShort(), buf.getShort(20)) // PCM format
        assertEquals(1.toShort(), buf.getShort(22)) // Mono
        assertEquals(16_000, buf.getInt(24)) // Sample rate
        assertEquals(32_000, buf.getInt(28)) // Byte rate
        assertEquals(2.toShort(), buf.getShort(32)) // Block align
        assertEquals(16.toShort(), buf.getShort(34)) // Bits per sample
        assertEquals(samples.size * 2, buf.getInt(40)) // Data bytes

        val decodedSamples = ShortArray(samples.size) { i ->
            buf.getShort(WavEncoder.HEADER_SIZE_BYTES + i * 2)
        }
        assertArrayEquals(samples, decodedSamples)

        val encodedBase64 = WavEncoder.encodeBase64(wav)
        assertArrayEquals(wav, Base64.getDecoder().decode(encodedBase64))
    }

    @Test
    fun wavEncoderSupportsMultipleChunksEquivalentlyToSingleArray() {
        val a = shortArrayOf(12, -34, 567)
        val b = shortArrayOf(-890, 1234)
        val single = WavEncoder.encodePcm16Mono(a + b)
        val multi = WavEncoder.encodePcm16Mono(listOf(a, b))

        assertArrayEquals(single, multi)
    }

    @Test
    fun segmenterIgnoresPureSilenceAndAdaptsNoiseFloor() {
        val segmenter = AdaptiveSpeechSegmenter()
        val quietFrame = constantFrame(amplitude = 120)

        repeat(100) { // 2 seconds of quiet room
            val step = segmenter.processFrame(quietFrame)
            assertFalse(step.isSpeaking)
            assertNull(step.completedClip)
        }

        assertTrue("Noise floor should adapt down toward ambient room level", segmenter.noiseFloorRms < 160.0)
    }

    @Test
    fun segmenterDiscardsShortTransientClicks() {
        val segmenter = AdaptiveSpeechSegmenter()
        val quiet = constantFrame(100)
        val loudClick = constantFrame(4_000)

        repeat(20) { assertNull(segmenter.processFrame(quiet).completedClip) }
        repeat(3) { assertNull(segmenter.processFrame(loudClick).completedClip) } // 60 ms click (< 120 ms onset)
        repeat(60) { assertNull(segmenter.processFrame(quiet).completedClip) }
    }

    @Test
    fun segmenterEmitsWavClipAfterSpeechAndTrailingPauseWithPreRoll() {
        val segmenter = AdaptiveSpeechSegmenter()
        val quiet = constantFrame(100)
        val speech = alternatingFrame(amplitude = 3_500)

        // 500 ms ambient pre-roll
        repeat(25) { assertNull(segmenter.processFrame(quiet).completedClip) }

        // 800 ms speech (40 frames * 20 ms)
        var sawSpeaking = false
        repeat(40) {
            val step = segmenter.processFrame(speech)
            if (step.isSpeaking) sawSpeaking = true
            assertNull(step.completedClip)
        }
        assertTrue(sawSpeaking)

        // 1000 ms pause -> should emit once endSilenceMs (850 ms) is reached
        var emitted: CapturedAudioClip? = null
        repeat(50) {
            val step = segmenter.processFrame(quiet)
            if (step.completedClip != null) emitted = step.completedClip
        }

        val clip = emitted
        assertNotNull(clip)
        assertTrue(clip!!.speechDurationMs >= 700L)
        // Includes ~320 ms pre-roll + 800 ms speech + <=200 ms trailing silence keep, trimmed well below full 1s pause
        assertTrue("Clip should include pre-roll", clip.durationMs >= 1_000L)
        assertTrue("Clip should trim excess trailing silence", clip.durationMs <= 1_450L)
        assertEquals("RIFF", String(clip.wavBytes, 0, 4))
    }

    @Test
    fun segmenterAdaptsToNoisyRoomWithoutFalseTriggers() {
        val segmenter = AdaptiveSpeechSegmenter()
        val roomHum = alternatingFrame(amplitude = 900)
        val louderVoice = alternatingFrame(amplitude = 5_000)

        // Let adaptive noise floor settle around 900 RMS
        repeat(120) {
            val step = segmenter.processFrame(roomHum)
            assertNull(step.completedClip)
        }
        assertTrue(segmenter.noiseFloorRms > 600.0)

        // Now speak well above the noise floor
        repeat(35) { segmenter.processFrame(louderVoice) }
        var emitted: CapturedAudioClip? = null
        repeat(60) {
            segmenter.processFrame(roomHum).completedClip?.let { emitted = it }
        }
        assertNotNull(emitted)
    }

    @Test
    fun segmenterSoftSplitsLongSpeechOnShortPause() {
        val config = AdaptiveSpeechSegmenter.Config(
            softMaxSpeechMs = 2_000L,
            softSplitSilenceMs = 200L,
            endSilenceMs = 850L,
            maxClipDurationMs = 5_000L,
        )
        val segmenter = AdaptiveSpeechSegmenter(config)
        val quiet = constantFrame(100)
        val speech = alternatingFrame(amplitude = 3_500)

        repeat(15) { segmenter.processFrame(quiet) }
        // 2.2 seconds of continuous speech
        repeat(110) { assertNull(segmenter.processFrame(speech).completedClip) }

        // A short 240 ms pause (well below endSilenceMs=850 ms) should trigger soft split
        var emitted: CapturedAudioClip? = null
        repeat(12) {
            segmenter.processFrame(quiet).completedClip?.let { emitted = it }
        }
        assertNotNull(emitted)
    }

    @Test
    fun segmenterHardSplitsContinuousMonologueAtMaxDuration() {
        val config = AdaptiveSpeechSegmenter.Config(
            softMaxSpeechMs = 4_000L,
            maxClipDurationMs = 2_000L,
        )
        val segmenter = AdaptiveSpeechSegmenter(config)
        val speech = alternatingFrame(amplitude = 3_500)

        var emitted: CapturedAudioClip? = null
        repeat(120) { // 2.4 seconds non-stop speech
            segmenter.processFrame(speech).completedClip?.let { emitted = it }
        }
        assertNotNull(emitted)
        assertTrue(emitted!!.durationMs >= 1_900L)
    }

    @Test
    fun flushEmitsInProgressSpeechAndResetClearsIt() {
        val segmenter = AdaptiveSpeechSegmenter()
        val speech = alternatingFrame(amplitude = 3_500)

        repeat(30) { segmenter.processFrame(speech) } // 600 ms
        val flushed = segmenter.flush()
        assertNotNull(flushed)
        assertNull(segmenter.flush())

        repeat(30) { segmenter.processFrame(speech) }
        segmenter.reset()
        assertNull(segmenter.flush())
    }

    private fun constantFrame(amplitude: Short, samples: Int = 320): ShortArray =
        ShortArray(samples) { amplitude }

    private fun alternatingFrame(amplitude: Short, samples: Int = 320): ShortArray =
        ShortArray(samples) { i -> if (i % 2 == 0) amplitude else (-amplitude).toShort() }
}
