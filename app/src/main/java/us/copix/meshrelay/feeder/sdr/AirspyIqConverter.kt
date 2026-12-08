package us.copix.meshrelay.feeder.sdr

import java.nio.ByteBuffer

/**
 * Native libairspy-equivalent conversion of raw real ADC words (2x the IQ rate, IF at fs/4)
 * into interleaved float IQ at the advertised Airspy sample rate.
 */
class AirspyIqConverter {
    private var handle: Long = nativeCreate()

    /** Converts [bytes] of [raw] (direct buffer) into [out]; returns floats written. */
    fun convert(raw: ByteBuffer, bytes: Int, out: FloatArray): Int =
        if (handle == 0L) 0 else nativeConvert(handle, raw, bytes, out)

    fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    protected fun finalize() {
        close()
    }

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeConvert(handle: Long, raw: ByteBuffer, bytes: Int, out: FloatArray): Int

    companion object {
        init {
            try {
                System.loadLibrary("meshrelay_native")
            } catch (_: UnsatisfiedLinkError) {
            }
        }
    }
}
