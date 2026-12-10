package net.indexarr.transl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MicSensitivityTest {
    @Test
    fun thresholdFallsAsSensitivityRises() {
        assertTrue(MicSensitivity.vadThreshold(0f) > MicSensitivity.vadThreshold(0.5f))
        assertTrue(MicSensitivity.vadThreshold(0.5f) > MicSensitivity.vadThreshold(1f))
        assertTrue(MicSensitivity.vadThreshold(MicSensitivity.DEFAULT) < 0.5f)
    }

    @Test
    fun gainIsUnityAtZeroAndGrowsWithSensitivity() {
        assertEquals(1f, MicSensitivity.inputGain(0f), 0.0001f)
        assertEquals(16f, MicSensitivity.inputGain(1f), 0.001f)
        assertTrue(MicSensitivity.inputGain(MicSensitivity.DEFAULT) > 1f)
    }

    @Test
    fun clampHandlesOutOfRangeAndNaN() {
        assertEquals(1f, MicSensitivity.clamp(5f), 0f)
        assertEquals(0f, MicSensitivity.clamp(-1f), 0f)
        assertEquals(MicSensitivity.DEFAULT, MicSensitivity.clamp(Float.NaN), 0f)
    }

    @Test
    fun applyGainClipsToFullScale() {
        val buf = floatArrayOf(0.1f, 0.5f, -0.5f)
        MicSensitivity.applyGain(buf, 3, 4f)
        assertEquals(0.4f, buf[0], 0.0001f)
        assertEquals(1f, buf[1], 0f)
        assertEquals(-1f, buf[2], 0f)
    }
}
