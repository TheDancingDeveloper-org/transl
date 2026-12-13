package net.indexarr.transl

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Conversation recording for ASR/translation tuning (WI-5561).
 *
 * Every live utterance is written to an on-disk queue as a 16 kHz mono PCM16 WAV plus a JSON
 * sidecar (written last, so a sidecar marks a complete item). A background loop uploads queued
 * items to S3-compatible storage (the homelab Garage over Tailscale by default) with exponential
 * backoff, and deletes or archives them locally once both objects are confirmed.
 */
data class RecordingSettings(
    val recordingEnabled: Boolean = false,
    val uploadEnabled: Boolean = false,
    val endpoint: String = DEFAULT_ENDPOINT,
    val bucket: String = DEFAULT_BUCKET,
    val prefix: String = DEFAULT_PREFIX,
    val region: String = DEFAULT_REGION,
    val accessKeyId: String = "",
    val secretAccessKey: String = "",
    val pathStyle: Boolean = true,
    val deleteAfterUpload: Boolean = true,
) {
    fun s3Target(): S3Target = S3Target(
        endpoint = endpoint.trim(),
        bucket = bucket.trim(),
        region = region.trim(),
        accessKeyId = accessKeyId.trim(),
        secretAccessKey = secretAccessKey.trim(),
        pathStyle = pathStyle,
    )

    /** Prefix normalised to end with exactly one `/` (or empty). */
    val normalizedPrefix: String
        get() = prefix.trim().trim('/').let { if (it.isEmpty()) "" else "$it/" }

    companion object {
        /** Homelab Garage S3 API: NodePort 30887 on winrarhost1, reached over the tailnet (ops apps/garage). */
        const val DEFAULT_ENDPOINT = "http://winrarhost1:30887"
        const val DEFAULT_BUCKET = "transl-recordings"
        const val DEFAULT_PREFIX = "conversations/"
        const val DEFAULT_REGION = "garage"
    }
}

interface RecordingSettingsStore {
    fun load(): RecordingSettings
    fun save(settings: RecordingSettings)
    fun clear()
}

class InMemoryRecordingSettingsStore(initial: RecordingSettings = RecordingSettings()) : RecordingSettingsStore {
    @Volatile private var value = initial
    override fun load(): RecordingSettings = value
    override fun save(settings: RecordingSettings) { value = settings }
    override fun clear() { value = RecordingSettings() }
}

/** Plain prefs for the switches and endpoint; the S3 secret key is encrypted with an Android Keystore key. */
class EncryptedRecordingSettingsStore(context: Context) : RecordingSettingsStore {
    private val preferences = context.applicationContext.getSharedPreferences(
        "conversation_recording_settings",
        Context.MODE_PRIVATE,
    )

    override fun load(): RecordingSettings = RecordingSettings(
        recordingEnabled = preferences.getBoolean(RECORDING_ENABLED, false),
        uploadEnabled = preferences.getBoolean(UPLOAD_ENABLED, false),
        endpoint = preferences.getString(ENDPOINT, null) ?: RecordingSettings.DEFAULT_ENDPOINT,
        bucket = preferences.getString(BUCKET, null) ?: RecordingSettings.DEFAULT_BUCKET,
        prefix = preferences.getString(PREFIX, null) ?: RecordingSettings.DEFAULT_PREFIX,
        region = preferences.getString(REGION, null) ?: RecordingSettings.DEFAULT_REGION,
        accessKeyId = preferences.getString(ACCESS_KEY_ID, null).orEmpty(),
        secretAccessKey = preferences.getString(ENCRYPTED_SECRET, null)?.let(::decrypt).orEmpty(),
        pathStyle = preferences.getBoolean(PATH_STYLE, true),
        deleteAfterUpload = preferences.getBoolean(DELETE_AFTER_UPLOAD, true),
    )

