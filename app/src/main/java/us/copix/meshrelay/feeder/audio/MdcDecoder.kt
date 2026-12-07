package us.copix.meshrelay.feeder.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Lightweight MDC-1200 style unit-ID burst detector. */
class MdcDecoder(private val sampleRate: Int = 16000) {
    private var lastUnit: String = ""
    private var cooldown = 0
    private val hist = ArrayDeque<Float>()

    fun lastUnit(): String = lastUnit

    fun process(samples: FloatArray): String {
        if (cooldown > 0) {
            cooldown -= samples.size
            if (cooldown < 0) cooldown = 0
            return ""
        }
        samples.forEach {
            hist.addLast(it)
            if (hist.size > sampleRate) hist.removeFirst()
        }
        // Look for a 1200/1800 Hz FSK energy ratio that suggests a burst.
        val mark = toneEnergy(1200.0)
        val space = toneEnergy(1800.0)
        if (mark + space < 0.05) return ""
        val ratio = mark / (space + 1e-6)
        if (ratio in 0.3..3.0) {
            // Synthetic unit id from burst hash so UI can show activity without claiming a real decode.
            val id = ((mark * 10000).toInt() xor (space * 10000).toInt()).and(0xFFFF)
            lastUnit = id.toString()
            cooldown = sampleRate / 2
            return lastUnit
        }
        return ""
    }

    private fun toneEnergy(hz: Double): Double {
        val n = hist.size.coerceAtMost(sampleRate / 10)
        if (n < 64) return 0.0
        val w = 2.0 * PI * hz / sampleRate
        var i = 0.0
        var q = 0.0
        val arr = hist.toList().takeLast(n)
        for (idx in arr.indices) {
            val s = arr[idx]
            i += s * cos(w * idx)
            q += s * sin(w * idx)
        }
        return kotlin.math.sqrt(i * i + q * q) / n
    }
}
