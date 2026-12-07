package us.copix.meshrelay.feeder.audio

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Complex FM demodulator for one NFM channel extracted from an IQ stream.
 * Input IQ is interleaved float I,Q at [sampleRate]. Output is mono PCM at [audioRate].
 */
class NfmDemod(
    private val sampleRate: Double,
    private val audioRate: Int = 16000,
    private val channelOffsetHz: Double,
) {
    private var loPhase = 0.0
    private var prevI = 1.0
    private var prevQ = 0.0
    private var audioAcc = 0.0
    private val decim = (sampleRate / audioRate).coerceAtLeast(1.0)
    private val out = ArrayDeque<Float>()

    fun processIq(iq: FloatArray): FloatArray {
        out.clear()
        var i = 0
        while (i + 1 < iq.size) {
            val si = iq[i].toDouble()
            val sq = iq[i + 1].toDouble()
            i += 2

            val loI = cos(loPhase)
            val loQ = sin(loPhase)
            loPhase += 2.0 * Math.PI * channelOffsetHz / sampleRate
            if (loPhase > Math.PI * 2) loPhase -= Math.PI * 2

            // Mix to baseband.
            val bi = si * loI + sq * loQ
            val bq = sq * loI - si * loQ

            // Polar discriminator.
            val det = atan2(prevI * bq - prevQ * bi, prevI * bi + prevQ * bq)
            prevI = bi
            prevQ = bq

            audioAcc += 1.0
            if (audioAcc >= decim) {
                audioAcc -= decim
                out.addLast(det.toFloat().coerceIn(-1f, 1f))
            }
        }
        return out.toFloatArray()
    }
}

class MultiChannelNfm(
    sampleRate: Double,
    audioRate: Int,
    channelOffsetsHz: Map<String, Double>,
) {
    private val demods = channelOffsetsHz.mapValues { (_, off) ->
        NfmDemod(sampleRate, audioRate, off)
    }

    fun process(iq: FloatArray): Map<String, FloatArray> =
        demods.mapValues { (_, d) -> d.processIq(iq) }
}
