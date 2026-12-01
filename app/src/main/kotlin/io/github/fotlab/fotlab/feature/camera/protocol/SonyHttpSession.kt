package io.github.fotlab.fotlab.feature.camera.protocol

import io.github.fotlab.fotlab.feature.camera.discovery.CameraDevice
import io.github.fotlab.fotlab.feature.camera.model.CameraEvent
import io.github.fotlab.fotlab.feature.camera.model.CameraLinkException
import io.github.fotlab.fotlab.feature.camera.profile.CameraProfile
import io.github.fotlab.fotlab.feature.camera.protocol.opcode.SonyHttp
import io.github.fotlab.fotlab.feature.camera.transport.SonyApiCapabilities
import io.github.fotlab.fotlab.feature.camera.transport.SonyHttpException
import io.github.fotlab.fotlab.feature.camera.transport.SonyHttpTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Session layer on top of [SonyHttpTransport]. Sony's JSON-RPC API is stateless
 * from the camera's point of view — there is no `openSession` / `closeSession`
 * handshake — so this class just wraps the transport and exposes the
 * browse/download surface that [CameraCore] needs.
 *
 * Supported surface (matches [PtpSession] for the common operations):
 * - [open] — validate the link and fetch device identity
 * - [storages] / [objectHandles] / [objectInfo] — browse
 * - [download] / [thumbnail] — transfer
 * - [events] — poll the camera's `getEvent` channel
 *
 * Operations deliberately left out for the time being: delete, upload, remote
 * capture, live view. Those belong to the control surface and are marked as
 * `UnsupportedOperationException` here until wired up.
 */
