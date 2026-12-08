package us.copix.meshrelay.feeder.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sqrt

data class GateResult(
    val open: Boolean,
    val transmit: FloatArray = FloatArray(0),
    val endTalk: Boolean = false,
)

/**
 * Tone gate matching the Linux feeder: Goertzel CTCSS (~400 ms blocks, thresh 0.17 / hyst 0.11),
 * Golay DCS correlation, or carrier RMS squelch for tone_type none.
 */
class ToneGate(
    private val toneType: String,
    private val toneHz: Double,
    private val dcsCode: String,
    private val sampleRate: Int,
    private val prerollMs: Int,
    private val hangMs: Int,
) {
    private var open = false
    private var hangUntil = 0L
    private val prerollSamples = (sampleRate * prerollMs / 1000).coerceAtLeast(0)
    private val buf = ArrayDeque<Float>()
    private val detector: Detector = when {
        toneType.equals("ctcss", ignoreCase = true) && toneHz > 0 -> CtcssDetector(toneHz, sampleRate)
        toneType.equals("dcs", ignoreCase = true) && dcsCode.isNotBlank() -> DcsDetector(dcsCode, sampleRate)
        else -> CarrierSquelch(sampleRate)
    }

    fun process(samples: FloatArray, nowMs: Long = System.currentTimeMillis()): GateResult {
        val tone = detector.process(samples)

        if (prerollSamples > 0) {
            samples.forEach { buf.addLast(it) }
            while (buf.size > prerollSamples) buf.removeFirst()
        }

        val wasOpen = open
        if (tone) {
            hangUntil = nowMs + hangMs
            if (!open) {
                open = true
                val out = if (buf.isEmpty()) samples.copyOf() else {
                    val pre = buf.toFloatArray()
                    buf.clear()
                    pre + samples
                }
                return GateResult(open = true, transmit = out)
            }
            return GateResult(open = true, transmit = samples.copyOf())
        }

        if (open && nowMs < hangUntil) {
            return GateResult(open = true, transmit = samples.copyOf())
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

/** Linux CTCSS Goertzel block detector (internal/audio/ctcss.go). */
class CtcssDetector(toneHz: Double, sampleRate: Int) : Detector {
    private val coeff = 2.0 * cos(2.0 * PI * toneHz / sampleRate)
    private val thresh = 0.17
    private val hyst = 0.11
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

/** Linux DCS Golay correlator (internal/audio/dcs.go). */
class DcsDetector(code: String, sampleRate: Int) : Detector {
    private val bits: DoubleArray
    private val samplesPerBit = sampleRate / 134.4
    private val thresh = 0.35
    private val window: DoubleArray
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

/** Linux carrier squelch for tone_type none. */
class CarrierSquelch(sampleRate: Int) : Detector {
    private val thresh = 0.018
    private val hyst = 0.012
    private val needHits = 2
    private val needMiss = 3
    private val block = max(160, sampleRate / 20)
    private var open = false
    private var hits = 0
    private var misses = 0
    private var n = 0
    private var total = 0.0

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
