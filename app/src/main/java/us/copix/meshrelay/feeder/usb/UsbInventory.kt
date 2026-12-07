package us.copix.meshrelay.feeder.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import us.copix.meshrelay.feeder.config.UsbDeviceInfo
import us.copix.meshrelay.feeder.plan.Profiles

class UsbInventory(context: Context) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(Context.USB_SERVICE) as UsbManager

    /** Supported SDR sticks only (used by the planner). */
    fun list(): List<UsbDeviceInfo> = listAll().filter { it.supported }

    /** Every attached USB device — unsupported ones help debug hubs / wrong PIDs. */
    fun listAll(): List<UsbDeviceInfo> {
        return manager.deviceList.values
            .mapIndexed { index, d -> toInfo(d, index) }
            .sortedWith(compareByDescending<UsbDeviceInfo> { it.supported }.thenBy { it.id })
    }

    fun devices(): List<UsbDevice> = manager.deviceList.values.filter { isSupported(it.vendorId, it.productId) }

    fun fingerprint(): String =
        manager.deviceList.values
            .map { "${it.deviceName}:${it.vendorId}:${it.productId}" }
            .sorted()
            .joinToString("|")

    fun hasPermission(device: UsbDevice): Boolean = manager.hasPermission(device)

    fun requestPermission(device: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= 31) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getBroadcast(app, device.deviceId, Intent(ACTION_USB_PERMISSION), flags)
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
                    ACTION_USB_PERMISSION -> {
                        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED ||
                            intent.action == ACTION_USB_PERMISSION
                        ) {
                            requestAll()
                        }
                        onChange()
                    }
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

    private fun toInfo(d: UsbDevice, index: Int): UsbDeviceInfo {
        val supported = isSupported(d.vendorId, d.productId)
        val profile = if (supported) Profiles.fromUsb(d.vendorId, d.productId).name else "unknown"
        return UsbDeviceInfo(
            id = d.deviceName.substringAfterLast('/').ifBlank { index.toString() },
            name = deviceName(d, supported),
            serial = safeSerial(d),
            vendorId = d.vendorId,
            productId = d.productId,
            profile = profile,
            supported = supported,
        )
    }

    companion object {
        const val ACTION_USB_PERMISSION = "us.copix.meshrelay.feeder.USB_PERMISSION"

        fun isSupported(vendorId: Int, productId: Int): Boolean {
            val key = (vendorId shl 16) or (productId and 0xffff)
            return SUPPORTED.contains(key)
        }

        // Realtek RTL2832U / RTL2838 + common tuner sticks, Airspy Mini/R2
        private val SUPPORTED = setOf(
            0x0bda2832, // RTL2832U
            0x0bda2838, // RTL2838 DVB-T
            0x0ccd00a9, // Terratec
            0x0ccd00b3,
            0x0ccd00d3,
            0x0ccd00d7,
            0x1f4db803,
            0x1f4dc803,
            0x1d5060a1, // Airspy Mini
            0x1d5060a2, // Airspy R2
            0x1d506089, // HackRF One (future / visible)
        )
    }

    private fun deviceName(d: UsbDevice, supported: Boolean): String = when {
        d.vendorId == 0x1d50 && d.productId == 0x60a2 -> "Airspy R2"
        d.vendorId == 0x1d50 && d.productId == 0x60a1 -> "Airspy Mini"
        d.vendorId == 0x1d50 && d.productId == 0x6089 -> "HackRF One"
        d.vendorId == 0x0bda && (d.productId == 0x2832 || d.productId == 0x2838) -> "RTL-SDR"
        supported && d.productName?.isNotBlank() == true -> d.productName!!
        d.productName?.isNotBlank() == true -> d.productName!!
        supported -> "RTL-SDR"
        else -> "USB %04x:%04x".format(d.vendorId, d.productId)
    }

    private fun safeSerial(d: UsbDevice): String = try {
        d.serialNumber?.takeIf { it.isNotBlank() } ?: d.deviceName.substringAfterLast('/')
    } catch (_: SecurityException) {
        d.deviceName.substringAfterLast('/')
    }
}
