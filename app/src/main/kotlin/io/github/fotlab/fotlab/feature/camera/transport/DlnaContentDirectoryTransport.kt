package io.github.fotlab.fotlab.feature.camera.transport

import android.util.Xml
import io.github.fotlab.fotlab.feature.camera.model.CameraLinkException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * DLNA MediaServer ContentDirectory HTTP SOAP transport. Used by Sony cameras
 * in "Share" mode (e.g. ILCE-7R) where the camera announces itself as a pure
 * MediaServer device with no ScalarWebAPI service.
 *
 * The [controlUrl] points to the ContentDirectory SOAP endpoint — parsed
 * from the Description XML's `<service><serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType><controlURL>` block.
 *
 * SOAP envelope format (Browse is the primary action we need):
 * ```xml
 * <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"
 *             s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
 *   <s:Body>
 *     <u:Browse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
 *       <ObjectID>0</ObjectID>
 *       <BrowseFlag>BrowseDirectChildren</BrowseFlag>
 *       <Filter>*</Filter>
 *       <StartingIndex>0</StartingIndex>
 *       <RequestedCount>100</RequestedCount>
 *       <SortCriteria></SortCriteria>
 *     </u:Browse>
 *   </s:Body>
 * </s:Envelope>
 * ```
 *
 * Response contains DIDL-Lite XML with folder/image/video entries. Each image
 * entry has one or more `<res>` children whose text is the direct HTTP GET URL
 * for downloading.
 */
