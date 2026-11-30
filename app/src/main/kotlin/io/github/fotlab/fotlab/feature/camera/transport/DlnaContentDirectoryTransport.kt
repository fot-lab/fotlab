package io.github.fotlab.fotlab.feature.camera.transport

import android.util.Xml
import io.github.fotlab.fotlab.feature.camera.model.CameraLinkException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * DLNA MediaServer ContentDirectory HTTP SOAP transport. Used by Sony cameras
 * in "Share" mode (e.g. ILCE-7R) where the camera announces itself as a pure
 * MediaServer device with no ScalarWebAPI service.
 *
 * Standard `ContentDirectory:1` actions come first: GetSortCapabilities, then
 * Browse. The vendor `XPushList:1` actions are transfer lifecycle notifications
 * only — they never replace Browse for file enumeration.
 *
 * [controlUrl] is the ContentDirectory SOAP endpoint parsed from the camera's
 * Description XML `<service><serviceType>...ContentDirectory:1</serviceType><controlURL>`.
 * [pushControlUrl], when present, is the sibling XPushList endpoint.
 */
class DlnaContentDirectoryTransport(
    private val controlUrl: String,
    private val pushControlUrl: String? = null,
) {

    /** Human-readable label for logs and errors. */
    val label: String get() = "DLNA-ContentDirectory $controlUrl"

    /** Which transfer mode is actually in use after root resolution. */
    val mode: DlnaBrowseMode
        get() = if (resolvedRootId == PUSH_ROOT) DlnaBrowseMode.PUSH else DlnaBrowseMode.PULL

    /** Hook fired exactly once when the link is torn down beyond recovery. */
    var onLinkBroken: (() -> Unit)? = null

    @Volatile
    private var closed: Boolean = false

    /** Resolved once: "0" for a pull server, "PushRoot" when that is the populated root. */
    @Volatile
    private var resolvedRootId: String? = null

    /** Value returned by the standard GetSortCapabilities action, or "" when unsupported. */
    @Volatile
    private var sortCriteria: String = ""

    private val pushScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ── Actions ──────────────────────────────────────────────────────

    /**
     * Browse the ContentDirectory. Returns a [BrowseResult] containing the
     * total matched count, the number of entries returned, and a list of
     * [DlnaEntry] (folders / images / videos).
     *
     * @param objectId `"0"` asks for the standard root; a container ObjectID
     *                 lists its children. The standard root is resolved lazily
     *                 and may be transparently switched to `"PushRoot"` when
     *                 the standard root has no content.
     * @param startingIndex paging offset (0-based).
     * @param requestedCount max entries to return. The DLNA spec caps at 100.
     */
    suspend fun browse(
        objectId: String = STANDARD_ROOT,
        browseFlag: String = "BrowseDirectChildren",
        startingIndex: Int = 0,
        requestedCount: Int = 100,
    ): BrowseResult = withContext(Dispatchers.IO) {
        val effectiveId = if (objectId == STANDARD_ROOT) resolveRootId() else objectId
        doBrowse(effectiveId, browseFlag, startingIndex, requestedCount)
    }

    /** The ObjectID that actually holds the camera's content. */
    suspend fun resolveRootId(): String = withContext(Dispatchers.IO) {
        resolvedRootId?.let { return@withContext it }

        // Standard action first; a camera that does not implement it simply
        // leaves SortCriteria empty (the original behaviour).
        runCatching { sortCriteria = requestSortCapabilities() }

        // Pull mode first: the standard root must offer items or
        // containers the user can actually expand (childCount > 0).
        val standard = runCatching {
            doBrowse(STANDARD_ROOT, "BrowseDirectChildren", 0, PULL_PROBE_COUNT)
        }.getOrNull()
        if (hasPullContent(standard)) {
            resolvedRootId = STANDARD_ROOT
            return@withContext STANDARD_ROOT
        }
        // Ambiguous: root returned only containers whose childCount is absent.
        // Probe the first one before giving up on pull mode.
        val wrapper = standard?.entries?.firstOrNull { it.type == DlnaEntry.Type.CONTAINER }
        if (wrapper != null) {
            val probe = runCatching {
                doBrowse(wrapper.objectId, "BrowseDirectChildren", 0, PULL_PROBE_COUNT)
            }.getOrNull()
            if (probe?.entries?.isNotEmpty() == true) {
                resolvedRootId = STANDARD_ROOT
                return@withContext STANDARD_ROOT
            }
        }

        // No browsable tree — fall back to the vendor push root.
        val push = runCatching {
            doBrowse(PUSH_ROOT, "BrowseDirectChildren", 0, 1)
        }.getOrNull()
        val resolved = when {
            hasContent(push) -> PUSH_ROOT
            standard != null -> STANDARD_ROOT
            push != null -> PUSH_ROOT
            else -> STANDARD_ROOT
        }
        resolvedRootId = resolved
        resolved
    }

    /**
     * Sony XPushList transfer lifecycle: announce the start of a transfer.
     * Both actions are posted without waiting for a response, matching the
     * vendor sequence; failures never tear down the ContentDirectory link.
     */
    fun notifyTransferStart() {
        val url = pushControlUrlForCurrentMode() ?: return
        pushScope.launch {
            // Sent back-to-back in order; neither response gates the download.
            runCatching {
                sendPush(url, "X_TransferStart", "<u:X_TransferStart xmlns:u=\"$XPUSH_NS\"></u:X_TransferStart>")
            }
            runCatching {
                sendPush(url, "X_GetPushRoot", "<u:X_GetPushRoot xmlns:u=\"$XPUSH_NS\"></u:X_GetPushRoot>")
            }
        }
    }

    /** Best-effort progress notification; no-op outside push mode. */
    fun notifyTransferProgress(total: Int, transferred: Int) {
        if (pushControlUrlForCurrentMode() == null) return
        postPush(
            "X_TransferProgress",
            "<u:X_TransferProgress xmlns:u=\"$XPUSH_NS\">" +
                "<NumTotal>$total</NumTotal><NumTransferd>$transferred</NumTransferd>" +
                "</u:X_TransferProgress>",
        )
    }

    /** Best-effort completion notification. [errorCode] 0=ok, 1=failed, 2=cancelled. */
    fun notifyTransferEnd(errorCode: Int) {
        if (pushControlUrlForCurrentMode() == null) return
        postPush(
            "X_TransferEnd",
            "<u:X_TransferEnd xmlns:u=\"$XPUSH_NS\"><ErrCode>$errorCode</ErrCode></u:X_TransferEnd>",
        )
    }

    /** Close the transport and release any underlying handle. */
    suspend fun close() {
        closed = true
        onLinkBroken = null
        pushScope.cancel()
    }

    // ── HTTP SOAP caller ─────────────────────────────────────────────

    private suspend fun doBrowse(
        objectId: String,
        browseFlag: String,
        startingIndex: Int,
        requestedCount: Int,
    ): BrowseResult {
        val soapAction = "urn:schemas-upnp-org:service:ContentDirectory:1#Browse"
        val responseText = try {
            call(soapAction, buildBrowseSoap(objectId, browseFlag, startingIndex, requestedCount, sortCriteria))
        } catch (error: CameraLinkException) {
            // A server may advertise a SortCriteria it cannot actually apply.
            // Drop it once and retry rather than failing the whole connection.
            if (sortCriteria.isBlank() || error.message?.contains("604") != true) throw error
            sortCriteria = ""
            call(soapAction, buildBrowseSoap(objectId, browseFlag, startingIndex, requestedCount, ""))
        }
        return parseBrowseResponse(responseText)
    }

    private suspend fun requestSortCapabilities(): String {
        val body = soapEnvelope(
            "<u:GetSortCapabilities xmlns:u=\"urn:schemas-upnp-org:service:ContentDirectory:1\">" +
                "</u:GetSortCapabilities>",
        )
        val response = call(
            "urn:schemas-upnp-org:service:ContentDirectory:1#GetSortCapabilities", body,
        )
        return chooseSortCapabilities(localNameTag(response, "SortCaps"))
    }

    private suspend fun call(
        soapAction: String,
        soapBody: String,
        bestEffort: Boolean = false,
    ): String = withContext(Dispatchers.IO) {
        if (closed) throw CameraLinkException("DLNA ContentDirectory transport is closed")
        val conn = (URL(controlUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            setRequestProperty("SOAPAction", "\"$soapAction\"")
            setRequestProperty("Connection", "close")
            setRequestProperty("User-Agent", "UPnP/1.0 DLNADOC/1.50")
            setRequestProperty(
                "X-AV-Client-Info",
                "av=5.0; hn=\"\"; cn=\"Sony Corp.\"; mn=\"FotLab\"; mv=\"1.0\";",
            )
        }
        try {
            conn.outputStream.use { it.write(soapBody.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            if (code < 200 || code >= 300) {
                val errorBody = runCatching<String> {
                    conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                }.getOrDefault("")
                val upnpError = parseSoapFault(errorBody)
                val detail = upnpError?.let { "UPnP ${it.code}: ${it.description}" }
                    ?: "HTTP $code ${errorBody.take(200)}"
                throw CameraLinkException("DLNA SOAP $soapAction failed: $detail")
            }
            conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } catch (error: IOException) {
            if (!bestEffort) markBroken()
            throw CameraLinkException("DLNA SOAP $soapAction failed: ${error.message}", error)
        } finally {
            conn.disconnect()
        }
    }

    /** X_ actions belong to push mode only (pull mode must not notify). */
    private fun pushControlUrlForCurrentMode(): String? {
        if (mode != DlnaBrowseMode.PUSH) return null
        return pushControlUrl?.takeIf { it.isNotBlank() }
    }

    /** Fire-and-forget XPushList notification. Never fails the calling download. */
    private fun postPush(action: String, innerBody: String) {
        val url = pushControlUrlForCurrentMode() ?: return
        pushScope.launch { runCatching { sendPush(url, action, innerBody) } }
    }

    private fun sendPush(url: String, action: String, innerBody: String) {
        val body = soapEnvelope(innerBody)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            setRequestProperty("SOAPAction", "\"$XPUSH_NS#$action\"")
            setRequestProperty("Connection", "close")
            setRequestProperty("User-Agent", "UPnP/1.0 DLNADOC/1.50")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            conn.responseCode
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
        const val STANDARD_ROOT = "0"
        const val PUSH_ROOT = "PushRoot"

        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val XPUSH_NS = "urn:schemas-sony-com:service:XPushList:1"
        private const val PULL_PROBE_COUNT = 8

        internal const val SOAP_ENVELOPE = """
<?xml version="1.0" encoding="UTF-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"
            s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:Browse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
      <ObjectID>%s</ObjectID>
      <BrowseFlag>%s</BrowseFlag>
      <Filter>*</Filter>
      <StartingIndex>%d</StartingIndex>
      <RequestedCount>%d</RequestedCount>
      <SortCriteria>%s</SortCriteria>
    </u:Browse>
  </s:Body>
</s:Envelope>"""

        private fun hasContent(result: BrowseResult?): Boolean =
            result != null && (result.entries.isNotEmpty() || result.totalMatched > 0)

        /** Pull mode needs an expandable tree, not just a wrapper container. */
        private fun hasPullContent(result: BrowseResult?): Boolean {
            if (result == null) return false
            if (result.entries.any { it.type == DlnaEntry.Type.ITEM }) return true
            return result.entries.any {
                // Missing childCount is common; keep the standard root in that case.
                it.type == DlnaEntry.Type.CONTAINER &&
                    (it.childCount?.let { count -> count > 0 } ?: true)
            }
        }
    }
}

/** Transfer mode: client-driven pull or camera-driven push. */
enum class DlnaBrowseMode {
    /** Pull: client browses the standard ContentDirectory tree and picks items. */
    PULL,
    /** Camera exposes a PushRoot; the client can only take what is pushed. */
    PUSH,
}

// ── SOAP builders / helpers ───────────────────────────────────────────

private fun soapEnvelope(innerBody: String): String = buildString {
    append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
    append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ")
    append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">")
    append("<s:Body>").append(innerBody).append("</s:Body></s:Envelope>")
}

private fun buildBrowseSoap(
    objectId: String,
    browseFlag: String,
    startingIndex: Int,
    requestedCount: Int,
    sortCriteria: String,
): String = String.format(
    DlnaContentDirectoryTransport.SOAP_ENVELOPE.trimIndent(),
    xmlEscape(objectId), xmlEscape(browseFlag), startingIndex, requestedCount,
    xmlEscape(sortCriteria),
)

private fun xmlEscape(value: String): String = buildString {
    for (char in value) {
        when (char) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(char)
        }
    }
}

/** Match XML tags by local name so prefixed (`dc:title`, `upnp:class`) and
 *  unprefixed responses are handled the same way. */
private fun localName(name: String): String = name.substringAfterLast(':')

/**
 * SortCaps is a comma-separated list of sortable keys. The reference client
 * prefers the first `-dc:date` or `-dc:title` it can use (descending order).
 */
private fun chooseSortCapabilities(caps: String?): String {
    if (caps.isNullOrBlank()) return ""
    return caps.split(',')
        .map { it.trim() }
        .firstOrNull { it.equals("dc:date", true) || it.equals("dc:title", true) }
        ?.let { "-$it" }
        ?: ""
}

/** Extract DLNA.ORG_PN / SONY.COM_PN from protocolInfo additionalInfo. */
private fun protocolProfile(additionalInfo: String): String? {
    val regex = Regex("(?:DLNA\\.ORG_PN|SONY\\.COM_PN)=([^;]+)", RegexOption.IGNORE_CASE)
    return regex.find(additionalInfo)?.groupValues?.getOrNull(1)?.trim()?.ifBlank { null }
}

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

/** One DIDL-Lite `<res>` element, with its protocolInfo retained for selection. */
data class DlnaResource(
    val url: String,
    val protocolInfo: String = "",
    /** `DLNA.ORG_PN` or `SONY.COM_PN` profile token from protocolInfo. */
    val profile: String? = null,
    val sizeBytes: Long? = null,
    val resolution: String? = null,
    val duration: String? = null,
) {
    /** Third protocolInfo field (content type / MIME), empty when absent. */
    val contentType: String
        get() = protocolInfo.split(':', limit = 4).getOrNull(2)?.trim().orEmpty()

    /** Lower-case file suffix of the URL path, without the dot; query and fragment ignored. */
    val urlExtension: String?
        get() {
            val name = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
            val dot = name.lastIndexOf('.')
            return if (dot in 0 until name.lastIndex) name.substring(dot + 1).lowercase() else null
        }

    /**
     * True when this `<res>` addresses a RAW container, by declaration (MIME, profile) or
     * by URL suffix. Declaration is preferred over content sniffing: skipping a multi-megabyte
     * download just to inspect its header would cost more than a wrong guess.
     */
    val isRaw: Boolean
        get() = contentType.contains("raw", ignoreCase = true) ||
            profile?.contains("RAW", ignoreCase = true) == true ||
            urlExtension?.let { it in RAW_EXTENSIONS } == true

    /** True when this resource is a thumbnail / proxy rather than the original. */
    val isThumbnail: Boolean
        get() = listOf("JPEG_TN", "JPEG_SM", "HEIF_TN", "THUMBNAIL").any {
            profile?.equals(it, ignoreCase = true) == true || protocolInfo.contains(it, ignoreCase = true)
        }

    companion object {
        /** RAW container suffixes seen from camera servers; used for the suffix check only. */
        private val RAW_EXTENSIONS = setOf(
            "arw", "sr2", "srf", "nef", "cr2", "cr3", "raf", "dng", "orf", "rw2", "pef", "x3f",
        )
    }
}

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
    /** All `<res>` elements with their protocolInfo. */
    val resources: List<DlnaResource> = emptyList(),
    /** DIDL `<childCount>` — tells us whether a container can be expanded. */
    val childCount: Int? = null,
    /** DIDL `<date>` value, when present. */
    val date: String? = null,
    /** First advertised `<res size>` value, when present. */
    val sizeBytes: Long? = null,
    /** First advertised `<res duration>` value, when present. */
    val duration: String? = null,
    /** Pixel width (if known). */
    val width: Int? = null,
    /** Pixel height (if known). */
    val height: Int? = null,
) {
    enum class Type { CONTAINER, ITEM }

    /** URL-only view kept for callers that do not need protocolInfo. */
    val resourceUrls: List<String> get() = resources.map { it.url }

    /** Best-effort filename — extension taken from the resource the download will stream. */
    val suggestedFilename: String get() = filenameFor(DlnaResourceSelector.originalResource(this))

    /**
     * Filename for [resource], i.e. the `<res>` that will actually be requested.
     *
     * The suffix comes from the resource URL so a RAW container is named after its real
     * container (`.ARW`) even when the entry title carries a JPEG suffix; only when the URL
     * has no suffix at all does the advertised MIME decide.
     */
    fun filenameFor(resource: DlnaResource?): String {
        if (type == Type.CONTAINER) return title
        val titleExt = title.substringAfterLast('.', "")
        val resExt = resource?.urlExtension
        if (!resExt.isNullOrBlank()) {
            if (titleExt.equals(resExt, ignoreCase = true)) return title
            val stem = if (titleExt.isBlank()) title else title.substringBeforeLast('.')
            val suffix = if (resource?.isRaw == true) resExt.uppercase() else resExt
            return "$stem.$suffix"
        }
        val mime = resource?.contentType?.takeIf { it.isNotBlank() } ?: mimeType ?: ""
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
        return if (ext.isNotEmpty() && !title.endsWith(".$ext", ignoreCase = true)) "$title.$ext" else title
    }
}

