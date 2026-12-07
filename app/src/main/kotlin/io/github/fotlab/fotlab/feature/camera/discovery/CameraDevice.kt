package io.github.fotlab.fotlab.feature.camera.discovery

import android.hardware.usb.UsbDevice
import io.github.fotlab.fotlab.feature.camera.model.CameraLink

/**
 * Upper-layer protocol spoken over the link. A USB link always uses PTP; an IP
 * link may speak PTP/IP (the default for Canon, Nikon, Sony wireless), Sony's
 * HTTP API (`urn:schemas-sony-com:service:ScalarWebAPI:1`), or DLNA MediaServer
 * ContentDirectory browsing (Sony "Share" mode, ILCE-7R).
 */
enum class TransportKind { PTP, HTTP_SONY, DLNA }

/**
 * File-transfer control model advertised by the camera.
 *
 * The values mirror the service/defaultFunction combination published in the
 * camera Description XML. Keeping it separate from [TransportKind] lets the
 * connection layer pick the right path before any protocol handshake, while
 * still falling back to other bearers when the primary path fails.
 */
enum class CameraControlModel {
    UNKNOWN,
    PTP_IP,
    PTP_SELECT_FUNCTION,
    SCALAR,
    CONTENTS_TRANSFER,
    PAIRING,
    CONTENTS_SYNC,
    DLNA_PULL,
    DLNA_PUSH,
}

/** A camera found by one of the discovery bearers. */
sealed class CameraDevice {
    abstract val id: String
    abstract val displayName: String
    abstract val link: CameraLink
    abstract val vendorId: Int?
    abstract val manufacturer: String?
    abstract val model: String?

    data class Usb(
        val device: UsbDevice,
        override val vendorId: Int,
        val productId: Int,
        override val manufacturer: String? = null,
        override val model: String? = null,
    ) : CameraDevice() {
        override val id: String = "usb:${device.deviceId}"
        override val displayName: String = model ?: manufacturer ?: device.deviceName
        override val link: CameraLink = CameraLink.USB
    }

    data class Ip(
        val host: String,
        val port: Int = 15740,
        /** Discovery bearer(s) that found this host — e.g. `listOf("ssdp")`, `listOf("mdns", "ssdp")`, `listOf("manual")`. */
        val sources: List<String> = listOf("manual"),
        override val vendorId: Int? = null,
        override val manufacturer: String? = null,
        override val model: String? = null,
        val friendlyName: String? = null,
        /** Sony HTTP API base URL (from SSDP `ActionList_URL`). Non-null implies [transportKind] is [TransportKind.HTTP_SONY]. */
        val actionListUrl: String? = null,
        /**
         * Full URL of the DLNA MediaServer ContentDirectory SOAP control endpoint,
         * parsed from the Description XML `<controlURL>` — never constructed by us.
         * The standard shape is `http://<host>:64321/upnp/control/ContentDirectory`;
         * only the port (64321) has real-device evidence, the path is whatever the
         * camera declares.
         */
        val dlnaControlUrl: String? = null,
        /** Full URL to the Sony XPushList SOAP control endpoint, when the device declares it. */
        val pushControlUrl: String? = null,
        /**
         * Upper-layer protocol of this particular link. One host may expose
         * several links (PTP/IP, Sony HTTP, DLNA); each gets its own device and
         * therefore its own discovery card. Together with [host] and [port] this
         * is the link identity — see [id].
         */
        val transportKind: TransportKind = TransportKind.PTP,
        /** Capability-derived transfer model; UNKNOWN keeps the legacy fallback order. */
        val controlModel: CameraControlModel = CameraControlModel.UNKNOWN,
        /** Scalar service names advertised in Description XML (camera/avContent/etc.). */
        val scalarServices: Set<String> = emptySet(),
        /** Sony X_ScalarWebAPI_DefaultFunction value, when advertised. */
        val defaultFunction: String? = null,
        /** Sony X_ScalarWebAPI_ContentSync_Mode value, when advertised. */
        val contentSyncMode: String? = null,
        /** Raw discovery response fragments from every bearer that answered this host, for diagnostics on connect failure. */
        val discoveryDump: List<String> = emptyList(),
    ) : CameraDevice() {
        /** Composite key of one network link: the same IP can yield several cards. */
        override val id: String = "ip:$host:$port:$transportKind"
        override val displayName: String = friendlyName ?: model ?: manufacturer ?: host
        override val link: CameraLink = CameraLink.IP
    }
}

/** Intermediate IP record produced by a probe before it is turned into a [CameraDevice.Ip]. */
data class DiscoveredIpDevice(
    val host: String,
    val name: String = "",
    val manufacturer: String? = null,
    val model: String? = null,
    val port: Int = 15740,
    /** Discovery bearer(s) that found this host — e.g. `listOf("ssdp")`, `listOf("mdns")`. */
    val sources: List<String> = emptyList(),
    /** Sony HTTP API base URL extracted from SSDP `X_ScalarWebAPI_ActionList_URL`. */
    val actionListUrl: String? = null,
    /** Full URL to the DLNA ContentDirectory SOAP control endpoint. */
    val dlnaControlUrl: String? = null,
    /** Full URL to the Sony XPushList SOAP control endpoint, when declared. */
    val pushControlUrl: String? = null,
    /** Upper-layer protocol of this link; [host]+[port]+[transportKind] is the merge key. */
    val transportKind: TransportKind = TransportKind.PTP,
    /** Capability-derived transfer model; UNKNOWN keeps the legacy fallback order. */
    val controlModel: CameraControlModel = CameraControlModel.UNKNOWN,
    /** Scalar service names advertised in Description XML (camera/avContent/etc.). */
    val scalarServices: Set<String> = emptySet(),
    /** Sony X_ScalarWebAPI_DefaultFunction value, when advertised. */
    val defaultFunction: String? = null,
    /** Sony X_ScalarWebAPI_ContentSync_Mode value, when advertised. */
    val contentSyncMode: String? = null,
    /** One free-form block per discovery source, containing every header / record the camera sent — for diagnostics on connect failure. */
    val discoveryDump: List<String> = emptyList(),
)

/** Composite identity of one IP connection link, shared by both discovery probes. */
internal data class IpLinkKey(
    val host: String,
    val port: Int,
    val kind: TransportKind,
)

internal fun DiscoveredIpDevice.linkKey(): IpLinkKey = IpLinkKey(host, port, transportKind)
