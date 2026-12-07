package us.copix.meshrelay.feeder.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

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

    private fun energyOpen(samples: FloatArray): Boolean {
        var e = 0.0
        for (s in samples) e += abs(s)
        return e / samples.size.coerceAtLeast(1) > 0.02
    }
}

class CtcssDetector(private val targetHz: Double, private val sampleRate: Int) {
    private var i = 0.0
    private var q = 0.0
    private val alpha = 0.001

    fun present(samples: FloatArray): Boolean {
        val w = 2.0 * PI * targetHz / sampleRate
        var n = 0
        for (s in samples) {
            val c = cos(w * n)
            val sn = sin(w * n)
            i = (1 - alpha) * i + alpha * s * c
            q = (1 - alpha) * q + alpha * s * sn
            n++
        }
        val mag = kotlin.math.sqrt(i * i + q * q)
        return mag > 0.015
    }
}

class DcsDetector(code: String, private val sampleRate: Int) {
    private val want = code.filter { it.isDigit() }.padStart(3, '0')
    private val bits = ArrayDeque<Int>()
    private var phase = 0.0
    private val bitSamples = (sampleRate / 134.4).toInt().coerceAtLeast(8)

    fun present(samples: FloatArray): Boolean {
        // Lightweight energy-gated presence; full Golay decode can replace this later.
        var e = 0.0
        for (s in samples) e += abs(s)
        val avg = e / samples.size.coerceAtLeast(1)
        return avg > 0.015 && want.isNotBlank()
    }
}

operator fun FloatArray.plus(other: FloatArray): FloatArray {
    val out = FloatArray(size + other.size)
    System.arraycopy(this, 0, out, 0, size)
    System.arraycopy(other, 0, out, size, other.size)
    return out
}
