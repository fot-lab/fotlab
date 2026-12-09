package io.github.fotlab.fotlab.feature.camera.routine

import android.content.Context
import io.github.fotlab.fotlab.feature.camera.CameraFileRepository
import io.github.fotlab.fotlab.feature.camera.action.CameraRoutine
import io.github.fotlab.fotlab.feature.camera.action.TransportPath
import io.github.fotlab.fotlab.feature.camera.discovery.CameraDevice
import io.github.fotlab.fotlab.feature.camera.discovery.CameraDiscovery
import io.github.fotlab.fotlab.feature.camera.discovery.SsdpProbe
import io.github.fotlab.fotlab.feature.camera.discovery.TransportKind
import io.github.fotlab.fotlab.feature.camera.model.CameraEvent
import io.github.fotlab.fotlab.feature.camera.profile.CameraFamily
import io.github.fotlab.fotlab.feature.camera.profile.CameraProfile
import io.github.fotlab.fotlab.feature.camera.model.CameraLinkException
import io.github.fotlab.fotlab.feature.camera.protocol.PtpDeviceIdentity
import io.github.fotlab.fotlab.feature.camera.protocol.PtpSession
import io.github.fotlab.fotlab.feature.camera.protocol.PtpTransport
import io.github.fotlab.fotlab.feature.camera.transport.DlnaContentDirectoryTransport
import io.github.fotlab.fotlab.feature.camera.transport.IpPtpTransport
import io.github.fotlab.fotlab.feature.camera.protocol.SonyHttpSession
import io.github.fotlab.fotlab.feature.camera.transport.SonyHttpTransport
import io.github.fotlab.fotlab.feature.camera.transport.UsbPtpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
    // The session owns the link verdict. The transport reports a dead socket to it
    // rather than straight to the caller, and the session forwards one teardown
    // signal upwards — business code never gets a say in either direction.
    transport.onLinkBroken = {
        session.declareLinkDead(
            CameraLinkException("${transport.label} reported the link broken"),
        )
    }
    session.onLinkDead = { error -> onLinkBroken(error.message ?: transport.label) }
    // A failed establishment owns the sockets it opened and must close them. A PTP/IP
    // responder keeps one connection (and one session) — leaving either behind makes the
    // next tap answer "already open", which reads to the user as "connect is broken and
    // only works after several tries".
    var eventJob: Job? = null
    try {
        val identity = session.open()
        val path = resolvePtpPath(device, profile)
        val routine = CameraRoutine.forPtp(
            session = session,
            path = path,
            profile = profile,
            ptpStdOnly = ptpStdOnly,
        )
        val reader = scope.launch {
            session.events().collect { event ->
                lastEvent.value = event
                onEvent(event)
            }
        }
        eventJob = reader
        val connection = ActiveConnection(
            device = device,
            routine = routine,
            repository = CameraFileRepository(context, routine),
            eventJob = reader,
            ptpSession = session,
        )
        return connection to identity
    } catch (error: Throwable) {
        eventJob?.cancel()
        // Sends CloseSession when the session got that far, then closes both sockets.
        runCatching { session.close() }
        throw error
    }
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
    try {
        SonyHttpSession(transport).open()
    } catch (error: Throwable) {
        // A candidate that failed must not keep its HTTP client alive for the
        // whole process lifetime.
        runCatching { transport.close() }
        throw error
    }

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
 * [controlUrl] is the SOAP control endpoint URL parsed from the camera's
 * Description XML `<service><serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType><controlURL>` block.
 * [pushControlUrl] is the optional Sony XPushList endpoint from the same document.
 *
 * Validation exercises the full HTTP/SOAP/DIDL stack with GetSortCapabilities
 * and Browse. The transport resolves the real root ObjectID lazily: it tries
 * the standard `"0"` first and only falls back to `"PushRoot"` when the
 * standard root has no content.
 */
