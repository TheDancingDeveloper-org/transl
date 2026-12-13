package net.indexarr.transl

import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationRecordingTest {
    private val root: File = Files.createTempDirectory("transl-rec").toFile()
    private val direct = Executor { it.run() }

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    private val configured = RecordingSettings(
        recordingEnabled = true,
        uploadEnabled = true,
        accessKeyId = "AK",
        secretAccessKey = "SK",
    )

    private fun recorder(settings: RecordingSettings, s3: S3ObjectClient = FakeS3()) =
        DiskConversationRecorder(root, InMemoryRecordingSettingsStore(settings), s3, clock = { 1_765_620_000_000L }, ioExecutor = direct)

    @Test
    fun recordingOffWritesNothing() {
        val rec = recorder(RecordingSettings(recordingEnabled = false))
        assertNull(rec.beginConversation())
        rec.recordUtterance(byteArrayOf(1), sampleMetadata())
        assertTrue(rec.queuedItems().isEmpty())
    }

    @Test
    fun persistsWavAndJsonSidecarWithMetadata() {
        val rec = recorder(configured.copy(uploadEnabled = false))
        val conversation = rec.beginConversation()!!
        val wav = floatSamplesToWav(floatArrayOf(0f, 0.5f, -0.5f, 1f), 16_000)
        rec.recordUtterance(wav, sampleMetadata())
        rec.recordUtterance(wav, sampleMetadata())

        val items = rec.queuedItems()
        assertEquals(2, items.size)
        assertEquals(listOf(1, 2), items.map { it.utteranceIndex })
        assertTrue(items[0].wav.readBytes().contentEquals(wav))
        assertEquals(44 + 4 * 2, wav.size)

        val json = JSONObject(items[0].json.readText())
        assertEquals(RECORDING_SCHEMA, json.getString("schema"))
        assertEquals(conversation, json.getString("conversation_id"))
        assertEquals(16_000, json.getJSONObject("audio").getInt("sample_rate_hz"))
        assertEquals("Guten Abend", json.getJSONObject("asr").getString("transcript"))
        assertEquals("GERMAN", json.getJSONObject("asr").getString("detected_language"))
        val turn = json.getJSONObject("translation").getJSONArray("turns").getJSONObject(0)
        assertEquals("Good evening", turn.getString("translated_text"))
        assertEquals("ENGLISH", turn.getString("target_language"))
        assertEquals(0.375, json.getJSONObject("settings").getDouble("vad_threshold"), 1e-6)
        assertEquals(2, rec.status.value.queuedItems)
        assertEquals(conversation, rec.status.value.activeConversationId)
    }

    @Test
    fun incompleteItemsWithoutSidecarAreNotUploaded() {
        val rec = recorder(configured)
        File(root, "queue").mkdirs()
        File(root, "queue/20261213T000000Z-abcd_00001.wav").writeBytes(byteArrayOf(1))
        File(root, "queue/20261213T000000Z-abcd_00002.json.part").writeText("{")
        assertTrue(rec.queuedItems().isEmpty())
    }

    @Test
    fun uploadsWavThenJsonAndDeletesAfterConfirmation() {
        val s3 = FakeS3()
        val rec = recorder(configured, s3)
        val conversation = rec.beginConversation()!!
        rec.recordUtterance(byteArrayOf(9, 9), sampleMetadata())

        val result = rec.drainOnce()

        assertEquals(1, result.uploaded)
        assertEquals(
            listOf("conversations/$conversation/00001.wav", "conversations/$conversation/00001.json"),
            s3.puts.map { it.first },
        )
        assertEquals("transl-recordings", s3.targets.first().bucket)
        assertTrue(s3.targets.first().pathStyle)
        assertTrue(rec.queuedItems().isEmpty())
        assertFalse(File(root, "uploaded").exists())
        assertEquals(1, rec.status.value.uploadedThisRun)
        assertNull(rec.status.value.lastError)
    }

    @Test
    fun keepsArchivedCopyWhenDeleteAfterUploadIsOff() {
        val s3 = FakeS3()
        val rec = recorder(configured.copy(deleteAfterUpload = false, prefix = "/tuning//"), s3)
        rec.beginConversation()
        rec.recordUtterance(byteArrayOf(1), sampleMetadata())
        rec.drainOnce()
        assertTrue(s3.puts.first().first.startsWith("tuning/"))
        assertEquals(2, File(root, "uploaded").listFiles()!!.size)
        assertTrue(rec.queuedItems().isEmpty())
    }

    @Test
    fun offlineFailureKeepsQueueAndBacksOffThenRetriesSuccessfully() {
        val s3 = FakeS3(failFirst = 2)
        val rec = recorder(configured, s3)
        rec.beginConversation()
        rec.recordUtterance(byteArrayOf(1), sampleMetadata())
        rec.recordUtterance(byteArrayOf(2), sampleMetadata())

        val first = rec.drainOnce()
        assertEquals(0, first.uploaded)
        assertEquals(2, first.remaining)
        assertNotNull(rec.status.value.lastError)
        assertEquals(1_765_620_000_000L + UploadBackoff.BASE_MS, rec.status.value.nextRetryAtMs)

        val second = rec.drainOnce()
        assertEquals(0, second.uploaded)
        assertEquals(1_765_620_000_000L + 2 * UploadBackoff.BASE_MS, rec.status.value.nextRetryAtMs)

        val third = rec.drainOnce()
        assertEquals(2, third.uploaded)
        assertEquals(0, third.remaining)
        assertNull(rec.status.value.lastError)
        assertNull(rec.status.value.nextRetryAtMs)
    }

    @Test
    fun queueSurvivesRecorderRestart() {
        val rec = recorder(configured.copy(uploadEnabled = false))
        rec.beginConversation()
        rec.recordUtterance(byteArrayOf(1), sampleMetadata())

        val s3 = FakeS3()
        val restarted = recorder(configured, s3)
        assertEquals(1, restarted.status.value.queuedItems)
        assertEquals(1, restarted.drainOnce().uploaded)
    }

    @Test
    fun uploadDisabledOrUnconfiguredLeavesQueueAlone() {
        val s3 = FakeS3()
        val rec = recorder(configured.copy(uploadEnabled = false), s3)
        rec.beginConversation()
        rec.recordUtterance(byteArrayOf(1), sampleMetadata())
        assertEquals(0, rec.drainOnce().uploaded)

        rec.updateSettings(configured.copy(secretAccessKey = ""))
        val result = rec.drainOnce()
        assertEquals("Upload storage is not fully configured", result.error)
        assertTrue(s3.puts.isEmpty())
        assertEquals(1, rec.queuedItems().size)
    }

    @Test
    fun deleteLocalRecordingsClearsQueue() {
        val rec = recorder(configured.copy(uploadEnabled = false))
        rec.beginConversation()
        rec.recordUtterance(byteArrayOf(1), sampleMetadata())
        rec.deleteLocalRecordings()
        assertTrue(rec.queuedItems().isEmpty())
        assertEquals(0, rec.status.value.queuedItems)
    }

    @Test
    fun backoffDoublesAndCaps() {
        assertEquals(0L, UploadBackoff.delayMs(0))
        assertEquals(15_000L, UploadBackoff.delayMs(1))
        assertEquals(30_000L, UploadBackoff.delayMs(2))
        assertEquals(UploadBackoff.MAX_MS, UploadBackoff.delayMs(10))
        assertEquals(UploadBackoff.MAX_MS, UploadBackoff.delayMs(100))
    }

    @Test
    fun defaultsPointAtHomelabGarage() {
        val d = RecordingSettings()
        assertFalse(d.recordingEnabled)
        assertEquals("http://winrarhost1:30887", d.endpoint)
        assertEquals("garage", d.region)
        assertEquals("conversations/", d.normalizedPrefix)
        assertEquals("", d.copy(prefix = " / ").normalizedPrefix)
    }

    class FakeS3(private var failFirst: Int = 0) : S3ObjectClient {
        val puts = mutableListOf<Pair<String, ByteArray>>()
        val targets = mutableListOf<S3Target>()
        override fun putObject(target: S3Target, key: String, body: ByteArray, contentType: String): S3PutResult {
            if (failFirst > 0) {
                failFirst -= 1
                return S3PutResult.Failure("connect timed out")
            }
            puts += key to body
            targets += target
            return S3PutResult.Success
        }
    }

    companion object {
        fun sampleMetadata() = UtteranceMetadata(
            captureMode = "LOCAL_SHERPA_ASR",
            segmentTimestampMs = 5_000L,
            durationMs = 1_500L,
            sampleRateHz = 16_000,
            speakerId = "speaker_1",
            speakerName = "Speaker 1",
            asrEngine = "sherpa",
            asrTranscript = "Guten Abend",
            asrDetectedLanguage = "GERMAN",
            asrLatencyMs = 240L,
            speakerEmbeddingLatencyMs = 30L,
            translations = listOf(
                TranslationRecord("GERMAN", "ENGLISH", "Guten Abend", "Good evening", "ONLINE"),
            ),
            translationLatencyMs = 800L,
            processingMode = "CLOUD_PREFERRED",
            translationModel = "deepseek-chat",
            translationProviderHost = "api.deepseek.com",
            micSensitivity = 0.5f,
            vadThreshold = 0.375f,
            inputGain = 4f,
            appVersionName = "test",
            appVersionCode = 1,
        )
    }
}
