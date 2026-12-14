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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeoutException

/**
 * RTL2832U + R820T/R828D. Programs the demod and tuner over vendor USB control
 * transfers, then streams unsigned 8-bit IQ on the bulk endpoint.
 */
class RtlSdrTuner(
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

    private var endpoint: UsbEndpoint? = null
    private var streaming = false
    @Volatile private var status = "rtl-pending"
    @Volatile private var liveMsps = 0.0
    private var reader: Reader? = null
    private val activeRequests = java.util.concurrent.CopyOnWriteArrayList<UsbRequest>()
    private val shadow = ByteArray(REG_COUNT)
    private var i2cAddr = I2C_R820T
    private var probeNote = ""
    private var appliedGain = Double.NaN
    private val free = ArrayBlockingQueue<FloatArray>(POOL)
    private val ready = ArrayBlockingQueue<FloatArray>(POOL + 4)

    init {
        repeat(POOL) { free.offer(FloatArray(CHUNK_FLOATS)) }
    }

    override fun sampleRateHz(): Double = SAMPLE_RATE.toDouble()
    override fun liveMsps(): Double = liveMsps
    override fun rateMsps(): Double = SAMPLE_RATE / 1e6
    override fun queueDepth(): Int = ready.size
    override fun iqSource(): String {
        val live = liveMsps
        return if (streaming && live > 0.0) "$status · ${"%.2f".format(live)} live" else status
    }
    override fun fault(): String =
        if (streaming && status.startsWith("rtl ")) "" else status

    override fun open() {
        val iface = device.getInterface(0)
        if (!connection.claimInterface(iface, true)) {
            status = "rtl-claim-failed"
            return
        }
        endpoint = (0 until iface.endpointCount)
            .map { iface.getEndpoint(it) }
            .firstOrNull { it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
        if (endpoint == null) {
            status = "rtl-no-endpoint"
            return
        }
        try {
            initBaseband()
            setSampleRate(SAMPLE_RATE)
            i2cRepeater(true)
            var tuner = probeTuner()
            if (tuner == 0) {
                // Same recovery librtlsdr uses when the first ID read misses: pulse the tuner reset.
                setGpioOutput(4)
                setGpioBit(4, true)
                setGpioBit(4, false)
                tuner = probeTuner()
            }
            if (tuner == 0) {
                status = "rtl-no-r820t $probeNote".trim()
                i2cRepeater(false)
                return
            }
            i2cAddr = tuner
            writeTuner(0x05, INIT_REGS)
            demodWrite(1, 0xb1, 0x1a, 1)
            demodWrite(0, 0x08, 0x4d, 1)
            setIfFreq(IF_HZ)
            demodWrite(1, 0x15, 0x01, 1)
            tuneHz(159_100_000)
            i2cRepeater(false)
            resetBuffer()
            startReader()
            streaming = true
            status = "rtl ${"%.1f".format(SAMPLE_RATE / 1e6)} Msps"
            Log.i(TAG, "open $status tuner=0x${tuner.toString(16)}")
        } catch (e: Exception) {
            Log.e(TAG, "rtl open failed", e)
            status = "rtl-open-failed ${e.message}"
            streaming = false
        }
    }

    override fun close() {
        val stopped = stopReader()
        streaming = false
        if (!stopped) {
            us.copix.meshrelay.feeder.FeederLog.record(
                "error",
                "rtl-$id",
                "USB reader did not stop before close",
                "Leave this stick plugged in and restart the app. Unplugging it while the prompt is open crashes the USB host.",
            )
            return
        }
        try {
            if (device.interfaceCount > 0) connection.releaseInterface(device.getInterface(0))
        } catch (_: Exception) {
        }
        try {
            connection.close()
        } catch (_: Exception) {
        }
        status = "rtl-closed"
    }

    override fun tune(centerMhz: Double, gain: Double, ppm: Double) {
        if (!streaming && !status.startsWith("rtl ")) return
        try {
            i2cRepeater(true)
            tuneHz((centerMhz * 1_000_000.0).toLong())
            if (gain != appliedGain) {
                setGain(gain)
                appliedGain = gain
            }
            i2cRepeater(false)
        } catch (e: Exception) {
            Log.w(TAG, "rtl tune $centerMhz failed", e)
            status = "rtl-tune-failed @$centerMhz"
        }
    }

    override fun readIq(maxSamples: Int): FloatArray {
        if (!streaming) return FloatArray(0)
        return ready.poll() ?: FloatArray(0)
    }

    override fun recycle(iq: FloatArray) {
        if (iq.size == CHUNK_FLOATS) free.offer(iq)
    }

    private fun tuneHz(rfHz: Long) {
        val lo = rfHz + IF_HZ
        setMux(lo)
        setPll(lo)
    }

    /** librtlsdr r82xx_set_gain: [gainDb] above 0 is manual LNA+mixer steps, 0 or less is tuner AGC. */
    private fun setGain(gainDb: Double) {
        if (gainDb <= 0.0) {
            writeRegMask(0x05, 0x00, 0x10)
            writeRegMask(0x07, 0x10, 0x10)
            writeRegMask(0x0c, 0x0b, 0x9f)
            return
        }
        writeRegMask(0x05, 0x10, 0x10)
        writeRegMask(0x07, 0x00, 0x10)
        writeRegMask(0x0c, 0x08, 0x9f)
        val want = Math.round(gainDb * 10.0).toInt()
        var total = 0
        var lna = 0
        var mix = 0
        for (i in 0 until 15) {
            if (total >= want) break
            total += LNA_GAIN_STEPS[++lna]
            if (total >= want) break
            total += MIXER_GAIN_STEPS[++mix]
        }
        writeRegMask(0x05, lna, 0x0f)
        writeRegMask(0x07, mix, 0x0f)
        Log.i(TAG, "gain ${gainDb} dB -> lna=$lna mixer=$mix (${total / 10.0} dB)")
    }

    private fun initBaseband() {
        writeReg(BLOCK_USB, USB_SYSCTL, 0x09, 1)
        writeReg(BLOCK_USB, USB_EPA_MAXPKT, 0x0002, 2)
        writeReg(BLOCK_USB, USB_EPA_CTL, 0x1002, 2)
        writeReg(BLOCK_SYS, DEMOD_CTL_1, 0x22, 1)
        writeReg(BLOCK_SYS, DEMOD_CTL, 0xe8, 1)
        demodWrite(1, 0x01, 0x14, 1)
        demodWrite(1, 0x01, 0x10, 1)
        demodWrite(1, 0x15, 0x00, 1)
        demodWrite(1, 0x16, 0x0000, 2)
        for (i in 0 until 6) demodWrite(1, 0x16 + i, 0x00, 1)
        writeFir()
        demodWrite(0, 0x19, 0x05, 1)
        demodWrite(1, 0x93, 0xf0, 1)
        demodWrite(1, 0x94, 0x0f, 1)
        demodWrite(1, 0x11, 0x00, 1)
        demodWrite(1, 0x04, 0x00, 1)
        demodWrite(0, 0x61, 0x60, 1)
        demodWrite(0, 0x06, 0x80, 1)
        demodWrite(1, 0xb1, 0x1b, 1)
        demodWrite(0, 0x0d, 0x83, 1)
    }

    private fun writeFir() {
        // 8 signed taps, then 8 twelve-bit taps packed into 12 bytes. 20 registers.
        val fir = IntArray(20)
        for (i in 0 until 8) fir[i] = FIR[i]
        var o = 8
        var i = 0
        while (i < 8) {
            val a = FIR[8 + i]
            val b = FIR[8 + i + 1]
            fir[o++] = a shr 4
            fir[o++] = (a shl 4) or ((b shr 8) and 0x0f)
            fir[o++] = b and 0xff
            i += 2
        }
        for (n in fir.indices) demodWrite(1, 0x1c + n, fir[n], 1)
    }

    private fun setSampleRate(rate: Int) {
        var ratio = ((XTAL.toLong() shl 22) / rate).toInt() and 0x0ffffffc.toInt()
        demodWrite(1, 0x9f, ratio ushr 16, 2)
        demodWrite(1, 0xa1, ratio and 0xffff, 2)
        demodWrite(1, 0x01, 0x14, 1)
        demodWrite(1, 0x01, 0x10, 1)
    }

    private fun setIfFreq(freq: Int) {
        val scaled = ((freq.toLong() shl 22) / XTAL).toInt() * -1
        demodWrite(1, 0x19, (scaled shr 16) and 0x3f, 1)
        demodWrite(1, 0x1a, (scaled shr 8) and 0xff, 1)
        demodWrite(1, 0x1b, scaled and 0xff, 1)
    }

    private fun probeTuner(): Int {
        val notes = ArrayList<String>(2)
        for (addr in intArrayOf(I2C_R820T, I2C_R828D)) {
            val wr = i2cWrite(addr, byteArrayOf(0))
            val buf = ByteArray(1)
            val rd = connection.controlTransfer(CTRL_IN, 0, addr, BLOCK_I2C shl 8, buf, 1, TIMEOUT)
            val b = if (rd > 0) buf[0].toInt() and 0xff else -1
            // The ID byte on the wire is 0x69. Reversing it first makes a real R820T look absent.
            if (b == 0x69 || (b >= 0 && bitrev(b) == 0x69)) return addr
            val shown = if (b < 0) "none" else "0x${b.toString(16)}"
            notes += "0x${addr.toString(16)} wr=$wr rd=$rd $shown"
        }
        probeNote = notes.joinToString(" ")
        return 0
    }

    private fun setMux(loHz: Long) {
        val mhz = loHz / 1_000_000
        val tf = when {
            mhz < 50 -> 0xdf
            mhz < 140 -> 0x24
            mhz < 180 -> 0x14
            mhz < 310 -> 0x13
            else -> 0x00
        }
        val mux = if (mhz >= 310) 0x41 else 0x02
        writeRegMask(0x17, if (mhz < 75) 0x08 else 0x00, 0x08)
        writeRegMask(0x1a, mux, 0xc3)
        writeTuner(0x1b, byteArrayOf(tf.toByte()))
        writeRegMask(0x10, 0x00, 0x0b)
    }

    private fun setPll(loHz: Long) {
        val ref = XTAL.toLong()
        val ref2 = ref * 2
        var div = 0
        var vco = loHz
        while (div < 5) {
            vco = loHz shl (div + 1)
            if (vco in 1_770_000_000L..3_900_000_000L) break
            div++
        }
        var nint = ((vco + (ref shr 16)) / ref2).toInt() - 13
        val ni = nint shr 2
        val si = nint - (ni shl 2)
        writeRegMask(0x10, div shl 5, 0xe0)
        writeRegMask(0x12, 0x00, 0x18)
        writeTuner(0x14, byteArrayOf((ni + (si shl 6)).toByte()))
        var frac = (vco - ref2 * (nint + 13)).toInt()
        if (frac == 0) {
            writeRegMask(0x12, 0x08, 0x08)
        } else {
            frac += (ref shr 16).toInt()
            var sdm = 0
            var left = frac
            for (n in 0 until 16) {
                val bit = (ref shr n).toInt()
                if (left >= bit) {
                    sdm = sdm or (0x8000 ushr n)
                    left -= bit
                    if (left == 0) break
                }
            }
            writeTuner(0x15, byteArrayOf((sdm and 0xff).toByte()))
            writeTuner(0x16, byteArrayOf(((sdm ushr 8) and 0xff).toByte()))
            writeRegMask(0x12, 0x00, 0x08)
        }
        val lock = i2cRead(i2cAddr, 3)
        val locked = lock.size >= 3 && (bitrev(lock[2].toInt() and 0xff) and 0x40) != 0
        if (!locked) Log.w(TAG, "pll not locked at $loHz")
    }

    private fun writeTuner(reg: Int, values: ByteArray) {
        var offset = 0
        var at = reg
        while (offset < values.size) {
            val n = minOf(7, values.size - offset)
            val buf = ByteArray(n + 1)
            buf[0] = at.toByte()
            values.copyInto(buf, 1, offset, offset + n)
            val sent = i2cWrite(i2cAddr, buf)
            if (sent < 0) throw IllegalStateException("tuner i2c $sent")
            for (k in 0 until n) {
                val idx = at + k - REG0
                if (idx in shadow.indices) shadow[idx] = values[offset + k]
            }
            offset += n
            at += n
        }
    }

    private fun writeRegMask(reg: Int, value: Int, mask: Int) {
        val idx = reg - REG0
        val cur = shadow[idx].toInt() and 0xff
        val next = (cur and mask.inv()) or (value and mask)
        shadow[idx] = next.toByte()
        writeTuner(reg, byteArrayOf(next.toByte()))
    }

    private fun resetBuffer() {
        writeReg(BLOCK_USB, USB_EPA_CTL, 0x1002, 2)
        writeReg(BLOCK_USB, USB_EPA_CTL, 0x0000, 2)
    }

    private fun i2cRepeater(on: Boolean) {
        demodWrite(1, 0x01, if (on) 0x18 else 0x10, 1)
    }

    private fun demodWrite(page: Int, addr: Int, value: Int, len: Int) {
        val data = ByteArray(len)
        if (len == 1) data[0] = (value and 0xff).toByte()
        else {
            data[0] = ((value ushr 8) and 0xff).toByte()
            data[1] = (value and 0xff).toByte()
        }
        val valueField = (addr shl 8) or 0x20
        val index = 0x10 or page
        val n = connection.controlTransfer(CTRL_OUT, 0, valueField, index, data, data.size, TIMEOUT)
        if (n < 0) throw IllegalStateException("demod write $addr -> $n")
        val dummy = ByteArray(1)
        connection.controlTransfer(CTRL_IN, 0, (0x01 shl 8) or 0x20, 0x0a, dummy, 1, TIMEOUT)
    }

    private fun writeReg(block: Int, addr: Int, value: Int, len: Int) {
        val data = ByteArray(len)
        if (len == 1) data[0] = (value and 0xff).toByte()
        else {
            data[0] = ((value ushr 8) and 0xff).toByte()
            data[1] = (value and 0xff).toByte()
        }
        // Low byte 0x10 is the write flag. Reads omit it. This stick stalls a write without it.
        val index = (block shl 8) or 0x10
        val n = connection.controlTransfer(CTRL_OUT, 0, addr, index, data, data.size, TIMEOUT)
        if (n < 0) throw IllegalStateException("reg write $addr index=$index -> $n")
    }

    private fun readReg(block: Int, addr: Int): Int {
        val data = ByteArray(1)
        val n = connection.controlTransfer(CTRL_IN, 0, addr, block shl 8, data, 1, TIMEOUT)
        return if (n < 1) -1 else data[0].toInt() and 0xff
    }

    private fun setGpioOutput(gpio: Int) {
        val bit = 1 shl gpio
        val direction = readReg(BLOCK_SYS, GPD)
        if (direction >= 0) writeReg(BLOCK_SYS, GPD, direction and bit.inv(), 1)
        val enable = readReg(BLOCK_SYS, GPOE)
        if (enable >= 0) writeReg(BLOCK_SYS, GPOE, enable or bit, 1)
    }

    private fun setGpioBit(gpio: Int, on: Boolean) {
        val bit = 1 shl gpio
        val cur = readReg(BLOCK_SYS, GPO)
        if (cur < 0) return
        writeReg(BLOCK_SYS, GPO, if (on) cur or bit else cur and bit.inv(), 1)
    }

    private fun i2cWrite(addr: Int, data: ByteArray): Int =
        connection.controlTransfer(CTRL_OUT, 0, addr, (BLOCK_I2C shl 8) or 0x10, data, data.size, TIMEOUT)

    private fun i2cRead(addr: Int, len: Int): ByteArray {
        val buf = ByteArray(len)
        val n = connection.controlTransfer(CTRL_IN, 0, addr, BLOCK_I2C shl 8, buf, len, TIMEOUT)
        return if (n <= 0) ByteArray(0) else buf.copyOf(n)
    }

    private fun bitrev(b: Int): Int {
        val lut = intArrayOf(0x0, 0x8, 0x4, 0xc, 0x2, 0xa, 0x6, 0xe, 0x1, 0x9, 0x5, 0xd, 0x3, 0xb, 0x7, 0xf)
        return (lut[b and 0xf] shl 4) or lut[b shr 4]
    }

    private fun startReader() {
        stopReader()
        while (true) {
            val stale = ready.poll() ?: break
            recycle(stale)
        }
        val ep = endpoint ?: return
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

    private inner class Reader(private val ep: UsbEndpoint) : Thread("rtl-$id") {
        @Volatile var running = true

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
                    val buf = ByteBuffer.allocateDirect(CHUNK_BYTES)
                    req.clientData = buf
                    if (req.queue(buf)) {
                        requests += req
                        activeRequests += req
                    } else req.close()
                }
                if (requests.isEmpty()) {
                    status = "rtl-usb-queue-failed"
                    return
                }
                Log.i(TAG, "reader queued ${requests.size} x $CHUNK_BYTES bytes")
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
                        liveMsps = windowBytes / 2.0 / ((now - windowStart) / 1e9) / 1e6
                        windowStart = now
                        windowBytes = 0
                    }
                }
            } catch (e: Throwable) {
                val hint = us.copix.meshrelay.feeder.FeederLog.hintFor(e)
                status = hint
                us.copix.meshrelay.feeder.FeederLog.record("error", "rtl-$id", e.toString(), hint)
                Log.e(TAG, "rtl reader stopped", e)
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
                liveMsps = 0.0
            }
        }

        private fun deliver(buf: ByteBuffer, n: Int) {
            val pairs = n / 2
            val chunk = free.poll()
            if (chunk == null) {
                sampleDrops++
                return
            }
            val count = minOf(pairs * 2, chunk.size)
            var o = 0
            buf.rewind()
            while (o < count && buf.remaining() > 0) {
                val b = buf.get().toInt() and 0xff
                chunk[o++] = (b - 127.5f) / 128f
            }
            val out = if (count == chunk.size) chunk else chunk.copyOf(count).also { recycle(chunk) }
            if (!ready.offer(out)) {
                sampleDrops++
                recycle(out)
            }
        }
    }

    companion object {
        private const val TAG = "RtlSdrTuner"
        private const val TIMEOUT = 300
        private const val CTRL_OUT = 0x40
        private const val CTRL_IN = 0xC0
        private const val BLOCK_USB = 1
        private const val BLOCK_SYS = 2
        private const val BLOCK_I2C = 6
        private const val USB_SYSCTL = 0x2000
        private const val USB_EPA_CTL = 0x2148
        private const val USB_EPA_MAXPKT = 0x2158
        private const val DEMOD_CTL = 0x3000
        private const val GPO = 0x3001
        private const val GPOE = 0x3003
        private const val GPD = 0x3004
        private const val DEMOD_CTL_1 = 0x300b
        private const val XTAL = 28_800_000
        private const val SAMPLE_RATE = 2_400_000
        private const val IF_HZ = 3_570_000
        private const val I2C_R820T = 0x34
        private const val I2C_R828D = 0x74
        private const val REG0 = 0x05
        private const val REG_COUNT = 27
        private const val CHUNK_BYTES = 16 * 1024
        private const val CHUNK_FLOATS = CHUNK_BYTES
        private const val POOL = 24
        private const val TRANSFER_COUNT = 8

        private val FIR = intArrayOf(
            -54, -36, -41, -40, -32, -14, 14, 53,
            101, 156, 215, 273, 327, 372, 404, 421,
        )

        // Tenths of a dB per step (librtlsdr tuner_r82xx.c).
        private val LNA_GAIN_STEPS = intArrayOf(0, 9, 13, 40, 38, 13, 31, 22, 26, 31, 26, 14, 19, 5, 35, 13)
        private val MIXER_GAIN_STEPS = intArrayOf(0, 5, 10, 10, 19, 9, 10, 25, 17, 10, 8, 16, 13, 6, 3, -8)

        private val INIT_REGS = byteArrayOf(
            0x83.toByte(), 0x32, 0x75, 0xc0.toByte(), 0x40, 0xd6.toByte(), 0x6c,
            0xf5.toByte(), 0x63, 0x75, 0x68, 0x6c, 0x83.toByte(), 0x80.toByte(), 0x00,
            0x0f, 0x00, 0xc0.toByte(), 0x30, 0x48, 0xcc.toByte(), 0x60, 0x00,
            0x54, 0xae.toByte(), 0x4a, 0xc0.toByte(),
        )

        fun isRtl(device: UsbDevice): Boolean =
            device.vendorId == 0x0bda && device.productId in setOf(0x2832, 0x2838)
    }
}