    override fun save(settings: RecordingSettings) {
        preferences.edit()
            .putBoolean(RECORDING_ENABLED, settings.recordingEnabled)
            .putBoolean(UPLOAD_ENABLED, settings.uploadEnabled)
            .putString(ENDPOINT, settings.endpoint.trim())
            .putString(BUCKET, settings.bucket.trim())
            .putString(PREFIX, settings.prefix.trim())
            .putString(REGION, settings.region.trim())
            .putString(ACCESS_KEY_ID, settings.accessKeyId.trim())
            .putString(ENCRYPTED_SECRET, settings.secretAccessKey.trim().takeIf(String::isNotBlank)?.let(::encrypt))
            .putBoolean(PATH_STYLE, settings.pathStyle)
            .putBoolean(DELETE_AFTER_UPLOAD, settings.deleteAfterUpload)
            .apply()
    }

    override fun clear() {
        preferences.edit().clear().apply()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
        val payload = cipher.iv + cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String = runCatching {
        val payload = Base64.decode(encoded, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            encryptionKey(),
            GCMParameterSpec(GCM_TAG_LENGTH_BITS, payload.copyOfRange(0, GCM_IV_LENGTH_BYTES)),
        )
        String(cipher.doFinal(payload.copyOfRange(GCM_IV_LENGTH_BYTES, payload.size)), StandardCharsets.UTF_8)
    }.getOrDefault("")

    private fun encryptionKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE).apply {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
        }.generateKey()
    }

    private companion object {
        const val RECORDING_ENABLED = "recording_enabled"
        const val UPLOAD_ENABLED = "upload_enabled"
        const val ENDPOINT = "endpoint"
        const val BUCKET = "bucket"
        const val PREFIX = "prefix"
        const val REGION = "region"
        const val ACCESS_KEY_ID = "access_key_id"
        const val ENCRYPTED_SECRET = "encrypted_secret_access_key"
        const val PATH_STYLE = "path_style"
        const val DELETE_AFTER_UPLOAD = "delete_after_upload"
        const val KEY_ALIAS = "transl_recording_upload_key"
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_LENGTH_BYTES = 12
        const val GCM_TAG_LENGTH_BITS = 128
    }
}

/** Everything known about one utterance at the time it is committed. Serialised as the JSON sidecar. */
data class UtteranceMetadata(
    val captureMode: String,
    val segmentTimestampMs: Long,
    val durationMs: Long,
    val sampleRateHz: Int,
    val speakerId: String?,
    val speakerName: String?,
    val asrEngine: String?,
    val asrTranscript: String,
    val asrDetectedLanguage: String?,
    val asrLatencyMs: Long?,
    val speakerEmbeddingLatencyMs: Long?,
    val translations: List<TranslationRecord>,
    val translationLatencyMs: Long?,
    val processingMode: String,
    val translationModel: String?,
    val translationProviderHost: String?,
    val micSensitivity: Float,
    val vadThreshold: Float,
    val inputGain: Float,
    val appVersionName: String,
    val appVersionCode: Int,
)

data class TranslationRecord(
    val sourceLanguage: String,
    val targetLanguage: String,
    val sourceText: String,
    val translatedText: String,
    val origin: String,
    val offlineFallbackReason: String? = null,
    val speakerId: String? = null,
)

