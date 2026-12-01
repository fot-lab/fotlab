package io.github.fotlab.fotlab.feature.camera.transport

import io.github.fotlab.fotlab.feature.camera.model.CameraLinkException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

/**
 * JSON-RPC 2.0 HTTP transport for Sony cameras that expose the
 * `urn:schemas-sony-com:service:ScalarWebAPI:1` SSDP service.
 *
 * The camera publishes two sub-path endpoints off the [baseUrl]:
 * - `camera` — control, live view, event polling
 * - `avContent` — content browsing and transfer
 *
 * Every [call] posts a JSON-RPC request body and parses the response. Errors
 * are surfaced as [CameraLinkException] on transport-level failures and as
 * [SonyHttpException] on protocol-level errors.
 */
class SonyHttpTransport(
    private val baseUrl: String,
) {

    /** Human-readable label for logs and errors. */
    val label: String get() = "SonyHTTP $baseUrl"

    /** Hook fired exactly once when the link is torn down beyond recovery. */
    var onLinkBroken: (() -> Unit)? = null

    /**
     * Latest `getAvailableApiList` answer, one set per endpoint, written by
     * [io.github.fotlab.fotlab.feature.camera.protocol.SonyHttpSession.open]
     * after the handshake. Read it through [supportsCamera] / [supportsAvContent]
     * rather than directly: a failed or impossible probe leaves the set empty,
     * and empty must mean *unknown*, not *unsupported*.
     */
    @Volatile
    var capabilities: SonyApiCapabilities = SonyApiCapabilities()
        private set

    /** Publish a fresh probe result. Called by the session layer, not by actions. */
    fun updateCapabilities(camera: Set<String>? = null, avContent: Set<String>? = null) {
        capabilities = SonyApiCapabilities(
            camera = camera ?: capabilities.camera,
            avContent = avContent ?: capabilities.avContent,
        )
    }

    /** True when the `camera` endpoint currently answers [method] (unknown → true). */
    fun supportsCamera(method: String): Boolean = capabilities.hasCamera(method)

    /** True when the `avContent` endpoint currently answers [method] (unknown → true). */
    fun supportsAvContent(method: String): Boolean = capabilities.hasAvContent(method)

    private val idCounter = AtomicInteger(0)
    @Volatile
    private var closed: Boolean = false

    private val cameraUrl: String get() = "$baseUrl/camera"
    private val avContentUrl: String get() = "$baseUrl/avContent"

    /** Short link: the camera service endpoint for control, events and live view. */
    suspend fun callCamera(method: String, params: List<Any?> = emptyList(), version: String = "1.0"): JSONObject =
        call(cameraUrl, method, params, version)

    /** Content service endpoint: browse, list, get URLs for media files. */
    suspend fun callAvContent(method: String, params: List<Any?> = emptyList(), version: String = "1.0"): JSONObject =
        call(avContentUrl, method, params, version)

    /** Close the transport and release any underlying handle. */
    suspend fun close() {
        closed = true
        onLinkBroken = null
    }

    private suspend fun call(
        endpoint: String,
        method: String,
        params: List<Any?>,
        version: String,
    ): JSONObject = withContext(Dispatchers.IO) {
        if (closed) throw CameraLinkException("Sony HTTP transport is closed")
        val body = JSONObject()
            .put("method", method)
            .put("params", JSONArray(params))
            .put("id", idCounter.incrementAndGet())
            .put("version", version)
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            if (code < 200 || code >= 300) {
                val errorBody = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }
                }.getOrDefault("")
                throw CameraLinkException(
                    "Sony HTTP call $method failed: HTTP $code $errorBody",
                )
            }
            val responseText = conn.inputStream.bufferedReader().use { it.readText() }
            val response = JSONObject(responseText)
            parseError(response)?.let { throw it }
            response
        } catch (error: IOException) {
            markBroken()
            throw CameraLinkException("Sony HTTP call $method failed: ${error.message}", error)
        } finally {
            conn.disconnect()
        }
    }

    private fun parseError(response: JSONObject): SonyHttpException? {
        val error = response.optJSONArray("error") ?: return null
        if (error.length() < 2) return null
        val code = error.optInt(0, 0)
        val message = error.optString(1)
        return SonyHttpException(code, message)
    }

    private fun markBroken() {
        if (closed) return
        closed = true
        val callback = onLinkBroken
        onLinkBroken = null
        callback?.invoke()
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 30_000
    }
}

/** Protocol-level error from the Sony JSON-RPC API (camera returned an "error" array). */
class SonyHttpException(val code: Int, override val message: String) : RuntimeException("Sony API error $code: $message")

/**
 * Method availability as reported by Sony's `getAvailableApiList`, keyed by the
 * endpoint the probe was posted to.
 *
 * Semantics that matter:
 * - **Per endpoint.** The `camera` and `avContent` services each answer for
 *   their own method namespace; the same body can accept `getContentList` on
 *   `avContent` while `camera` has never heard of it.
 * - **Per mode.** The list changes after `setCameraFunction` / `setShootMode`,
 *   so a snapshot is only valid for the mode it was taken in.
 * - **Empty means unknown.** Older firmware refuses the probe, and plenty of
 *   bodies answer an empty array. Treating that as "unsupported" would disable
 *   working features, so both [hasCamera] and [hasAvContent] answer `true` for
 *   an empty set and only filter once a non-empty answer exists.
 */
data class SonyApiCapabilities(
    val camera: Set<String> = emptySet(),
    val avContent: Set<String> = emptySet(),
) {
    val cameraProbed: Boolean get() = camera.isNotEmpty()
    val avContentProbed: Boolean get() = avContent.isNotEmpty()

    fun hasCamera(method: String): Boolean = camera.isEmpty() || method in camera
    fun hasAvContent(method: String): Boolean = avContent.isEmpty() || method in avContent
}
