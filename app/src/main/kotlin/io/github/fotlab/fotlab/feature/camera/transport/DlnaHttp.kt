package io.github.fotlab.fotlab.feature.camera.transport

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 60_000
        }
        try {
            val code = conn.responseCode
            if (code < 200 || code >= 300) {
                throw IllegalStateException("DLNA download HTTP $code for $url")
            }
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }
}