internal fun UtteranceMetadata.toJson(
    conversationId: String,
    utteranceIndex: Int,
    recordedAtMs: Long,
    audioFile: String,
    audioBytes: Int,
): JSONObject = JSONObject().apply {
    put("schema", RECORDING_SCHEMA)
    put("conversation_id", conversationId)
    put("utterance_index", utteranceIndex)
    put("recorded_at", Instant.ofEpochMilli(recordedAtMs).toString())
    put("segment_timestamp", Instant.ofEpochMilli(segmentTimestampMs).toString())
    put("capture_mode", captureMode)
    put(
        "audio",
        JSONObject()
            .put("file", audioFile)
            .put("format", "wav")
            .put("encoding", "pcm_s16le")
            .put("channels", 1)
            .put("sample_rate_hz", sampleRateHz)
            .put("duration_ms", durationMs)
            .put("bytes", audioBytes),
    )
    put("speaker", JSONObject().put("id", speakerId ?: JSONObject.NULL).put("name", speakerName ?: JSONObject.NULL))
    put(
        "asr",
        JSONObject()
            .put("engine", asrEngine ?: JSONObject.NULL)
            .put("transcript", asrTranscript)
            .put("detected_language", asrDetectedLanguage ?: JSONObject.NULL)
            .put("latency_ms", asrLatencyMs ?: JSONObject.NULL)
            .put("speaker_embedding_latency_ms", speakerEmbeddingLatencyMs ?: JSONObject.NULL),
    )
    put(
        "translation",
        JSONObject()
            .put("mode", processingMode)
            .put("model", translationModel ?: JSONObject.NULL)
            .put("provider_host", translationProviderHost ?: JSONObject.NULL)
            .put("latency_ms", translationLatencyMs ?: JSONObject.NULL)
            .put(
                "turns",
                org.json.JSONArray().apply {
                    translations.forEach { t ->
                        put(
                            JSONObject()
                                .put("source_language", t.sourceLanguage)
                                .put("target_language", t.targetLanguage)
                                .put("source_text", t.sourceText)
                                .put("translated_text", t.translatedText)
                                .put("origin", t.origin)
                                .put("offline_fallback_reason", t.offlineFallbackReason ?: JSONObject.NULL)
                                .put("speaker_id", t.speakerId ?: JSONObject.NULL),
                        )
                    }
                },
            ),
    )
    put(
        "settings",
        JSONObject()
            .put("mic_sensitivity", micSensitivity.toDouble())
            .put("vad_threshold", vadThreshold.toDouble())
            .put("input_gain", inputGain.toDouble()),
    )
    put("app", JSONObject().put("version_name", appVersionName).put("version_code", appVersionCode))
}

internal const val RECORDING_SCHEMA = "transl.utterance.v1"

data class RecordingStatus(
    val recordingEnabled: Boolean = false,
    val uploadEnabled: Boolean = false,
    val activeConversationId: String? = null,
    val queuedItems: Int = 0,
    val queuedBytes: Long = 0,
    val uploading: Boolean = false,
    val uploadedThisRun: Int = 0,
    val lastUploadAtMs: Long? = null,
    val lastError: String? = null,
    val nextRetryAtMs: Long? = null,
)

interface ConversationRecorderPort {
    val status: StateFlow<RecordingStatus>
    val settings: RecordingSettings
    fun updateSettings(settings: RecordingSettings)
    /** Starts a new conversation id when recording is on; returns it, or null when off. */
    fun beginConversation(): String?
    fun endConversation()
    fun recordUtterance(wav: ByteArray, metadata: UtteranceMetadata)
    /** Wakes the background uploader now (e.g. after a settings change or "Upload now"). */
    fun requestUpload()
    /** Deletes every queued and archived recording on this device. */
    fun deleteLocalRecordings()
}

object NoOpConversationRecorder : ConversationRecorderPort {
    override val status: StateFlow<RecordingStatus> = MutableStateFlow(RecordingStatus())
    override val settings: RecordingSettings = RecordingSettings()
    override fun updateSettings(settings: RecordingSettings) = Unit
    override fun beginConversation(): String? = null
    override fun endConversation() = Unit
    override fun recordUtterance(wav: ByteArray, metadata: UtteranceMetadata) = Unit
    override fun requestUpload() = Unit
    override fun deleteLocalRecordings() = Unit
}

/** Exponential backoff: 15 s, 30 s, 1 min … capped at 15 min. */
object UploadBackoff {
    const val BASE_MS = 15_000L
    const val MAX_MS = 15 * 60_000L

    fun delayMs(consecutiveFailures: Int): Long {
        if (consecutiveFailures <= 0) return 0L
        val shift = min(consecutiveFailures - 1, 16)
        return min(BASE_MS shl shift, MAX_MS)
    }
}

/** One complete queued item: `<id>.json` (always) and `<id>.wav`. */
data class QueuedRecording(val id: String, val json: File, val wav: File, val conversationId: String, val utteranceIndex: Int) {
    fun objectKey(prefix: String, extension: String): String =
        "$prefix$conversationId/${"%05d".format(utteranceIndex)}.$extension"
}

/**
 * Disk-backed recorder and upload queue under [rootDir]:
 * `queue/` holds items waiting for upload; `uploaded/` holds archived copies when
 * [RecordingSettings.deleteAfterUpload] is off. Writes go through [ioExecutor] so the UI thread
 * never touches disk.
 */