/** Chooses between the original file and a thumbnail/proxy `<res>`. */
object DlnaResourceSelector {
    /**
     * The resource to stream for "original", in order:
     *
     * 1. a RAW container — declared MIME/profile `raw`, or a `.ARW`-style URL suffix;
     * 2. Sony DLNA original — `profile == null` (protocolInfo PN field is wildcard `*`) AND
     *    URL basename starts `ORG_`. Double condition prevents false positive on files that
     *    merely happen to be named ORG_*. PNG_ORIGINAL is a Sony HTTP JSON-RPC token, not a
     *    DLNA ContentDirectory concept, so it is intentionally absent from this path;
     * 3. `JPEG_LRG` — the ~2M rendition camera apps settle for, best effort fallback when
     *    the server does not expose a wildcard original;
     * 4. any non-thumbnail, then any resource at all.
     *
     * Steps 2-4 are the fallback chain: a server that never exposes RAW still yields a
     * usable file, so "no RAW available" is not an error for the caller.
     */
    fun originalResource(entry: DlnaEntry): DlnaResource? {
        val usable = entry.resources.filter { it.url.isNotBlank() }
        usable.firstOrNull { it.isRaw }?.let { return it }
        // Sony ILCE-7R DLNA ContentDirectory marks the original file with protocolInfo
        // wildcard PN (`http-get:*:image/jpeg:*` → profile=null) AND URL prefix ORG_.
        // The LRG/SM/TN variants all carry explicit PN tokens, so profile=null alone is
        // nearly sufficient; we also check ORG_ to guard against non-Sony MediaServers
        // that may expose a wildcard resource that is not the original.
        usable.firstOrNull { it.profile == null && urlBasename(it.url).startsWith("ORG_", ignoreCase = true) }
            ?.let { return it }
        usable.firstOrNull { it.profile?.equals("JPEG_LRG", ignoreCase = true) == true }?.let { return it }
        return usable.firstOrNull { !it.isThumbnail } ?: usable.firstOrNull()
    }

