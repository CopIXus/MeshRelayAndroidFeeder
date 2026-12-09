package us.copix.meshrelay.feeder.audio

/**
 * NDK FFT channelizer: one shared FFT of the Airspy IQ stream, then NFM discriminate
 * or AM envelope only the bins for each analog channel, low-pass ~8 kHz, resample to 16 kHz.
 * Replaces the per-channel one-pole path previously in [NfmDemod].
 */
class FftChannelizer(
    private val sampleRate: Double,
    private val audioRate: Int,
    channelOffsetsHz: Map<String, Double>,
    channelModes: Map<String, String> = emptyMap(),
) {
    private val channelIds: List<String> = channelOffsetsHz.keys.toList()
    private var handle: Long = 0L

    init {
        handle = nativeCreate(sampleRate, audioRate, channelIds.size)
        channelIds.forEachIndexed { idx, id ->
            val mode = if (channelModes[id].orEmpty().equals("AM", ignoreCase = true)) 1 else 0
            nativeSetChannel(handle, idx, channelOffsetsHz[id] ?: 0.0, mode)
        }
    }

    fun process(iq: FloatArray): Map<String, FloatArray> {
        if (handle == 0L || channelIds.isEmpty()) return emptyMap()
        val arrays = nativeProcess(handle, iq) ?: return emptyMap()
        val out = LinkedHashMap<String, FloatArray>(channelIds.size)
        for (i in channelIds.indices) {
            val pcm = if (i < arrays.size) arrays[i] else FloatArray(0)
            out[channelIds[i]] = pcm
        }
        return out
    }

    /** dB above noise floor per channel id; missing when slot inactive. */
    fun rfLevels(): Map<String, Double> {
        if (handle == 0L || channelIds.isEmpty()) return emptyMap()
        val raw = try {
            nativeRfLevels(handle) ?: return emptyMap()
        } catch (_: UnsatisfiedLinkError) {
            return emptyMap()
        }
        val out = LinkedHashMap<String, Double>(channelIds.size)
        for (i in channelIds.indices) {
            if (i >= raw.size) break
            val v = raw[i]
            if (!v.isNaN()) out[channelIds[i]] = (Math.round(v * 10.0) / 10.0)
        }
        return out
    }

    fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    protected fun finalize() {
        close()
    }

    private external fun nativeCreate(sampleRate: Double, audioRate: Int, maxChannels: Int): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeSetChannel(handle: Long, index: Int, offsetHz: Double, mode: Int)
    private external fun nativeProcess(handle: Long, iq: FloatArray): Array<FloatArray>?
    private external fun nativeRfLevels(handle: Long): FloatArray?

    companion object {
        init {
            try {
                System.loadLibrary("meshrelay_native")
            } catch (_: UnsatisfiedLinkError) {
            }
        }
    }
}

/**
 * Fallback multi-channel NFM used only when the native library failed to load.
 * Production path is [FftChannelizer]. AM falls back to empty audio without native.
 */
class MultiChannelNfm(
    sampleRate: Double,
    audioRate: Int,
    channelOffsetsHz: Map<String, Double>,
    channelModes: Map<String, String> = emptyMap(),
) {
    private val native: FftChannelizer? = try {
        FftChannelizer(sampleRate, audioRate, channelOffsetsHz, channelModes)
    } catch (_: Throwable) {
        null
    }
    private val demods = if (native == null) {
        channelOffsetsHz.mapValues { (id, off) ->
            // Kotlin fallback is NFM-only; AM needs the native envelope path.
            if (channelModes[id].orEmpty().equals("AM", ignoreCase = true)) null
            else NfmDemod(sampleRate, audioRate, off)
        }
    } else emptyMap()

    fun process(iq: FloatArray): Map<String, FloatArray> {
        native?.let { return it.process(iq) }
        return demods.mapValues { (_, d) -> d?.processIq(iq) ?: FloatArray(0) }
    }

    fun rfLevels(): Map<String, Double> = native?.rfLevels().orEmpty()

    fun close() {
        native?.close()
    }
}
