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
    /** Hands a chunk from [readIq] back once every consumer is done with it. */
    fun recycle(iq: FloatArray) {}
    fun iqSource(): String
    /** Empty when this tuner is producing real samples. Otherwise what the operator must do. */
    fun fault(): String = ""
    fun sampleRateHz(): Double = profile.sampleRateMhz * 1e6
    /** Measured IQ rate from USB bytes in the last second. */
    fun liveMsps(): Double = 0.0
    /** Configured stream rate in Msps. */
    fun rateMsps(): Double = sampleRateHz() / 1e6
    /** Queued IQ chunks waiting for the demod tick. */
    fun queueDepth(): Int = 0
    /** Percent of expected samples missing (delivered vs configured rate). */
    fun lossPercent(): Double {
        val want = rateMsps()
        val got = liveMsps()
        if (want <= 0.0 || got <= 0.0) return 0.0
        return ((1.0 - got / want) * 100.0).coerceAtLeast(0.0)
    }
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
            usbDevice != null && connection != null &&
                (RtlSdrTuner.isRtl(usbDevice) || profile.name == "rtlsdr") ->
                RtlSdrTuner(id, profile, serial, label, usbDevice, connection)
            else -> BlockedTuner(
                id, profile, serial, label,
                "No USB stick is open. Plug in an Airspy or RTL-SDR and allow USB access.",
            )
        }
    }
}

/** A receiver slot that is not producing IQ. readIq stays empty so nothing is invented. */
class BlockedTuner(
    override val id: String,
    override val profile: Profile,
    override val serial: String,
    override val label: String,
    private val reason: String,
) : SdrTuner {
    override var sampleDrops: Long = 0
    override var usbFrames: Long = 0
    override var simFallbacks: Long = 0
    override fun open() {}
    override fun close() {}
    override fun tune(centerMhz: Double, gain: Double, ppm: Double) {}
    override fun readIq(maxSamples: Int): FloatArray = FloatArray(0)
    override fun iqSource(): String = "blocked"
    override fun fault(): String = reason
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
    private var lastSource = "rtl-pending"

    override fun open() {
        streaming = true
        if (device.interfaceCount > 0) {
            connection.claimInterface(device.getInterface(0), true)
        }
        lastSource = "rtl-no-protocol"
    }

    override fun close() {
        streaming = false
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
    }

    override fun iqSource(): String = lastSource

    override fun fault(): String =
        "RTL-SDR is visible but this app does not program the R820T tuner yet, so it is not receiving. Use an Airspy Mini or R2."

    override fun readIq(maxSamples: Int): FloatArray {
        sampleDrops++
        return FloatArray(0)
    }
}
