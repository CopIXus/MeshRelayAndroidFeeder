package us.copix.meshrelay.feeder.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class GateResult(
    val open: Boolean,
    val transmit: FloatArray = FloatArray(0),
    val endTalk: Boolean = false,
)

/**
 * Tone gate matching the Linux feeder: Goertzel CTCSS (~400 ms blocks, thresh 0.17 / hyst 0.11),
 * Golay DCS correlation, or carrier RMS squelch for tone_type none.
 *
 * NFM also requires an FM carrier ([NoiseSquelch]), so discriminator noise on an
 * empty channel is never sent. AM (aviation) skips the FM noise test and opens on
 * envelope RMS with a higher threshold (native RF mute zeros idle noise first).
 * Hang time after the carrier drops is sent as silence.
 */
class ToneGate(
    private val toneType: String,
    private val toneHz: Double,
    private val dcsCode: String,
    private val sampleRate: Int,
    private val prerollMs: Int,
    private val hangMs: Int,
    private val am: Boolean = false,
) {
    private var open = false
    private var hangUntil = 0L
    private val prerollSamples = (sampleRate * prerollMs / 1000).coerceAtLeast(0)
    private val buf = ArrayDeque<Float>()
    private val squelch = if (am) null else NoiseSquelch(sampleRate)
    // AM audio-RMS gate is stricter than NFM carrier squelch: residual envelope
    // noise after DC removal sits around 0.02–0.04; real voice is well above that.
    private val amCarrier = if (am) CarrierSquelch(sampleRate, thresh = 0.055, hyst = 0.035) else null
    private val detector: Detector = when {
        am -> amCarrier!!
        toneType.equals("ctcss", ignoreCase = true) && toneHz > 0 -> CtcssDetector(toneHz, sampleRate)
        toneType.equals("dcs", ignoreCase = true) && dcsCode.isNotBlank() -> DcsDetector(dcsCode, sampleRate)
        else -> CarrierSquelch(sampleRate)
    }

    /** Last 20 ms HF noise RMS (1.0 = 5 kHz deviation), or -1 before the first block / on AM. */
    fun noiseLevel(): Double = squelch?.level ?: -1.0

    fun carrier(): Boolean = if (am) amCarrier?.isOpen() == true else squelch?.isOpen() == true

    fun process(samples: FloatArray, nowMs: Long = System.currentTimeMillis()): GateResult {
        val carrier = if (am) {
            amCarrier!!.process(samples)
        } else {
            squelch!!.process(samples)
        }
        val code = if (am) carrier else detector.process(samples)
        val tone = code && carrier

        if (prerollSamples > 0) {
            samples.forEach { buf.addLast(it) }
            while (buf.size > prerollSamples) buf.removeFirst()
        }

        val wasOpen = open
        if (tone) {
            hangUntil = nowMs + hangMs
            if (!open) {
                open = true
                // The preroll buffer already ends with this chunk; sending both repeated it.
                val pre = buf.toFloatArray()
                buf.clear()
                val out = if (pre.size >= samples.size) pre else samples.copyOf()
                return GateResult(open = true, transmit = out)
            }
            return GateResult(open = true, transmit = samples.copyOf())
        }

        if (open && nowMs < hangUntil) {
            val out = if (carrier) samples.copyOf() else FloatArray(samples.size)
            return GateResult(open = true, transmit = out)
        }

        val end = wasOpen && open
        open = false
        return GateResult(open = false, endTalk = end)
    }

    fun isOpen(): Boolean = open
}

private interface Detector {
    fun process(samples: FloatArray): Boolean
}

/**
 * FM noise squelch. Without a carrier the discriminator output is broadband noise; with one,
 * the band above voice (radios splatter-filter at 3 kHz) goes quiet. RMS of a 4th-order
 * Butterworth high-pass at ~4.5 kHz over 20 ms blocks, with hysteresis. On the S10+/Airspy
 * an empty channel reads 0.23-0.33 and a quieting carrier ~0.02, so both limits sit below
 * the noise floor (a close limit inside it latches the squelch open on noise).
 */
class NoiseSquelch(sampleRate: Int) : Detector {
    private val openBelow = 0.15
    private val closeAbove = 0.20
    private val needHits = 2
    private val needMiss = 3
    private val block = max(80, sampleRate / 50)
    private val hp1: Biquad
    private val hp2: Biquad
    private var open = false
    private var hits = 0
    private var misses = 0
    private var n = 0
    private var total = 0.0

    @Volatile var level: Double = -1.0
        private set

    init {
        val fc = min(4500.0, 0.3 * sampleRate)
        hp1 = Biquad.highPass(fc, sampleRate.toDouble(), 0.5411961)
        hp2 = Biquad.highPass(fc, sampleRate.toDouble(), 1.3065630)
    }

    fun isOpen(): Boolean = open

    override fun process(samples: FloatArray): Boolean {
        for (s in samples) {
            val y = hp2.step(hp1.step(s.toDouble()))
            total += y * y
            n++
            if (n >= block) {
                val rms = sqrt(total / n)
                level = rms
                val quiet = if (open) rms < closeAbove else rms < openBelow
                if (quiet) {
                    hits++
                    misses = 0
                    if (hits >= needHits) open = true
                } else {
                    misses++
                    hits = 0
                    if (misses >= needMiss) open = false
                }
                n = 0
                total = 0.0
            }
        }
        return open
    }
}

