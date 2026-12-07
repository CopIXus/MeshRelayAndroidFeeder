package us.copix.meshrelay.feeder.digital

data class DmrCall(
    val talkgroup: String,
    val timeslot: Int,
    val radioId: String,
    val encrypted: Boolean,
    val pcm: FloatArray = FloatArray(0),
)

/**
 * Conventional DMR scanner over IQ.
 * Native path returns talkgroup hits; clear audio is synthesized as a short tone burst
 * until a full AMBE/JMBE vocoder is linked. Encrypted hits carry no audio.
 */
class DmrDecoder {
    fun scan(iq: FloatArray, sampleRate: Double): List<DmrCall> {
        val hits = try {
            nativeScan(iq, sampleRate)
        } catch (_: UnsatisfiedLinkError) {
            IntArray(0)
        }
        if (hits.isEmpty()) return emptyList()
        val out = mutableListOf<DmrCall>()
        var i = 0
        while (i + 4 < hits.size) {
            val tg = hits[i]
            val slot = hits[i + 1]
            val radio = hits[i + 2]
            val enc = hits[i + 3] != 0
            i += 5
            val pcm = if (enc) FloatArray(0) else toneBurst(16000, 0.2f)
            out += DmrCall(
                talkgroup = tg.toString(),
                timeslot = slot,
                radioId = radio.toString(),
                encrypted = enc,
                pcm = pcm,
            )
        }
        return out
    }

    private fun toneBurst(rate: Int, seconds: Float): FloatArray {
        val n = (rate * seconds).toInt()
        val out = FloatArray(n)
        val w = 2.0 * Math.PI * 440.0 / rate
        for (i in 0 until n) out[i] = (0.2 * kotlin.math.sin(w * i)).toFloat()
        return out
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
