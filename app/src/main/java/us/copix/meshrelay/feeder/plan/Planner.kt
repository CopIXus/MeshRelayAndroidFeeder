package us.copix.meshrelay.feeder.plan

import kotlinx.serialization.Serializable
import us.copix.meshrelay.feeder.config.Channel
import us.copix.meshrelay.feeder.config.FeederConfig
import us.copix.meshrelay.feeder.config.UsbDeviceInfo
import us.copix.meshrelay.feeder.config.receiveMhz
import us.copix.meshrelay.feeder.config.receiveMhzList
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

@Serializable
data class Assignment(
    val receivers: List<ReceiverOut> = emptyList(),
    val channels: List<ChannelOut> = emptyList(),
    val notes: List<String> = emptyList(),
    val moreReceiversNeeded: Int = 0,
    val moreReceiverProfile: String = "",
)

@Serializable
data class ReceiverOut(
    val receiverId: String = "",
    val profile: String = "",
    val role: String = "",
    val centerMhz: Double = 0.0,
    val channelIds: List<String> = emptyList(),
    val spareMhz: Double = 0.0,
    val status: String = "Not needed",
    val serial: String = "",
    val label: String = "",
)

@Serializable
data class ChannelOut(
    val channelId: String = "",
    val receiverId: String = "",
    val status: String = "Listening",
    val reason: String = "",
    val neededProfile: String = "",
)

data class StickIn(
    val id: String,
    val serial: String,
    val label: String,
    val profile: Profile,
    val lockedCenter: Double = 0.0,
    val locked: Boolean = false,
    val role: String = "",
)

object Planner {
    fun plan(config: FeederConfig, usb: List<UsbDeviceInfo>): Assignment {
        val sticks = usb.map { u ->
            val locked = config.receivers.find { it.serial == u.serial || it.serial == u.id }
            StickIn(
                id = u.id,
                serial = u.serial.ifBlank { u.id },
                label = locked?.label?.ifBlank { u.name } ?: u.name,
                profile = Profiles.of(locked?.profile?.ifBlank { u.profile } ?: u.profile),
                lockedCenter = if (locked?.locked == true) locked.centerMhz else 0.0,
                locked = locked?.locked == true,
                role = locked?.role.orEmpty(),
            )
        }.sortedByDescending { it.profile.usableSpanMhz }

        val enabled = config.channels.filter { it.enabled && it.receiveMhz(config) > 0 }
        if (enabled.isEmpty()) {
            return Assignment(
                receivers = sticks.map {
                    ReceiverOut(
                        receiverId = it.id,
                        profile = it.profile.name,
                        status = "Not needed",
                        serial = it.serial,
                        label = it.label,
                    )
                },
                notes = listOf("No enabled channels yet. Add frequencies in Setup."),
            )
        }

        val remaining = enabled.toMutableList()
        val used = mutableListOf<ReceiverOut>()
        val channelOut = mutableMapOf<String, ChannelOut>()
        val usedIds = mutableSetOf<String>()

        placePinned(config, sticks, remaining, used, channelOut, usedIds)

        // Prefer locked sticks first — digital channels need every system site in-band.
        // role=dmr sticks claim first and stay digital-only (Linux SDRTrunk parity:
        // dedicated city DMR stick must not lose Paty/Milligan to a wider Airspy pack).
        val lockedSticks = sticks.filter { it.locked && it.lockedCenter > 0 }
            .sortedByDescending { it.role.equals("dmr", ignoreCase = true) }
        for (stick in lockedSticks) {
            val dmrOnly = stick.role.equals("dmr", ignoreCase = true)
            val fitted = remaining.filter { ch ->
                if (dmrOnly && !ch.digital) return@filter false
                ch.receiveMhzList(config).all { freqFits(stick.profile, stick.lockedCenter, it) }
            }
            if (fitted.isEmpty()) continue
            place(config, stick, stick.lockedCenter, fitted, used, channelOut, usedIds)
            remaining.removeAll(fitted)
        }

        // Pack widest sticks first on remaining frequencies (expand digital to all sites).
        for (stick in sticks.filter { it.id !in usedIds }) {
            if (remaining.isEmpty()) break
            val packFreqs = remaining.flatMap { it.receiveMhzList(config) }
            val pack = bestPack(stick.profile, packFreqs) ?: continue
            val fitted = remaining.filter { ch ->
                ch.receiveMhzList(config).all { mhz ->
                    pack.freqs.any { f -> abs(f - mhz) < 1e-6 } ||
                        freqFits(stick.profile, pack.center, mhz)
                }
            }.filter { ch ->
                // Only claim a channel when every one of its sites is in this pack's RF window.
                ch.receiveMhzList(config).all { freqFits(stick.profile, pack.center, it) }
            }
            if (fitted.isEmpty()) continue
            place(config, stick, pack.center, fitted, used, channelOut, usedIds)
            remaining.removeAll(fitted.toSet())
        }

        // Leftover sticks are not needed.
        for (stick in sticks.filter { it.id !in usedIds }) {
            used += ReceiverOut(
                receiverId = stick.id,
                profile = stick.profile.name,
                status = "Not needed",
                serial = stick.serial,
                label = stick.label,
            )
        }

        val waiting = remaining.map { ch ->
            val sites = ch.receiveMhzList(config)
            val anchor = sites.firstOrNull() ?: 0.0
            // Only cluster nearby leftovers for the suggestion — do not mix airband
            // (~120 MHz) with leftover VHF LMR (~155 MHz) into a fake R2 ask.
            val nearby = remaining.flatMap { it.receiveMhzList(config) }
                .filter { abs(it - anchor) <= 5.0 }
            val need = suggestProfile(anchor, nearby.ifEmpty { sites })
            ChannelOut(
                channelId = ch.id,
                status = "Needs another ${Profiles.label(need)}",
                reason = "%s does not fit attached sticks".format(
                    sites.joinToString("+") { "%.4f".format(it) } + " MHz",
                ),
                neededProfile = need.name,
            )
        }
        waiting.forEach { channelOut[it.channelId] = it }

        val notes = mutableListOf<String>()
        if (waiting.isNotEmpty()) {
            notes += "Need ${waiting.size} more channel(s). Attach another ${Profiles.label(Profiles.of(waiting.first().neededProfile))}."
        }
        val spareCount = used.count { it.status == "Not needed" }
        if (spareCount > 0) {
            notes += "$spareCount stick(s) available and not needed for this list."
        }

        return Assignment(
            receivers = used,
            channels = enabled.map { channelOut[it.id] ?: ChannelOut(it.id, status = "Listening") },
            notes = notes,
            moreReceiversNeeded = if (waiting.isEmpty()) 0 else 1,
            moreReceiverProfile = waiting.firstOrNull()?.neededProfile.orEmpty(),
        )
    }