/** RBJ cookbook biquad (direct form I). */
class Biquad private constructor(
    private val b0: Double,
    private val b1: Double,
    private val b2: Double,
    private val a1: Double,
    private val a2: Double,
) {
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    fun step(x: Double): Double {
        val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1
        x1 = x
        y2 = y1
        y1 = y
        return y
    }

    companion object {
        fun highPass(fc: Double, fs: Double, q: Double): Biquad {
            val w0 = 2.0 * PI * fc / fs
            val alpha = sin(w0) / (2.0 * q)
            val c = cos(w0)
            val a0 = 1.0 + alpha
            return Biquad(
                b0 = (1.0 + c) / 2.0 / a0,
                b1 = -(1.0 + c) / a0,
                b2 = (1.0 + c) / 2.0 / a0,
                a1 = -2.0 * c / a0,
                a2 = (1.0 - alpha) / a0,
            )
        }
    }
}

/** Linux CTCSS Goertzel block detector (internal/audio/ctcss.go). */
class CtcssDetector(toneHz: Double, sampleRate: Int) : Detector {
    private val coeff = 2.0 * cos(2.0 * PI * toneHz / sampleRate)
    // Slightly below Linux defaults so a quieted carrier with a weak PL (e.g. Detention
    // 146.2) still opens once NoiseSquelch already shows carrier present.
    private val thresh = 0.13
    private val hyst = 0.09
    private val needHits = 2
    private val needMiss = 2
    private val block = max(320, sampleRate * 2 / 5) // ~400 ms
    private var open = false
    private var hits = 0
    private var misses = 0
    private var n = 0
    private var s1 = 0.0
    private var s2 = 0.0
    private var total = 0.0

    override fun process(samples: FloatArray): Boolean {
        for (x0 in samples) {
            val x = x0.toDouble()
            val s0 = x + coeff * s1 - s2
            s2 = s1
            s1 = s0
            total += x * x
            n++
            if (n >= block) {
                val mag2 = s1 * s1 + s2 * s2 - coeff * s1 * s2
                val rms = sqrt(total / n)
                val rel = if (rms > 1e-4) sqrt(max(mag2, 0.0)) / (n * rms) else 0.0
                val limit = if (open) hyst else thresh
                if (rel >= limit) {
                    hits++
                    misses = 0
                    if (hits >= needHits) open = true
                } else {
                    misses++
                    hits = 0
                    if (misses >= needMiss) open = false
                }
                n = 0
                s1 = 0.0
                s2 = 0.0
                total = 0.0
            }
        }
        return open
    }
}

/** Linux DCS Golay correlator (internal/audio/dcs.go), evaluated every ~20 ms. */
class DcsDetector(code: String, sampleRate: Int) : Detector {
    private val bits: DoubleArray
    private val samplesPerBit = sampleRate / 134.4
    private val thresh = 0.35
    private val window: DoubleArray
    private val evalEvery = max(1, sampleRate / 50)
    private var sinceEval = 0
    private var winPos = 0
    private var open = false

    init {
        val raw = code.filter { it.isDigit() }.ifBlank { "000" }
        val n = raw.toInt(8)
        val word = golay23Encode(dcsDataWord(n and 0x1FF))
        bits = DoubleArray(23) { i -> if ((word shr i) and 1 == 1) 1.0 else -1.0 }
        var win = (samplesPerBit * 23 * 2).toInt()
        if (win < 256) win = 256
        window = DoubleArray(win)
    }

    override fun process(samples: FloatArray): Boolean {
        for (s in samples) {
            window[winPos] = s.toDouble()
            winPos = (winPos + 1) % window.size
        }
        sinceEval += samples.size
        if (sinceEval < evalEvery) return open
        sinceEval = 0
        var best = 0.0
        for (pol in 0 until 2) {
            val sign = if (pol == 0) 1.0 else -1.0
            var offset = 0.0
            while (offset < samplesPerBit) {
                var sum = 0.0
                var count = 0.0
                for (bit in 0 until 23 * 2) {
                    var idx = ((winPos + offset + bit * samplesPerBit).toInt()) % window.size
                    if (idx < 0) idx += window.size
                    sum += window[idx] * bits[bit % 23] * sign
                    count++
                }
                if (count > 0) {
                    val c = abs(sum / count)
                    if (c > best) best = c
                }
                offset += samplesPerBit / 4
            }
        }
        var energy = 0.0
        for (x in window) energy += x * x
        val rms = sqrt(energy / window.size)
        val rel = if (rms > 1e-6) best / rms else 0.0
        open = rel >= thresh
        return open
    }

    companion object {
        private fun dcsDataWord(code9: Int): Int = 0x800 or (code9 and 0x1FF)

        private fun golay23Encode(data12: Int): Int {
            val gen = 0xC75
            var poly = (data12 and 0xFFF) shl 11
            for (i in 22 downTo 11) {
                if ((poly shr i) and 1 != 0) {
                    poly = poly xor (gen shl (i - 11))
                }
            }
            return (data12 and 0xFFF) or ((poly and 0x7FF) shl 12)
        }
    }
}

/** Linux carrier squelch for tone_type none / AM envelope RMS. */
class CarrierSquelch(
    sampleRate: Int,
    private val thresh: Double = 0.018,
    private val hyst: Double = 0.012,
) : Detector {
    private val needHits = 2
    private val needMiss = 3
    private val block = max(160, sampleRate / 20)
    private var open = false
    private var hits = 0
    private var misses = 0
    private var n = 0
    private var total = 0.0

    fun isOpen(): Boolean = open

    override fun process(samples: FloatArray): Boolean {
        for (s in samples) {
            val x = s.toDouble()
            total += x * x
            n++
            if (n >= block) {
                val rms = sqrt(total / n)
                val limit = if (open) hyst else thresh
                if (rms >= limit) {
                    hits++
                    misses = 0
                    if (hits >= needHits) open = true
                } else {
                    misses++
                    hits = 0
                    if (misses >= needMiss) open = false
                }
                n = 0
                total = 0.0
            }
        }
        return open
    }
}
