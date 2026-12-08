package us.copix.meshrelay.feeder.audio

/**
 * 20 ms Opus frames via NDK libopus into the secure MRS1 client.
 * nativeEncode returns zero or more concatenated Opus packets (no OPS1 stub header).
 */
class OpusEncoder(private val sampleRate: Int = 16000) {
    private val frameSamples = (sampleRate / 50).coerceAtLeast(1) // 20 ms
    private val pending = ArrayDeque<Float>()

    fun encode(pcm: FloatArray): ByteArray {
        return try {
            // Native buffers incomplete frames and emits only full 20 ms Opus packets.
            nativeEncode(pcm, sampleRate)
        } catch (_: UnsatisfiedLinkError) {
            // JVM unit-test fallback: still emit 20 ms PCM16 chunks (not Opus).
            for (s in pcm) pending.addLast(s)
            val out = ArrayList<Byte>()
            while (pending.size >= frameSamples) {
                for (i in 0 until frameSamples) {
                    val v = (pending.removeFirst() * 32767f).toInt().coerceIn(-32768, 32767)
                    out.add((v and 0xff).toByte())
                    out.add(((v shr 8) and 0xff).toByte())
                }
            }
            out.toByteArray()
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
