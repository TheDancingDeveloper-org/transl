package net.indexarr.transl

import kotlin.math.sqrt

data class SpeakerMatch(
    val speakerId: String,
    val displayName: String,
    val similarity: Float,
    val isNewSpeaker: Boolean,
)

/**
 * Session-only online cosine-similarity clusterer over neural speaker embeddings (e.g. 3D-Speaker
 * CAM++ 192-dim vectors).
 *
 * Keeps a running L2-normalized EMA centroid per enrolled speaker in memory (never written to
 * disk). Protects against spurious new speakers on short (<1.4s) exclamations by using a softer
 * match threshold or falling back to the most recent active speaker when speech is too brief for a
 * stable voiceprint.
 */
class SpeakerClusterer(
    private val enrollThreshold: Float = 0.42f,
    private val shortClipMatchThreshold: Float = 0.28f,
    private val minEnrollDurationMs: Long = 1_400L,
    private val centroidUpdateAlpha: Float = 0.15f,
    private val maxSpeakers: Int = 8,
) {
    private data class EnrolledSpeaker(
        val id: String,
        var displayName: String,
        var centroid: FloatArray,
        var sampleCount: Int = 1,
    )

    private val enrolled = mutableListOf<EnrolledSpeaker>()
    private var lastSpeakerId: String? = null

    fun assign(embedding: FloatArray?, speechDurationMs: Long): SpeakerMatch {
        val unit = embedding?.let(::normalizeUnit)
        if (unit == null) {
            val fallback = enrolled.firstOrNull { it.id == lastSpeakerId } ?: enrolled.firstOrNull()
            return if (fallback != null) {
                SpeakerMatch(fallback.id, fallback.displayName, similarity = 0f, isNewSpeaker = false)
            } else {
                SpeakerMatch("speaker_1", "Speaker 1", similarity = 0f, isNewSpeaker = false)
            }
        }

        if (enrolled.isEmpty()) {
            val first = EnrolledSpeaker(
                id = "speaker_1",
                displayName = "Speaker 1",
                centroid = unit,
            )
            enrolled.add(first)
            lastSpeakerId = first.id
            return SpeakerMatch(first.id, first.displayName, similarity = 1f, isNewSpeaker = true)
        }

        var bestSpeaker = enrolled[0]
        var bestScore = cosine(bestSpeaker.centroid, unit)
        for (i in 1 until enrolled.size) {
            val candidate = enrolled[i]
            val score = cosine(candidate.centroid, unit)
            if (score > bestScore) {
                bestScore = score
                bestSpeaker = candidate
            }
        }

        val isShortClip = speechDurationMs < minEnrollDurationMs
        val shouldMatchExisting = when {
            bestScore >= enrollThreshold -> true
            isShortClip && bestScore >= shortClipMatchThreshold -> true
            enrolled.size >= maxSpeakers -> true
            isShortClip -> false // fall through to recent speaker below without enrolling
            else -> false
        }

        if (shouldMatchExisting) {
            if (!isShortClip || bestScore >= enrollThreshold) {
                bestSpeaker.centroid = blendAndNormalize(bestSpeaker.centroid, unit, centroidUpdateAlpha)
                bestSpeaker.sampleCount += 1
            }
            lastSpeakerId = bestSpeaker.id
            return SpeakerMatch(bestSpeaker.id, bestSpeaker.displayName, bestScore, isNewSpeaker = false)
        }

        if (isShortClip) {
            val recent = enrolled.firstOrNull { it.id == lastSpeakerId } ?: bestSpeaker
            return SpeakerMatch(recent.id, recent.displayName, bestScore, isNewSpeaker = false)
        }

        val nextNumber = enrolled.size + 1
        val created = EnrolledSpeaker(
            id = "speaker_$nextNumber",
            displayName = "Speaker $nextNumber",
            centroid = unit,
        )
        enrolled.add(created)
        lastSpeakerId = created.id
        return SpeakerMatch(created.id, created.displayName, bestScore, isNewSpeaker = true)
    }

    fun rename(speakerId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        enrolled.firstOrNull { it.id == speakerId }?.displayName = trimmed
    }

    fun currentProfiles(): List<SpeakerProfile> = enrolled.map { sp ->
        SpeakerProfile(
            id = sp.id,
            displayName = sp.displayName,
            voiceSummary = "On-device neural voice profile (${sp.sampleCount} clips)",
        )
    }

    fun reset() {
        enrolled.clear()
        lastSpeakerId = null
    }

    companion object {
        fun normalizeUnit(vector: FloatArray): FloatArray? {
            if (vector.isEmpty()) return null
            var sumSq = 0.0
            for (v in vector) sumSq += v.toDouble() * v.toDouble()
            val norm = sqrt(sumSq)
            if (norm <= 1e-8) return null
            return FloatArray(vector.size) { i -> (vector[i] / norm).toFloat() }
        }

        fun cosine(a: FloatArray, b: FloatArray): Float {
            val len = minOf(a.size, b.size)
            if (len == 0) return 0f
            var dot = 0.0
            for (i in 0 until len) dot += a[i].toDouble() * b[i].toDouble()
            return dot.toFloat()
        }

        private fun blendAndNormalize(oldUnit: FloatArray, newUnit: FloatArray, alpha: Float): FloatArray {
            val keep = 1f - alpha
            val blended = FloatArray(oldUnit.size) { i -> keep * oldUnit[i] + alpha * newUnit[i] }
            return normalizeUnit(blended) ?: oldUnit
        }
    }
}
