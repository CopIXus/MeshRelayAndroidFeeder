package us.copix.meshrelay.feeder.digital

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

data class DmrCall(
    val talkgroup: String,
    val timeslot: Int,
    val radioId: String,
    val encrypted: Boolean,
    val pcm: FloatArray = FloatArray(0),
)

data class DmrScanResult(
    val calls: List<DmrCall> = emptyList(),
    val channelEnergy: Double = 0.0,
    val detail: String = "",
    val sync: Boolean = false,
)

/**
 * Conventional DMR helper over wideband IQ.
 *
 * Current native path is a stub (no AMBE/JMBE). We mix to the digital channel offset and
 * report energy honestly so Live does not invent talkgroups. Real TG decode comes later.
 */
class DmrDecoder {
    private val sync = DmrSync()

    fun scanAtOffset(
        iq: FloatArray,
        sampleRate: Double,
        offsetHz: Double,
        routes: List<Pair<String, String>>, // talkgroup to channelId unused until decoder lands
    ): DmrScanResult {
        if (iq.size < 1024) {
            return DmrScanResult(detail = "DMR stub · waiting for IQ")
        }
        val heard = sync.feed(iq, sampleRate, offsetHz)
        val detail = if (heard) {
            "DMR sync heard. Voice audio is not decoded (AMBE)."
        } else {
            "DMR idle. The bar lights when a radio transmits. Voice audio is not decoded (AMBE)."
        }
        return DmrScanResult(calls = emptyList(), channelEnergy = if (heard) 1.0 else 0.0, detail = detail, sync = heard)
    }

}

/**
 * Conventional DMR 4FSK sync detector. Finds the voice sync words so the
 * channel bar lights on a real transmission. AMBE voice payload is not decoded.
 */
internal class DmrSync {
    private var lo = 0.0
    private var acc = 0.0
    private var prevI = 0.0
    private var prevQ = 0.0
    private var bucket = 0.0
    private var bucketN = 0
    private val dibits = ArrayDeque<Int>()

    fun feed(iq: FloatArray, sampleRate: Double, offsetHz: Double): Boolean {
        val step = 2.0 * kotlin.math.PI * offsetHz / sampleRate
        val decim = (sampleRate / SYMBOL_HZ / 10.0).coerceAtLeast(1.0)
        var hit = false
        var i = 0
        while (i + 1 < iq.size) {
            val si = iq[i].toDouble()
            val sq = iq[i + 1].toDouble()
            i += 2
            val loI = cos(lo)
            val loQ = sin(lo)
            lo += step
            if (lo > 2 * kotlin.math.PI) lo -= 2 * kotlin.math.PI
            val bi = si * loI + sq * loQ
            val bq = sq * loI - si * loQ
            val det = atan2(prevI * bq - prevQ * bi, prevI * bi + prevQ * bq)
            prevI = bi
            prevQ = bq
            val hz = det * sampleRate / (2.0 * kotlin.math.PI)
            acc += 1.0
            if (acc < decim) continue
            acc -= decim
            bucket += hz
            bucketN++
            if (bucketN >= 10) {
                val sym = quantize(bucket / bucketN)
                bucket = 0.0
                bucketN = 0
                dibits.addLast(sym)
                while (dibits.size > 24) dibits.removeFirst()
                if (dibits.size == 24 && matchesSync()) hit = true
            }
        }
        return hit
    }

    private fun matchesSync(): Boolean {
        for (pattern in PATTERNS) {
            var score = 0
            var inv = 0
            for (n in 0 until 24) {
                val got = dibits.elementAt(n)
                if (got == pattern[n]) score++
                if ((3 - got) == pattern[n]) inv++
            }
            if (score >= 18 || inv >= 18) return true
        }
        return false
    }

    private fun quantize(hz: Double): Int = when {
        hz >= 1296.0 -> 1
        hz >= 0.0 -> 0
        hz >= -1296.0 -> 2
        else -> 3
    }

    companion object {
        private const val SYMBOL_HZ = 4800.0
        private val PATTERNS = arrayOf(
            dibits(0x755FD7DF75F7L),
            dibits(0xD5D7F77FD757L),
            dibits(0xDFF57D75DF5DL),
            dibits(0x7F7D5DD57DFDL),
        )

        private fun dibits(pattern: Long): IntArray = IntArray(24) { i ->
            ((pattern shr ((23 - i) * 2)) and 3L).toInt()
        }
    }
}