    /** Extract the path basename (no directory, no query, no fragment) for URL-prefix matching. */
    private fun urlBasename(url: String): String {
        val trimmed = url.substringBefore('?').substringBefore('#')
        return trimmed.substringAfterLast('/')
    }

    /** URL-only form of [originalResource]. */
    fun original(entry: DlnaEntry): String? = originalResource(entry)?.url

    /** Explicit thumbnail profiles only; no "second res" guess. */
    fun thumbnail(entry: DlnaEntry): String? {
        val usable = entry.resources.filter { it.url.isNotBlank() }
        return usable.firstOrNull { it.profile.equals("JPEG_TN", ignoreCase = true) }?.url
            ?: usable.firstOrNull { it.profile.equals("HEIF_TN", ignoreCase = true) }?.url
            ?: usable.firstOrNull { it.profile.equals("JPEG_SM", ignoreCase = true) }?.url
    }

    /** Large preview, matching the reference client's 2M/JPEG_LRG choice. */
    fun large(entry: DlnaEntry): String? = entry.resources
        .firstOrNull { it.url.isNotBlank() && it.profile.equals("JPEG_LRG", ignoreCase = true) }
        ?.url
}

// ── DIDL-Lite parser ───────────────────────────────────────────────────

/**
 * Parse the SOAP response body. `<Result>` carries an XML-escaped DIDL-Lite
 * document, which is extracted here and parsed in a second pass.
 *
 * Tags are matched by local name (`dc:title`, `upnp:class`, `res`, ...).
 * An entry is kept as soon as it has an ObjectID — the class is metadata,
 * not a validity condition; some servers omit it entirely.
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
            when (localName(parser.name)) {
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

/** Extract one tag by local name from a flat SOAP response. */
private fun localNameTag(xml: String, tag: String): String? {
    val parser = Xml.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
    }
    parser.setInput(xml.reader())
    var event = parser.eventType
    while (event != XmlPullParser.END_DOCUMENT) {
        if (event == XmlPullParser.START_TAG && localName(parser.name) == tag) {
            return parser.nextText()
        }
        event = parser.next()
    }
    return null
}

