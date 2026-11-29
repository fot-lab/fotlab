package io.github.fotlab.fotlab.feature.camera.routine

import android.content.Context
import io.github.fotlab.fotlab.feature.camera.CameraFileRepository
import io.github.fotlab.fotlab.feature.camera.action.CameraRoutine
import io.github.fotlab.fotlab.feature.camera.action.TransportPath
import io.github.fotlab.fotlab.feature.camera.discovery.CameraDevice
import io.github.fotlab.fotlab.feature.camera.discovery.CameraDiscovery
import io.github.fotlab.fotlab.feature.camera.model.CameraEvent
import io.github.fotlab.fotlab.feature.camera.profile.CameraFamily
import io.github.fotlab.fotlab.feature.camera.profile.CameraProfile
import io.github.fotlab.fotlab.feature.camera.protocol.PtpDeviceIdentity
import io.github.fotlab.fotlab.feature.camera.protocol.PtpSession
import io.github.fotlab.fotlab.feature.camera.protocol.PtpTransport
import io.github.fotlab.fotlab.feature.camera.protocol.CameraLinkException
import io.github.fotlab.fotlab.feature.camera.transport.DlnaContentDirectoryTransport
import io.github.fotlab.fotlab.feature.camera.transport.IpPtpTransport
import io.github.fotlab.fotlab.feature.camera.protocol.SonyHttpSession
import io.github.fotlab.fotlab.feature.camera.transport.SonyHttpTransport
import io.github.fotlab.fotlab.feature.camera.transport.UsbPtpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Pick the exact [TransportPath] for a PTP session from device info
 * and the resolved profile. This is the single place that decides
 * whether a connection gets the generic ISO path or a vendor block.
 *
 * The ptpStdOnly flag is *not* applied here — it is evaluated at
 * operation time inside PtpExecutor so the routine still tries the
 * vendor opcode first, then falls back to standard when the device
 * refuses (which is how we discover the real capability).
 */
fun resolvePtpPath(device: CameraDevice, profile: CameraProfile): TransportPath {
    val isUsb = device is CameraDevice.Usb
    val family = profile.family
    return when {
        family == CameraFamily.SONY && isUsb ->
            TransportPath.PTP_USB_SONY_0X92XX
        family == CameraFamily.SONY && !isUsb ->
            TransportPath.PTP_IP_STD_ISO
        family == CameraFamily.CANON && isUsb ->
            TransportPath.PTP_USB_CANON_0X91XX
        family == CameraFamily.CANON && !isUsb ->
            TransportPath.PTP_IP_CANON_0X91XX
        family == CameraFamily.NIKON && isUsb ->
            TransportPath.PTP_USB_NIKON_0X90XX
        family == CameraFamily.NIKON && !isUsb ->
            TransportPath.PTP_IP_NIKON_0X90XX
        family == CameraFamily.FUJIFILM && isUsb ->
            TransportPath.PTP_USB_FUJI_0XD2XX
        else -> if (isUsb) TransportPath.PTP_USB_STD_ISO else TransportPath.PTP_IP_STD_ISO
    }
}

fun transportForPtp(
    engine: CameraDiscovery,
    device: CameraDevice,
    profile: CameraProfile,
): PtpTransport = when (device) {
    is CameraDevice.Usb -> UsbPtpTransport(device.device, engine.usbDiscovery)
    is CameraDevice.Ip -> {
        val port = if (device.port == 15740) profile.initPort else device.port
        IpPtpTransport(device.host, port, profile)
    }
}

/**
 * Open a PTP session — USB or IP standard or Fuji extended init.
 * Returns both the [ActiveConnection] (with a running event collection
 * coroutine) and the PTP identity so callers can publish them.
 *
 * [onLinkBroken] is wired into the transport's link-broken hook. [onEvent]
 * is called for every PTP event the session emits. [lastEvent] is updated
 * with the latest event so the screen can observe it.
 */
