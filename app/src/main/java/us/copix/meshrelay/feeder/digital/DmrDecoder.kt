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
)

/**
 * Conventional DMR helper over wideband IQ.
 *
 * Current native path is a stub (no AMBE/JMBE). We mix to the digital channel offset and
 * report energy honestly so Live does not invent talkgroups. Real TG decode comes later.
 */
class DmrDecoder {
    fun scanAtOffset(
        iq: FloatArray,
        sampleRate: Double,
        offsetHz: Double,
        routes: List<Pair<String, String>>, // talkgroup to channelId unused until decoder lands
    ): DmrScanResult {
        if (iq.size < 1024) {
            return DmrScanResult(detail = "DMR stub · waiting for IQ")
        }
        val energy = channelEnergy(iq, sampleRate, offsetHz)
        // Keep a very light native probe for bring-up, but do not invent talkgroup traffic.
        val hits = try {
            nativeScan(iq, sampleRate)
        } catch (_: UnsatisfiedLinkError) {
            IntArray(0)
        }
        val detail = when {
            energy < 0.02 -> "DMR · quiet on channel"
            hits.isNotEmpty() -> "DMR stub · RF energy seen (no TG decode yet)"
            else -> "DMR stub · energy ${"%.3f".format(energy)} (no TG decode yet)"
        }
        return DmrScanResult(calls = emptyList(), channelEnergy = energy, detail = detail)
    }

    private fun channelEnergy(iq: FloatArray, sampleRate: Double, offsetHz: Double): Double {
        var phase = 0.0
        var e = 0.0
        var n = 0
        var prevI = 0.0
        var prevQ = 0.0
        var i = 0
        while (i + 1 < iq.size) {
            val si = iq[i].toDouble()
            val sq = iq[i + 1].toDouble()
            i += 2
            val loI = cos(phase)
            val loQ = sin(phase)
            phase += 2.0 * Math.PI * offsetHz / sampleRate
            val bi = si * loI + sq * loQ
            val bq = sq * loI - si * loQ
            // Cheap FM magnitude proxy after mix.
            val det = atan2(prevI * bq - prevQ * bi, prevI * bi + prevQ * bq)
            prevI = bi
            prevQ = bq
            e += kotlin.math.abs(det)
            n++
        }
        return if (n == 0) 0.0 else e / n
    }

    private external fun nativeScan(iq: FloatArray, sampleRate: Double): IntArray

    companion object {
        init {
            try {
                System.loadLibrary("meshrelay_native")
            } catch (_: UnsatisfiedLinkError) {
            }
        }
    }
}