class DlnaContentDirectoryTransport(
    private val controlUrl: String,
) {

    /** Human-readable label for logs and errors. */
    val label: String get() = "DLNA-ContentDirectory $controlUrl"

    /** Hook fired exactly once when the link is torn down beyond recovery. */
    var onLinkBroken: (() -> Unit)? = null

    @Volatile
    private var closed: Boolean = false

    // ── Actions ──────────────────────────────────────────────────────

    /**
     * Browse the ContentDirectory. Returns a [BrowseResult] containing the
     * total matched count, the number of entries returned, and a list of
     * [DlnaEntry] (folders / images / videos).
     *
     * @param objectId `"0"` lists top-level containers; a container ObjectID
     *                 lists its children.
     * @param startingIndex paging offset (0-based).
     * @param requestedCount max entries to return. The DLNA spec caps at 100.
     */
    suspend fun browse(
        objectId: String = "0",
        browseFlag: String = "BrowseDirectChildren",
        startingIndex: Int = 0,
        requestedCount: Int = 100,
    ): BrowseResult = withContext(Dispatchers.IO) {
        val soapAction = "urn:schemas-upnp-org:service:ContentDirectory:1#Browse"
        val soapBody = buildBrowseSoap(objectId, browseFlag, startingIndex, requestedCount)
        val responseText = call(soapAction, soapBody)
        parseBrowseResponse(responseText)
    }

    /** Close the transport and release any underlying handle. */
    suspend fun close() {
        closed = true
        onLinkBroken = null
    }

    // ── HTTP SOAP caller ─────────────────────────────────────────────

    private suspend fun call(soapAction: String, soapBody: String): String =
        withContext(Dispatchers.IO) {
            if (closed) throw CameraLinkException("DLNA ContentDirectory transport is closed")
            val conn = (URL(controlUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Content-Type", "text/xml; charset=utf-8")
                setRequestProperty("SOAPAction", "\"$soapAction\"")
            }
            try {
                conn.outputStream.use { it.write(soapBody.toByteArray()) }
                val code = conn.responseCode
                if (code < 200 || code >= 300) {
                    val errorBody = runCatching<String> {
                        conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                    }.getOrDefault("")
                    val upnpError = parseSoapFault(errorBody)
                    val detail = upnpError?.let { "UPnP ${it.code}: ${it.description}" }
                        ?: "HTTP $code ${errorBody.take(200)}"
                    throw CameraLinkException("DLNA Browse failed: $detail")
                }
                conn.inputStream.bufferedReader().use { it.readText() }
            } catch (error: IOException) {
                markBroken()
                throw CameraLinkException("DLNA Browse failed: ${error.message}", error)
            } finally {
                conn.disconnect()
            }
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

        internal const val SOAP_ENVELOPE = """
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"
            s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:Browse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
      <ObjectID>%s</ObjectID>
      <BrowseFlag>%s</BrowseFlag>
      <Filter>*</Filter>
      <StartingIndex>%d</StartingIndex>
      <RequestedCount>%d</RequestedCount>
      <SortCriteria></SortCriteria>
    </u:Browse>
  </s:Body>
</s:Envelope>"""
    }
}

// ── SOAP builders ────────────────────────────────────────────────────

private fun buildBrowseSoap(
    objectId: String,
    browseFlag: String,
    startingIndex: Int,
    requestedCount: Int,
): String = String.format(
    DlnaContentDirectoryTransport.SOAP_ENVELOPE.trimIndent(),
    objectId, browseFlag, startingIndex, requestedCount,
)

// ── Response model ───────────────────────────────────────────────────

/** Parsed result of a ContentDirectory Browse SOAP response. */
data class BrowseResult(
    /** Total number of entries that match the filter (before paging). */
    val totalMatched: Int,
    /** Number of entries returned in this page. */
    val numberReturned: Int,
    /** Parsed DIDL-Lite container / image / video entries. */
    val entries: List<DlnaEntry>,
)

/** One DIDL-Lite entry — either a folder container or a media item. */
data class DlnaEntry(
    /** DIDL object ID — stable handle for subsequent Browse calls. */
    val objectId: String,
    /** Parent object ID ("0" = root). */
    val parentId: String,
    /** Human-readable title (usually the filename without extension). */
    val title: String,
    /** Folder container vs media item. */
    val type: Type,
    /** Media class URI — e.g. `object.item.imageItem.photo`. */
    val upnpClass: String,
    /** MIME type of the media (for items only). */
    val mimeType: String? = null,
    /** Direct HTTP GET URL(s) for downloading. The first one is the raw file;
     *  additional `<res>` elements may be thumbnails or transcoded variants. */
    val resourceUrls: List<String> = emptyList(),
    /** Pixel width (if known). */
    val width: Int? = null,
    /** Pixel height (if known). */
    val height: Int? = null,
) {
    enum class Type { CONTAINER, ITEM }

    /** Best-effort filename — uses title + extension derived from first resource MIME type. */
    val suggestedFilename: String get() {
        if (type == Type.CONTAINER) return title
        val mime = mimeType ?: ""
        val ext = when {
            mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
            mime.contains("png") -> "png"
            mime.contains("gif") -> "gif"
            mime.contains("tiff") -> "tif"
            mime.contains("bmp") -> "bmp"
            mime.contains("raw") -> "ARW"
            mime.contains("mp4") || mime.contains("mpeg4") -> "mp4"
            mime.contains("x-matroska") -> "mkv"
            else -> ""
        }
        return if (ext.isNotEmpty() && !title.endsWith(".$ext")) "$title.$ext" else title
    }
}

// ── DIDL-Lite parser ───────────────────────────────────────────────────

/**
 * Parse the SOAP response body. The ContentDirectory Browse response looks like:
 * ```xml
 * <s:Envelope>
 *   <s:Body>
 *     <u:BrowseResponse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
 *       <Result>
 *         &lt;DIDL-Lite xmlns=&quot;urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/&quot;&gt;
 *           ... XML-escaped DIDL ...
 *         &lt;/DIDL-Lite&gt;
 *       </Result>
 *       <NumberReturned>50</NumberReturned>
 *       <TotalMatches>120</TotalMatches>
 *       <UpdateID>2</UpdateID>
 *     </u:BrowseResponse>
 *   </s:Body>
 * </s:Envelope>
 * ```
 *
 * The `<Result>` element's text is an **XML-escaped DIDL-Lite** document — we
 * extract it, then feed it to a second parser.
 */
private fun parseBrowseResponse(xml: String): BrowseResult {
    val parser = Xml.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
    }
    parser.setInput(xml.reader())
    var totalMatched = 0
    var numberReturned = 0
    var didlLiteText: String? = null

    var event = parser.eventType
    while (event != XmlPullParser.END_DOCUMENT) {
        if (event == XmlPullParser.START_TAG) {
            when (parser.name) {
                "TotalMatches" -> totalMatched = parser.nextText()?.trim()?.toIntOrNull() ?: 0
                "NumberReturned" -> numberReturned = parser.nextText()?.trim()?.toIntOrNull() ?: 0
                "Result" -> didlLiteText = parser.nextText()
            }
        }
        event = parser.next()
    }

    val entries = if (!didlLiteText.isNullOrBlank()) {
        parseDidlLite(didlLiteText)
    } else {
        emptyList()
    }

    return BrowseResult(totalMatched = totalMatched, numberReturned = numberReturned, entries = entries)
}

