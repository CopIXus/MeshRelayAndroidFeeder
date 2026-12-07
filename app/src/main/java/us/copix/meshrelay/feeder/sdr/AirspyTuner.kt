package us.copix.meshrelay.feeder.sdr

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.util.Log
import us.copix.meshrelay.feeder.plan.Profile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Airspy One / Mini / R2 over the vendor USB protocol used by libairspy.
 * Unpacked 12-bit offset-binary IQ (uint16 I, uint16 Q), converted to float.
 * Does not invent samples when the radio is silent or the transfer times out.
 */
class AirspyTuner(
    override val id: String,
    override val profile: Profile,
    override val serial: String,
    override val label: String,
    private val device: UsbDevice,
    private val connection: UsbDeviceConnection,
) : SdrTuner {
    override var sampleDrops: Long = 0
    override var usbFrames: Long = 0
    override var simFallbacks: Long = 0

    private var streaming = false
    private var configured = false
    private var endpoint: UsbEndpoint? = null
    private var rateHz: Int = (profile.sampleRateMhz * 1_000_000).toInt()
    private var status = "airspy-pending"
    private val raw = ByteArray(16 * 1024)

    override fun sampleRateHz(): Double = rateHz.toDouble()

    override fun iqSource(): String = status

    override fun fault(): String =
        if (status.contains("Msps") && !status.contains("failed")) "" else status

    override fun open() {
        val iface = (0 until device.interfaceCount)
            .map { device.getInterface(it) }
            .firstOrNull { inf ->
                (0 until inf.endpointCount).any { inf.getEndpoint(it).address == ENDPOINT_IN }
            } ?: if (device.interfaceCount > 0) device.getInterface(0) else null
        if (iface == null) {
            status = "airspy-no-interface"
            return
        }
        if (!connection.claimInterface(iface, true)) {
            status = "airspy-claim-failed"
            return
        }
        endpoint = (0 until iface.endpointCount)
            .map { iface.getEndpoint(it) }
            .firstOrNull { it.address == ENDPOINT_IN && it.direction == UsbConstants.USB_DIR_IN }
            ?: (0 until iface.endpointCount)
                .map { iface.getEndpoint(it) }
                .firstOrNull { it.direction == UsbConstants.USB_DIR_IN }
        if (endpoint == null) {
            status = "airspy-no-endpoint"
            return
        }
        try {
            configure()
        } catch (e: Exception) {
            Log.e(TAG, "airspy configure failed", e)
            status = "airspy-config-failed"
            configured = false
        }
    }

    override fun close() {
        if (streaming) {
            vendorOut(CMD_RECEIVER_MODE, RECEIVER_OFF, 0, null)
            streaming = false
        }
        try {
            if (device.interfaceCount > 0) connection.releaseInterface(device.getInterface(0))
        } catch (_: Exception) {
        }
        connection.close()
        status = "airspy-closed"
    }

    override fun tune(centerMhz: Double, gain: Double, ppm: Double) {
        if (!configured) return
        val hz = (centerMhz * 1_000_000.0).toLong().toInt()
        val freq = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(hz).array()
        val n = vendorOut(CMD_SET_FREQ, 0, 0, freq)
        if (n < 4) {
            status = "airspy-tune-failed @$centerMhz"
            Log.w(TAG, "set freq $hz -> $n")
            return
        }
        if (!streaming) {
            vendorOut(CMD_RECEIVER_MODE, RECEIVER_OFF, 0, null)
            val started = vendorOut(CMD_RECEIVER_MODE, RECEIVER_RX, 0, null)
            streaming = started == 0
            status = if (streaming) {
                "airspy ${"%.3f".format(rateHz / 1e6)} Msps"
            } else {
                "airspy-rx-start-failed ($started)"
            }
            Log.i(TAG, "rx mode $status center=$centerMhz")
        }
    }

    override fun readIq(maxSamples: Int): FloatArray {
        val ep = endpoint
        if (!streaming || ep == null) return FloatArray(0)
        // Each complex sample is 4 bytes (uint16 I + uint16 Q). Android bulk cap is 16 KiB.
        val wantBytes = (maxSamples.coerceAtLeast(4) * 2).coerceAtMost(raw.size)
        val aligned = wantBytes - (wantBytes % 4)
        val n = connection.bulkTransfer(ep, raw, aligned, 20)
        if (n < 4) {
            sampleDrops++
            return FloatArray(0)
        }
        usbFrames++
        val samples = n / 2
        val out = FloatArray(samples)
        var b = 0
        var o = 0
        while (b + 1 < n) {
            val u = (raw[b].toInt() and 0xff) or ((raw[b + 1].toInt() and 0xff) shl 8)
            out[o++] = (u - 2048) / 2048f
            b += 2
        }
        return if (o == out.size) out else out.copyOf(o)
    }

    private fun configure() {
        val countBuf = ByteArray(4)
        val countN = vendorIn(CMD_GET_SAMPLERATES, 0, 0, countBuf)
        val rates = mutableListOf<Int>()
        if (countN >= 4) {
            val count = ByteBuffer.wrap(countBuf).order(ByteOrder.LITTLE_ENDIAN).int.coerceIn(0, 8)
            if (count > 0) {
                val buf = ByteArray(count * 4)
                val got = vendorIn(CMD_GET_SAMPLERATES, 0, count, buf)
                if (got >= 4) {
                    val bb = ByteBuffer.wrap(buf, 0, got).order(ByteOrder.LITTLE_ENDIAN)
                    while (bb.remaining() >= 4) rates += bb.int
                }
            }
        }
        if (rates.isEmpty()) {
            // Airspy Mini fallback if firmware list read fails.
            rates += 6_000_000
            rates += 3_000_000
        }
        // Widest rate that is a real IQ rate. Closest-to-6 picked 2.5 MHz over 10 MHz
        // and left sheriff/rescue outside the tuner.
        val usable = rates.filter { it in 1_000_000..20_000_000 }
        val chosen = (if (usable.isNotEmpty()) usable else rates).maxOrNull() ?: rates.first()
        val index = rates.indexOf(chosen).coerceAtLeast(0)
        rateHz = rates[index]
        val pack = vendorIn(CMD_SET_PACKING, 0, 0, ByteArray(1))
        val rateRc = vendorIn(CMD_SET_SAMPLERATE, 0, index, ByteArray(1))
        // Mid linearity-ish gains (0–14 / 0–15).
        vendorIn(CMD_SET_LNA_GAIN, 0, 10, ByteArray(1))
        vendorIn(CMD_SET_MIXER_GAIN, 0, 10, ByteArray(1))
        vendorIn(CMD_SET_VGA_GAIN, 0, 10, ByteArray(1))
        configured = rateRc >= 1
        status = if (configured) {
            "airspy configured ${"%.3f".format(rateHz / 1e6)} Msps pack=$pack"
        } else {
            "airspy-samplerate-failed rates=${rates.joinToString()} rc=$rateRc"
        }
        Log.i(TAG, status)
    }

    private fun vendorIn(request: Int, value: Int, index: Int, buffer: ByteArray): Int =
        connection.controlTransfer(REQ_IN, request, value, index, buffer, buffer.size, TIMEOUT)

    private fun vendorOut(request: Int, value: Int, index: Int, data: ByteArray?): Int =
        connection.controlTransfer(REQ_OUT, request, value, index, data, data?.size ?: 0, TIMEOUT)

    companion object {
        private const val TAG = "AirspyTuner"
        private const val ENDPOINT_IN = 0x81
        private const val REQ_OUT = 0x40
        private const val REQ_IN = 0xC0
        private const val TIMEOUT = 500
        private const val CMD_RECEIVER_MODE = 1
        private const val CMD_SET_SAMPLERATE = 12
        private const val CMD_SET_FREQ = 13
        private const val CMD_SET_LNA_GAIN = 14
        private const val CMD_SET_MIXER_GAIN = 15
        private const val CMD_SET_VGA_GAIN = 16
        private const val CMD_GET_SAMPLERATES = 25
        private const val CMD_SET_PACKING = 26
        private const val RECEIVER_OFF = 0
        private const val RECEIVER_RX = 1

        fun isAirspy(device: UsbDevice): Boolean =
            device.vendorId == 0x1d50 && device.productId in setOf(0x60a1, 0x60a2)
    }
}
