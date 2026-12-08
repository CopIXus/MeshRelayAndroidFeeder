package us.copix.meshrelay.feeder.digital

/**
 * Conventional DMR over wideband IQ: NDK 4FSK + sync/BPTC/EMB front end calling mbelib
 * for clear AMBE+2 voice. Encrypted bursts stay silent and labeled encrypted.
 */
class DmrDecoder {
    fun scanAtOffset(
        iq: FloatArray,
        sampleRate: Double,
        offsetHz: Double,
        routes: List<Pair<String, String>>,
    ): DmrScanResult {
        if (iq.size < 1024) {
            return DmrScanResult(detail = "DMR · waiting for IQ")
        }
        return try {
            val pack = nativeProcess(iq, sampleRate, offsetHz) ?: return idle("DMR idle")
            if (pack.size < 2) return idle("DMR idle")
            val meta = pack[0] as? IntArray ?: return idle("DMR idle")
            @Suppress("UNCHECKED_CAST")
            val pcm = pack[1] as? FloatArray ?: FloatArray(0)
            val talkgroup = meta.getOrElse(0) { 0 }
            val timeslot = meta.getOrElse(1) { 1 }
            val radioId = meta.getOrElse(2) { 0 }
            val encrypted = meta.getOrElse(3) { 0 } != 0
            val sync = meta.getOrElse(4) { 0 } != 0
            if (!sync && talkgroup == 0 && pcm.isEmpty()) {
                return idle("DMR idle. The bar lights when a radio transmits.")
            }
            val tgStr = talkgroup.toString()
            val routed = routes.any { it.first == tgStr || it.first == talkgroup.toString() }
            val calls = when {
                encrypted -> listOf(
                    DmrCall(
                        talkgroup = tgStr,
                        timeslot = timeslot,
                        radioId = radioId.toString(),
                        encrypted = true,
                        pcm = FloatArray(0),
                    )
                )
                pcm.isNotEmpty() && talkgroup > 0 -> listOf(
                    DmrCall(
                        talkgroup = tgStr,
                        timeslot = timeslot,
                        radioId = radioId.toString(),
                        encrypted = false,
                        pcm = pcm,
                    )
                )
                else -> emptyList()
            }
            val detail = when {
                encrypted -> "DMR TG$tgStr encrypted · voice held"
                pcm.isNotEmpty() -> "DMR TG$tgStr clear · mbelib voice"
                sync -> "DMR sync · assembling voice"
                else -> "DMR idle"
            }
            DmrScanResult(
                calls = calls,
                channelEnergy = if (sync || pcm.isNotEmpty()) 1.0 else 0.0,
                detail = detail + if (!routed && talkgroup > 0) " (unrouted TG)" else "",
                sync = sync || pcm.isNotEmpty() || encrypted,
            )
        } catch (_: UnsatisfiedLinkError) {
            // Host tests: sync-only Kotlin fallback
            val heard = fallbackSync.feed(iq, sampleRate, offsetHz)
            DmrScanResult(
                calls = emptyList(),
                channelEnergy = if (heard) 1.0 else 0.0,
                detail = if (heard) "DMR sync (host fallback, no mbelib)" else "DMR idle",
                sync = heard,
            )
        }
    }

    private fun idle(detail: String) = DmrScanResult(detail = detail)

    private external fun nativeProcess(
        iq: FloatArray,
        sampleRate: Double,
        offsetHz: Double,
    ): Array<Any>?

    companion object {
        private val fallbackSync = DmrSync()

        init {
            try {
                System.loadLibrary("meshrelay_native")
            } catch (_: UnsatisfiedLinkError) {
            }
        }
    }
}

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

/** Host-only sync detector when JNI is unavailable. */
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
            val loI = kotlin.math.cos(lo)
            val loQ = kotlin.math.sin(lo)
            lo += step
            if (lo > 2 * kotlin.math.PI) lo -= 2 * kotlin.math.PI
            val bi = si * loI + sq * loQ
            val bq = sq * loI - si * loQ
            val det = kotlin.math.atan2(prevI * bq - prevQ * bi, prevI * bi + prevQ * bq)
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
