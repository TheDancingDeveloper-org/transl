package net.indexarr.transl

import org.junit.Assert.assertFalse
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
}
