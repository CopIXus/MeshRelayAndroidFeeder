package us.copix.meshrelay.feeder.sdr

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbRequest
import android.os.Process
import android.util.Log
import us.copix.meshrelay.feeder.plan.Profile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeoutException

/**
 * Airspy One / Mini / R2 over the vendor USB protocol used by libairspy.
 * The radio streams unpacked 12-bit REAL samples at twice the IQ rate; a reader thread
 * keeps [TRANSFER_COUNT] bulk transfers queued so the stream is gap-free, and
 * [AirspyIqConverter] turns each transfer into contiguous float IQ.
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
    @Volatile override var sampleDrops: Long = 0
    @Volatile override var usbFrames: Long = 0
    override var simFallbacks: Long = 0

    private var streaming = false
    private var configured = false
    private var endpoint: UsbEndpoint? = null
    private var rateHz: Int = (profile.sampleRateMhz * 1_000_000).toInt()
    private var rateList: String = ""
    private var appliedGain = Double.NaN
    @Volatile private var status = "airspy-pending"
    @Volatile private var liveMsps = 0.0
    private var reader: Reader? = null
    private val activeRequests = java.util.concurrent.CopyOnWriteArrayList<UsbRequest>()
    private val free = ArrayBlockingQueue<FloatArray>(POOL_CHUNKS)
    private val ready = ArrayBlockingQueue<FloatArray>(POOL_CHUNKS + 8)

    init {
        repeat(POOL_CHUNKS) { free.offer(FloatArray(CHUNK_FLOATS)) }
    }

    override fun sampleRateHz(): Double = rateHz.toDouble()

    override fun liveMsps(): Double = liveMsps

    override fun rateMsps(): Double = rateHz / 1e6

    override fun queueDepth(): Int = ready.size

    override fun iqSource(): String {
        val live = liveMsps
        return if (streaming && live > 0.0) "$status · ${"%.2f".format(live)} live" else status
    }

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
        val stopped = stopReader()
        if (!stopped) {
            us.copix.meshrelay.feeder.FeederLog.record(
                "error",
                "airspy-$id",
                "USB reader did not stop before close",
                "Leave this stick plugged in and restart the app. Unplugging it while the prompt is open crashes the USB host.",
            )
            return
        }
        if (streaming) {
            vendorOut(CMD_RECEIVER_MODE, RECEIVER_OFF, 0, null)
            streaming = false
        }
        try {
            if (device.interfaceCount > 0) connection.releaseInterface(device.getInterface(0))
        } catch (_: Exception) {
        }
        try {
            connection.close()
        } catch (_: Exception) {
        }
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
        if (gain != appliedGain) {
            applyGain(gain)
            appliedGain = gain
        }
        if (!streaming) {
            vendorOut(CMD_RECEIVER_MODE, RECEIVER_OFF, 0, null)
            val ep = endpoint
            if (ep == null) {
                status = "airspy-no-endpoint"
                return
            }
            // Queue transfers before RX so the radio's FIFO never overflows at start.
            startReader(ep)
            val started = vendorOut(CMD_RECEIVER_MODE, RECEIVER_RX, 0, null)
            streaming = started == 0
            status = if (streaming) {
                "airspy ${"%.3f".format(rateHz / 1e6)} Msps" +
                    if (rateList.isBlank()) "" else " list $rateList"
            } else {
                stopReader()
                "airspy-rx-start-failed ($started)"
            }
            Log.i(TAG, "rx mode $status center=$centerMhz")
        }
    }

    /** Next contiguous IQ chunk (interleaved I,Q) or empty when none is waiting. */
    override fun readIq(maxSamples: Int): FloatArray {
        if (!streaming) return FloatArray(0)
        return ready.poll() ?: FloatArray(0)
    }

    override fun recycle(iq: FloatArray) {
        if (iq.size == CHUNK_FLOATS) free.offer(iq)
    }

    private fun startReader(ep: UsbEndpoint) {
        stopReader()
        while (true) {
            val stale = ready.poll() ?: break
            recycle(stale)
        }
        reader = Reader(ep).also { it.start() }
    }

    private fun stopReader(): Boolean {
        val r = reader ?: return true
        reader = null
        r.running = false
        activeRequests.forEach { req ->
            try {
                req.cancel()
            } catch (_: Exception) {
            }
        }
        try {
            r.join(2000)
        } catch (_: InterruptedException) {
        }
        return !r.isAlive
    }

    private inner class Reader(private val ep: UsbEndpoint) : Thread("airspy-$id") {
        @Volatile var running = true
        private val converter = AirspyIqConverter()

        override fun run() {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {
            }
            val requests = ArrayList<UsbRequest>(TRANSFER_COUNT)
            try {
                repeat(TRANSFER_COUNT) {
                    val req = UsbRequest()
                    if (!req.initialize(connection, ep)) {
                        req.close()
                        return@repeat
                    }
                    val buf = ByteBuffer.allocateDirect(TRANSFER_BYTES)
                    req.clientData = buf
                    if (req.queue(buf)) {
                        requests += req
                        activeRequests += req
                    } else req.close()
                }
                if (requests.isEmpty()) {
                    status = "airspy-usb-queue-failed"
                    return
                }
                Log.i(TAG, "reader queued ${requests.size} x $TRANSFER_BYTES bytes")
                var windowStart = System.nanoTime()
                var windowBytes = 0L
                while (running) {
                    val done = try {
                        connection.requestWait(250)
                    } catch (_: TimeoutException) {
                        null
                    } ?: continue
                    val buf = done.clientData as? ByteBuffer ?: continue
                    val n = buf.position()
                    if (n >= 4) {
                        usbFrames++
                        windowBytes += n
                        deliver(buf, n)
                    }
                    buf.clear()
                    if (running && !done.queue(buf)) {
                        Log.w(TAG, "requeue failed")
                        requests.remove(done)
                        done.close()
                        if (requests.isEmpty()) break
                    }
                    val now = System.nanoTime()
                    if (now - windowStart >= 1_000_000_000L) {
                        val live = windowBytes / 4.0 / ((now - windowStart) / 1e9) / 1e6
                        liveMsps = live
                        // The 6 Msps request can be ignored. Follow the bytes that actually arrive
                        // so the demodulator stays matched to the radio.
                        if (rateHz <= 6_000_000 && live > 7.5) rateHz = 10_000_000
                        else if (rateHz >= 10_000_000 && live in 4.8..6.8) rateHz = 6_000_000
                        windowStart = now
                        windowBytes = 0
                    }
                }
            } catch (e: Throwable) {
                val hint = us.copix.meshrelay.feeder.FeederLog.hintFor(e)
                status = hint
                us.copix.meshrelay.feeder.FeederLog.record("error", "airspy-$id", e.toString(), hint)
                Log.e(TAG, "airspy reader stopped", e)
            } finally {
                requests.forEach { req ->
                    try {
                        req.cancel()
                    } catch (_: Exception) {
                    }
                    try {
                        req.close()
                    } catch (_: Exception) {
                    }
                    activeRequests.remove(req)
                }
                converter.close()
                liveMsps = 0.0
            }
        }

        private fun deliver(buf: ByteBuffer, bytes: Int) {
            val chunk = free.poll()
            if (chunk == null) {
                // Engine is behind; this transfer is lost and the next chunk starts a new run.
                sampleDrops++
                return
            }
            val written = converter.convert(buf, bytes, chunk)
            val out = if (written == chunk.size) chunk else chunk.copyOf(written).also { recycle(chunk) }
            if (written <= 0 || !ready.offer(out)) {
                sampleDrops++
                recycle(out)
            }
        }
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
        // Narrowest IQ rate that still covers the planner's profile span (USB carries 4 bytes
        // per IQ sample, so 10 MSPS is 40 MB/s). R2 firmware lists only 10 and 2.5 MSPS.
        val usable = rates.filter { it in 1_000_000..20_000_000 }.ifEmpty { rates }
        val want = (profile.sampleRateMhz * 1_000_000).toInt()
        val chosen = usable.filter { it >= want }.minOrNull() ?: usable.maxOrNull() ?: rates.first()
        val index = rates.indexOf(chosen).coerceAtLeast(0)
        rateHz = rates.getOrElse(index) { chosen }
        rateList = usable.joinToString("/") {
            val mhz = it / 1_000_000.0
            if (mhz % 1.0 == 0.0) mhz.toInt().toString() else "%.1f".format(mhz)
        }
        val pack = vendorIn(CMD_SET_PACKING, 0, 0, ByteArray(1))
        var rateRc = vendorIn(CMD_SET_SAMPLERATE, 0, index, ByteArray(1))
        // A Mini at 10 Msps is 40 MB/s. Sharing the phone's USB bus with an RTL-SDR
        // drops samples and the CTCSS detector never opens. 6 Msps still covers this plan.
        if (device.productId == 0x60a1 && rateHz > 6_000_000) {
            val encoded = 6_000_000 / 1000 * 2
            val alt = vendorIn(CMD_SET_SAMPLERATE, 0, encoded, ByteArray(1))
            if (alt >= 1) {
                rateHz = 6_000_000
                rateRc = alt
            }
        }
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

    /**
     * [preset] 0–21 is libairspy's linearity gain (21 = most). The receiver gain field is in dB
     * for RTL sticks, so any value outside 0–21 (the 32.8 default) keeps fixed LNA/mixer/VGA 10.
     */
    private fun applyGain(preset: Double) {
        vendorIn(CMD_SET_LNA_AGC, 0, 0, ByteArray(1))
        vendorIn(CMD_SET_MIXER_AGC, 0, 0, ByteArray(1))
        val i = if (preset in 0.0..21.0) LINEARITY_STEPS - Math.round(preset).toInt() else -1
        val lna = if (i >= 0) LINEARITY_LNA[i] else 10
        val mixer = if (i >= 0) LINEARITY_MIXER[i] else 10
        val vga = if (i >= 0) LINEARITY_VGA[i] else 10
        vendorIn(CMD_SET_LNA_GAIN, 0, lna, ByteArray(1))
        vendorIn(CMD_SET_MIXER_GAIN, 0, mixer, ByteArray(1))
        vendorIn(CMD_SET_VGA_GAIN, 0, vga, ByteArray(1))
        Log.i(TAG, "gain preset=$preset lna=$lna mixer=$mixer vga=$vga")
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
        private const val CMD_SET_LNA_AGC = 17
        private const val CMD_SET_MIXER_AGC = 18
        private const val CMD_GET_SAMPLERATES = 25
        private const val CMD_SET_PACKING = 26
        private const val RECEIVER_OFF = 0
        private const val RECEIVER_RX = 1
        private const val TRANSFER_BYTES = 64 * 1024
        private const val TRANSFER_COUNT = 32
        private const val CHUNK_FLOATS = TRANSFER_BYTES / 2
        private const val POOL_CHUNKS = 128

        // libairspy airspy_set_linearity_gain tables, indexed by 21 - preset.
        private const val LINEARITY_STEPS = 21
        private val LINEARITY_VGA = intArrayOf(13, 12, 11, 11, 11, 11, 11, 10, 10, 10, 10, 10, 10, 10, 10, 10, 9, 8, 7, 6, 5, 4)
        private val LINEARITY_MIXER = intArrayOf(12, 12, 11, 9, 8, 7, 6, 6, 5, 0, 0, 1, 0, 0, 2, 2, 1, 1, 1, 1, 0, 0)
        private val LINEARITY_LNA = intArrayOf(14, 14, 14, 13, 12, 10, 9, 9, 8, 9, 8, 6, 5, 3, 1, 0, 0, 0, 0, 0, 0, 0)

        fun isAirspy(device: UsbDevice): Boolean =
            device.vendorId == 0x1d50 && device.productId in setOf(0x60a1, 0x60a2)
    }
}
