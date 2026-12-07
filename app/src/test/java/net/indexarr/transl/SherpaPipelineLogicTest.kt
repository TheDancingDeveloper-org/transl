package net.indexarr.transl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SherpaPipelineLogicTest {
    @Test
    fun speakerClustererEnrollsMatchesAndAvoidsShortClipSpuriousSpeakers() {
        val clusterer = SpeakerClusterer()

        // First voice enrolls Speaker 1
        val voiceA1 = floatArrayOf(1f, 0f, 0f, 0f)
        val match1 = clusterer.assign(voiceA1, speechDurationMs = 2_000L)
        assertEquals("speaker_1", match1.speakerId)
        assertEquals("Speaker 1", match1.displayName)
        assertTrue(match1.isNewSpeaker)

        // Similar voice matches Speaker 1 and updates EMA centroid
        val voiceA2 = floatArrayOf(0.95f, 0.25f, 0f, 0f)
        val match2 = clusterer.assign(voiceA2, speechDurationMs = 1_800L)
        assertEquals("speaker_1", match2.speakerId)
        assertFalse(match2.isNewSpeaker)
        assertTrue(match2.similarity > 0.8f)

        // Short (<1.4s) noisy exclamation with orthogonal embedding does NOT enroll a spurious speaker
        val shortNoise = floatArrayOf(0f, 0f, 1f, 0f)
        val matchShort = clusterer.assign(shortNoise, speechDurationMs = 700L)
        assertEquals("speaker_1", matchShort.speakerId)
        assertFalse(matchShort.isNewSpeaker)
        assertEquals(1, clusterer.currentProfiles().size)

        // Longer distinct voice enrolls Speaker 2
        val voiceB1 = floatArrayOf(0f, 0f, 1f, 0f)
        val match3 = clusterer.assign(voiceB1, speechDurationMs = 2_100L)
        assertEquals("speaker_2", match3.speakerId)
        assertEquals("Speaker 2", match3.displayName)
        assertTrue(match3.isNewSpeaker)
        assertEquals(2, clusterer.currentProfiles().size)

        // Rename persists across subsequent matches
        clusterer.rename("speaker_2", "Max")
        val voiceB2 = floatArrayOf(0f, 0.1f, 0.99f, 0f)
        val match4 = clusterer.assign(voiceB2, speechDurationMs = 1_600L)
        assertEquals("speaker_2", match4.speakerId)
        assertEquals("Max", match4.displayName)
        assertEquals("Max", clusterer.currentProfiles()[1].displayName)

        // Null or zero vector falls back to most recent active speaker cleanly
        val fallback = clusterer.assign(floatArrayOf(0f, 0f, 0f, 0f), speechDurationMs = 1_500L)
        assertEquals("speaker_2", fallback.speakerId)
        assertEquals("Max", fallback.displayName)

        // Reset clears all enrolled profiles
        clusterer.reset()
        assertTrue(clusterer.currentProfiles().isEmpty())
    }

    @Test
    fun detectLanguageDistinguishesGermanAndEnglish() {
        assertEquals(Language.GERMAN, TranscriptStitcher.detectLanguage("Wir können heute Abend sehr gut essen gehen."))
        assertEquals(Language.GERMAN, TranscriptStitcher.detectLanguage("Schön, dass ihr hier seid!"))
        assertEquals(Language.ENGLISH, TranscriptStitcher.detectLanguage("We can have dinner together tonight, thanks!"))
        assertEquals(Language.ENGLISH, TranscriptStitcher.detectLanguage("That sounds really good to me."))
        // Ambiguous single word respects fallback
        assertEquals(Language.ENGLISH, TranscriptStitcher.detectLanguage("OK", fallback = Language.ENGLISH))
        assertEquals(Language.GERMAN, TranscriptStitcher.detectLanguage("123", fallback = Language.GERMAN))
    }

    @Test
    fun deduplicateOverlapStripsBoundaryWordsAndDetectsRedundantClips() {
        assertEquals(
            "wie geht es dir?",
            TranscriptStitcher.deduplicateOverlap("Hallo und guten Morgen", "Guten Morgen, wie geht es dir?"),
        )
        assertEquals(
            "to the station",
            TranscriptStitcher.deduplicateOverlap("We are going", "are going to the station"),
        )
        assertEquals(
            "",
            TranscriptStitcher.deduplicateOverlap("Guten Morgen zusammen", "Morgen zusammen."),
        )
        assertEquals(
            "Ganz neuer Satz.",
            TranscriptStitcher.deduplicateOverlap("Hallo Welt.", "Ganz neuer Satz."),
        )
    }

    @Test
    fun shouldCoalesceMergesUnfinishedSameSpeakerClausesAndSplitsSpeakerOrLanguageChanges() {
        val unfinishedGerman = TranslationResult(
            sourceText = "Ich glaube wir sollten morgen",
            translatedText = "I think we should tomorrow",
            direction = TranslationDirection(Language.GERMAN, Language.ENGLISH),
            origin = TranslationOrigin.ONLINE,
            speakerName = "Speaker 1",
            speakerId = "speaker_1",
            timestampMs = 10_000L,
        )

        // Same speaker, same language, unfinished clause, within 4s -> coalesce
        assertTrue(
            TranscriptStitcher.shouldCoalesce(
                previous = unfinishedGerman,
                nextSpeakerId = "speaker_1",
                nextSourceLanguage = Language.GERMAN,
                gapMs = 3_200L,
            ),
        )
        // Different speaker -> new bubble
        assertFalse(
            TranscriptStitcher.shouldCoalesce(
                previous = unfinishedGerman,
                nextSpeakerId = "speaker_2",
                nextSourceLanguage = Language.GERMAN,
                gapMs = 1_000L,
            ),
        )
        // Language switch -> new bubble
        assertFalse(
            TranscriptStitcher.shouldCoalesce(
                previous = unfinishedGerman,
                nextSpeakerId = "speaker_1",
                nextSourceLanguage = Language.ENGLISH,
                gapMs = 1_000L,
            ),
        )
        // Long pause (> 4s) -> new bubble
        assertFalse(
            TranscriptStitcher.shouldCoalesce(
                previous = unfinishedGerman,
                nextSpeakerId = "speaker_1",
                nextSourceLanguage = Language.GERMAN,
                gapMs = 5_000L,
            ),
        )

        val finishedSentence = unfinishedGerman.copy(sourceText = "Das war ein langer Tag.")
        // Finished sentence + pause > 2.5s -> new bubble
        assertFalse(
            TranscriptStitcher.shouldCoalesce(
                previous = finishedSentence,
                nextSpeakerId = "speaker_1",
                nextSourceLanguage = Language.GERMAN,
                gapMs = 3_000L,
            ),
        )
        // Short finished sentence + immediate continuation (<= 2.5s) -> coalesce
        assertTrue(
            TranscriptStitcher.shouldCoalesce(
                previous = finishedSentence,
                nextSpeakerId = "speaker_1",
                nextSourceLanguage = Language.GERMAN,
                gapMs = 1_500L,
            ),
        )

        assertEquals("Ich glaube morgen früh", TranscriptStitcher.joinText("Ich glaube...", "morgen früh"))
        assertEquals("Hallo Welt.", TranscriptStitcher.joinText("Hallo", "Welt."))
    }

    @Test
    fun speakerPaletteAssignsDistinctColorsForSpeakers1Through8() {
        val speakerIds = (1..SPEAKER_PALETTE_SIZE).map { "speaker_$it" }
        val indexMap = speakerIds.mapIndexed { idx, id -> id to idx }.toMap()

        val assigned = speakerIds.map { speakerPaletteIndex(it, indexMap) }
        assertEquals((0 until SPEAKER_PALETTE_SIZE).toList(), assigned)
        assertEquals(SPEAKER_PALETTE_SIZE, assigned.toSet().size)

        // Even before speakerIndexById is populated, speaker_1 and speaker_3 get distinct indices
        val fallback1 = speakerPaletteIndex("speaker_1", emptyMap())
        val fallback3 = speakerPaletteIndex("speaker_3", emptyMap())
        assertTrue(fallback1 != fallback3)
    }
}
