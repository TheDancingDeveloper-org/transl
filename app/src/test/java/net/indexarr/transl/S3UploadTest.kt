package net.indexarr.transl

import java.net.ServerSocket
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class S3UploadTest {
    @Test
    fun sigV4MatchesPublishedAwsGetObjectExample() {
        // "Example: GET Object" from the AWS S3 SigV4 header-auth documentation.
        val emptyHash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val auth = S3SigV4.authorization(
            method = "GET",
            canonicalUri = "/test.txt",
            canonicalQuery = "",
            headers = mapOf(
                "Host" to "examplebucket.s3.amazonaws.com",
                "Range" to "bytes=0-9",
                "x-amz-content-sha256" to emptyHash,
                "x-amz-date" to "20130524T000000Z",
            ),
            payloadHash = emptyHash,
            amzDate = "20130524T000000Z",
            region = "us-east-1",
            accessKeyId = "AKIAIOSFODNN7EXAMPLE",
            secretAccessKey = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
        )
        assertEquals(
            "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request, " +
                "SignedHeaders=host;range;x-amz-content-sha256;x-amz-date, " +
                "Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41",
            auth,
        )
    }

    @Test
    fun requestTargetUsesPathStyleWithPortAndEncodesKey() {
        val target = S3Target("http://winrarhost1:30887/", "transl-recordings", "garage", "k", "s", pathStyle = true)
        val req = s3RequestTarget(target, "conversations/a b/00001.wav")
        assertEquals("http://winrarhost1:30887/transl-recordings/conversations/a%20b/00001.wav", req.url)
        assertEquals("winrarhost1:30887", req.hostHeader)
        assertEquals("/transl-recordings/conversations/a%20b/00001.wav", req.canonicalUri)

        val vhost = s3RequestTarget(target.copy(endpoint = "https://s3.example.com", pathStyle = false), "x.json")
        assertEquals("https://transl-recordings.s3.example.com/x.json", vhost.url)
        assertEquals("transl-recordings.s3.example.com", vhost.hostHeader)
    }

    @Test
    fun httpClientPutsSignedObjectAndReportsS3Errors() {
        val received = java.util.Collections.synchronizedList(mutableListOf<Triple<String, String?, ByteArray>>())
        val server = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                sock.use { s ->
                    val input = java.io.BufferedInputStream(s.getInputStream())
                    fun line(): String {
                        val sb = StringBuilder()
                        while (true) {
                            val c = input.read()
                            if (c == -1 || c == '\n'.code) break
                            if (c != '\r'.code) sb.append(c.toChar())
                        }
                        return sb.toString()
                    }
                    val path = line().split(' ')[1]
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val h = line()
                        if (h.isEmpty()) break
                        headers[h.substringBefore(':').trim().lowercase()] = h.substringAfter(':').trim()
                    }
                    val len = headers["content-length"]?.toInt() ?: 0
                    val body = ByteArray(len)
                    var off = 0
                    while (off < len) { val n = input.read(body, off, len - off); if (n < 0) break; off += n }
                    received += Triple(path, headers["authorization"], body)
                    val resp = if (path.endsWith("denied.wav")) {
                        val err = "<Error><Code>AccessDenied</Code></Error>"
                        "HTTP/1.1 403 Forbidden\r\nContent-Length: ${err.length}\r\nConnection: close\r\n\r\n$err"
                    } else {
                        "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    }
                    s.getOutputStream().apply { write(resp.toByteArray()); flush() }
                }
            }
        }
        try {
            val target = S3Target("http://127.0.0.1:${server.localPort}", "bucket", "garage", "AK", "SK")
            val client = HttpS3ObjectClient(clock = { 1_700_000_000_000L })
            assertEquals(S3PutResult.Success, client.putObject(target, "p/ok.wav", byteArrayOf(1, 2, 3), "audio/wav"))
            val failure = client.putObject(target, "p/denied.wav", byteArrayOf(1), "audio/wav")
            assertEquals(S3PutResult.Failure("HTTP 403 (AccessDenied)", 403), failure)

            assertEquals("/bucket/p/ok.wav", received[0].first)
            assertTrue(received[0].second!!.startsWith("AWS4-HMAC-SHA256 Credential=AK/20231114/garage/s3/aws4_request"))
            assertTrue(received[0].third.contentEquals(byteArrayOf(1, 2, 3)))
        } finally {
            server.close()
        }
    }

    @Test
    fun unreachableEndpointIsAFailureNotACrash() {
        val target = S3Target("http://127.0.0.1:1", "b", "garage", "AK", "SK")
        val result = HttpS3ObjectClient(connectTimeoutMs = 2_000).putObject(target, "k", byteArrayOf(), "audio/wav")
        assertTrue(result is S3PutResult.Failure)
    }

    @Test
    fun incompleteTargetIsRejectedWithoutNetwork() {
        val result = HttpS3ObjectClient().putObject(S3Target("http://x", "b", "garage", "", ""), "k", byteArrayOf(), "a")
        assertEquals(S3PutResult.Failure("Upload storage is not fully configured"), result)
    }
}
