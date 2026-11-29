package io.github.fotlab.fotlab.feature.camera.routine

import android.content.Context
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import io.github.fotlab.fotlab.feature.camera.discovery.CameraDiscovery
import io.github.fotlab.fotlab.feature.camera.discovery.CameraDevice
import io.github.fotlab.fotlab.feature.camera.discovery.UsbCameraDiscovery
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Suspend until the user grants (or denies) USB permission for this device. */
suspend fun ensureUsbPermission(
    context: Context,
    device: CameraDevice.Usb,
    engine: CameraDiscovery,
) {
    if (engine.usbDiscovery.hasPermission(device.device)) return
    val granted = suspendCancellableCoroutine<Boolean> { continuation ->
        var receiver: android.content.BroadcastReceiver? = null
        receiver = engine.usbDiscovery.permissionReceiver { grantedDevice, result ->
            if (grantedDevice == null || grantedDevice.deviceId == device.device.deviceId) {
                receiver?.let { runCatching { context.unregisterReceiver(it) } }
                if (continuation.isActive) continuation.resume(result)
            }
        }
        val activeReceiver = receiver ?: return@suspendCancellableCoroutine
        context.registerReceiver(
            activeReceiver,
            IntentFilter(UsbCameraDiscovery.ACTION_USB_PERMISSION),
        )
        continuation.invokeOnCancellation { runCatching { context.unregisterReceiver(activeReceiver) } }
        engine.usbDiscovery.requestPermission(device.device)
    }
    if (!granted) throw SecurityException("USB permission denied for ${device.displayName}")
}

/**
 * Register the USB hot-plug receiver once. Attaching refreshes the device
 * list; detaching the currently connected USB camera tears down the session.
 *
 * Returns the receiver so the caller can store it for unregistration.
 */
fun watchUsbHotPlug(
    context: Context,
    engine: CameraDiscovery,
    onAttached: () -> Unit,
    onDetached: (UsbDevice) -> Unit,
): android.content.BroadcastReceiver {
    val receiver = engine.usbDiscovery.hotPlugReceiver(
        onAttached = { onAttached() },
        onDetached = { device -> onDetached(device) },
    )
    val filter = IntentFilter().apply {
        UsbCameraDiscovery.HOT_PLUG_ACTIONS.forEach { addAction(it) }
    }
    context.registerReceiver(receiver, filter)
    return receiver
}