class DiskConversationRecorder(
    private val rootDir: File,
    private val settingsStore: RecordingSettingsStore,
    private val s3Client: S3ObjectClient = HttpS3ObjectClient(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val ioExecutor: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "transl-recorder").apply { isDaemon = true } },
) : ConversationRecorderPort {
    private val queueDir = File(rootDir, "queue")
    private val uploadedDir = File(rootDir, "uploaded")
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val utteranceCounter = AtomicInteger(0)
    private val drainLock = Any()

    @Volatile override var settings: RecordingSettings = settingsStore.load()
        private set

    @Volatile private var conversationId: String? = null
    @Volatile private var consecutiveFailures = 0

    private val _status = MutableStateFlow(RecordingStatus())
    override val status: StateFlow<RecordingStatus> = _status.asStateFlow()

    init {
        refreshQueueStatus()
    }

    override fun updateSettings(settings: RecordingSettings) {
        settingsStore.save(settings)
        this.settings = settings
        if (!settings.recordingEnabled) conversationId = null
        consecutiveFailures = 0
        refreshQueueStatus()
        requestUpload()
    }

    override fun beginConversation(): String? {
        if (!settings.recordingEnabled) {
            conversationId = null
            refreshQueueStatus()
            return null
        }
        val id = newConversationId(clock())
        conversationId = id
        utteranceCounter.set(0)
        refreshQueueStatus()
        return id
    }

    override fun endConversation() {
        conversationId = null
        refreshQueueStatus()
        requestUpload()
    }

    override fun recordUtterance(wav: ByteArray, metadata: UtteranceMetadata) {
        if (!settings.recordingEnabled) return
        val conversation = conversationId ?: beginConversation() ?: return
        val index = utteranceCounter.incrementAndGet()
        val recordedAt = clock()
        ioExecutor.execute {
            runCatching {
                writeItem(conversation, index, recordedAt, wav, metadata)
            }.onFailure { err ->
                _status.update { it.copy(lastError = "Could not save recording: ${err.message ?: err.javaClass.simpleName}") }
            }
            refreshQueueStatus()
            requestUpload()
        }
    }

    internal fun writeItem(conversation: String, index: Int, recordedAtMs: Long, wav: ByteArray, metadata: UtteranceMetadata) {
        queueDir.mkdirs()
        val id = "${conversation}_${"%05d".format(index)}"
        val wavFile = File(queueDir, "$id.wav")
        val jsonFile = File(queueDir, "$id.json")
        writeAtomically(wavFile, wav)
        val json = metadata.toJson(conversation, index, recordedAtMs, wavFile.name, wav.size)
        // Sidecar last: its presence marks the item complete and uploadable.
        writeAtomically(jsonFile, json.toString(2).toByteArray(StandardCharsets.UTF_8))
    }

    override fun requestUpload() {
        wake.trySend(Unit)
    }

    override fun deleteLocalRecordings() {
        ioExecutor.execute {
            synchronized(drainLock) {
                queueDir.deleteRecursively()
                uploadedDir.deleteRecursively()
            }
            refreshQueueStatus()
        }
    }

    /** Complete items, oldest first. Leftover `.part` files and orphan WAVs are ignored. */
    fun queuedItems(): List<QueuedRecording> =
        queueDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            .orEmpty()
            .sortedBy { it.name }
            .mapNotNull { json ->
                val id = json.name.removeSuffix(".json")
                val conversation = id.substringBeforeLast('_', "")
                val index = id.substringAfterLast('_', "").toIntOrNull()
                if (conversation.isEmpty() || index == null) null
                else QueuedRecording(id, json, File(queueDir, "$id.wav"), conversation, index)
            }

    data class DrainResult(val uploaded: Int, val failed: Int, val remaining: Int, val error: String? = null)

    /**
     * Uploads every queued item once, stopping at the first failure so ordering and backoff stay
     * simple. Safe to call from any background thread.
     */
    fun drainOnce(): DrainResult = synchronized(drainLock) {
        val current = settings
        val items = queuedItems()
        if (!current.uploadEnabled || items.isEmpty()) {
            refreshQueueStatus()
            return DrainResult(0, 0, items.size)
        }
        val target = current.s3Target()
        if (!target.isComplete) {
            val message = "Upload storage is not fully configured"
            _status.update { it.copy(lastError = message) }
            return DrainResult(0, 0, items.size, message)
        }
        _status.update { it.copy(uploading = true) }
        var uploaded = 0
        var error: String? = null
        for (item in items) {
            val prefix = current.normalizedPrefix
            val wavResult = if (item.wav.exists()) {
                s3Client.putObject(target, item.objectKey(prefix, "wav"), item.wav.readBytes(), "audio/wav")
            } else {
                S3PutResult.Success
            }
            val result = if (wavResult is S3PutResult.Success) {
                s3Client.putObject(target, item.objectKey(prefix, "json"), item.json.readBytes(), "application/json")
            } else {
                wavResult
            }
            if (result is S3PutResult.Failure) {
                error = result.message
                break
            }
            finishUploaded(item, current.deleteAfterUpload)
            uploaded += 1
        }
        val now = clock()
        consecutiveFailures = if (error == null) 0 else consecutiveFailures + 1
        val remaining = queuedItems().size
        _status.update {
            it.copy(
                uploading = false,
                uploadedThisRun = it.uploadedThisRun + uploaded,
                lastUploadAtMs = if (uploaded > 0) now else it.lastUploadAtMs,
                lastError = error?.let { e -> "Upload failed: $e" },
                nextRetryAtMs = if (error != null) now + UploadBackoff.delayMs(consecutiveFailures) else null,
            )
        }
        refreshQueueStatus()
        DrainResult(uploaded, if (error != null) 1 else 0, remaining, error)
    }

    /** Runs the upload loop until [scope] is cancelled. [scope] must use an IO dispatcher: uploads block. */
    fun startBackgroundUploads(scope: CoroutineScope, idlePollMs: Long = 60_000L): Job = scope.launch {
        while (true) {
            val result = drainOnce()
            val waitMs = if (result.error != null) UploadBackoff.delayMs(consecutiveFailures) else idlePollMs
            withTimeoutOrNull(waitMs) { wake.receive() }
        }
    }

    private fun finishUploaded(item: QueuedRecording, delete: Boolean) {
        if (delete) {
            item.wav.delete()
            item.json.delete()
        } else {
            uploadedDir.mkdirs()
            if (item.wav.exists()) item.wav.renameTo(File(uploadedDir, item.wav.name))
            item.json.renameTo(File(uploadedDir, item.json.name))
        }
    }

    private fun refreshQueueStatus() {
        val files = queueDir.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".part") }
        val current = settings
        _status.update {
            it.copy(
                recordingEnabled = current.recordingEnabled,
                uploadEnabled = current.uploadEnabled,
                activeConversationId = conversationId,
                queuedItems = files.count { f -> f.name.endsWith(".json") },
                queuedBytes = files.sumOf { f -> f.length() },
            )
        }
    }

    private fun writeAtomically(dest: File, bytes: ByteArray) {
        val tmp = File(dest.parentFile, "${dest.name}.part")
        tmp.outputStream().use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        fun newConversationId(epochMs: Long): String {
            val stamp = S3SigV4.amzDate(epochMs) // e.g. 20261213T101500Z, sorts by time
            return "$stamp-${UUID.randomUUID().toString().substring(0, 8)}"
        }
    }
}

/** Converts float samples in [-1, 1] to a 16-bit WAV. */
fun floatSamplesToWav(samples: FloatArray, sampleRateHz: Int): ByteArray {
    val pcm = ShortArray(samples.size) { i ->
        (samples[i].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
    }
    return WavEncoder.encodePcm16Mono(pcm, sampleRateHz)
}

/** One recorder and upload loop per process, shared by every activity/ViewModel instance. */
object ConversationRecordingRuntime {
    @Volatile private var instance: DiskConversationRecorder? = null

    fun get(context: Context): DiskConversationRecorder = instance ?: synchronized(this) {
        instance ?: DiskConversationRecorder(
            rootDir = File(context.applicationContext.filesDir, "recordings"),
            settingsStore = EncryptedRecordingSettingsStore(context),
        ).also { recorder ->
            recorder.startBackgroundUploads(
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO),
            )
            instance = recorder
        }
    }
}
