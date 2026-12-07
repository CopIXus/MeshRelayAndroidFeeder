package us.copix.meshrelay.feeder.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import us.copix.meshrelay.feeder.config.UsbDeviceInfo
import us.copix.meshrelay.feeder.plan.Profiles

class UsbInventory(context: Context) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(Context.USB_SERVICE) as UsbManager

    fun list(): List<UsbDeviceInfo> {
        return manager.deviceList.values
            .filter { isSupported(it) }
            .mapIndexed { index, d ->
                val profile = Profiles.fromUsb(d.vendorId, d.productId)
                UsbDeviceInfo(
                    id = d.deviceName.substringAfterLast('/').ifBlank { index.toString() },
                    name = deviceName(d),
                    serial = safeSerial(d),
                    vendorId = d.vendorId,
                    productId = d.productId,
                    profile = profile.name,
                )
            }
            .sortedBy { it.id }
    }

    fun devices(): List<UsbDevice> = manager.deviceList.values.filter { isSupported(it) }

    fun hasPermission(device: UsbDevice): Boolean = manager.hasPermission(device)

    fun requestPermission(device: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= 31) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getBroadcast(app, 0, Intent(ACTION_USB_PERMISSION), flags)
        manager.requestPermission(device, pi)
    }

    fun requestAll() {
        devices().filter { !hasPermission(it) }.forEach { requestPermission(it) }
    }

    fun openDevice(device: UsbDevice) = manager.openDevice(device)

    fun registerAttach(onChange: () -> Unit): BroadcastReceiver {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    UsbManager.ACTION_USB_DEVICE_ATTACHED,
                    UsbManager.ACTION_USB_DEVICE_DETACHED,
                    ACTION_USB_PERMISSION -> onChange()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_PERMISSION)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            app.registerReceiver(receiver, filter)
        }
        return receiver
    }

    fun unregister(receiver: BroadcastReceiver) {
        try {
            app.unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
    }

    private fun isSupported(d: UsbDevice): Boolean {
        val v = d.vendorId
        val p = d.productId
        return (v == 0x0bda && (p == 0x2832 || p == 0x2838)) ||
            (v == 0x1d50 && (p == 0x60a1 || p == 0x60a2))
    }

    private fun deviceName(d: UsbDevice): String = when {
        d.vendorId == 0x1d50 && d.productId == 0x60a2 -> "Airspy R2"
        d.vendorId == 0x1d50 && d.productId == 0x60a1 -> "Airspy Mini"
        d.productName?.isNotBlank() == true -> d.productName!!
        else -> "RTL-SDR"
    }

    private fun safeSerial(d: UsbDevice): String = try {
        d.serialNumber?.takeIf { it.isNotBlank() } ?: d.deviceName.substringAfterLast('/')
    } catch (_: SecurityException) {
        d.deviceName.substringAfterLast('/')
    }

    companion object {
        const val ACTION_USB_PERMISSION = "us.copix.meshrelay.feeder.USB_PERMISSION"
    }
}
