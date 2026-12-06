package net.indexarr.transl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechRecognitionModeTest {
    @Test
    fun phoneSpeechServiceSelectionIsPersistedInSettings() {
        val offline = OnlineTranslationSettings(apiKey = "key")
        val phoneService = offline.copy(allowDeviceSpeechService = true)

        assertFalse(offline.allowDeviceSpeechService)
        assertTrue(phoneService.allowDeviceSpeechService)
    }

    @Test
    fun localeMatcherPrefersExactMatchThenBareCodeThenRegionalVariant() {
        assertEquals(
            "de-DE",
            SpeechLocaleMatcher.findBestLocaleMatch(Language.GERMAN, listOf("de-AT", "de-DE", "en-GB")),
        )
        assertEquals(
            "de_DE",
            SpeechLocaleMatcher.findBestLocaleMatch(Language.GERMAN, listOf("en-US", "de_DE")),
        )
        assertEquals(
            "en-GB",
            SpeechLocaleMatcher.findBestLocaleMatch(Language.ENGLISH, listOf("de-DE", "en-GB", "en-AU")),
        )
        assertEquals(
            "de",
            SpeechLocaleMatcher.findBestLocaleMatch(Language.GERMAN, listOf("de-CH", "de")),
        )
        assertNull(
            SpeechLocaleMatcher.findBestLocaleMatch(Language.GERMAN, listOf("en-US", "fr-FR")),
        )
    }

    @Test
    fun onDeviceSupportDecisionPrioritizesInstalledPendingSupportedThenUnsupported() {
        assertEquals(
            RecognitionSupportDecision.Ready("en-GB"),
            SpeechLocaleMatcher.decideOnDeviceSupport(
                requested = Language.ENGLISH,
                installed = listOf("de-DE", "en-GB"),
                pending = listOf("en-US"),
                supported = listOf("en-US"),
            ),
        )
        assertEquals(
            RecognitionSupportDecision.Downloading("de-DE"),
            SpeechLocaleMatcher.decideOnDeviceSupport(
                requested = Language.GERMAN,
                installed = listOf("en-US"),
                pending = listOf("de-DE"),
                supported = listOf("de-DE"),
            ),
        )
        assertEquals(
            RecognitionSupportDecision.DownloadRequired("de-DE"),
            SpeechLocaleMatcher.decideOnDeviceSupport(
                requested = Language.GERMAN,
                installed = listOf("en-US"),
                pending = emptyList(),
                supported = listOf("de-DE", "fr-FR"),
            ),
        )
        assertEquals(
            RecognitionSupportDecision.Unsupported,
            SpeechLocaleMatcher.decideOnDeviceSupport(
                requested = Language.GERMAN,
                installed = listOf("en-US"),
                pending = emptyList(),
                supported = listOf("fr-FR"),
            ),
        )
    }

    @Test
    fun partialTranscriptRescueSavesNonBlankPartialsOnTransientErrorsOnly() {
        assertEquals(
            "Guten Morgen",
            PartialTranscriptRescue.rescue(PartialTranscriptRescue.ERROR_NO_MATCH, "  Guten Morgen  "),
        )
        assertEquals(
            "Hello",
            PartialTranscriptRescue.rescue(PartialTranscriptRescue.ERROR_SPEECH_TIMEOUT, "Hello"),
        )
        assertEquals(
            "Danke",
            PartialTranscriptRescue.rescue(PartialTranscriptRescue.ERROR_CLIENT, "Danke"),
        )
        assertEquals(
            "Bis bald",
            PartialTranscriptRescue.rescue(PartialTranscriptRescue.ERROR_SERVER_DISCONNECTED, "Bis bald"),
        )

        // Fatal errors (e.g. ERROR_AUDIO = 3, ERROR_INSUFFICIENT_PERMISSIONS = 9) must not be masked
        assertNull(PartialTranscriptRescue.rescue(3, "Guten Morgen"))
        assertNull(PartialTranscriptRescue.rescue(9, "Guten Morgen"))
        assertNull(PartialTranscriptRescue.rescue(PartialTranscriptRescue.ERROR_NO_MATCH, "   "))
        assertNull(PartialTranscriptRescue.rescue(PartialTranscriptRescue.ERROR_NO_MATCH, null))

        assertEquals("Final text", PartialTranscriptRescue.rescueFinalResult("Final text", "Partial"))
        assertEquals("Partial", PartialTranscriptRescue.rescueFinalResult("  ", "Partial"))
        assertNull(PartialTranscriptRescue.rescueFinalResult(null, null))
    }
}
