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

/** ContentDirectory (+ optional XPushList) endpoints resolved from a Description XML. */
data class DlnaEndpoints(
    /**
     * Absolute SOAP control endpoint, exactly as the Description XML declares it
     * (the standard shape is `http://<host>:<port>/upnp/control/<Service>`, but
     * the path is never assumed — it is read from `<controlURL>`).
     */
    val controlUrl: String,
    /** Sibling Sony XPushList endpoint, when the same document declares one. */
    val pushControlUrl: String? = null,
)

/** SSDP M-SEARCH probe for cameras that announce themselves on the local network. */
object SsdpProbe {
    private const val MULTICAST = "239.255.255.250"
    private const val PORT = 1900
    private const val SOCKET_TIMEOUT_MS = 4_400
    private const val LOCATION_TIMEOUT_MS = 2_500

    /** Sony MediaServer serves its Description XML and ContentDirectory on this port. */
    const val DLNA_PORT = 64321

    /**
     * Description XML paths tried when nothing advertised one.
     *
     * Only the first entry has real-device evidence: an ILCE-7R answered SSDP
     * with `Location: http://10.0.0.1:64321/DmsDescPush.xml` (see
     * `rules/REVIEW/detail/CAMERA-DISCOV-000001.md`). The other two are generic
     * UPnP / Sony naming conventions — neither the Sony reference clients in
     * `external/` nor our own captures ever name a description document beyond
     * this one, so treat them as guesses that cost one 2.5 s round each when
     * they miss. Order keeps the evidenced name first; the list stays short on
     * purpose.
     */
    private val DLNA_DESC_PATHS = listOf(
        "/DmsDescPush.xml", // evidenced
        "/Desc.xml",        // convention, unverified
        "/DmsDesc.xml",     // convention, unverified
    )

    /**
     * Resolve ContentDirectory endpoints by reading the Description XML off
     * `host:port` (64321 by default).
     *
     * Discovery normally hands us the description URL already, so this is the
     * fallback for the cases where it did not: a manually typed IP, an SSDP
     * answer whose location document was unreachable, or a camera whose
     * advertised endpoint refused. Sony MediaServer devices serve the
     * description on the ContentDirectory port itself, so the controlURL is
     * recovered exactly the way the SSDP path does it — no path guessing.
     *
     * Returns null when no candidate document declares a ContentDirectory service.
     */
    suspend fun probeDlnaEndpoints(
        host: String,
        port: Int = DLNA_PORT,
        paths: List<String> = DLNA_DESC_PATHS,
    ): DlnaEndpoints? = withContext(Dispatchers.IO) {
        for (path in paths) {
            val description = fetchDescriptionSafe("http://$host:$port$path")
            if (description.isEmpty()) continue
            val control = description["dlna_control_url"] ?: continue
            return@withContext DlnaEndpoints(control, description["dlna_push_control_url"])
        }
        null
    }

    private val SEARCH_TARGETS = listOf(
        "urn:schemas-canon-com:service:ICPO-SmartPhoneEOSSystemService:1",
        "urn:schemas-canon-com:service:MobileConnectedCameraService:1",
        "urn:schemas-sony-com:service:ScalarWebAPI:1",
        "urn:schemas-sony-com:service:DigitalImaging:1",
        "ssdp:all",
    )