    private fun placePinned(
        config: FeederConfig,
        sticks: List<StickIn>,
        remaining: MutableList<Channel>,
        used: MutableList<ReceiverOut>,
        channelOut: MutableMap<String, ChannelOut>,
        usedIds: MutableSet<String>,
    ) {
        val groups = remaining.filter { it.stickSerial.isNotBlank() }.groupBy { it.stickSerial }
        for ((serial, pinned) in groups) {
            val stick = sticks.find { it.serial == serial }
            if (stick == null || stick.id in usedIds) {
                pinned.forEach { ch ->
                    channelOut[ch.id] = ChannelOut(
                        channelId = ch.id,
                        status = "Stick missing",
                        reason = "Pinned stick $serial is not attached",
                    )
                }
                remaining.removeAll(pinned)
                continue
            }
            val sites = pinned.flatMap { it.receiveMhzList(config) }.distinct()
            val center = if (stick.locked && stick.lockedCenter > 0.0) {
                stick.lockedCenter
            } else {
                findCenter(stick.profile, sites)
            }
            val unfit = if (center == null) sites else sites.filter { !freqFits(stick.profile, center, it) }
            if (center == null || unfit.isNotEmpty()) {
                val where = stick.label.ifBlank { stick.serial }
                val detail = if (center == null) {
                    "Pinned channels do not fit together on $where"
                } else {
                    unfit.joinToString(", ") { "%.4f MHz".format(it) } +
                        " outside $where at %.3f".format(center)
                }
                pinned.forEach { ch ->
                    channelOut[ch.id] = ChannelOut(
                        channelId = ch.id,
                        status = "Out of bounds",
                        reason = detail,
                    )
                }
                remaining.removeAll(pinned)
                continue
            }
            val extras = remaining.filter { ch ->
                ch.stickSerial.isBlank() &&
                    (!stick.role.equals("dmr", ignoreCase = true) || ch.digital) &&
                    ch.receiveMhzList(config).all { freqFits(stick.profile, center, it) }
            }
            place(config, stick, center, pinned + extras, used, channelOut, usedIds)
            remaining.removeAll(pinned)
            remaining.removeAll(extras)
        }
    }

