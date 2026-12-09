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
            val rows = unpackDmrNative(pack)
            if (rows.isEmpty()) return idle("DMR idle")
            val sync = rows.any { it.sync }
            val counters = stats()
            val voiced = rows.filter { it.pcm.isNotEmpty() || it.encrypted || it.talkgroup != 0 }
            if (!sync && voiced.isEmpty()) {
                return idle("DMR idle", counters)
            }
            val unknownTg = voiced.filter { it.talkgroup == 0 && it.pcm.isNotEmpty() }
            val routedVoice = voiced.filter { it.talkgroup != 0 && (it.pcm.isNotEmpty() || it.encrypted) }
            val calls = routedVoice.map { row ->
                DmrCall(
                    talkgroup = row.talkgroup.toString(),
                    timeslot = row.timeslot,
                    radioId = row.radioId.toString(),
                    encrypted = row.encrypted,
                    pcm = if (row.encrypted) FloatArray(0) else row.pcm,
                    voiceErrs = row.voiceErrs,
                )
            }
            val primary = routedVoice.maxByOrNull { if (it.encrypted) 0 else it.pcm.size }
            val unrouted = primary != null && routes.none { routeMatches(it.first, primary.talkgroup) }
            val errs = routedVoice.sumOf { it.voiceErrs }
            val detail = when {
                unknownTg.isNotEmpty() && primary == null ->
                    "DMR voice, talkgroup unknown (${unknownTg.sumOf { it.pcm.size } * 1000 / 16000} ms)"
                primary == null && sync -> "DMR sync · assembling voice"
                primary == null -> "DMR idle"
                primary.encrypted -> "DMR TG${primary.talkgroup} encrypted · voice held"
                errs > (primary.pcm.size / 320) * 3 -> "DMR TG${primary.talkgroup} noisy"
                else -> "DMR TG${primary.talkgroup} clear"
            }
            DmrScanResult(
                calls = calls,
                channelEnergy = if (sync || calls.isNotEmpty() || unknownTg.isNotEmpty()) 1.0 else 0.0,
                detail = detail + if (unrouted) " (unrouted TG)" else "",
                sync = sync || calls.isNotEmpty() || unknownTg.isNotEmpty(),
                counters = counters,
                unknownTgVoiceMs = unknownTg.sumOf { it.pcm.size.toLong() * 1000 / 16000 },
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

    fun stats(): DmrCounters {
        return try {
            val raw = nativeStats() ?: return DmrCounters()
            DmrCounters(
                syncCount = raw.getOrElse(0) { 0 }.toLong(),
                lcHits = raw.getOrElse(1) { 0 }.toLong(),
                voiceErrs = raw.getOrElse(2) { 0 }.toLong(),
                sliceRejects = raw.getOrElse(3) { 0 }.toLong(),
                voiceSyncCount = raw.getOrElse(4) { 0 }.toLong(),
                dataSyncCount = raw.getOrElse(5) { 0 }.toLong(),
                framesSynth = raw.getOrElse(6) { 0 }.toLong(),
                meanSliceErr = raw.getOrElse(7) { 0 } / 1000.0,
                syncSpacingErr = raw.getOrElse(8) { 0 } / 100.0,
                freqOffsetHz = raw.getOrElse(9) { 0 }.toDouble(),
                unknownTgVoiceMs = raw.getOrElse(10) { 0 }.toLong(),
                rfDb = raw.getOrElse(11) { -990 } / 10.0,
            )
        } catch (_: UnsatisfiedLinkError) {
            DmrCounters()
        } catch (_: Exception) {
            DmrCounters()
        }
    }

    private fun idle(detail: String, counters: DmrCounters = DmrCounters()) =
        DmrScanResult(detail = detail, counters = counters)

    private external fun nativeProcess(
        iq: FloatArray,
        sampleRate: Double,
        offsetHz: Double,
    ): Array<Any>?

    private external fun nativeStats(): IntArray?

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
    val voiceErrs: Int = 0,
)

/** One timeslot row from the native decoder. Meta stride is 7 ints per row. */
internal data class DmrNativeRow(
    val talkgroup: Int,
    val timeslot: Int,
    val radioId: Int,
    val encrypted: Boolean,
    val sync: Boolean,
    val pcm: FloatArray,
    val voiceErrs: Int,
)

internal fun unpackDmrNative(pack: Array<Any>): List<DmrNativeRow> {
    val meta = pack.getOrNull(0) as? IntArray ?: return emptyList()
    val stride = when {
        meta.size >= 7 && meta.size % 7 == 0 -> 7
        meta.size >= 6 && meta.size % 6 == 0 -> 6
        else -> return emptyList()
    }
    val rows = meta.size / stride
    return (0 until rows).map { r ->
        val base = r * stride
        DmrNativeRow(
            talkgroup = meta[base],
            timeslot = meta[base + 1],
            radioId = meta[base + 2],
            encrypted = meta[base + 3] != 0,
            sync = meta[base + 4] != 0,
            pcm = pack.getOrNull(1 + r) as? FloatArray ?: FloatArray(0),
            voiceErrs = if (stride >= 7) meta[base + 6] else 0,
        )
    }
}

/** "TG1", "tg 4", and "1" all match talkgroup 1. Same rule as the Linux feeder. */
internal fun talkgroupKey(raw: String): String {
    var s = raw.trim().uppercase()
    if (s.startsWith("TALKGROUP")) s = s.removePrefix("TALKGROUP")
    if (s.startsWith("TG")) s = s.removePrefix("TG")
    return s.trim()
}

internal fun routeMatches(routeTalkgroup: String, decodedTalkgroup: Int): Boolean {
    if (decodedTalkgroup <= 0) return false
    return talkgroupKey(routeTalkgroup) == decodedTalkgroup.toString()
}

data class DmrCounters(
    val syncCount: Long = 0,
    val lcHits: Long = 0,
    val voiceErrs: Long = 0,
    val sliceRejects: Long = 0,
    val voiceSyncCount: Long = 0,
    val dataSyncCount: Long = 0,
    val framesSynth: Long = 0,
    val meanSliceErr: Double = 0.0,
    val syncSpacingErr: Double = 0.0,
    val freqOffsetHz: Double = 0.0,
    val unknownTgVoiceMs: Long = 0,
    val rfDb: Double = -99.0,
)

data class DmrScanResult(
    val calls: List<DmrCall> = emptyList(),
    val channelEnergy: Double = 0.0,
    val detail: String = "",
    val sync: Boolean = false,
    val counters: DmrCounters = DmrCounters(),
    val unknownTgVoiceMs: Long = 0,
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
