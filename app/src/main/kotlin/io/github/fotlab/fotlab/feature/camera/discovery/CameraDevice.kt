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
        /** Full URL to the DLNA MediaServer ContentDirectory SOAP control endpoint — e.g. `http://10.0.0.1:64321/upnp/control/ContentDirectory`. */
        val dlnaControlUrl: String? = null,
        /** Upper-layer protocol; defaults to PTP/IP, may be HTTP_SONY or DLNA. */
        val transportKind: TransportKind = TransportKind.PTP,
        /** Raw discovery response fragments from every bearer that answered this host, for diagnostics on connect failure. */
        val discoveryDump: List<String> = emptyList(),
    ) : CameraDevice() {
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
    /** Upper-layer protocol negotiated at discovery time. */
    val transportKind: TransportKind = TransportKind.PTP,
    /** One free-form block per discovery source, containing every header / record the camera sent — for diagnostics on connect failure. */
    val discoveryDump: List<String> = emptyList(),
)