suspend fun connectPtp(
    device: CameraDevice,
    engine: CameraDiscovery,
    profile: CameraProfile,
    context: Context,
    scope: CoroutineScope,
    ptpStdOnly: Boolean,
    onLinkBroken: (String) -> Unit,
    onEvent: (CameraEvent) -> Unit,
    lastEvent: MutableStateFlow<CameraEvent?>,
): Pair<ActiveConnection, PtpDeviceIdentity> {
    val transport = transportForPtp(engine, device, profile)
    val session = PtpSession(transport, profile.sessionId)
    transport.onLinkBroken = { onLinkBroken(transport.label) }
    val identity = session.open()
    val path = resolvePtpPath(device, profile)
    val routine = CameraRoutine.forPtp(
        session = session,
        path = path,
        profile = profile,
        ptpStdOnly = ptpStdOnly,
    )
    val eventJob = scope.launch {
        session.events().collect { event ->
            lastEvent.value = event
            onEvent(event)
        }
    }
    val connection = ActiveConnection(
        device = device,
        routine = routine,
        repository = CameraFileRepository(context, routine),
        eventJob = eventJob,
        ptpSession = session,
    )
    return connection to identity
}

/** Open a Sony Camera Remote API beta HTTP JSON-RPC session. */
suspend fun connectHttpSony(
    device: CameraDevice.Ip,
    profile: CameraProfile,
    context: Context,
    baseUrl: String,
    scope: CoroutineScope,
    onLinkBroken: (String) -> Unit,
): ActiveConnection {
    val transport = SonyHttpTransport(baseUrl)
    transport.onLinkBroken = { onLinkBroken(transport.label) }

    // Validate the link with the real JSON-RPC handshake — Sony Camera Remote
    // API beta has no explicit openSession call, but SonyHttpSession.open()
    // issues getSchemeList + getApplicationInfo which covers every layer of
    // the path: TCP refused → HTTP 404 → JSON-RPC error → success. If this
    // fails the fallback loop catches it and moves to the next candidate.
    SonyHttpSession(transport).open()

    val path = TransportPath.HTTP_IP_SONY_NEX
    val routine = CameraRoutine.forHttp(
        transport = transport,
        path = path,
        profile = profile,
    )
    val eventJob = scope.launch { /* no-op: HTTP has no PTP event stream */ }
    return ActiveConnection(
        device = device,
        routine = routine,
        repository = CameraFileRepository(context, routine),
        eventJob = eventJob,
        httpTransport = transport,
    )
}

/**
 * Open a DLNA MediaServer ContentDirectory HTTP SOAP session.
 *
 * This path handles Sony "Share" mode (DmsDescPush.xml) cameras like the
 * ILCE-7R — they expose a pure DLNA MediaServer (deviceType MediaServer:1)
 * with no ScalarWebAPI service. Browsing/download goes through ContentDirectory
 * SOAP Browse responses containing DIDL-Lite XML.
 *
 * [connectUrl] is the SOAP control endpoint URL parsed from the camera's
 * Description XML `<service><serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType><controlURL>` block.
 *
 * We validate by issuing a real Browse request (ObjectID="0", one entry) —
 * this exercises the full HTTP/HTTPSOAP/DIDL parsing stack. If this fails,
 * the fallback loop catches it and moves to the next candidate.
 */
suspend fun connectDlnaContentDirectory(
    device: CameraDevice.Ip,
    profile: CameraProfile,
    context: Context,
    controlUrl: String,
    scope: CoroutineScope,
    onLinkBroken: (String) -> Unit,
): ActiveConnection {
    val transport = DlnaContentDirectoryTransport(controlUrl)
    transport.onLinkBroken = { onLinkBroken(transport.label) }

    // Validate the link with a real Browse call — covers TCP refused →
    // HTTP 404 → SOAP error → DIDL-Lite parse failure → success.
    transport.browse(objectId = "0", browseFlag = "BrowseDirectChildren",
        startingIndex = 0, requestedCount = 1)

    val path = TransportPath.DLNA_IP_SONY_NEX
    val routine = CameraRoutine.forDlna(
        transport = transport,
        path = path,
        profile = profile,
    )
    val eventJob = scope.launch { /* no-op: DLNA has no event stream */ }
    return ActiveConnection(
        device = device,
        routine = routine,
        repository = CameraFileRepository(context, routine),
        eventJob = eventJob,
        dlnaTransport = transport,
    )
}

