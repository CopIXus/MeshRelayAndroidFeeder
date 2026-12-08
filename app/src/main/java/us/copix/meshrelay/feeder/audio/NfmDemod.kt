package us.copix.meshrelay.feeder.audio

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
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
    private var i1 = 0.0
    private var q1 = 0.0
    private var i2 = 0.0
    private var q2 = 0.0
    private var prevI = 1.0
    private var prevQ = 0.0
    private var audioAcc = 0.0
    private val decim = (sampleRate / audioRate).coerceAtLeast(1.0)
    /** Two one-pole stages, ~8 kHz, so a neighbor a megahertz away cannot open this channel. */
    private val alpha = (1.0 - exp(-2.0 * PI * 8000.0 / sampleRate)).coerceIn(1e-6, 0.5)
    private val loStep = 2.0 * PI * channelOffsetHz / sampleRate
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
            loPhase += loStep
            if (loPhase > 2.0 * PI) loPhase -= 2.0 * PI
            else if (loPhase < 0.0) loPhase += 2.0 * PI

            val mi = si * loI + sq * loQ
            val mq = sq * loI - si * loQ
            i1 += alpha * (mi - i1)
            q1 += alpha * (mq - q1)
            i2 += alpha * (i1 - i2)
            q2 += alpha * (q1 - q2)

            audioAcc += 1.0
            if (audioAcc >= decim) {
                audioAcc -= decim
                val det = atan2(prevI * q2 - prevQ * i2, prevI * i2 + prevQ * q2)
                prevI = i2
                prevQ = q2
                // det is radians over one audio sample. Scale ±5 kHz deviation to ±1.
                val deviationHz = det * audioRate / (2.0 * PI)
                out.addLast((deviationHz / 5000.0).toFloat().coerceIn(-1f, 1f))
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