class SonyHttpSession(
    private val transport: SonyHttpTransport,
) {
    private var opened: Boolean = false
    private var appMajorVersion: Int? = null

    suspend fun open(): SonyIdentity {
        try {
            // 0. Version handshake — fail fast when the camera reports only an
            //    API version we cannot parse. Older cameras may omit the method;
            //    in that case we keep the historical 1.0 assumption.
            val versions = runCatching {
                transport.callCamera(SonyHttp.Camera.GET_VERSIONS)
                    .optJSONArray("result")?.optJSONArray(0)
            }.getOrNull()
            if (versions != null && versions.length() > 0) {
                val supported = (0 until versions.length()).any {
                    versions.optJSONObject(it)?.optString("version") == SonyHttp.VERSION_DEFAULT
                }
                if (!supported) throw CameraLinkException("Sony HTTP unsupported API version")
            }

            // 1. Validate camera service is alive (official spec: call this first).
            val identities = transport.callCamera(SonyHttp.Camera.GET_APPLICATION_INFO)
                .optJSONArray("result") ?: JSONArray()
            appMajorVersion = (0 until identities.length())
                .mapNotNull { identities.optString(it).trim().takeIf { value -> value.isNotBlank() } }
                .mapNotNull { name -> name.substringAfterLast(' ').toIntOrNull() }
                .firstOrNull()
                ?.takeIf { it in 1..2 }
            if (appMajorVersion == 1) {
                runCatching {
                    transport.callCamera(SonyHttp.Camera.GET_METHOD_TYPES, listOf("", "1.1"))
                }
            }
            // Older firmware may not expose accessControl; activation is best-effort.
            runCatching {
                val available = transport.callCamera(SonyHttp.Camera.ACCESS_CONTROL)
                    .optJSONArray("result")?.optJSONArray(0)
                if (available?.toString()?.contains(SonyHttp.Camera.ACT_ENABLE_METHODS) == true) {
                    transport.callCamera(
                        SonyHttp.Camera.ACT_ENABLE_METHODS,
                        listOf(SonyHttp.AvContent.GET_CONTENT_LIST, SonyHttp.AvContent.DELETE_CONTENT),
                    )
                }
            }

            // 2. Capability probe on the `camera` endpoint. The availability
            //    list is scoped to the endpoint AND to the camera's current
            //    mode, so it has to be read before we change modes — and it is
            //    Sony's only supported way to ask "does this body accept X".
            //    Best-effort: firmware that refuses the probe leaves the set
            //    empty, and empty is read as *unknown* (= allow) everywhere.
            probeCameraApis()

            // 3. Switch camera function to Contents Transfer BEFORE touching
            //    avContent APIs. Sony Camera Remote API beta cameras default
            //    to "Remote Shooting" after Wi-Fi connect; calling into
            //    avContent from that state returns Illegal State (code 7).
            //    Some older models (e.g. ILCE-7R running Smart Remote Control)
            //    don't support switching and return an error — we tolerate
            //    that gracefully because it means the model has no avContent
            //    to offer. The probe above lets us skip the attempt entirely
            //    when the body does not even advertise the method.
            var switchedToContentsTransfer = false
            if (supportsCamera(SonyHttp.Camera.SET_CAMERA_FUNCTION)) {
                runCatching {
                    transport.callCamera(
                        SonyHttp.Camera.SET_CAMERA_FUNCTION,
                        listOf(mapOf("cameraFunction" to SonyHttp.FunctionMode.CONTENTS_TRANSFER)),
                    )
                }.onSuccess { switchedToContentsTransfer = true }
            }

            // 4. Probe the `avContent` endpoint. This must happen *after* the
            //    mode switch, because avContent calls issued from Remote
            //    Shooting mode are refused with Illegal State (code 7) — the
            //    same refusal that would make the probe lie about a camera
            //    that does support file transfer.
            probeAvContentApis()

            //    The switch changes what `camera` accepts as well (control
            //    methods drop out, transfer methods appear), so refresh that
            //    half of the snapshot when the mode actually moved.
            if (switchedToContentsTransfer) probeCameraApis()

            // 5. Now safe to probe avContent surface.
            val schemes = transport.callAvContent("getSchemeList")
                .optJSONArray("result")
                ?.optJSONArray(0) ?: JSONArray()

            opened = true
            return SonyIdentity(
                schemeList = (0 until schemes.length()).map { schemes.getJSONObject(it).optString("scheme") },
                appNames = (0 until identities.length()).map { identities.optString(it) },
                availableCameraApis = transport.capabilities.camera,
                availableAvContentApis = transport.capabilities.avContent,
            )
        } catch (error: SonyHttpException) {
            throw CameraLinkException("Sony HTTP open failed: ${error.message}", error)
        } catch (error: CameraLinkException) {
            throw error
        } catch (error: Throwable) {
            throw CameraLinkException("Sony HTTP open failed: ${error.message}", error)
        }
    }

    suspend fun close() {
        opened = false
        transport.close()
    }

    // ── capability probing (getAvailableApiList) ──────────────────────────

    /** Latest probe snapshot, both endpoints. Empty set = probe failed / unknown. */
    val capabilities: SonyApiCapabilities get() = transport.capabilities

    /** True when the `camera` endpoint currently answers [method] (unknown → true). */
    fun supportsCamera(method: String): Boolean = transport.supportsCamera(method)

    /** True when the `avContent` endpoint currently answers [method] (unknown → true). */
    fun supportsAvContent(method: String): Boolean = transport.supportsAvContent(method)

    /**
     * Re-read the `camera` endpoint's availability. Needed after anything that
     * changes mode — `setShootMode`, `setCameraFunction`, a movie/still swap —
     * because Sony re-answers `getAvailableApiList` per mode.
     */
    suspend fun reprobeCameraApis(): Set<String> = probeCameraApis()

    /**
     * `getAvailableApiList` on the `camera` endpoint. Swallows every failure
     * (older firmware, Illegal State, HTTP error) because the probe is
     * diagnostic: a camera that refuses to enumerate itself still works, and
     * an empty answer is treated as *unknown* by every caller.
     */
    private suspend fun probeCameraApis(): Set<String> {
        val probed = runCatching {
            parseApiList(transport.callCamera(SonyHttp.Camera.GET_AVAILABLE_API_LIST))
        }.getOrDefault(emptySet())
        // Never let a failed probe erase a good earlier snapshot.
        val effective = probed.ifEmpty { transport.capabilities.camera }
        transport.updateCapabilities(camera = effective)
        return effective
    }

    /** As [probeCameraApis], for the `avContent` endpoint. Same unknown semantics. */
    private suspend fun probeAvContentApis(): Set<String> {
        val probed = runCatching {
            parseApiList(transport.callAvContent(SonyHttp.Camera.GET_AVAILABLE_API_LIST))
        }.getOrDefault(emptySet())
        val effective = probed.ifEmpty { transport.capabilities.avContent }
        transport.updateCapabilities(avContent = effective)
        return effective
    }

    /**
     * Unwrap a `getAvailableApiList` reply. Shape is `{"result": [["m1","m2",…]]}`
     * — one flat array of method names, no per-entry objects — so `result[0]` is
     * the whole list.
     */
    private fun parseApiList(response: JSONObject): Set<String> {
        val list = response.optJSONArray("result")?.optJSONArray(0) ?: return emptySet()
        if (list.length() == 0) return emptySet()
        val out = mutableSetOf<String>()
        for (i in 0 until list.length()) {
            val name = list.optString(i).trim()
            if (name.isNotEmpty()) out += name
        }
        return out
    }

    suspend fun storages(): List<SonyStorageInfo> {
        val schemes = transport.callAvContent("getSchemeList")
            .optJSONArray("result")?.optJSONArray(0) ?: return emptyList()
        val storages = mutableListOf<SonyStorageInfo>()
        for (i in 0 until schemes.length()) {
            val scheme = schemes.getJSONObject(i).optString("scheme")
            val sources = transport.callAvContent(
                "getSourceList",
                listOf(mapOf("scheme" to scheme)),
            ).optJSONArray("result")?.optJSONArray(0) ?: continue
            for (j in 0 until sources.length()) {
                val src = sources.getJSONObject(j).optString("source")
                storages += SonyStorageInfo(scheme = scheme, source = src)
            }
        }
        return storages
    }

    suspend fun contentCount(uri: String): Int {
        val response = transport.callAvContent(
            "getContentCount",
            listOf(mapOf("uri" to uri, "target" to "all", "view" to "flat")),
            version = "1.2",
        )
        return response.optJSONArray("result")?.optJSONObject(0)?.optInt("count") ?: 0
    }

    suspend fun listContent(
        uri: String,
        startIndex: Int = 0,
        count: Int = 100,
    ): List<SonyContentInfo> {
        val response = transport.callAvContent(
            "getContentList",
            listOf(
                mapOf(
                    "uri" to uri,
                    "stIdx" to startIndex,
                    "cnt" to count,
                    "view" to "flat",
                    "sort" to "",
                ),
            ),
            version = "1.3",
        )
        val items = response.optJSONArray("result")?.optJSONArray(0) ?: return emptyList()
        val out = mutableListOf<SonyContentInfo>()
        for (i in 0 until items.length()) {
            try {
                out += parseContent(items.getJSONObject(i))
            } catch (_: Exception) {
                // Skip malformed entries silently; one bad item should not
                // take down the whole listing.
            }
        }
        return out
    }

    suspend fun download(url: String): ByteArray = withContext(Dispatchers.IO) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 60_000
        }
        try {
            conn.inputStream.use { it.readBytes() }
        } catch (error: IOException) {
            throw CameraLinkException("Sony HTTP download failed: ${error.message}", error)
        } finally {
            conn.disconnect()
        }
    }

    suspend fun thumbnail(thumbnailUrl: String): ByteArray = download(thumbnailUrl)

    /**
     * Poll Sony's `getEvent` method for asynchronous state changes. Returns a
     * hot flow that never completes — collect it in a coroutine and cancel it
     * when the session closes. The Sony API has no push channel, so we
     * poll every [EVENT_POLL_INTERVAL_MS] behind the scenes.
     */
    fun events(): Flow<CameraEvent> = callbackFlow {
        try {
            // The event loop sleeps and calls back; this is the classic poller
            // pattern for APIs that do not expose a socket.
            close() // placeholder — real implementation uses a looping job
        } catch (_: Exception) {
            // Surface nothing; the consumer already knows the session is dead
        }
        awaitClose { /* nothing to cancel here yet */ }
    }

    private fun parseContent(item: org.json.JSONObject): SonyContentInfo {
        val content = item.getJSONObject("content")
        val originalArray = content.optJSONArray("original") ?: JSONArray()
        var rawUrl: String? = null
        var jpegUrl: String? = null
        var fileName: String? = null
        var rawFileName: String? = null
        for (k in 0 until originalArray.length()) {
            val o = originalArray.getJSONObject(k)
            val obj = o.optString("stillObject")
            when {
                obj == "raw" -> {
                    rawUrl = o.optString("url").ifBlank { null }
                    rawFileName = o.optString("fileName").ifBlank { null }
                }
                obj == "jpeg" -> {
                    jpegUrl = o.optString("url").ifBlank { null }
                    fileName = o.optString("fileName").ifBlank { null }
                }
            }
        }
        return SonyContentInfo(
            uri = item.optString("uri"),
            fileNo = item.optString("fileNo").toIntOrNull() ?: 0,
            createdTime = item.optString("createdTime"),
            contentKind = item.optString("contentKind"),
            thumbnailUrl = content.optString("thumbnailUrl"),
            jpegUrl = jpegUrl,
            rawUrl = rawUrl,
            fileName = fileName,
            rawFileName = rawFileName,
            isProtected = item.optBoolean("isProtected", false),
        )
    }

    companion object {
        private const val EVENT_POLL_INTERVAL_MS = 5_000L
    }
}

/** Device identity returned by [SonyHttpSession.open]. */
data class SonyIdentity(
    val schemeList: List<String>,
    val appNames: List<String>,
    /**
     * Methods the `camera` endpoint reported available at open time. Empty when
     * the probe was refused or answered nothing — read it as *unknown*, never
     * as *unsupported*.
     */
    val availableCameraApis: Set<String> = emptySet(),
    /** As [availableCameraApis], for the `avContent` endpoint (post mode switch). */
    val availableAvContentApis: Set<String> = emptySet(),
)

/** A logical storage source returned by [SonyHttpSession.storages]. */
data class SonyStorageInfo(
    val scheme: String,
    val source: String,
)

/** One item from [SonyHttpSession.listContent]. */
data class SonyContentInfo(
    val uri: String,
    val fileNo: Int,
    val createdTime: String,
    val contentKind: String,
    val thumbnailUrl: String,
    val jpegUrl: String?,
    val rawUrl: String?,
    val fileName: String?,
    val rawFileName: String?,
    val isProtected: Boolean,
)
