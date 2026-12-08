package us.copix.meshrelay.feeder.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class GateResult(
    val open: Boolean,
    val transmit: FloatArray = FloatArray(0),
    val endTalk: Boolean = false,
)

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
    private var presentStreak = 0
    private var absentStreak = 0
    private val openNeed = 3
    private val closeNeed = 2
    private val prerollSamples = (sampleRate * prerollMs / 1000).coerceAtLeast(0)
    private val buf = ArrayDeque<Float>()
    private val ctcss = if (toneType == "ctcss" && toneHz > 0) CtcssDetector(toneHz, sampleRate) else null
    private val dcs = if (toneType == "dcs" && dcsCode.isNotBlank()) DcsDetector(dcsCode, sampleRate) else null

    fun process(samples: FloatArray, nowMs: Long = System.currentTimeMillis()): GateResult {
        val tone = when {
            toneType == "none" || toneType.isBlank() -> energyOpen(samples)
            ctcss != null -> ctcss.present(samples)
            dcs != null -> dcs.present(samples)
            else -> energyOpen(samples)
        }

        if (tone) {
            presentStreak++
            absentStreak = 0
        } else {
            absentStreak++
            presentStreak = 0
        }

        if (prerollSamples > 0) {
            samples.forEach { buf.addLast(it) }
            while (buf.size > prerollSamples) buf.removeFirst()
        }

        val wasOpen = open
        if (presentStreak >= openNeed) {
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

        if (open && nowMs < hangUntil && absentStreak < closeNeed * 4) {
            return GateResult(open = true, transmit = samples.copyOf())
        }

        val end = wasOpen && open && absentStreak >= closeNeed
        if (end || (!tone && nowMs >= hangUntil)) {
            open = false
            return GateResult(open = false, endTalk = wasOpen)
        }
        return GateResult(open = open, transmit = if (open) samples.copyOf() else FloatArray(0))
    }

    fun isOpen(): Boolean = open

    private fun energyOpen(samples: FloatArray): Boolean {
        var e = 0.0
        for (s in samples) e += abs(s)
        return e / samples.size.coerceAtLeast(1) > 0.04
    }
}

class CtcssDetector(private val targetHz: Double, private val sampleRate: Int) {
    private var i = 0.0
    private var q = 0.0
    private var n = 0
    private val alpha = 0.002

    fun present(samples: FloatArray): Boolean {
        val w = 2.0 * PI * targetHz / sampleRate
        for (s in samples) {
            val c = cos(w * n)
            val sn = sin(w * n)
            i = (1 - alpha) * i + alpha * s * c
            q = (1 - alpha) * q + alpha * s * sn
            n++
        }
        val mag = sqrt(i * i + q * q)
        var e = 0.0
        for (s in samples) e += abs(s)
        e /= samples.size.coerceAtLeast(1)
        // CTCSS deviation is about a tenth of voice. A 500 Hz tone is ~0.1 full scale,
        // so the correlator settles near 0.05. Do not compare that to one tiny chunk.
        return mag > 0.02 && (samples.size < 32 || mag > e * 0.15)
    }
}

class DcsDetector(code: String, private val sampleRate: Int) {
    private val want = code.filter { it.isDigit() }.padStart(3, '0')
    private val bits = ArrayDeque<Int>()
    private var phase = 0.0
    private val bitSamples = (sampleRate / 134.4).toInt().coerceAtLeast(8)

    fun present(samples: FloatArray): Boolean {
        // Lightweight presence: require a stable low-frequency component near DCS mark/space,
        // not a full Golay decode. Still stricter than raw energy.
        var lo = 0.0
        var hi = 0.0
        var n = 0
        val wLo = 2.0 * PI * 100.0 / sampleRate
        val wHi = 2.0 * PI * 200.0 / sampleRate
        for (s in samples) {
            lo += abs(s * cos(wLo * n))
            hi += abs(s * cos(wHi * n))
            n++
            phase += 1.0
            if (phase >= bitSamples) {
                bits.addLast(if (lo > hi) 1 else 0)
                while (bits.size > 23) bits.removeFirst()
                phase = 0.0
                lo = 0.0
                hi = 0.0
            }
        }
        if (bits.size < 12) return false
        // Accept only when bit stream is not nearly all 0 or all 1 (noise).
        val ones = bits.count { it == 1 }
        return ones in (bits.size / 4)..(bits.size * 3 / 4) && want.isNotBlank()
    }
}
