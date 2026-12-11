package us.copix.meshrelay.feeder.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import us.copix.meshrelay.feeder.FeederLog
import us.copix.meshrelay.feeder.config.UsbDeviceInfo
import us.copix.meshrelay.feeder.plan.Profiles

class UsbInventory(context: Context) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(Context.USB_SERVICE) as UsbManager
    private val serialCache = app.getSharedPreferences(PREFS_SERIAL, Context.MODE_PRIVATE)
    private var lastRequestAt = 0L

    /** Supported SDR sticks only (used by the planner). */
    fun list(): List<UsbDeviceInfo> {
        return safeDeviceList()
            .filter { isSupported(it.vendorId, it.productId) }
            .mapIndexed { index, d -> toInfo(d, index, supported = true) }
            .sortedBy { it.id }
    }

    /** Every attached USB device — unsupported ones help debug hubs / wrong PIDs. */
    fun listAll(): List<UsbDeviceInfo> {
        return safeDeviceList()
            .mapIndexed { index, d ->
                toInfo(d, index, supported = isSupported(d.vendorId, d.productId))
            }
            .sortedWith(compareByDescending<UsbDeviceInfo> { it.supported }.thenBy { it.id })
    }

    fun devices(): List<UsbDevice> =
        safeDeviceList().filter { isSupported(it.vendorId, it.productId) }

    fun fingerprint(): String =
        safeDeviceList()
            .map { "${it.deviceName}:${it.vendorId}:${it.productId}" }
            .sorted()
            .joinToString("|")

    fun hasPermission(device: UsbDevice): Boolean = try {
        manager.hasPermission(device)
    } catch (_: Exception) {
        false
    }

    fun requestPermission(device: UsbDevice) {
        try {
            val flags = if (Build.VERSION.SDK_INT >= 31) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(app.packageName)
            val pi = PendingIntent.getBroadcast(app, device.deviceId, intent, flags)
            manager.requestPermission(device, pi)
        } catch (e: Exception) {
            Log.w(TAG, "requestPermission failed", e)
        }
    }

    fun requestAll() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRequestAt < 2_000L) return
        lastRequestAt = now
        try {
            devices().filter { !hasPermission(it) }.forEach { requestPermission(it) }
        } catch (e: Exception) {
            Log.w(TAG, "requestAll failed", e)
            FeederLog.record("error", "usb", "requestPermission failed: ${e.message}", FeederLog.hintFor(e))
        }
    }

    fun openDevice(device: UsbDevice) = try {
        manager.openDevice(device)
    } catch (e: Exception) {
        Log.w(TAG, "openDevice failed", e)
        null
    }

    fun registerAttach(onChange: () -> Unit): BroadcastReceiver {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                try {
                    when (intent?.action) {
                        UsbManager.ACTION_USB_DEVICE_ATTACHED -> requestAll()
                        ACTION_USB_PERMISSION -> onPermissionResult(intent)
                    }
                    onChange()
                } catch (e: Exception) {
                    Log.w(TAG, "usb receiver failed", e)
                    FeederLog.record("error", "usb", e.toString(), FeederLog.hintFor(e))
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_PERMISSION)
        }
        try {
            // USB attach/detach are system broadcasts — must be exported on API 33+.
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(receiver, filter)
            }
        } catch (e: Exception) {
            Log.e(TAG, "registerReceiver failed", e)
        }
        return receiver
    }

    private fun onPermissionResult(intent: Intent) {
        val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
        val device = usbDevice(intent)
        val name = device?.let { deviceName(it, isSupported(it.vendorId, it.productId)) } ?: "USB device"
        if (granted) {
            FeederLog.record(
                "info",
                name,
                "USB permission granted",
                "If the stick stays blocked, unplug it and plug it back in. Do not tap Allow twice.",
            )
        } else {
            FeederLog.record(
                "error",
                name,
                "USB permission denied",
                "Unplug the stick and plug it back in, then tap Allow once. On Atlas, confirm this stick's vendor and product are on the default-access list and USB host is Allowed.",
            )
        }
    }

    private fun usbDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    fun unregister(receiver: BroadcastReceiver) {
        try {
            app.unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
    }

    private fun safeDeviceList(): List<UsbDevice> = try {
        manager.deviceList?.values?.toList().orEmpty()
    } catch (e: Exception) {
        Log.w(TAG, "deviceList failed", e)
        emptyList()
    }

    private fun toInfo(d: UsbDevice, index: Int, supported: Boolean): UsbDeviceInfo {
        val profile = if (supported) Profiles.fromUsb(d.vendorId, d.productId).name else "unknown"
        return UsbDeviceInfo(
            id = d.deviceName.substringAfterLast('/').ifBlank { index.toString() },
            name = deviceName(d, supported),
            serial = safeSerial(d),
            vendorId = d.vendorId,
            productId = d.productId,
            vendorHex = "%04x".format(d.vendorId),
            productHex = "%04x".format(d.productId),
            profile = profile,
            supported = supported,
            hasPermission = hasPermission(d),
        )
    }

    private fun deviceName(d: UsbDevice, supported: Boolean): String {
        when {
            d.vendorId == 0x1d50 && d.productId == 0x60a2 -> return "Airspy R2"
            d.vendorId == 0x1d50 && d.productId == 0x60a1 -> return "Airspy Mini"
            d.vendorId == 0x1d50 && d.productId == 0x6089 -> return "HackRF One"
            d.vendorId == 0x0bda && (d.productId == 0x2832 || d.productId == 0x2838) -> return "RTL-SDR"
        }
        // productName can throw SecurityException without USB permission on Samsung.
        val product = safeProductName(d)
        return when {
            !product.isNullOrBlank() -> product
            supported -> "RTL-SDR"
            else -> "USB %04x:%04x".format(d.vendorId, d.productId)
        }
    }

    private fun safeProductName(d: UsbDevice): String? = try {
        d.productName
    } catch (_: SecurityException) {
        null
    } catch (_: Exception) {
        null
    }

    private fun cacheKey(d: UsbDevice): String =
        "%04x:%04x:%s".format(d.vendorId, d.productId, d.deviceName)

    private fun rememberSerial(d: UsbDevice, serial: String) {
        if (serial.isBlank()) return
        // Don't persist path-only placeholders — they collide across hubs.
        if (serial == d.deviceName.substringAfterLast('/')) return
        try {
            serialCache.edit().putString(cacheKey(d), serial).apply()
        } catch (_: Exception) {
        }
    }

    private fun cachedSerial(d: UsbDevice): String? = try {
        serialCache.getString(cacheKey(d), null)?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    private fun safeSerial(d: UsbDevice): String {
        val pathId = d.deviceName.substringAfterLast('/')
        return try {
            val live = d.serialNumber?.takeIf { it.isNotBlank() }
            if (live != null) {
                rememberSerial(d, live)
                live
            } else {
                cachedSerial(d) ?: pathId
            }
        } catch (_: SecurityException) {
            // After an APK update Android often revokes USB grants; keep last EEPROM
            // serial so role=dmr / locked centers still match until Allow is tapped.
            cachedSerial(d) ?: pathId
        } catch (_: Exception) {
            cachedSerial(d) ?: pathId
        }
    }

    companion object {
        private const val TAG = "UsbInventory"
        private const val PREFS_SERIAL = "usb_serial_cache"
        const val ACTION_USB_PERMISSION = "us.copix.meshrelay.feeder.USB_PERMISSION"

        fun isSupported(vendorId: Int, productId: Int): Boolean {
            val key = (vendorId shl 16) or (productId and 0xffff)
            return SUPPORTED.contains(key)
        }

        private val SUPPORTED = setOf(
            0x0bda2832,
            0x0bda2838,
            0x0ccd00a9,
            0x0ccd00b3,
            0x0ccd00d3,
            0x0ccd00d7,
            0x1f4db803,
            0x1f4dc803,
            0x1d5060a1,
            0x1d5060a2,
            0x1d506089,
        )
    }
}