    private fun place(
        config: FeederConfig,
        stick: StickIn,
        center: Double,
        channels: List<Channel>,
        used: MutableList<ReceiverOut>,
        channelOut: MutableMap<String, ChannelOut>,
        usedIds: MutableSet<String>,
    ) {
        usedIds += stick.id
        val freqs = channels.flatMap { it.receiveMhzList(config) }.distinct()
        val span = if (freqs.isEmpty()) 0.0 else freqs.maxOrNull()!! - freqs.minOrNull()!!
        used += ReceiverOut(
            receiverId = stick.id,
            profile = stick.profile.name,
            role = when {
                stick.role.equals("dmr", ignoreCase = true) && channels.all { it.digital } -> "dmr"
                channels.any { it.digital } -> "mixed"
                else -> "analog"
            },
            centerMhz = center,
            channelIds = channels.map { it.id },
            spareMhz = max(0.0, stick.profile.usableSpanMhz - span),
            status = "In use",
            serial = stick.serial,
            label = stick.label,
        )
        channels.forEach { ch ->
            channelOut[ch.id] = ChannelOut(
                channelId = ch.id,
                receiverId = stick.id,
                status = "Listening",
            )
        }
    }

    private data class Pack(val center: Double, val freqs: List<Double>)

    private fun bestPack(profile: Profile, freqs: List<Double>): Pack? {
        if (freqs.isEmpty()) return null
        val sorted = freqs.distinct().sorted()
        var best: Pack? = null
        for (i in sorted.indices) {
            for (j in i until sorted.size) {
                val subset = sorted.subList(i, j + 1)
                val span = subset.last() - subset.first()
                if (span > profile.usableSpanMhz - profile.edgeGuardKhz / 500.0) continue
                val center = (subset.first() + subset.last()) / 2.0
                if (!subset.all { freqFits(profile, center, it) }) {
                    val found = findCenter(profile, subset) ?: continue
                    val candidate = Pack(found, subset.toList())
                    if (best == null || candidate.freqs.size > best.freqs.size) best = candidate
                } else {
                    val candidate = Pack(center, subset.toList())
                    if (best == null || candidate.freqs.size > best.freqs.size) best = candidate
                }
            }
        }
        return best
    }

    fun freqFits(profile: Profile, centerMhz: Double, freqMhz: Double): Boolean {
        val half = profile.usableSpanMhz / 2.0
        val edge = profile.edgeGuardKhz / 1000.0
        val dc = profile.dcNotchKhz / 1000.0
        if (freqMhz < centerMhz - half + edge || freqMhz > centerMhz + half - edge) return false
        if (abs(freqMhz - centerMhz) < dc) return false
        return true
    }

    fun findCenter(profile: Profile, freqs: List<Double>): Double? {
        if (freqs.isEmpty()) return 0.0
        val half = profile.usableSpanMhz / 2.0
        val edge = profile.edgeGuardKhz / 1000.0
        val dc = profile.dcNotchKhz / 1000.0
        val minF = freqs.minOrNull()!!
        val maxF = freqs.maxOrNull()!!
        val lo = minF - half + edge
        val hi = maxF + half - edge
        if (lo > hi) return null
        val mid = (minF + maxF) / 2.0
        if (freqs.all { freqFits(profile, mid, it) }) return mid
        // The mid sits on the DC notch (e.g. a lone channel). Take the center that keeps every
        // channel farthest from both the notch and the band edge, where RTL rolloff costs SNR.
        val steps = 400
        val step = (hi - lo) / steps
        var best: Double? = null
        var bestMargin = Double.NEGATIVE_INFINITY
        for (i in 0..steps) {
            val c = lo + i * step
            if (!freqs.all { freqFits(profile, c, it) }) continue
            val margin = freqs.minOf { f ->
                val off = abs(f - c)
                min(half - edge - off, off - dc)
            }
            if (margin > bestMargin) {
                bestMargin = margin
                best = c
            }
        }
        return best
    }

    private fun suggestProfile(freq: Double, cluster: List<Double>): Profile {
        val span = max(cluster.maxOrNull() ?: freq, freq) - min(cluster.minOrNull() ?: freq, freq)
        return when {
            span > 4.5 -> Profiles.AIRSPY_R2
            span > 1.8 -> Profiles.AIRSPY_MINI
            else -> Profiles.RTLSDR
        }
    }
}
