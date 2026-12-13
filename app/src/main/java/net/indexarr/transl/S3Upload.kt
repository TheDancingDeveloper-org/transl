package net.indexarr.transl

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Where and how recordings are uploaded. Any S3-compatible store (Garage, MinIO, AWS S3) works. */
data class S3Target(
    val endpoint: String,
    val bucket: String,
    val region: String,
    val accessKeyId: String,
    val secretAccessKey: String,
    val pathStyle: Boolean = true,
) {
    val isComplete: Boolean
        get() = endpoint.isNotBlank() && bucket.isNotBlank() && region.isNotBlank() &&
            accessKeyId.isNotBlank() && secretAccessKey.isNotBlank()
}

sealed interface S3PutResult {
    data object Success : S3PutResult
    data class Failure(val message: String, val httpStatus: Int? = null) : S3PutResult
}

interface S3ObjectClient {
    fun putObject(target: S3Target, key: String, body: ByteArray, contentType: String): S3PutResult
}

/**
 * AWS Signature Version 4 for S3 requests. Pure JVM so it is unit-tested against the
 * published AWS example vectors.
 */
object S3SigV4 {
    const val ALGORITHM = "AWS4-HMAC-SHA256"
    private const val SERVICE = "s3"
    private val AMZ_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")

    fun amzDate(epochMs: Long): String =
        ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(epochMs), ZoneOffset.UTC).format(AMZ_DATE)

    fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    /** RFC 3986 encoding of each path segment, keeping `/` separators, as S3 expects. */
    fun encodePath(path: String): String = path.split('/').joinToString("/") { uriEncode(it) }

    fun uriEncode(value: String): String {
        val out = StringBuilder()
        for (b in value.toByteArray(StandardCharsets.UTF_8)) {
            val c = b.toInt() and 0xff
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.' || ch == '~') {
                out.append(ch)
            } else {
                out.append('%').append("%02X".format(c))
            }
        }
        return out.toString()
    }

    /**
     * Returns the `Authorization` header value. [headers] must already contain `host`,
     * `x-amz-date` and `x-amz-content-sha256`; every header passed is signed.
     */
    fun authorization(
        method: String,
        canonicalUri: String,
        canonicalQuery: String,
        headers: Map<String, String>,
        payloadHash: String,
        amzDate: String,
        region: String,
        accessKeyId: String,
        secretAccessKey: String,
    ): String {
        val sorted = headers.entries
            .map { it.key.lowercase() to it.value.trim().replace(Regex("\\s+"), " ") }
            .sortedBy { it.first }
        val canonicalHeaders = sorted.joinToString("") { "${it.first}:${it.second}\n" }
        val signedHeaders = sorted.joinToString(";") { it.first }
        val canonicalRequest = listOf(method, canonicalUri, canonicalQuery, canonicalHeaders, signedHeaders, payloadHash)
            .joinToString("\n")
        val date = amzDate.substring(0, 8)
        val scope = "$date/$region/$SERVICE/aws4_request"
        val stringToSign = listOf(ALGORITHM, amzDate, scope, sha256Hex(canonicalRequest.toByteArray(StandardCharsets.UTF_8)))
            .joinToString("\n")
        val kDate = hmac("AWS4$secretAccessKey".toByteArray(StandardCharsets.UTF_8), date)
        val kRegion = hmac(kDate, region)
        val kService = hmac(kRegion, SERVICE)
        val kSigning = hmac(kService, "aws4_request")
        val signature = hmac(kSigning, stringToSign).toHex()
        return "$ALGORITHM Credential=$accessKeyId/$scope, SignedHeaders=$signedHeaders, Signature=$signature"
    }

    private fun hmac(key: ByteArray, data: String): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data.toByteArray(StandardCharsets.UTF_8))
        }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/** Resolved request line for a PUT of [key]: URL plus the Host header value that gets signed. */
data class S3RequestTarget(val url: String, val hostHeader: String, val canonicalUri: String)

fun s3RequestTarget(target: S3Target, key: String): S3RequestTarget {
    val endpoint = URI(target.endpoint.trim().trimEnd('/'))
    val scheme = endpoint.scheme ?: throw IllegalArgumentException("Endpoint needs http:// or https://")
    val host = endpoint.host ?: throw IllegalArgumentException("Endpoint has no host")
    val defaultPort = if (scheme == "https") 443 else 80
    val portSuffix = if (endpoint.port == -1 || endpoint.port == defaultPort) "" else ":${endpoint.port}"
    val basePath = endpoint.rawPath.orEmpty().trimEnd('/')
    val encodedKey = S3SigV4.encodePath(key.trimStart('/'))
    return if (target.pathStyle) {
        val path = "$basePath/${S3SigV4.uriEncode(target.bucket)}/$encodedKey"
        S3RequestTarget("$scheme://$host$portSuffix$path", "$host$portSuffix", path)
    } else {
        val path = "$basePath/$encodedKey"
        val vhost = "${target.bucket}.$host$portSuffix"
        S3RequestTarget("$scheme://$vhost$path", vhost, path)
    }
}

/** Minimal signed PUT client over [HttpURLConnection]; no SDK dependency. */
class HttpS3ObjectClient(
    private val clock: () -> Long = System::currentTimeMillis,
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 60_000,
) : S3ObjectClient {
    override fun putObject(target: S3Target, key: String, body: ByteArray, contentType: String): S3PutResult {
        if (!target.isComplete) return S3PutResult.Failure("Upload storage is not fully configured")
        val request = try {
            s3RequestTarget(target, key)
        } catch (ex: IllegalArgumentException) {
            return S3PutResult.Failure(ex.message ?: "Invalid storage endpoint")
        }
        val amzDate = S3SigV4.amzDate(clock())
        val payloadHash = S3SigV4.sha256Hex(body)
        val signedHeaders = linkedMapOf(
            "host" to request.hostHeader,
            "content-type" to contentType,
            "x-amz-content-sha256" to payloadHash,
            "x-amz-date" to amzDate,
        )
        val authorization = S3SigV4.authorization(
            method = "PUT",
            canonicalUri = request.canonicalUri,
            canonicalQuery = "",
            headers = signedHeaders,
            payloadHash = payloadHash,
            amzDate = amzDate,
            region = target.region,
            accessKeyId = target.accessKeyId,
            secretAccessKey = target.secretAccessKey,
        )
        var connection: HttpURLConnection? = null
        return try {
            connection = (URI(request.url).toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                setFixedLengthStreamingMode(body.size)
                setRequestProperty("Content-Type", contentType)
                setRequestProperty("x-amz-content-sha256", payloadHash)
                setRequestProperty("x-amz-date", amzDate)
                setRequestProperty("Authorization", authorization)
            }
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            if (code in 200..299) {
                S3PutResult.Success
            } else {
                val detail = runCatching {
                    connection.errorStream?.bufferedReader()?.use { it.readText() }
                }.getOrNull().orEmpty()
                val s3Code = Regex("<Code>([^<]+)</Code>").find(detail)?.groupValues?.get(1)
                S3PutResult.Failure("HTTP $code${s3Code?.let { " ($it)" }.orEmpty()}", code)
            }
        } catch (ex: IOException) {
            S3PutResult.Failure(ex.message ?: ex.javaClass.simpleName)
        } catch (ex: SecurityException) {
            S3PutResult.Failure(ex.message ?: "Network access refused")
        } finally {
            connection?.disconnect()
        }
    }
}
