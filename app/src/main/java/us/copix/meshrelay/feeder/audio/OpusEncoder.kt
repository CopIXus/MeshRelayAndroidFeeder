package us.copix.meshrelay.feeder.audio

/**
 * 20 ms Opus frames via NDK libopus into the secure MRS1 client.
 * [encode] returns one raw Opus packet per complete 20 ms frame (no OPS1 stub header),
 * matching the Linux feeder's one-AUDIO_OPUS-per-frame cadence.
 */
class OpusEncoder(private val sampleRate: Int = 16000) {
    private val frameSamples = (sampleRate / 50).coerceAtLeast(1) // 20 ms
    private val pending = ArrayDeque<Float>()

    fun encode(pcm: FloatArray): List<ByteArray> {
        return try {
            // Native buffers incomplete frames and emits only full 20 ms Opus packets.
            nativeEncodeEach(pcm, sampleRate).toList()
        } catch (_: UnsatisfiedLinkError) {
            // JVM unit-test fallback: still emit 20 ms PCM16 chunks (not Opus).
            for (s in pcm) pending.addLast(s)
            val frames = ArrayList<ByteArray>()
            while (pending.size >= frameSamples) {
                val out = ByteArray(frameSamples * 2)
                for (i in 0 until frameSamples) {
                    val v = (pending.removeFirst() * 32767f).toInt().coerceIn(-32768, 32767)
                    out[2 * i] = (v and 0xff).toByte()
                    out[2 * i + 1] = ((v shr 8) and 0xff).toByte()
                }
                frames += out
            }
            frames
        }
    }

    private external fun nativeEncodeEach(pcm: FloatArray, sampleRate: Int): Array<ByteArray>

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
