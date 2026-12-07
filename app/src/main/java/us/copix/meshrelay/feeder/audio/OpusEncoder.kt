package us.copix.meshrelay.feeder.audio

class OpusEncoder(private val sampleRate: Int = 16000) {
    fun encode(pcm: FloatArray): ByteArray {
        return try {
            nativeEncode(pcm, sampleRate)
        } catch (_: UnsatisfiedLinkError) {
            // JVM unit-test / host fallback: raw PCM16
            val out = ByteArray(pcm.size * 2)
            for (i in pcm.indices) {
                val v = (pcm[i] * 32767f).toInt().coerceIn(-32768, 32767)
                out[i * 2] = (v and 0xff).toByte()
                out[i * 2 + 1] = ((v shr 8) and 0xff).toByte()
            }
            out
        }
    }

    private external fun nativeEncode(pcm: FloatArray, sampleRate: Int): ByteArray

    companion object {
        init {
            try {
                System.loadLibrary("meshrelay_native")
            } catch (_: UnsatisfiedLinkError) {
            }
        }
    }
}

object NativeAudio {
    external fun nativeVersion(): String

    init {
        try {
            System.loadLibrary("meshrelay_native")
        } catch (_: UnsatisfiedLinkError) {
        }
    }
}