/**
 * Try every plausible transport path for an IP camera in order:
 *   1. PTP/IP standard (CIPA type-12, port 15740 or discovery-reported port)
 *   2. PTP/IP Fuji WiFi (CIPA type-11, ports 55740/55741, extended init)
 *   3. Sony HTTP JSON-RPC — first the URL the camera advertised over SSDP,
 *      then Sony's canonical API port (10000), then guessed paths.
 *
 * The first variant that opens successfully wins; every failed attempt is
 * appended to [errors] with the exact transport/URL that was tried.
 *
 * Returns the winning connection + identity; throws on final failure.
 */
suspend fun connectIpWithFallback(
    device: CameraDevice.Ip,
    engine: CameraDiscovery,
    profile: CameraProfile,
    context: Context,
    scope: CoroutineScope,
    ptpStdOnly: Boolean,
    onLinkBroken: (String) -> Unit,
    onEvent: (CameraEvent) -> Unit,
    lastEvent: MutableStateFlow<CameraEvent?>,
    errors: MutableList<String>,
): Pair<ActiveConnection, PtpDeviceIdentity?> {
    // Variant 1 — PTP/IP standard CIPA type-12.
    runCatching {
        connectPtp(device, engine, profile, context, scope, ptpStdOnly,
            onLinkBroken, onEvent, lastEvent)
    }.onSuccess { return it }
        .onFailure { errors.add("PTP/IP std (port ${device.port}): ${it.message}") }

    // Variant 2 — PTP/IP Fuji WiFi CIPA type-11.
    runCatching {
        val fujiProfile = profile.copy(initPort = 55740, extendedInit = true)
        val fujiDevice = device.copy(port = 55740)
        connectPtp(fujiDevice, engine, fujiProfile, context, scope, ptpStdOnly,
            onLinkBroken, onEvent, lastEvent)
    }.onSuccess { return it }
        .onFailure { errors.add("PTP/IP Fuji (port 55740): ${it.message}") }

    // Variant 3 — Sony Camera Remote API beta (ScalarWebAPI) HTTP JSON-RPC.
    // The API base URL has exactly two authoritative sources:
    //   1. The X_ScalarWebAPI_ActionList_URL the camera announced over SSDP
    //      (either in the headers or inside the UPnP Description XML) — this
    //      is the most precise value, complete with the correct port.
    //   2. Sony's canonical API port 10000 at /sony — Camera Remote API beta
    //      always listens there when Smart Remote Control is active.
    // Any other port (80, 8080, or device.port which is a PTP port) is a guess
    // with no protocol basis — skip it.
    val httpCandidates = buildList {
        device.actionListUrl?.let { add(it) }
        add("http://${device.host}:10000/sony")
    }
    for (baseUrl in httpCandidates) {
        runCatching {
            connectHttpSony(device, profile, context, baseUrl, scope, onLinkBroken)
        }.onSuccess { return it to null }
            .onFailure { errors.add("Sony HTTP ($baseUrl): ${it.message}") }
    }

    // Variant 4 — DLNA MediaServer ContentDirectory. This is the path for
    // cameras that announce themselves as pure DLNA MediaServer devices
    // (deviceType MediaServer:1, no ScalarWebAPI service) — e.g. Sony ILCE-7R
    // "Share" mode. The SOAP controlURL is parsed from the Description XML's
    // ContentDirectory service <controlURL> — a relative path that we resolve
    // against the SSDP Location host+port.
    //
    // IMPORTANT: We do NOT fall back to device.port here. device.port is the
    // PTP port (default 15740), but DLNA MediaServer runs on the SSDP
    // Description XML port (e.g. 64321). If discovery did not produce a
    // dlnaControlUrl, the device simply is not a usable DLNA MediaServer —
    // skip this variant entirely rather than guessing a wrong port.
    val dlnaUrl = device.dlnaControlUrl
    if (dlnaUrl != null) {
        runCatching {
            connectDlnaContentDirectory(device, profile, context, dlnaUrl, scope, onLinkBroken)
        }.onSuccess { return it to null }
            .onFailure { errors.add("DLNA ContentDirectory ($dlnaUrl): ${it.message}") }
    }

    throw CameraLinkException(
        "All IP transport variants failed:\n${errors.joinToString("\n")}",
    )
}