private fun parseDidlLite(xml: String): List<DlnaEntry> {
    val parser = Xml.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
    }
    parser.setInput(xml.reader())
    val result = mutableListOf<DlnaEntry>()

    // Current entry being built
    var inContainer = false
    var inItem = false
    var currentType: DlnaEntry.Type? = null
    var objectId = ""
    var parentId = ""
    var title = ""
    var upnpClass = ""
    var mimeType: String? = null
    val resourceUrls = mutableListOf<String>()
    var width: Int? = null
    var height: Int? = null

    fun flush() {
        if (objectId.isNotEmpty() && upnpClass.isNotEmpty()) {
            result += DlnaEntry(
                objectId = objectId,
                parentId = parentId,
                title = title.ifBlank { objectId },
                type = currentType ?: return,
                upnpClass = upnpClass,
                mimeType = mimeType,
                resourceUrls = resourceUrls.toList(),
                width = width,
                height = height,
            )
        }
        objectId = ""; parentId = ""; title = ""; upnpClass = ""
        mimeType = null; resourceUrls.clear(); width = null; height = null
        currentType = null
    }

    var event = parser.eventType
    while (event != XmlPullParser.END_DOCUMENT) {
        if (event == XmlPullParser.START_TAG) {
            when (parser.name) {
                "container" -> {
                    flush()
                    inContainer = true; inItem = false; currentType = DlnaEntry.Type.CONTAINER
                    objectId = parser.getAttributeValue(null, "id") ?: ""
                    parentId = parser.getAttributeValue(null, "parentID") ?: ""
                }
                "item" -> {
                    flush()
                    inItem = true; inContainer = false; currentType = DlnaEntry.Type.ITEM
                    objectId = parser.getAttributeValue(null, "id") ?: ""
                    parentId = parser.getAttributeValue(null, "parentID") ?: ""
                }
                "title" -> {
                    if (inContainer || inItem) title = parser.nextText()?.trim().orEmpty()
                }
                "class" -> {
                    if (inContainer || inItem) upnpClass = parser.nextText()?.trim().orEmpty()
                }
                "res" -> {
                    if (inItem) {
                        val protocolInfo = parser.getAttributeValue(null, "protocolInfo").orEmpty()
                        // protocolInfo format per UPnP spec: scheme:protocol:contentType:additionalInfo
                        // e.g. "http-get:*:image/jpeg:*" or "http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_LRG"
                        // We want field 2 (contentType/MIME). Use limit=4 so additionalInfo may
                        // safely contain colons (per spec it shouldn't, but some devices embed them).
                        val parts = protocolInfo.split(':', limit = 4)
                        mimeType = parts.getOrNull(2)?.takeIf { it.isNotBlank() && it != "*" }
                        val resUrl = parser.nextText()?.trim().orEmpty()
                        if (resUrl.isNotEmpty()) resourceUrls += resUrl
                    }
                }
                "width" -> {
                    if (inItem) width = parser.nextText()?.trim()?.toIntOrNull()
                }
                "height" -> {
                    if (inItem) height = parser.nextText()?.trim()?.toIntOrNull()
                }
            }
        } else if (event == XmlPullParser.END_TAG) {
            when (parser.name) {
                "container" -> { inContainer = false; flush() }
                "item" -> { inItem = false; flush() }
            }
        }
        event = parser.next()
    }
    flush()
    return result
}

// ── SOAP Fault parser ──────────────────────────────────────────────────

/** Parsed UPnP SOAP Fault from HTTP 500 response body. */
private data class UpnpSoapError(val code: Int, val description: String)

/**
 * UPnP SOAP Fault body format per UPnP spec (HTTP 500 response):
 * ```xml
 * <s:Fault>
 *   <faultcode>s:Client</faultcode>
 *   <faultstring>UPnPError</faultstring>
 *   <detail>
 *     <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
 *       <errorCode>601</errorCode>
 *       <errorDescription>Invalid Browse Flag</errorDescription>
 *     </UPnPError>
 *   </detail>
 * </s:Fault>
 * ```
 *
 * ContentDirectory error codes (600–699):
 *   600 NoSuchObject   601 InvalidBrowseFlag   602 UnsupportedSearch
 *   603 NoSearchCapabilities  604 BadSortCriteria  605 NoSortCapabilities
 *   606 NoSuchContainer  607 RestrictedObject  608 BadObject  609 CanNotProcess
 *
 * Returns null if the body is not a recognizable SOAP fault.
 */
private fun parseSoapFault(body: String): UpnpSoapError? {
    if (body.isBlank()) return null
    return runCatching {
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        }
        parser.setInput(body.reader())
        var code: Int? = null
        var description = ""
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "errorCode" -> code = parser.nextText()?.trim()?.toIntOrNull()
                    "errorDescription" -> description = parser.nextText()?.trim().orEmpty()
                }
            }
            event = parser.next()
        }
        code?.let { UpnpSoapError(it, description.ifBlank { "Unknown UPnP error" }) }
    }.getOrNull()
}
