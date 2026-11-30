package io.github.fotlab.fotlab.feature.camera.transport

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Plain HTTP GET helper used by DLNA ContentDirectory routines for downloading
 * media files from DIDL-Lite `<res>` URLs. Sony HTTP paths have their own
 * [io.github.fotlab.fotlab.feature.camera.protocol.SonyHttpExecutor] — this
 * is intentionally minimal because DLNA download URLs are plain HTTP GETs with
 * no auth, SOAP, or JSON-RPC overhead.
 */
object DlnaHttp {

    suspend fun download(url: String): ByteArray = withContext(Dispatchers.IO) {
        val out = java.io.ByteArrayOutputStream()
        downloadTo(url, out)
        out.toByteArray()
    }

    /**
     * Stream a res URL into [output]. Mirrors the reference client: require
     * HTTP 200 + Content-Length, copy in bounded chunks, and verify the byte
     * count so a truncated Wi-Fi transfer cannot be reported as success.
     */
    suspend fun downloadTo(
        url: String,
        output: OutputStream,
        onProgress: (Long) -> Unit = {},
    ): Long = withContext(Dispatchers.IO) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("Connection", "close")
        }
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("DLNA download HTTP $code for $url")
            }
            val expected = conn.contentLengthLong
            if (expected <= 0L) {
                throw IOException("DLNA download missing Content-Length for $url")
            }
            val buffer = ByteArray(64 * 1024)
            var copied = 0L
            conn.inputStream.use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    output.write(buffer, 0, read)
                    copied += read
                    onProgress(copied)
                }
            }
            output.flush()
            if (copied != expected) {
                throw IOException("DLNA download short read: expected $expected, got $copied")
            }
            copied
        } finally {
            conn.disconnect()
        }
    }
}
