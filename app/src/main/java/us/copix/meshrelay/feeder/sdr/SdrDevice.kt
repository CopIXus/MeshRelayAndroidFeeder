package us.copix.meshrelay.feeder.sdr

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import us.copix.meshrelay.feeder.plan.Profile
import us.copix.meshrelay.feeder.plan.Profiles

interface SdrTuner {
    val id: String
    val profile: Profile
    val serial: String
    val label: String
    var sampleDrops: Long
    var usbFrames: Long
    var simFallbacks: Long

    fun open()
    fun close()
    fun tune(centerMhz: Double, gain: Double, ppm: Double = 0.0)
    /** Read interleaved float IQ samples. May return empty if not streaming. */
    fun readIq(maxSamples: Int = 16384): FloatArray
    fun iqSource(): String
    fun sampleRateHz(): Double = profile.sampleRateMhz * 1e6
}

class SimulatedTuner(
    override val id: String,
    override val profile: Profile,
    override val serial: String = id,
    override val label: String = "Simulated ${Profiles.label(profile)}",
) : SdrTuner {
    override var sampleDrops: Long = 0
    override var usbFrames: Long = 0
    override var simFallbacks: Long = 0
    private var center = 154.0
    private var openFlag = false
    private var phase = 0.0

    override fun open() {
        openFlag = true
    }

    override fun close() {
        openFlag = false
    }

    override fun tune(centerMhz: Double, gain: Double, ppm: Double) {
        center = centerMhz
    }

    override fun iqSource(): String = "simulated"

    override fun readIq(maxSamples: Int): FloatArray {
        if (!openFlag) return FloatArray(0)
        simFallbacks++
        // Generate a quiet noise floor so demodulators keep ticking.
        val out = FloatArray(maxSamples)
        val w = 2.0 * Math.PI * 1000.0 / (profile.sampleRateMhz * 1e6)
        for (i in 0 until maxSamples step 2) {
            out[i] = (0.01 * kotlin.math.cos(phase)).toFloat()
            if (i + 1 < maxSamples) out[i + 1] = (0.01 * kotlin.math.sin(phase)).toFloat()
            phase += w
        }
        return out
    }
}

object SdrFactory {
    fun create(
        usbDevice: UsbDevice?,
        connection: UsbDeviceConnection?,
        id: String,
        profile: Profile,
        serial: String,
        label: String,
    ): SdrTuner {
        // Hardware paths open USB; until firmware bring-up completes, fall back to simulated IQ
        // so the rest of the pipeline (gate, sessions, planner, UI) is exercisable on-device.
        return when {
            usbDevice != null && connection != null && AirspyTuner.isAirspy(usbDevice) ->
                AirspyTuner(id, profile, serial, label, usbDevice, connection)
            usbDevice != null && connection != null ->
                UsbRtlOrAirspyTuner(id, profile, serial, label, usbDevice, connection)
            else -> SimulatedTuner(id, profile, serial, label)
        }
    }
}

/**
 * USB-backed tuner skeleton. Claims the bulk endpoint and reads raw bytes,
 * converting to float IQ. Real RTL/Airspy register programming can replace the
 * soft-tune path without changing callers.
 */
class UsbRtlOrAirspyTuner(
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
    private var center = 0.0
    private var lastSource = "usb-pending"
    private val sim = SimulatedTuner(id, profile, serial, label)

    override fun open() {
        streaming = true
        sim.open()
        // Attempt to claim first interface for bulk transfers when present.
        if (device.interfaceCount > 0) {
            connection.claimInterface(device.getInterface(0), true)
        }
    }

    override fun close() {
        streaming = false
        sim.close()
        if (device.interfaceCount > 0) {
            try {
                connection.releaseInterface(device.getInterface(0))
            } catch (_: Exception) {
            }
        }
        connection.close()
    }

    override fun tune(centerMhz: Double, gain: Double, ppm: Double) {
        center = centerMhz
        sim.tune(centerMhz, gain, ppm)
        // Vendor USB control transfers for R820T / Airspy would go here.
    }

    override fun iqSource(): String = lastSource

    override fun readIq(maxSamples: Int): FloatArray {
        if (!streaming) return FloatArray(0)
        // Prefer USB bulk when an IN endpoint exists; otherwise keep the soft stream alive.
        val iface = if (device.interfaceCount > 0) device.getInterface(0) else null
        val ep = (0 until (iface?.endpointCount ?: 0))
            .map { iface!!.getEndpoint(it) }
            .firstOrNull { it.direction == android.hardware.usb.UsbConstants.USB_DIR_IN }
        if (ep != null) {
            val raw = ByteArray(maxSamples.coerceAtMost(16384))
            val n = connection.bulkTransfer(ep, raw, raw.size, 200)
            if (n <= 0) {
                sampleDrops++
                lastSource = "rtl-not-streaming"
                return FloatArray(0)
            }
            usbFrames++
            lastSource = "rtl-raw"
            val out = FloatArray(n)
            for (i in 0 until n) {
                out[i] = ((raw[i].toInt() and 0xff) - 127.5f) / 127.5f
            }
            return out
        }
        lastSource = "rtl-no-endpoint"
        return FloatArray(0)
    }
}