suspend fun connectDlnaContentDirectory(
    device: CameraDevice.Ip,
    profile: CameraProfile,
    context: Context,
    controlUrl: String,
    scope: CoroutineScope,
    onLinkBroken: (String) -> Unit,
    pushControlUrl: String? = null,
): ActiveConnection {
    val transport = DlnaContentDirectoryTransport(controlUrl, pushControlUrl)
    transport.onLinkBroken = { onLinkBroken(transport.label) }

    // TCP refused → HTTP 404 → SOAP error → DIDL-Lite parse failure all throw.
    // An empty directory is still a valid connection; only transport errors fail.
    try {
        transport.resolveRootId()
    } catch (error: Throwable) {
        runCatching { transport.close() }
        throw error
    }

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
 * Connect the exact link represented by [device].
 *
 * A discovered card carries one [TransportKind]; only that link is attempted.
 * Trying PTP on a DLNA-only camera (or HTTP on a PTP-only camera) cannot work
 * when discovery already said which bearers exist — it just adds latency and
 * hides the real error. Endpoint fallbacks *within* the discovered link stay:
 * Sony's canonical `:10000/sony` URL for HTTP and the MediaServer description
 * on `:64321` for DLNA.
 *
 * A manually typed address has no discovery result to constrain the choice, so
 * it alone keeps the legacy probe-all order (see [connectIpProbeAll]).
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
    if (device.sources.size == 1 && device.sources.first() == "manual") {
        return connectIpProbeAll(device, engine, profile, context, scope, ptpStdOnly,
            onLinkBroken, onEvent, lastEvent, errors)
    }

    return when (device.transportKind) {
        TransportKind.PTP -> {
            // 55740/55741 is Fuji's type-11 WiFi init. Only use the extended
            // handshake when discovery actually reported such a port.
            val ptpProfile = if (device.port == 55740 || device.port == 55741) {
                profile.copy(extendedInit = true)
            } else {
                profile
            }
            runCatching {
                connectPtp(device, engine, ptpProfile, context, scope, ptpStdOnly,
                    onLinkBroken, onEvent, lastEvent)
            }.getOrElse { error ->
                errors.add("PTP/IP (port ${device.port}): ${error.message}")
                throw CameraLinkException("PTP/IP (port ${device.port}) failed: ${error.message}")
            }
        }

        TransportKind.HTTP_SONY -> {
            val candidates = buildList {
                device.actionListUrl?.let { add(it) }
                add("http://${device.host}:10000/sony")
            }.distinct()
            for (baseUrl in candidates) {
                runCatching {
                    connectHttpSony(device, profile, context, baseUrl, scope, onLinkBroken)
                }.onSuccess { return it to null }.onFailure {
                    errors.add("Sony HTTP ($baseUrl): ${it.message}")
                }
            }
            throw CameraLinkException("Sony HTTP failed:\n${errors.joinToString("\n")}")
        }

        TransportKind.DLNA -> {
            device.dlnaControlUrl?.let { dlnaUrl ->
                runCatching {
                    connectDlnaContentDirectory(
                        device, profile, context, dlnaUrl, scope, onLinkBroken,
                        pushControlUrl = device.pushControlUrl,
                    )
                }.onSuccess { return it to null }.onFailure {
                    errors.add("DLNA ContentDirectory ($dlnaUrl): ${it.message}")
                }
            }
            // The camera advertised no control URL, or that endpoint refused.
            // Sony MediaServer serves its Description XML on the port itself,
            // so read the controlURL off :64321 rather than guessing the path.
            val probed = runCatching { SsdpProbe.probeDlnaEndpoints(device.host) }.getOrNull()
            if (probed != null) {
                runCatching {
                    connectDlnaContentDirectory(
                        device, profile, context, probed.controlUrl, scope, onLinkBroken,
                        pushControlUrl = probed.pushControlUrl ?: device.pushControlUrl,
                    )
                }.onSuccess { return it to null }.onFailure {
                    errors.add("DLNA ContentDirectory (${probed.controlUrl}): ${it.message}")
                }
            } else if (device.dlnaControlUrl == null) {
                errors.add(
                    "DLNA ContentDirectory (port ${SsdpProbe.DLNA_PORT}): " +
                        "no ContentDirectory service in the Description XML",
                )
            }
            throw CameraLinkException("DLNA ContentDirectory failed:\n${errors.joinToString("\n")}")
        }
    }
}

/** Legacy probe-everything order, used only when the user typed a bare address. */
private suspend fun connectIpProbeAll(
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
    for (variant in listOf("ptp", "fuji", "http", "dlna")) {
        when (variant) {
            "ptp" -> runCatching {
                connectPtp(device, engine, profile, context, scope, ptpStdOnly,
                    onLinkBroken, onEvent, lastEvent)
            }.onSuccess { return it }.onFailure {
                errors.add("PTP/IP std (port ${device.port}): ${it.message}")
            }

            "fuji" -> runCatching {
                val fujiProfile = profile.copy(initPort = 55740, extendedInit = true)
                val fujiDevice = device.copy(port = 55740)
                connectPtp(fujiDevice, engine, fujiProfile, context, scope, ptpStdOnly,
                    onLinkBroken, onEvent, lastEvent)
            }.onSuccess { return it }.onFailure {
                errors.add("PTP/IP Fuji (port 55740): ${it.message}")
            }

            "http" -> {
                val candidates = buildList {
                    device.actionListUrl?.let { add(it) }
                    add("http://${device.host}:10000/sony")
                }
                for (baseUrl in candidates) {
                    runCatching {
                        connectHttpSony(device, profile, context, baseUrl, scope, onLinkBroken)
                    }.onSuccess { return it to null }.onFailure {
                        errors.add("Sony HTTP ($baseUrl): ${it.message}")
                    }
                }
            }

            "dlna" -> {
                device.dlnaControlUrl?.let { dlnaUrl ->
                    runCatching {
                        connectDlnaContentDirectory(
                            device, profile, context, dlnaUrl, scope, onLinkBroken,
                            pushControlUrl = device.pushControlUrl,
                        )
                    }.onSuccess { return it to null }.onFailure {
                        errors.add("DLNA ContentDirectory ($dlnaUrl): ${it.message}")
                    }
                }

                val probed = runCatching { SsdpProbe.probeDlnaEndpoints(device.host) }.getOrNull()
                if (probed != null) {
                    runCatching {
                        connectDlnaContentDirectory(
                            device, profile, context, probed.controlUrl, scope, onLinkBroken,
                            pushControlUrl = probed.pushControlUrl ?: device.pushControlUrl,
                        )
                    }.onSuccess { return it to null }.onFailure {
                        errors.add("DLNA ContentDirectory (${probed.controlUrl}): ${it.message}")
                    }
                } else if (device.dlnaControlUrl == null) {
                    errors.add(
                        "DLNA ContentDirectory (port ${SsdpProbe.DLNA_PORT}): " +
                            "no ContentDirectory service in the Description XML",
                    )
                }
            }
        }
    }

    throw CameraLinkException(
        "All IP transport variants failed:\n${errors.joinToString("\n")}",
    )
}
