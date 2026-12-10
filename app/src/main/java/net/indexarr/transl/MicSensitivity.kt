package net.indexarr.transl

import android.content.Context
import kotlin.math.pow

/**
 * User-facing microphone sensitivity for live room capture.
 *
 * A single 0..1 slider drives two things: the Silero VAD speech-probability threshold (lower = quieter
 * speech counts as speech) and a software input gain applied before the VAD, so far-away or soft
 * speakers are lifted above the detection floor. 0.5 is the default and already more sensitive than
 * the former fixed threshold of 0.5 with no gain.
 */
object MicSensitivity {
    const val MIN = 0f
    const val MAX = 1f
    const val DEFAULT = 0.5f

    private const val THRESHOLD_LEAST_SENSITIVE = 0.60f
    private const val THRESHOLD_MOST_SENSITIVE = 0.15f
    private const val MAX_GAIN_STEPS_DOUBLINGS = 4.0 // up to 16x (+24 dB)

    fun clamp(value: Float): Float = if (value.isNaN()) DEFAULT else value.coerceIn(MIN, MAX)

    fun vadThreshold(sensitivity: Float): Float {
        val s = clamp(sensitivity)
        return THRESHOLD_LEAST_SENSITIVE + (THRESHOLD_MOST_SENSITIVE - THRESHOLD_LEAST_SENSITIVE) * s
    }

    fun inputGain(sensitivity: Float): Float =
        2.0.pow(MAX_GAIN_STEPS_DOUBLINGS * clamp(sensitivity)).toFloat()

    /** Applies [gain] in place and hard-clips to [-1, 1]. */
    fun applyGain(samples: FloatArray, count: Int, gain: Float) {
        if (gain == 1f) return
        for (i in 0 until count) samples[i] = (samples[i] * gain).coerceIn(-1f, 1f)
    }
}

interface MicSensitivityStore {
    fun load(): Float
    fun save(value: Float)
}

class SharedPrefsMicSensitivityStore(context: Context) : MicSensitivityStore {
    private val preferences = context.applicationContext.getSharedPreferences(
        "mic_sensitivity_settings",
        Context.MODE_PRIVATE,
    )

    override fun load(): Float = MicSensitivity.clamp(preferences.getFloat(KEY, MicSensitivity.DEFAULT))

    override fun save(value: Float) {
        preferences.edit().putFloat(KEY, MicSensitivity.clamp(value)).apply()
    }

    private companion object {
        const val KEY = "sensitivity"
    }
}
