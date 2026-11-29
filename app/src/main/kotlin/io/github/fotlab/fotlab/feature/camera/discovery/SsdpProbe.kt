package io.github.fotlab.fotlab.feature.camera.discovery

import android.util.Xml
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.URL
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser

/** SSDP M-SEARCH probe for cameras that announce themselves on the local network. */
object SsdpProbe {
    private const val MULTICAST = "239.255.255.250"
    private const val PORT = 1900
    private const val SOCKET_TIMEOUT_MS = 4_400
    private const val LOCATION_TIMEOUT_MS = 2_500

    private val SEARCH_TARGETS = listOf(
        "urn:schemas-canon-com:service:ICPO-SmartPhoneEOSSystemService:1",
        "urn:schemas-canon-com:service:MobileConnectedCameraService:1",
        "urn:schemas-sony-com:service:ScalarWebAPI:1",
        "urn:schemas-sony-com:service:DigitalImaging:1",
        "ssdp:all",
    )

    suspend fun probe(): List<DiscoveredIpDevice> = withContext(Dispatchers.IO) {
        val found = LinkedHashMap<String, DiscoveredIpDevice>()
        val socket = MulticastSocket().apply {
            soTimeout = SOCKET_TIMEOUT_MS
            setTimeToLive(4)
        }
        try {
            val address = InetAddress.getByName(MULTICAST)
            repeat(2) { round ->
                SEARCH_TARGETS.forEach { target ->
                    val request = buildSearch(target).toByteArray()
                    val packet = DatagramPacket(request, request.size, address, PORT)
                    runCatching { socket.send(packet) }
                    delay(100)
                }
                if (round == 0) delay(150)
            }
            val deadline = System.currentTimeMillis() + SOCKET_TIMEOUT_MS.toLong()
            while (System.currentTimeMillis() < deadline) {
                val buffer = ByteArray(8_192)
                val response = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(response)
                } catch (_: java.net.SocketTimeoutException) {
                    break
                }
                val headers = parseHeaders(
                    String(response.data, response.offset, response.length, StandardCharsets.UTF_8),
                )
                val location = headers["location"] ?: continue
                val locationUrl = runCatching { URL(location) }.getOrNull()
                val host = locationUrl?.host
                    ?: response.address.hostAddress
                    ?: continue
                // Do NOT use the Location URL's port as the camera port. The
                // Location points to the UPnP Description XML endpoint (an HTTP
                // URL), not the PTP port or the Sony HTTP API port. The real HTTP
                // API base URL (e.g. http://host:10000/sony) lives inside the
                // Description XML as X_ScalarWebAPI_ActionList_URL, which we
                // parse below. device.port stays at the PTP default (15740)
                // unless mDNS reported a non-standard PTP port.
                //
                // SonyImagingDevice (XPushList ST) cameras announce a Push-role
                // Description XML in Location (e.g. DmsDescPush.xml) that does
                // NOT contain ScalarWebAPI info. The Remote-role Description
                // XML lives at a sibling path (DmsDescRmt.xml for the Push→Rmt
                // pattern, or Desc.xml for generic UPnP devices). We try the
                // primary Location URL first, then fall back to the canonical
                // variants until we find one with actual content.
                val description = fetchDescriptionWithFallbacks(location)
                // Sony Camera Remote API beta (Smart Remote Control) devices
                // do NOT broadcast X_ScalarWebAPI_ActionList_URL in the SSDP
                // response headers — they publish it inside the Description XML
                // under <av:X_ScalarWebAPI_ActionList_URL> instead. Prefer the
                // header if present, otherwise fall back to the XML value.
                val actionListUrl = extractActionListUrl(headers)
                    ?: description["X_ScalarWebAPI_ActionList_URL"]
                val dlnaControlUrl = description["dlna_control_url"]
                val friendlyName = description["friendlyName"] ?: ""
                val modelName = description["modelName"]
                val manufacturer = description["manufacturer"]?.trim()?.ifBlank { null }
                    ?: BrandMatcher.matchFromNames(friendlyName, modelName, host)

                // Transport priority: HTTP_SONY > UPNP > PTP.
                // HTTP_SONY is the camera explicitly giving us its Sony HTTP
                // API base URL — most capable path.
                // UPNP means we found a UPnP ContentDirectory controlURL in
                // a MediaServer deviceType (e.g. Sony ILCE-7R Share mode).
                // PTP is the safe fallback.
                val existing = found[host]
                val transportKind = when {
                    actionListUrl != null -> TransportKind.HTTP_SONY
                    dlnaControlUrl != null -> TransportKind.DLNA
                    else -> existing?.transportKind ?: TransportKind.PTP
                }
                val merged = DiscoveredIpDevice(
                    host = host,
                    name = friendlyName.ifBlank { existing?.name.orEmpty() },
                    manufacturer = manufacturer ?: existing?.manufacturer,
                    model = modelName ?: existing?.model,
                    sources = listOf("ssdp"),
                    actionListUrl = actionListUrl ?: existing?.actionListUrl,
                    dlnaControlUrl = dlnaControlUrl ?: existing?.dlnaControlUrl,
                    transportKind = transportKind,
                    discoveryDump = listOf(formatSsdpDump(host, headers, description, SEARCH_TARGETS)),
                )
                found[host] = merged
            }
        } finally {
            socket.close()
        }
        found.values.toList()
    }

    private fun buildSearch(target: String): String = buildString {
        append("M-SEARCH * HTTP/1.1\r\n")
        append("HOST: $MULTICAST:$PORT\r\n")
        append("MAN: \"ssdp:discover\"\r\n")
        append("MX: 1\r\n")
        append("ST: $target\r\n")
        append("\r\n")
    }

    private fun parseHeaders(raw: String): Map<String, String> {
        val lines = raw.replace("\r", "").split("\n")
        val result = LinkedHashMap<String, String>()
        lines.drop(1).forEach { line ->
            val index = line.indexOf(':')
            if (index > 0) {
                result.putIfAbsent(
                    line.substring(0, index).trim().lowercase(),
                    line.substring(index + 1).trim(),
                )
            }
        }
        return result
    }

    /**
     * Fetch the Description XML from the primary [location] URL, then try
     * canonical variants when the primary either returns empty content or
     * lacks ScalarWebAPI info. The SonyImagingDevice family is the reason
     * this exists: their SSDP responses advertise a Push-role Description
     * XML (e.g. DmsDescPush.xml) that is missing camera/avContent service
     * declarations, while the Remote-role Description XML (DmsDescRmt.xml)
     * on the same port contains them.
     *
     * Returns the first non-empty map fetched, preferring any map that
     * already contains X_ScalarWebAPI_ActionList_URL over one that does not.
     */
    private fun fetchDescriptionWithFallbacks(location: String): Map<String, String> {
        val primary = fetchDescriptionSafe(location)
        if (primary.containsKey("X_ScalarWebAPI_ActionList_URL") || primary.isNotEmpty()) {
            if (primary.containsKey("X_ScalarWebAPI_ActionList_URL")) return primary
        }
        for (variant in descriptionVariants(location)) {
            val alt = fetchDescriptionSafe(variant)
            if (alt.containsKey("X_ScalarWebAPI_ActionList_URL")) return alt
        }
        // Nothing better — return whatever primary gave us (even if sparse)
        return primary
    }

    /**
     * Build sibling-path variants of the primary Description XML URL.
     * Order is conservative:
     *   1. Push→Rmt (DmsDescPush.xml → DmsDescRmt.xml) — SonyImagingDevice
     *   2. Push→Remote (DmsDescPush.xml → DmsDescRemote.xml) — some Sony models
     *   3. .../Desc.xml — generic UPnP
     *   4. .../DmsDesc.xml — Sony generic
     */
    private fun descriptionVariants(location: String): List<String> {
        val url = runCatching { URL(location) }.getOrNull() ?: return emptyList()
        val base = "${url.protocol}://${url.host}${if (url.port != -1) ":${url.port}" else ""}"
        val path = url.path
        val dir = path.substringBeforeLast('/')
        val file = path.substringAfterLast('/', missingDelimiterValue = "")
        val siblings = mutableListOf<String>()
        // Push → Rmt (most common SonyImagingDevice pattern)
        siblings += "$dir/${file.replace("Push", "Rmt")}"
        // Push → Remote
        siblings += "$dir/${file.replace("Push", "Remote")}"
        // .../Desc.xml
        siblings += "$dir/Desc.xml"
        // .../DmsDesc.xml
        siblings += "$dir/DmsDesc.xml"
        // DmsDescPush.xml → DmsDesc.xml (strip role suffix)
        if (file.isNotBlank() && file.contains("Push") or file.contains("Rmt")) {
            siblings += "$dir/${file.replace("Push", "").replace("Rmt", "")}"
        }
        return siblings.distinct().map { sibling -> base + sibling }
    }

    /** Safe wrapper around [fetchDescription] that returns emptyMap() on any error. */
    private fun fetchDescriptionSafe(location: String): Map<String, String> =
        runCatching { fetchDescription(location) }.getOrDefault(emptyMap())

    private fun fetchDescription(location: String): Map<String, String> {
        val connection = URL(location).openConnection().apply {
            connectTimeout = LOCATION_TIMEOUT_MS
            readTimeout = LOCATION_TIMEOUT_MS
        }
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        }
        connection.getInputStream().use { stream ->
            parser.setInput(stream, "UTF-8")
            // Keys matched by local name (namespace prefix stripped by the
            // parser once FEATURE_PROCESS_NAMESPACES is on). Sony Description
            // XML nests X_ScalarWebAPI_ActionList_URL inside <av:X_ScalarWebAPI_Service>.
            val keys = setOf(
                "friendlyName", "manufacturer", "modelName", "deviceType",
                "X_ScalarWebAPI_ActionList_URL",
            )
            val values = LinkedHashMap<String, String>()
            // Walk the XML once. In addition to the flat keys above, we also
            // drill into each <service> block to find a ContentDirectory
            // service (UPnP standard file browsing) so we can extract its
            // <controlURL> for the SOAP endpoint.
            var inService = false
            var inContentDirectoryService = false
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    val name = parser.name
                    when {
                        name == "service" -> {
                            inService = true
                            inContentDirectoryService = false
                        }
                        inService && name == "serviceType" -> {
                            val st = parser.nextText()?.trim().orEmpty()
                            if (st.startsWith("urn:schemas-upnp-org:service:ContentDirectory:")) {
                                inContentDirectoryService = true
                            }
                            event = parser.eventType
                            continue
                        }
                        inContentDirectoryService && name == "controlURL" -> {
                            val rel = parser.nextText()?.trim().orEmpty()
                            val base = URL(location)
                            val url = if (rel.startsWith("http")) rel else
                                "${base.protocol}://${base.host}${if (base.port != -1) ":${base.port}" else ""}$rel"
                            values.putIfAbsent("dlna_control_url", url)
                            event = parser.eventType
                            continue
                        }
                        name in keys -> {
                            val text = parser.nextText()?.trim().orEmpty()
                            if (text.isNotEmpty()) values.putIfAbsent(name, text)
                            event = parser.eventType
                            continue
                        }
                    }
                } else if (event == XmlPullParser.END_TAG && parser.name == "service") {
                    inService = false
                    inContentDirectoryService = false
                }
                event = parser.next()
            }
            return values
        }
    }

    /**
     * Pull the Sony HTTP API base URL out of the SSDP response headers. Sony
     * ScalarWebAPI devices publish multiple `X_ScalarWebAPI_*` headers; the
     * one we need is `X_ScalarWebAPI_ActionList_URL`, which lists the HTTP
     * base where `av:XXXX` SOAP actions live.
     */
    private fun extractActionListUrl(headers: Map<String, String>): String? {
        val direct = headers["x_scalarwebapi_actionlist_url"]
        if (!direct.isNullOrBlank()) return direct.trim()
        // Sony also embeds an XML document in a single X_ScalarWebAPI_DeviceInfo
        // header that contains every service type and its ActionList_URL.
        val deviceInfo = headers["x_scalarwebapi_deviceinfo"]
        if (!deviceInfo.isNullOrBlank()) {
            runCatching { parseDeviceInfoXml(deviceInfo) }.getOrNull()?.let { return it }
        }
        // Some models lowercase or hyphenate the header name differently;
        // fall back to a prefix scan.
        return headers.entries.firstOrNull { (k, v) ->
            k.startsWith("x_scalarwebapi_", ignoreCase = true) &&
                k.contains("actionlist", ignoreCase = true) &&
                v.isNotBlank()
        }?.value?.trim()
    }

    /**
     * Parse the Sony-specific XML that the camera ships in
     * `X_ScalarWebAPI_DeviceInfo`. It contains one `X_ScalarWebAPI_Service`
     * block per endpoint (`camera`, `avContent`, etc.) and we want the URL of
     * whichever one exposes the `camera` service — that is the HTTP base for
     * the JSON-RPC control API.
     */
    private fun parseDeviceInfoXml(xml: String): String? {
        val parser = Xml.newPullParser()
        parser.setInput(xml.reader())
        var event = parser.eventType
        var inService = false
        var serviceType: String? = null
        var actionList: String? = null
        while (event != XmlPullParser.END_DOCUMENT) {
            val name = parser.name
            if (event == XmlPullParser.START_TAG) {
                when {
                    name?.equals("X_ScalarWebAPI_Service", ignoreCase = true) == true -> {
                        inService = true
                        serviceType = null
                        actionList = null
                    }
                    inService && name?.equals("X_ScalarWebAPI_ServiceType", ignoreCase = true) == true ->
                        serviceType = parser.nextText()?.trim()
                    inService && name?.equals("X_ScalarWebAPI_ActionList_URL", ignoreCase = true) == true ->
                        actionList = parser.nextText()?.trim()
                }
            } else if (event == XmlPullParser.END_TAG &&
                name?.equals("X_ScalarWebAPI_Service", ignoreCase = true) == true
            ) {
                if (actionList != null && (serviceType == "camera" || serviceType == null)) {
                    return actionList
                }
                inService = false
            }
            event = parser.next()
        }
        return actionList
    }

    /**
     * Build a human-readable dump of one SSDP response, for display on
     * connect failure so the user can see exactly what the camera announced.
     */
    private fun formatSsdpDump(
        host: String,
        headers: Map<String, String>,
        description: Map<String, String>,
        searchTargets: List<String>,
    ): String = buildString {
        appendLine("=== SSDP (host=$host) ===")
        appendLine("M-SEARCH targets sent by client:")
        searchTargets.forEach { appendLine("  ST: $it") }
        appendLine()
        appendLine("Response headers:")
        headers.forEach { (k, v) -> appendLine("  $k: $v") }
        appendLine()
        appendLine("Description XML summary:")
        if (description.isEmpty()) {
            appendLine("  (none fetched)")
        } else {
            description.forEach { (k, v) -> appendLine("  $k: $v") }
        }
    }
}