private fun parseDidlLite(xml: String): List<DlnaEntry> {
    val parser = Xml.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
    }
    parser.setInput(xml.reader())
    val result = mutableListOf<DlnaEntry>()

    var inContainer = false
    var inItem = false
    var currentType: DlnaEntry.Type? = null
    var objectId = ""
    var parentId = ""
    var title = ""
    var upnpClass = ""
    var mimeType: String? = null
    val resources = mutableListOf<DlnaResource>()
    var childCount: Int? = null
    var date: String? = null
    var sizeBytes: Long? = null
    var duration: String? = null
    var width: Int? = null
    var height: Int? = null

    fun flush() {
        if (objectId.isNotEmpty()) {
            result += DlnaEntry(
                objectId = objectId,
                parentId = parentId,
                title = title.ifBlank { objectId },
                type = currentType ?: DlnaEntry.Type.ITEM,
                upnpClass = upnpClass,
                mimeType = mimeType,
                resources = resources.toList(),
                childCount = childCount,
                date = date,
                sizeBytes = sizeBytes,
                duration = duration,
                width = width,
                height = height,
            )
        }
        objectId = ""; parentId = ""; title = ""; upnpClass = ""
        mimeType = null; resources.clear(); childCount = null
        date = null; sizeBytes = null; duration = null
        width = null; height = null
        currentType = null
    }

    var event = parser.eventType
    while (event != XmlPullParser.END_DOCUMENT) {
        when (event) {
            XmlPullParser.START_TAG -> when (localName(parser.name)) {
                "container" -> {
                    flush()
                    inContainer = true; inItem = false; currentType = DlnaEntry.Type.CONTAINER
                    objectId = parser.getAttributeValue(null, "id").orEmpty()
                    parentId = parser.getAttributeValue(null, "parentID").orEmpty()
                    childCount = parser.getAttributeValue(null, "childCount")?.toIntOrNull()
                }
                "item" -> {
                    flush()
                    inItem = true; inContainer = false; currentType = DlnaEntry.Type.ITEM
                    objectId = parser.getAttributeValue(null, "id").orEmpty()
                    parentId = parser.getAttributeValue(null, "parentID").orEmpty()
                }
                "title" -> {
                    if (inContainer || inItem) title = parser.nextText()?.trim().orEmpty()
                }
                "class" -> {
                    if (inContainer || inItem) upnpClass = parser.nextText()?.trim().orEmpty()
                }
                "date" -> {
                    if (inItem && date == null) date = parser.nextText()?.trim()
                }
                "res" -> {
                    if (inItem) {
                        val protocolInfo = parser.getAttributeValue(null, "protocolInfo").orEmpty()
                        // protocolInfo: scheme:protocol:contentType:additionalInfo
                        val parts = protocolInfo.split(':', limit = 4)
                        val parsedMime = parts.getOrNull(2)?.takeIf { it.isNotBlank() && it != "*" }
                        if (mimeType == null) mimeType = parsedMime
                        val resSize = parser.getAttributeValue(null, "size")?.toLongOrNull()
                        val resolution = parser.getAttributeValue(null, "resolution")
                        val resDuration = parser.getAttributeValue(null, "duration")
                        if (sizeBytes == null) sizeBytes = resSize
                        if (duration == null) duration = resDuration
                        if (width == null && height == null) {
                            val dimensions = resolution?.split('x', ignoreCase = true)
                            if (dimensions?.size == 2) {
                                width = dimensions[0].trim().toIntOrNull()
                                height = dimensions[1].trim().toIntOrNull()
                            }
                        }
                        val resUrl = parser.nextText()?.trim().orEmpty()
                        if (resUrl.isNotEmpty()) {
                            resources += DlnaResource(
                                url = resUrl,
                                protocolInfo = protocolInfo,
                                profile = protocolProfile(parts.getOrNull(3).orEmpty()),
                                sizeBytes = resSize,
                                resolution = resolution,
                                duration = resDuration,
                            )
                        }
                    }
                }
                "childCount" -> {
                    // Some servers use an element instead of the standard attribute.
                    if (inContainer && childCount == null) {
                        childCount = parser.nextText()?.trim()?.toIntOrNull()
                    }
                }
                "width" -> {
                    if (inItem && width == null) width = parser.nextText()?.trim()?.toIntOrNull()
                }
                "height" -> {
                    if (inItem && height == null) height = parser.nextText()?.trim()?.toIntOrNull()
                }
            }
            XmlPullParser.END_TAG -> when (localName(parser.name)) {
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
 * `<s:Fault><detail><UPnPError><errorCode>600</errorCode>...`.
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
                when (localName(parser.name)) {
                    "errorCode" -> code = parser.nextText()?.trim()?.toIntOrNull()
                    "errorDescription" -> description = parser.nextText()?.trim().orEmpty()
                }
            }
            event = parser.next()
        }
        code?.let { UpnpSoapError(it, description.ifBlank { "Unknown UPnP error" }) }
    }.getOrNull()
}