    suspend fun probe(): List<DiscoveredIpDevice> = withContext(Dispatchers.IO) {
        val found = LinkedHashMap<IpLinkKey, DiscoveredIpDevice>()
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
                val pushControlUrl = description["dlna_push_control_url"]
                val friendlyName = description["friendlyName"] ?: ""
                val modelName = description["modelName"]
                val manufacturer = description["manufacturer"]?.trim()?.ifBlank { null }
                    ?: BrandMatcher.matchFromNames(friendlyName, modelName, host)

                val scalarServices = description["scalar_service_types"]
                    ?.split(',')
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.toSet()
                    ?: emptySet()
                val defaultFunction = description["X_ScalarWebAPI_DefaultFunction"]?.trim()?.ifBlank { null }
                val contentSyncMode = description["X_ScalarWebAPI_ContentSync_Mode"]?.trim()?.ifBlank { null }
                val controlModel = classifyControlModel(description, scalarServices, actionListUrl != null)

                // A single Description XML may advertise several bearers — a Sony
                // camera can expose ScalarWebAPI and ContentDirectory side by side.
                // Emit one record per advertised link instead of letting one kind
                // win and silently hiding the others; both probes then merge by
                // (host, port, kind), so mDNS PTP and SSDP DLNA stay separate cards.
                val dump = listOf(formatSsdpDump(host, headers, description, SEARCH_TARGETS))
                val port = 15740 // PTP/IP default; HTTP/DLNA endpoints carry their own port in their URLs
                advertisedKinds(actionListUrl, description).forEach { kind ->
                    val key = IpLinkKey(host, port, kind)
                    val existing = found[key]
                    found[key] = DiscoveredIpDevice(
                        host = host,
                        name = friendlyName.ifBlank { existing?.name.orEmpty() },
                        manufacturer = manufacturer ?: existing?.manufacturer,
                        model = modelName ?: existing?.model,
                        port = port,
                        sources = listOf("ssdp"),
                        actionListUrl = actionListUrl ?: existing?.actionListUrl,
                        dlnaControlUrl = dlnaControlUrl ?: existing?.dlnaControlUrl,
                        pushControlUrl = pushControlUrl ?: existing?.pushControlUrl,
                        transportKind = kind,
                        controlModel = controlModelForKind(kind, controlModel, description),
                        scalarServices = scalarServices.ifEmpty { existing?.scalarServices ?: emptySet() },
                        defaultFunction = defaultFunction ?: existing?.defaultFunction,
                        contentSyncMode = contentSyncMode ?: existing?.contentSyncMode,
                        discoveryDump = existing?.discoveryDump?.plus(dump) ?: dump,
                    )
                }
            }
        } finally {
            socket.close()
        }
        found.values.toList()
    }

    /**
     * Single-return capability classification, mirroring the order used by the
     * reference implementation: explicit defaultFunction first, then Scalar
     * service set, then DLNA push, then DLNA pull, then PTP hints.
     */
    private fun classifyControlModel(
        description: Map<String, String>,
        scalarServices: Set<String>,
        hasActionListUrl: Boolean,
    ): CameraControlModel {
        val defaultFunction = description["X_ScalarWebAPI_DefaultFunction"]?.trim()
        val hasScalar = hasActionListUrl || scalarServices.isNotEmpty()
        if (hasScalar && defaultFunction == "ContentsTransfer") return CameraControlModel.CONTENTS_TRANSFER
        if (hasScalar) {
            if (scalarServices.isEmpty() || scalarServices.any { it.equals("camera", ignoreCase = true) }) {
                return CameraControlModel.SCALAR
            }
            if (scalarServices.any { it.equals("contentSync", ignoreCase = true) }) {
                return when (description["X_ScalarWebAPI_ContentSync_Mode"]?.trim()) {
                    "Pairing" -> CameraControlModel.PAIRING
                    "Sync" -> CameraControlModel.CONTENTS_SYNC
                    else -> CameraControlModel.SCALAR
                }
            }
        }
        if (description.containsKey("dlna_push_control_url")) return CameraControlModel.DLNA_PUSH
        val sonyImaging = description["modelName"]?.let { model ->
            model.startsWith("Bloggie", ignoreCase = true) ||
                model.startsWith("SonyImaging", ignoreCase = true)
        } ?: false
        if (description.containsKey("dlna_control_url") && sonyImaging) return CameraControlModel.DLNA_PULL
        if (description.containsKey("X_PTP_Versions")) {
            val mediaServer = description["X_PTP_MediaServerSupport"]?.trim()?.let {
                it.equals("1") || it.equals("true", ignoreCase = true) || it.equals("enable", ignoreCase = true)
            } ?: false
            if (mediaServer) return CameraControlModel.PTP_SELECT_FUNCTION
            return CameraControlModel.PTP_IP
        }
        return CameraControlModel.UNKNOWN
    }

    /**
     * Every independently connectable link this camera advertised. Keeping all
     * of them (instead of picking a winner) is what lets one IP show several
     * cards. A response with no recognised capability still gets one PTP record
     * so legacy/manual-style discovery does not regress into an empty list.
     */
    private fun advertisedKinds(
        actionListUrl: String?,
        description: Map<String, String>,
    ): List<TransportKind> = buildList {
        if (actionListUrl != null || description.containsKey("scalar_service_types")) {
            add(TransportKind.HTTP_SONY)
        }
        if (description.containsKey("dlna_control_url") || description.containsKey("dlna_push_control_url")) {
            add(TransportKind.DLNA)
        }
        if (description.containsKey("X_PTP_Versions") || description.containsKey("ptp_scpd_url")) {
            add(TransportKind.PTP)
        }
        if (isEmpty()) add(TransportKind.PTP)
    }.distinct()

    /** The coarse control model belonging to one emitted link, not to the host as a whole. */
    private fun controlModelForKind(
        kind: TransportKind,
        classified: CameraControlModel,
        description: Map<String, String>,
    ): CameraControlModel = when (kind) {
        TransportKind.HTTP_SONY -> when (classified) {
            CameraControlModel.CONTENTS_TRANSFER, CameraControlModel.SCALAR,
            CameraControlModel.PAIRING, CameraControlModel.CONTENTS_SYNC -> classified
            else -> CameraControlModel.SCALAR
        }
        TransportKind.DLNA -> if (description.containsKey("dlna_push_control_url")) {
            CameraControlModel.DLNA_PUSH
        } else {
            CameraControlModel.DLNA_PULL
        }
        TransportKind.PTP -> when {
            !description.containsKey("X_PTP_Versions") -> CameraControlModel.UNKNOWN
            description["X_PTP_MediaServerSupport"]?.trim()?.let {
                it == "1" || it.equals("true", ignoreCase = true) || it.equals("enable", ignoreCase = true)
            } == true -> CameraControlModel.PTP_SELECT_FUNCTION
            else -> CameraControlModel.PTP_IP
        }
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
        // Merge by key: the Push-role document carries ContentDirectory/XPushList
        // control URLs while the Remote-role sibling may carry ScalarWebAPI.
        // Returning one whole map would silently discard the other's fields.
        val merged = LinkedHashMap<String, String>()
        fun absorb(map: Map<String, String>) {
            map.forEach { (key, value) -> merged.putIfAbsent(key, value) }
        }
        absorb(fetchDescriptionSafe(location))
        for (variant in descriptionVariants(location)) {
            if (merged.containsKey("X_ScalarWebAPI_ActionList_URL") &&
                merged.containsKey("dlna_control_url") &&
                merged.containsKey("dlna_push_control_url")
            ) break
            absorb(fetchDescriptionSafe(variant))
        }
        // DigitalImaging capabilities live in a separate SCPD document referenced
        // from the device description. They are the only way to distinguish
        // PTP-only cameras from cameras that can expose a file browser.
        merged["ptp_scpd_url"]?.let { rel ->
            resolveDescriptionUrl(location, rel)?.let { url -> absorb(fetchDescriptionSafe(url)) }
        }
        return merged
    }

    /** Resolve a Description-XML relative URL against the Location document. */
    private fun resolveDescriptionUrl(location: String, relative: String): String? {
        if (relative.startsWith("http", ignoreCase = true)) return relative
        val base = runCatching { URL(location) }.getOrNull() ?: return null
        val path = if (relative.startsWith("/")) relative else {
            val dir = base.path.substringBeforeLast('/')
            "$dir/${relative.removePrefix("./")}"
        }
        return "${base.protocol}://${base.host}${if (base.port != -1) ":${base.port}" else ""}$path"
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
                "X_ScalarWebAPI_ActionList_URL", "X_ScalarWebAPI_DefaultFunction",
                "X_ScalarWebAPI_ContentSync_Mode", "X_PTP_Versions",
                "X_PTP_MediaServerSupport", "X_PTP_RemoteControlSupport",
            )
            val values = LinkedHashMap<String, String>()
            // Walk the XML once. In addition to the flat keys above, we also
            // drill into each <service> block to find a ContentDirectory
            // service (UPnP standard file browsing) so we can extract its
            // <controlURL> for the SOAP endpoint.
            var inService = false
            var serviceKey: String? = null
            var currentServiceType: String? = null
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    val name = parser.name
                    when {
                        name == "service" -> {
                            inService = true
                            serviceKey = null
                            currentServiceType = null
                        }
                        inService && name == "serviceType" -> {
                            val st = parser.nextText()?.trim().orEmpty()
                            currentServiceType = st
                            serviceKey = when {
                                st.startsWith("urn:schemas-upnp-org:service:ContentDirectory:") ->
                                    "dlna_control_url"
                                st.startsWith("urn:schemas-sony-com:service:XPushList:") ->
                                    "dlna_push_control_url"
                                else -> null
                            }
                            event = parser.eventType
                            continue
                        }
                        inService && name == "SCPDURL" &&
                            currentServiceType?.startsWith("urn:schemas-sony-com:service:DigitalImaging:") == true -> {
                            val rel = parser.nextText()?.trim().orEmpty()
                            if (rel.isNotBlank()) values.putIfAbsent("ptp_scpd_url", rel)
                            event = parser.eventType
                            continue
                        }
                        name == "X_ScalarWebAPI_ServiceType" -> {
                            val serviceName = parser.nextText()?.trim().orEmpty()
                            if (serviceName.isNotBlank()) {
                                values.merge("scalar_service_types", serviceName) { old, value ->
                                    if (old.contains(value)) old else "$old,$value"
                                }
                            }
                            event = parser.eventType
                            continue
                        }
                        inService && serviceKey != null && name == "controlURL" -> {
                            val rel = parser.nextText()?.trim().orEmpty()
                            val base = URL(location)
                            val url = if (rel.startsWith("http")) rel else
                                "${base.protocol}://${base.host}${if (base.port != -1) ":${base.port}" else ""}$rel"
                            values.putIfAbsent(serviceKey!!, url)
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
                    serviceKey = null
                    currentServiceType = null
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
