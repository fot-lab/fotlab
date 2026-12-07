package io.github.fotlab.fotlab.feature.camera.discovery

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Runs the two network probes together and merges their results by link. */
class IpCameraDiscovery(private val context: Context) {

    /**
     * Runs the SSDP and mDNS probes concurrently and merges their results.
     *
     * [mdnsTimeoutMs] is the window the mDNS query is given to collect answers; the
     * SSDP probe keeps its own, shorter, socket timeouts. A shorter mDNS window makes
     * the whole discovery return sooner, which is what the user trades away when they
     * lower the setting: fewer chances for a slow camera to answer.
     */
    suspend fun discover(mdnsTimeoutMs: Long = MdnsProbe.DEFAULT_TIMEOUT_MS): List<DiscoveredIpDevice> {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = runCatching {
            wifi?.createMulticastLock("camera-discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
        return try {
            coroutineScope {
                val ssdp = async { runCatching { SsdpProbe.probe() }.getOrDefault(emptyList()) }
                val mdns = async { runCatching { MdnsProbe.probe(mdnsTimeoutMs) }.getOrDefault(emptyList()) }
                merge(ssdp.await() + mdns.await())
            }
        } finally {
            lock?.let { runCatching { if (it.isHeld) it.release() } }
        }
    }

    fun manual(host: String, port: Int = 15740): DiscoveredIpDevice =
        DiscoveredIpDevice(
            host = host.trim(),
            port = port,
            sources = listOf("manual"),
            discoveryDump = listOf(
                buildString {
                    appendLine("=== Manual entry ===")
                    appendLine("Host: $host")
                    appendLine("Port: $port")
                },
            ),
        )

    /**
     * Merge answers for the *same link* only. Host alone is not an identity:
     * SSDP may advertise DLNA on an IP while mDNS advertises PTP/IP on it.
     * Those are two cards, because connecting to one says nothing about the
     * other. Answers for one link from both probes are folded into a single
     * record so the UI does not show duplicates.
     *
     * [host]+[port]+[transportKind] is the composite key, matching
     * [CameraDevice.Ip.id] — no post-hoc kind arbitration here.
     */
    private fun merge(devices: List<DiscoveredIpDevice>): List<DiscoveredIpDevice> {
        val byLink = LinkedHashMap<IpLinkKey, DiscoveredIpDevice>()
        devices.forEach { device ->
            val key = device.linkKey()
            val existing = byLink[key]
            if (existing == null) {
                byLink[key] = device
            } else {
                byLink[key] = existing.copy(
                    name = existing.name.ifBlank { device.name },
                    manufacturer = existing.manufacturer ?: device.manufacturer,
                    model = existing.model ?: device.model,
                    sources = (existing.sources + device.sources).distinct(),
                    actionListUrl = existing.actionListUrl ?: device.actionListUrl,
                    dlnaControlUrl = existing.dlnaControlUrl ?: device.dlnaControlUrl,
                    pushControlUrl = existing.pushControlUrl ?: device.pushControlUrl,
                    controlModel = mergeControlModel(existing.controlModel, device.controlModel),
                    scalarServices = existing.scalarServices + device.scalarServices,
                    defaultFunction = existing.defaultFunction ?: device.defaultFunction,
                    contentSyncMode = existing.contentSyncMode ?: device.contentSyncMode,
                    discoveryDump = existing.discoveryDump + device.discoveryDump,
                )
            }
        }
        return byLink.values.toList()
    }

    /** A known model always beats UNKNOWN; conflicting known models keep the first. */
    private fun mergeControlModel(
        existing: CameraControlModel,
        incoming: CameraControlModel,
    ): CameraControlModel = if (existing == CameraControlModel.UNKNOWN) incoming else existing
}
