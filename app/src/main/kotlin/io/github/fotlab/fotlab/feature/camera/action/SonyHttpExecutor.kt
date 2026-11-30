package io.github.fotlab.fotlab.feature.camera.action

import io.github.fotlab.fotlab.feature.camera.model.CameraLinkException
import io.github.fotlab.fotlab.feature.camera.protocol.opcode.SonyHttp
import io.github.fotlab.fotlab.feature.camera.transport.SonyHttpTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sony HTTP executor — wraps [SonyHttpTransport] with endpoint routing,
 * version defaults, and error normalisation.
 *
 * HTTP actions call through this executor instead of constructing raw JSON-RPC
 * payloads themselves. Endpoint selection (camera vs avContent) and the
 * version string are all routed here — one place to tune when Sony bumps an API.
 */
object SonyHttpExecutor {

    suspend fun callCamera(
        ctx: CameraActionContext,
        method: String,
        params: List<Any?> = emptyList(),
        version: String = SonyHttp.VERSION_DEFAULT,
    ): JSONObject {
        val transport = ctx.httpTransport
            ?: throw CameraLinkException("No Sony HTTP transport available")
        return transport.callCamera(method, params, version)
    }

    suspend fun callAvContent(
        ctx: CameraActionContext,
        method: String,
        params: List<Any?> = emptyList(),
        version: String = SonyHttp.VERSION_DEFAULT,
    ): JSONObject {
        val transport = ctx.httpTransport
            ?: throw CameraLinkException("No Sony HTTP transport available")
        return transport.callAvContent(method, params, version)
    }

    suspend fun download(ctx: CameraActionContext, url: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        downloadTo(ctx, url, out)
        return out.toByteArray()
    }

    /** Stream a Scalar-advertised media URL into [output] with chunked progress. */
    suspend fun downloadTo(
        ctx: CameraActionContext,
        url: String,
        output: OutputStream,
        onProgress: (Long) -> Unit = {},
    ): Long {
        if (ctx.httpTransport == null) throw CameraLinkException("No Sony HTTP transport available")
        return downloadUrlTo(url, output, onProgress)
    }
}

/**
 * Extension for [SonyHttpTransport] to expose direct URL download.
 * SonyHttpTransport only had JSON-RPC call methods before; actions need
 * the same transport instance to also pull raw bytes from a URL the
 * camera advertised (e.g. jpegUrl, thumbnailUrl).
 */
suspend fun SonyHttpTransport.downloadUrl(url: String): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    downloadUrlTo(url, out)
    return out.toByteArray()
}

/** Shared streaming GET for both original files and thumbnails. */
suspend fun downloadUrlTo(
    url: String,
    output: OutputStream,
    onProgress: (Long) -> Unit = {},
): Long = withContext(Dispatchers.IO) {
    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = 8_000
        readTimeout = 60_000
        setRequestProperty("Connection", "close")
    }
    try {
        val code = conn.responseCode
        if (code != HttpURLConnection.HTTP_OK) {
            throw IOException("Sony HTTP download HTTP $code for $url")
        }
        val expected = conn.contentLengthLong
        if (expected <= 0L) {
            throw IOException("Sony HTTP download missing Content-Length for $url")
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
            throw IOException("Sony HTTP download short read: expected $expected, got $copied")
        }
        copied
    } catch (error: IOException) {
        throw CameraLinkException("Sony HTTP download failed: ${error.message}", error)
    } finally {
        conn.disconnect()
    }
}
