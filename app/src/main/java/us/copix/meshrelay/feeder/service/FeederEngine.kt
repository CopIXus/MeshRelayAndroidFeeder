package us.copix.meshrelay.feeder.service

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import us.copix.meshrelay.feeder.BuildConfig
import kotlinx.coroutines.sync.Mutex
import us.copix.meshrelay.feeder.FeederLog
import us.copix.meshrelay.feeder.audio.ChannelCapture
import us.copix.meshrelay.feeder.audio.MdcDecoder
import us.copix.meshrelay.feeder.audio.MultiChannelNfm
import us.copix.meshrelay.feeder.audio.OpusEncoder
import us.copix.meshrelay.feeder.audio.ToneGate
import us.copix.meshrelay.feeder.config.AudioChannelStage
import us.copix.meshrelay.feeder.config.AudioDebug
import us.copix.meshrelay.feeder.config.AudioEvent
import us.copix.meshrelay.feeder.config.ChannelStatus
import us.copix.meshrelay.feeder.config.ConfigStore
import us.copix.meshrelay.feeder.config.DigitalRepeaterStatus
import us.copix.meshrelay.feeder.config.DigitalStatus
import us.copix.meshrelay.feeder.config.FeederConfig
import us.copix.meshrelay.feeder.config.PhoneStats
import us.copix.meshrelay.feeder.config.ReceiverStatus
import us.copix.meshrelay.feeder.config.SessionStatus
import us.copix.meshrelay.feeder.config.StatusSnapshot
import us.copix.meshrelay.feeder.config.SystemStatus
import us.copix.meshrelay.feeder.config.TakStatus
import us.copix.meshrelay.feeder.config.receiveMhz
import us.copix.meshrelay.feeder.config.receiveMhzList
import us.copix.meshrelay.feeder.digital.DmrDecoder
import us.copix.meshrelay.feeder.digital.routeMatches
import us.copix.meshrelay.feeder.digital.talkgroupKey
import us.copix.meshrelay.feeder.mrs1.Mrs1Client
import us.copix.meshrelay.feeder.mrs1.SessionConfig
import us.copix.meshrelay.feeder.plan.Assignment
import us.copix.meshrelay.feeder.plan.Planner
import us.copix.meshrelay.feeder.plan.Profiles
import us.copix.meshrelay.feeder.sdr.BlockedTuner
import us.copix.meshrelay.feeder.sdr.SdrFactory
import us.copix.meshrelay.feeder.sdr.SdrTuner
import us.copix.meshrelay.feeder.tak.TakClient
import us.copix.meshrelay.feeder.usb.UsbInventory
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class FeederEngine(private val context: Context) {
    private val store = ConfigStore.get(context)
    private val usb = UsbInventory(context)
    private val tak = TakClient()
    /** One decoder per repeater offset. Police and fire share one. */
    private val dmrByOffset = ConcurrentHashMap<Long, DmrDecoder>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val paused = AtomicBoolean(false)

    private var startedAt = System.currentTimeMillis()
    private var loopJob: Job? = null
    private var assignment: Assignment = Assignment()
    private val tuners = ConcurrentHashMap<String, SdrTuner>()
    private val channelRuntime = ConcurrentHashMap<String, ChannelRuntime>()
    private val sessions = ConcurrentHashMap<String, Mrs1Client>()
    /** Persistent FFT channelizer (or host fallback) keyed by receiver id. */
    private val nfmByReceiver = ConcurrentHashMap<String, Pair<String, MultiChannelNfm>>()
    private val capture = ChannelCapture()
    private val dmrCaptureByChannel = ConcurrentHashMap<String, String>()
    private val dmrCaptureAlias = ConcurrentHashMap<String, List<String>>()
    /** Offset-Hz key → last time this DMR site had sync or voice (for cold-site scan skip). */
    private val dmrSiteLastActiveMs = ConcurrentHashMap<Long, Long>()

    @Volatile private var digitalStatus = DigitalStatus()
    private val repeaterStatus = ConcurrentHashMap<Long, DigitalRepeaterStatus>()
    private val audioEvents = ArrayDeque<AudioEvent>()
    private val audioEventsLock = Any()
    private val tickUsedUs = AtomicLong(0)
    /** Share of wall time the processing loop spends in [tick], in tenths of a percent. */
    private val loopBusyPermille = AtomicLong(0)
    private val processLock = Any()
    private val dropSnapshots = ConcurrentHashMap<String, Pair<Long, Long>>()
    private var usbReceiver: android.content.BroadcastReceiver? = null
    private val rebuildMutex = Mutex()
    @Volatile private var rebuildPendingReason: String? = null
    private var lastCpuSampleAt = 0L
    private var lastCpuProc = 0L
    private var lastCpuTotal = 0L
    @Volatile private var lastCpuPct = -1.0

    data class ChannelRuntime(
        val id: String,
        val name: String,
        val digital: Boolean,
        val frequencyMhz: Double,
        val mode: String = "NFM",
        val gate: ToneGate?,
        val mdc: MdcDecoder?,
        val encoder: OpusEncoder,
        var receiverId: String = "",
        var toneOpen: Boolean = false,
        var lastHeardAt: Long = 0L,
        var calls: Long = 0,
        var airtimeMs: Long = 0,
        var airtimeSamples: Long = 0,
        var lastUnitId: String = "",
        var quality: String = "—",
        val traffic: IntArray = IntArray(TRAFFIC_HISTORY_SEC),
        var trafficIdx: Int = 0,
        var lastTrafficSec: Long = 0L,
        var gapMaxMs: Long = 0,
        var lastAudioAt: Long = 0,
        var lastSentAt: Long = 0L,
        var stage: String = "idle",
        var stageDetail: String = "",
        var lastTalkgroup: String = "",
        var digitalSync: Boolean = false,
        var unrouted: Boolean = false,
        var encrypted: Boolean = false,
        var rfDb: Double = -99.0,
    ) {
        /** Chronological 10-minute bins (oldest first). Pads with zeros until history fills. */
        fun orderedTraffic(): List<Int> = traffic.toList()
    }

    fun start() {
        startedAt = System.currentTimeMillis()
        try {
            usbReceiver = usb.registerAttach {
                scope.launch {
                    try {
                        rebuild("usb-change")
                    } catch (e: Exception) {
                        Log.e(TAG, "usb-change rebuild failed", e)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "USB register failed", e)
        }
        try {
            usb.requestAll()
        } catch (e: Exception) {
            Log.e(TAG, "USB requestAll failed", e)
        }
        store.addListener { cfg ->
            scope.launch {
                try {
                    applyConfig(cfg, "store")
                } catch (e: Exception) {
                    Log.e(TAG, "store applyConfig failed", e)
                }
            }
        }
        scope.launch {
            try {
                applyConfig(store.current(), "start")
            } catch (e: Exception) {
                Log.e(TAG, "start applyConfig failed", e)
            }
        }
        loopJob = scope.launch { runLoop() }
    }

    fun stop() {
        loopJob?.cancel()
        usbReceiver?.let { usb.unregister(it) }
        synchronized(processLock) { closeAll() }
        scope.cancel()
    }

    fun pause(value: Boolean) {
        paused.set(value)
    }

    fun isPaused(): Boolean = paused.get()

    fun snapshot(): StatusSnapshot {
        val cfg = store.current()
        val now = System.currentTimeMillis()
        val usbDevices = try {
            usb.listAll()
        } catch (e: Exception) {
            Log.w(TAG, "usb listAll failed", e)
            emptyList()
        }
        val chans = cfg.channels.map { ch -> buildChannelStatus(ch, cfg, now) }
        val sess = sessions.map { (key, c) ->
            val parts = key.split("|")
            SessionStatus(
                label = c.label(),
                server = parts.getOrNull(0).orEmpty(),
                channelId = parts.getOrNull(1).orEmpty(),
                kind = parts.getOrNull(2) ?: "lmr",
                online = c.online(),
                lastError = c.lastError(),
                sent = c.sent(),
                dropped = c.dropped(),
            )
        }
        val rx = assignment.receivers.map { r -> buildReceiverStatus(r) }
        val dig = digitalStatus.copy(repeaters = repeaterStatus.values.sortedBy { it.receiveMhz })
        val sys = systemStatus(cfg, rx)
        val audio = buildAudioDebug(cfg, chans, rx, usbDevices, dig, sys, now)
        val takSnap = tak.snapshot()
        val takConfigured = if (takSnap.enabled && takSnap.host.isNotBlank()) 1 else 0
        return StatusSnapshot(
            startedAt = startedAt,
            channels = chans,
            sessions = sess,
            digital = dig,
            receivers = rx,
            usb = usbDevices,
            system = sys,
            assignment = assignment,
            paused = paused.get(),
            audio = audio,
            tak = TakStatus(
                enabled = takSnap.enabled,
                online = takSnap.online,
                host = takSnap.host,
                sent = takSnap.sent,
                detail = takSnap.detail,
                allowlistCount = takSnap.allowlistCount,
                connected = if (takSnap.online) 1 else 0,
                configured = takConfigured,
            ),
        )
    }

    fun audioSnapshot(): AudioDebug = snapshot().audio

    /** WAV bytes for a rolling capture of [channelId] (analog PCM or DMR site IQ). */
    fun captureWav(channelId: String, secs: Int = 60): ByteArray? {
        capture.toWav(channelId, secs)?.let { return it }
        val alias = dmrCaptureByChannel[channelId] ?: return null
        return capture.toWav(alias, secs)
    }

    private fun captureAnalog(channelId: String, pcm: FloatArray) {
        if (pcm.isEmpty()) return
        capture.ensure(channelId, 16000, 1)
        capture.pushMono(channelId, pcm)
    }

    /** Mix/decimate wideband IQ to ~48 kHz complex baseband for capture/replay. */
    private fun captureDmrIq(id: String, iq: FloatArray, sampleRate: Double, offsetHz: Double) {
        if (iq.size < 4 || sampleRate < 1.0) return
        val decim = (sampleRate / 48000.0).toInt().coerceAtLeast(1)
        val step = -2.0 * Math.PI * offsetHz / sampleRate
        var ph = 0.0
        val out = FloatArray((iq.size / 2 / decim) * 2)
        var o = 0
        var n = 0
        var i = 0
        while (i + 1 < iq.size && o + 1 < out.size) {
            val si = iq[i].toDouble()
            val sq = iq[i + 1].toDouble()
            i += 2
            val c = kotlin.math.cos(ph)
            val s = kotlin.math.sin(ph)
            ph += step
            val bi = (si * c - sq * s).toFloat()
            val bq = (si * s + sq * c).toFloat()
            if (++n < decim) continue
            n = 0
            out[o++] = bi
            out[o++] = bq
        }
        if (o >= 2) capture.pushIq(id, out.copyOf(o))
    }

    private fun defaultDigitalChannel(cfg: FeederConfig, channelIds: Set<String>): String? {
        for (ch in cfg.channels.filter { it.id in channelIds && it.digital }) {
            val sys = cfg.systems.find { it.id == ch.systemId } ?: continue
            val def = sys.defaultChannelId
            if (def.isNotBlank() && def in channelIds) return def
        }
        return null
    }

    private fun buildChannelStatus(
        ch: us.copix.meshrelay.feeder.config.Channel,
        cfg: FeederConfig,
        now: Long,
    ): ChannelStatus {
        val rt = channelRuntime[ch.id]
        val assigned = assignment.channels.find { it.channelId == ch.id }
        val assignedRx = assigned?.receiverId.orEmpty()
        val rxAssign = if (assignedRx.isEmpty()) null else assignment.receivers.find { it.receiverId == assignedRx }
        // ConcurrentHashMap rejects null keys — disabled channels are absent from assignment.
        val halfMhz = (assignedRx.takeIf { it.isNotEmpty() }?.let { tuners[it] }?.sampleRateHz() ?: 0.0) / 1e6 * 0.40
        val rfList = ch.receiveMhzList(cfg)
        val rfMhz = rfList.firstOrNull() ?: ch.receiveMhz(cfg)
        // Warn if any required site (e.g. Milligan) falls outside the stick window.
        val outOfBand = rxAssign != null && halfMhz > 0.2 &&
            rfList.any { kotlin.math.abs(it - rxAssign.centerMhz) > halfMhz }
        refreshChannelStage(ch, cfg, rt, now)
        val status = when {
            !ch.enabled -> "disabled" to ""
            assigned != null && assigned.receiverId.isBlank() -> assigned.status to "warn"
            outOfBand -> "Out of band" to "warn"
            rt?.toneOpen == true -> "Open" to "ok"
            rt != null && rt.lastHeardAt > 0 -> "Active" to "ok"
            assigned != null -> "Listening" to "ok"
            else -> "Listening" to "ok"
        }
        return ChannelStatus(
            id = ch.id,
            name = ch.name,
            enabled = ch.enabled,
            digital = ch.digital,
            mode = ch.mode.ifBlank { if (ch.digital) "DMR" else "NFM" },
            frequencyMhz = ch.frequencyMhz,
            receiveMhz = rfMhz,
            toneType = ch.toneType,
            toneHz = ch.toneHz,
            dcsCode = ch.dcsCode,
            toneOpen = rt?.toneOpen == true,
            lastHeardAt = rt?.lastHeardAt ?: 0L,
            lastHeardAgeMs = if (rt != null && rt.lastHeardAt > 0) now - rt.lastHeardAt else -1,
            calls = rt?.calls ?: 0,
            airtimeMs = rt?.airtimeMs ?: 0,
            lastUnitId = rt?.lastUnitId.orEmpty(),
            receiverId = rt?.receiverId.orEmpty(),
            status = status.first,
            statusClass = status.second,
            quality = rt?.quality ?: "—",
            traffic = rt?.orderedTraffic() ?: emptyList(),
            fault = channelFault(ch, assigned, outOfBand),
            squelchNoise = rt?.gate?.noiseLevel()?.let { Math.round(it * 1000) / 1000.0 } ?: -1.0,
            carrier = rt?.gate?.carrier() == true,
            stage = rt?.stage ?: "idle",
            stageDetail = rt?.stageDetail.orEmpty(),
            lastTalkgroup = rt?.lastTalkgroup.orEmpty(),
            digitalSync = rt?.digitalSync == true,
            unrouted = rt?.unrouted == true,
            encrypted = rt?.encrypted == true,
            rfDb = rt?.rfDb ?: -99.0,
        )
    }

    private fun buildReceiverStatus(r: us.copix.meshrelay.feeder.plan.ReceiverOut): ReceiverStatus {
        val t = tuners[r.receiverId]
        val drops = t?.sampleDrops ?: 0L
        val now = System.currentTimeMillis()
        val prev = dropSnapshots[r.receiverId]
        val dps = if (prev != null && now > prev.first) {
            (drops - prev.second).toDouble() * 1000.0 / (now - prev.first).toDouble()
        } else {
            0.0
        }
        dropSnapshots[r.receiverId] = now to drops
        return ReceiverStatus(
            id = r.receiverId,
            label = r.label.ifBlank { r.receiverId },
            profile = r.profile,
            status = r.status,
            centerMhz = r.centerMhz,
            channelCount = r.channelIds.size,
            sampleDrops = drops,
            dropsPerSec = Math.round(dps * 10) / 10.0,
            usbFrames = t?.usbFrames ?: 0,
            simFallbacks = t?.simFallbacks ?: 0,
            iqSource = t?.iqSource().orEmpty(),
            liveMsps = Math.round((t?.liveMsps() ?: 0.0) * 100) / 100.0,
            rateMsps = Math.round((t?.rateMsps() ?: 0.0) * 100) / 100.0,
            queueDepth = t?.queueDepth() ?: 0,
            lossPct = Math.round((t?.lossPercent() ?: 0.0) * 10) / 10.0,
            serial = r.serial,
        )
    }

    private fun buildAudioDebug(
        cfg: FeederConfig,
        chans: List<ChannelStatus>,
        rx: List<ReceiverStatus>,
        usbDevices: List<us.copix.meshrelay.feeder.config.UsbDeviceInfo>,
        dig: DigitalStatus,
        sys: SystemStatus,
        now: Long,
    ): AudioDebug {
        val stages = chans.map { c ->
            val sessFor = sessions.filterKeys { it.contains("|${c.id}|") }.values
            val online = sessFor.any { it.online() }
            val err = sessFor.firstOrNull { !it.online() && it.lastError().isNotBlank() }?.lastError().orEmpty()
            val sent = sessFor.sumOf { it.sent() }
            val dropped = sessFor.sumOf { it.dropped() }
            val lastSent = channelRuntime[c.id]?.lastSentAt ?: 0L
            AudioChannelStage(
                id = c.id,
                name = c.name,
                enabled = c.enabled,
                digital = c.digital,
                mode = c.mode,
                frequencyMhz = c.frequencyMhz,
                receiveMhz = c.receiveMhz,
                toneType = c.toneType,
                toneHz = c.toneHz,
                dcsCode = c.dcsCode,
                receiverId = c.receiverId,
                status = c.status,
                fault = c.fault,
                stage = c.stage,
                detail = c.stageDetail,
                toneOpen = c.toneOpen,
                carrier = c.carrier,
                squelchNoise = c.squelchNoise,
                lastTalkgroup = c.lastTalkgroup,
                digitalSync = c.digitalSync,
                unrouted = c.unrouted,
                encrypted = c.encrypted,
                sessionOnline = online,
                sessionError = err,
                framesSent = sent,
                framesDropped = dropped,
                lastSentAgeMs = if (lastSent > 0) now - lastSent else -1,
                rfDb = c.rfDb,
            )
        }
        val events = synchronized(audioEventsLock) { audioEvents.toList().asReversed() }
        return AudioDebug(
            channels = stages,
            events = events,
            repeaters = dig.repeaters,
            phone = PhoneStats(
                cpuPct = sys.cpuPct,
                ramUsedMb = sys.ramUsedMb,
                ramAvailMb = sys.ramAvailMb,
                thermalStatus = sys.thermalStatus,
                tickBudgetUs = sys.tickBudgetUs,
                tickUsedUs = sys.tickUsedUs,
                tickUsedPct = sys.tickUsedPct,
                batteryPct = sys.batteryPct,
                batteryCharging = sys.batteryCharging,
            ),
            receivers = rx,
            usb = usbDevices,
        )
    }

    private fun refreshChannelStage(
        ch: us.copix.meshrelay.feeder.config.Channel,
        cfg: FeederConfig,
        rt: ChannelRuntime?,
        now: Long,
    ) {
        if (rt == null) return
        if (!ch.enabled) {
            setStage(rt, "disabled", "Channel disabled")
            return
        }
        val sess = sessions.entries.firstOrNull { it.key.contains("|${ch.id}|") }?.value
        val sessNote = when {
            sess == null -> "no MeshRelay feed"
            sess.online() -> "session online"
            else -> "session ${sess.lastError().ifBlank { "offline" }}"
        }
        if (ch.digital) {
            val recent = rt.lastSentAt > 0 && now - rt.lastSentAt < 1500L
            val stage = when {
                recent && !rt.encrypted -> "sending"
                rt.encrypted -> "encrypted"
                rt.unrouted && rt.lastTalkgroup.isNotBlank() -> "unrouted"
                rt.digitalSync && rt.lastTalkgroup.isBlank() -> "sync, no talkgroup"
                rt.digitalSync -> "sync"
                else -> "idle"
            }
            val detail = buildString {
                append("%.4f MHz".format(ch.receiveMhz(cfg)))
                if (rt.lastTalkgroup.isNotBlank()) append(" · TG ").append(rt.lastTalkgroup)
                if (rt.quality.isNotBlank() && rt.quality != "—") append(" · ").append(rt.quality)
                append(" · ").append(sessNote)
            }
            setStage(rt, stage, detail)
            return
        }
        val carrier = rt.gate?.carrier() == true
        val noise = rt.gate?.noiseLevel()
        val sending = rt.toneOpen || (rt.lastSentAt > 0 && now - rt.lastSentAt < 1000L)
        val stage = when {
            sending -> "sending"
            carrier -> "carrier, tone closed"
            else -> "idle"
        }
        val detail = buildString {
            append("%.4f MHz".format(ch.frequencyMhz))
            if (noise != null && noise >= 0) append(" · noise ").append("%.3f".format(noise))
            append(" · ").append(sessNote)
        }
        setStage(rt, stage, detail)
    }

    private fun setStage(rt: ChannelRuntime, stage: String, detail: String) {
        val changed = rt.stage != stage
        rt.stage = stage
        rt.stageDetail = detail
        if (changed) {
            pushAudioEvent(rt.id, stage, detail)
        }
    }

    private fun pushAudioEvent(channel: String, kind: String, message: String) {
        val event = AudioEvent(
            at = System.currentTimeMillis(),
            channel = channel,
            kind = kind,
            message = message,
        )
        synchronized(audioEventsLock) {
            audioEvents.addLast(event)
            while (audioEvents.size > AUDIO_EVENT_LIMIT) audioEvents.removeFirst()
        }
    }

    private fun systemStatus(cfg: FeederConfig, receivers: List<ReceiverStatus>): SystemStatus {
        val wifi = ipv4On("wlan", "eth", "ap")
        val tail = ipv4On("tun", "tailscale", "wg")
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val charging = bm.isCharging
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val active = receivers.filter { it.status == "In use" }
        val usbDenied = try {
            usb.listAll().filter { it.supported && !it.hasPermission }
        } catch (_: Exception) {
            emptyList()
        }
        val note = when {
            active.isEmpty() && usbDenied.isNotEmpty() ->
                "USB permission missing for ${usbDenied.joinToString { "${it.vendorHex}:${it.productHex}" }}"
            active.isEmpty() -> "No SDR in use"
            usbDenied.isNotEmpty() ->
                "USB permission missing for ${usbDenied.joinToString { "${it.vendorHex}:${it.productHex}" }}"
            active.any { it.iqSource == "blocked" || it.iqSource.startsWith("airspy-") } ->
                active.firstOrNull { it.iqSource == "blocked" || it.iqSource.startsWith("airspy-") }?.iqSource
                    ?: "USB tuner is not receiving"
            active.any { it.iqSource.startsWith("airspy") } ->
                "Receiving ${active.joinToString { it.iqSource }}"
            active.any { it.sampleDrops > 100 } ->
                "High USB sample drops (${active.sumOf { it.sampleDrops }}) — check OTG power/hub"
            else -> "IQ path ${active.joinToString { it.iqSource.ifBlank { "unknown" } }}"
        }
        val usedUs = tickUsedUs.get()
        // Every pass drains all queued IQ and then sleeps 5 ms, so one pass against the 60 ms
        // budget reads low. The loop's busy share of wall time is the real headroom.
        val tickPct = loopBusyPermille.get() / 10.0
        val mem = memoryStats()
        return SystemStatus(
            hostname = Build.MODEL,
            version = BuildConfig.VERSION_NAME,
            wifiIp = wifi,
            tailscaleIp = tail,
            consoleUrl = "http://${wifi.ifBlank { "127.0.0.1" }}:8820/",
            batteryCharging = charging,
            batteryPct = pct,
            thermalStatus = thermalStatus(),
            configSource = cfg.configSource,
            configAppliedAt = cfg.configAppliedAt,
            transmitCapable = false,
            receiveOnly = true,
            debugNote = note,
            cpuPct = sampleCpuPct(),
            ramUsedMb = mem.first,
            ramAvailMb = mem.second,
            tickBudgetUs = TICK_BUDGET_US,
            tickUsedUs = usedUs,
            tickUsedPct = tickPct,
            appLog = FeederLog.lines().map {
                us.copix.meshrelay.feeder.config.AppLogLine(it.at, it.level, it.source, it.message, it.hint)
            },
        )
    }

    private fun thermalStatus(): String {
        return try {
            if (Build.VERSION.SDK_INT < 29) return "unknown"
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            when (pm.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> "none"
                PowerManager.THERMAL_STATUS_LIGHT -> "light"
                PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
                PowerManager.THERMAL_STATUS_SEVERE -> "severe"
                PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
                PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
                PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
                else -> "unknown"
            }
        } catch (_: Exception) {
            "unknown"
        }
    }

    private fun memoryStats(): Pair<Long, Long> {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            val rt = Runtime.getRuntime()
            val used = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
            val avail = info.availMem / (1024L * 1024L)
            used to avail
        } catch (_: Exception) {
            -1L to -1L
        }
    }

    private fun sampleCpuPct(): Double {
        return try {
            val now = SystemClock.elapsedRealtime()
            if (lastCpuSampleAt > 0 && now - lastCpuSampleAt < 800L) return lastCpuPct
            val proc = readProcStat(Process.myPid())
            val total = readProcStat(null)
            if (proc != null && total != null && lastCpuSampleAt > 0 && total > lastCpuTotal && proc >= lastCpuProc) {
                val dProc = (proc - lastCpuProc).toDouble()
                val dTotal = (total - lastCpuTotal).toDouble()
                lastCpuPct = Math.round((dProc / dTotal) * 1000.0) / 10.0
            }
            if (proc != null) lastCpuProc = proc
            if (total != null) lastCpuTotal = total
            lastCpuSampleAt = now
            lastCpuPct
        } catch (_: Exception) {
            -1.0
        }
    }

    /** Sum of jiffies from /proc/[pid]/stat or /proc/stat. */
    private fun readProcStat(pid: Int?): Long? {
        return try {
            if (pid == null) {
                RandomAccessFile("/proc/stat", "r").use { f ->
                    val parts = f.readLine().split(Regex("\\s+"))
                    if (parts.size < 5 || parts[0] != "cpu") return null
                    parts.drop(1).take(7).sumOf { it.toLongOrNull() ?: 0L }
                }
            } else {
                RandomAccessFile("/proc/$pid/stat", "r").use { f ->
                    val line = f.readLine()
                    val close = line.lastIndexOf(')')
                    val parts = line.substring(close + 1).trim().split(Regex("\\s+"))
                    // utime + stime (fields 14 and 15, 0-based after comm)
                    (parts.getOrNull(11)?.toLongOrNull() ?: 0L) + (parts.getOrNull(12)?.toLongOrNull() ?: 0L)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun ipv4On(vararg nameHints: String): String {
        return try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { ni -> nameHints.any { ni.name.contains(it, ignoreCase = true) } && ni.isUp }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress
                .orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private suspend fun applyConfig(cfg: FeederConfig, reason: String) {
        Log.i(TAG, "applyConfig reason=$reason channels=${cfg.channels.size}")
        try {
            tak.apply(cfg.tak)
        } catch (e: Exception) {
            Log.w(TAG, "tak apply failed", e)
        }
        rebuild(reason)
    }

    private suspend fun rebuild(reason: String) {
        if (!rebuildMutex.tryLock()) {
            rebuildPendingReason = reason
            return
        }
        var why: String? = reason
        try {
            while (why != null) {
                rebuildPendingReason = null
                try {
                    rebuildOnce(why)
                } catch (e: Exception) {
                    Log.e(TAG, "rebuild $why failed", e)
                    FeederLog.record("error", "usb", "${e.javaClass.simpleName}: ${e.message}", FeederLog.hintFor(e))
                }
                why = rebuildPendingReason
            }
        } finally {
            rebuildMutex.unlock()
        }
    }

    private suspend fun rebuildOnce(reason: String) {
        // APK updates revoke USB grants; ask again before planning so EEPROM serials
        // (and role=dmr locks) come back as soon as the user taps Allow.
        try {
            usb.requestAll()
        } catch (e: Exception) {
            Log.w(TAG, "usb requestAll failed", e)
        }
        val cfg = store.current()
        val devices = try {
            usb.list()
        } catch (e: Exception) {
            Log.w(TAG, "usb list failed", e)
            emptyList()
        }
        // tick() runs on another Default thread inside native channelizer/DMR code; closing
        // those handles under it is a use-after-free that kills the process.
        synchronized(processLock) { rebuildLocked(reason, cfg, devices) }
    }

    private fun rebuildLocked(
        reason: String,
        cfg: FeederConfig,
        devices: List<us.copix.meshrelay.feeder.config.UsbDeviceInfo>,
    ) {
        try {
            assignment = Planner.plan(cfg, devices)
        } catch (e: Exception) {
            Log.e(TAG, "planner failed", e)
            assignment = Assignment(notes = listOf("Planner error: ${e.message}"))
        }
        try {
            closeTunersNotNeeded()
            openAssignedTuners(cfg)
        } catch (e: Exception) {
            Log.e(TAG, "tuner open failed", e)
        }
        try {
            rebuildRuntimes(cfg)
        } catch (e: Exception) {
            Log.e(TAG, "runtime rebuild failed", e)
        }
        try {
            rebuildSessions(cfg)
        } catch (e: Exception) {
            Log.e(TAG, "session rebuild failed", e)
        }
        dmrByOffset.clear()
        dmrSiteLastActiveMs.clear()
        repeaterStatus.clear()
        digitalStatus = DigitalStatus(
            enabled = cfg.digital.enabled,
            receiving = false,
            detail = if (cfg.digital.enabled) "DMR · waiting" else "off",
        )
        nfmByReceiver.values.forEach { it.second.close() }
        nfmByReceiver.clear()
        Log.i(TAG, "rebuild $reason receivers=${assignment.receivers.size} usb=${devices.size}")
    }

    private fun closeTunersNotNeeded() {
        val needed = assignment.receivers.filter { it.status == "In use" }.map { it.receiverId }.toSet()
        tuners.keys.toList().forEach { id ->
            if (id !in needed) {
                tuners.remove(id)?.close()
                nfmByReceiver.remove(id)?.second?.close()
            }
        }
    }

    private fun openAssignedTuners(cfg: FeederConfig) {
        val usbDevices = usb.devices()
        for (r in assignment.receivers.filter { it.status == "In use" }) {
            try {
                openOneTuner(cfg, r, usbDevices)
            } catch (e: Throwable) {
                val hint = FeederLog.hintFor(e)
                FeederLog.record(
                    "error",
                    r.label.ifBlank { r.serial },
                    "${e.javaClass.simpleName}: ${e.message}",
                    hint,
                )
                tuners[r.receiverId] = BlockedTuner(
                    r.receiverId,
                    Profiles.of(r.profile),
                    r.serial,
                    r.label,
                    "$hint (${e.javaClass.simpleName}: ${e.message})",
                )
            }
        }
    }

    private fun openOneTuner(
        cfg: FeederConfig,
        r: us.copix.meshrelay.feeder.plan.ReceiverOut,
        usbDevices: List<android.hardware.usb.UsbDevice>,
    ) {
            val existing = tuners[r.receiverId]
            if (existing != null && existing.fault().isBlank()) {
                existing.tune(r.centerMhz, gainFor(cfg, r))
                return
            }
            if (existing != null) {
                tuners.remove(r.receiverId)?.close()
            }
            val match = usbDevices.find {
                val serial = try {
                    it.serialNumber
                } catch (_: SecurityException) {
                    null
                }
                serial == r.serial || it.deviceName.substringAfterLast('/') == r.receiverId
            }
            val profile = Profiles.of(r.profile)
            if (match == null) {
                tuners[r.receiverId] = BlockedTuner(
                    r.receiverId, profile, r.serial, r.label,
                    "No SDR is plugged in. Connect an Airspy with a USB OTG adapter, then tap Allow.",
                )
                return
            }
            if (!usb.hasPermission(match)) {
                usb.requestPermission(match)
                FeederLog.record("error", r.label.ifBlank { r.serial }, "USB permission denied", USB_PERMISSION_FAULT)
                tuners[r.receiverId] = BlockedTuner(
                    r.receiverId, profile, r.serial, r.label, USB_PERMISSION_FAULT,
                )
                return
            }
            val conn = usb.openDevice(match)
            if (conn == null) {
                usb.requestPermission(match)
                tuners[r.receiverId] = BlockedTuner(
                    r.receiverId, profile, r.serial, r.label, USB_OPEN_FAULT,
                )
                FeederLog.record("error", r.label.ifBlank { r.serial }, "openDevice returned null", USB_OPEN_FAULT)
                return
            }
            val tuner = SdrFactory.create(match, conn, r.receiverId, profile, r.serial, r.label)
            tuner.open()
            if (tuner.fault().isNotBlank()) {
                Log.w(TAG, "tuner ${r.receiverId} ${tuner.fault()}")
            }
            tuner.tune(r.centerMhz, gainFor(cfg, r))
            tuners[r.receiverId] = tuner
    }

    private fun gainFor(cfg: FeederConfig, r: us.copix.meshrelay.feeder.plan.ReceiverOut): Double =
        cfg.receivers.find { it.serial == r.serial }?.gain ?: cfg.sdr.gain

    private fun channelFault(
        ch: us.copix.meshrelay.feeder.config.Channel,
        assigned: us.copix.meshrelay.feeder.plan.ChannelOut?,
        outOfBand: Boolean,
    ): String {
        if (!ch.enabled) return ""
        if (assigned != null && assigned.receiverId.isBlank() && assigned.reason.isNotBlank()) {
            return assigned.reason
        }
        val tuner = assigned?.receiverId?.takeIf { it.isNotEmpty() }?.let { tuners[it] }
        val tunerFault = tuner?.fault().orEmpty()
        if (tuner == null || tunerFault.isNotBlank()) {
            return tunerFault.ifBlank {
                "This channel has no receiver. Plug in an Airspy or RTL-SDR and allow USB access."
            }
        }
        if (outOfBand) {
            return "This frequency is outside the stick's bandwidth. Split the list across two SDRs or use a wider Airspy rate."
        }
        if (ch.digital) {
            val session = sessions.entries.firstOrNull { it.key.contains("|${ch.id}|") }?.value
            if (session != null && !session.online()) {
                val why = session.lastError().ifBlank { "not connected" }
                return "Audio is not reaching MeshRelay ($why)."
            }
            return ""
        }
        val session = sessions.entries.firstOrNull { it.key.contains("|${ch.id}|") }?.value
        if (session != null && !session.online()) {
            val why = session.lastError().ifBlank { "not connected" }
            return "Audio is not reaching MeshRelay ($why)."
        }
        return ""
    }

    private fun rebuildRuntimes(cfg: FeederConfig) {
        val keep = cfg.channels.map { it.id }.toSet()
        channelRuntime.keys.filter { it !in keep }.forEach { channelRuntime.remove(it) }
        for (ch in cfg.channels) {
            val existing = channelRuntime[ch.id]
            if (existing != null &&
                existing.frequencyMhz == ch.frequencyMhz &&
                existing.digital == ch.digital &&
                existing.mode.equals(ch.mode, ignoreCase = true)
            ) {
                existing.receiverId = assignment.channels.find { it.channelId == ch.id }?.receiverId.orEmpty()
                continue
            }
            val am = ch.mode.equals("AM", ignoreCase = true)
            val gate = if (!ch.digital) {
                ToneGate(ch.toneType, ch.toneHz, ch.dcsCode, cfg.opusHz, cfg.prerollMs, cfg.hangMs, am = am)
            } else null
            channelRuntime[ch.id] = ChannelRuntime(
                id = ch.id,
                name = ch.name,
                digital = ch.digital,
                frequencyMhz = ch.frequencyMhz,
                mode = ch.mode.ifBlank { "NFM" },
                gate = gate,
                mdc = if (!ch.digital && !am) MdcDecoder(cfg.opusHz) else null,
                encoder = OpusEncoder(cfg.opusHz),
                receiverId = assignment.channels.find { it.channelId == ch.id }?.receiverId.orEmpty(),
            )
        }
    }

    private fun rebuildSessions(cfg: FeederConfig) {
        val wanted = mutableSetOf<String>()
        for (srv in cfg.servers.filter { it.enabled }) {
            for (feed in srv.feeds) {
                if (feed.lmrUsername.isNotBlank()) {
                    val key = "${srv.id}|${feed.channelId}|lmr"
                    wanted += key
                    if (!sessions.containsKey(key)) {
                        val c = Mrs1Client(
                            SessionConfig(
                                host = srv.host,
                                port = srv.port,
                                username = feed.lmrUsername,
                                password = feed.lmrPassword,
                                agency = srv.agency,
                                needFloor = false,
                                label = feed.lmrUsername,
                            )
                        )
                        c.start()
                        sessions[key] = c
                    }
                }
                if (feed.zelloUsername.isNotBlank()) {
                    val key = "${srv.id}|${feed.channelId}|zello"
                    wanted += key
                    if (!sessions.containsKey(key)) {
                        val c = Mrs1Client(
                            SessionConfig(
                                host = srv.host,
                                port = srv.port,
                                username = feed.zelloUsername,
                                password = feed.zelloPassword,
                                agency = srv.agency,
                                channel = feed.zelloMeshChannel,
                                forceJoin = true,
                                needFloor = true,
                                label = feed.zelloUsername,
                            )
                        )
                        c.start()
                        sessions[key] = c
                    }
                }
            }
        }
        sessions.keys.filter { it !in wanted }.forEach { k ->
            sessions.remove(k)?.stop()
        }
    }

    private fun closeAll() {
        sessions.values.forEach { it.stop() }
        sessions.clear()
        tuners.values.forEach { it.close() }
        tuners.clear()
        channelRuntime.clear()
    }

    @Volatile private var lastUsbFingerprint: String = ""

    private suspend fun runLoop() {
        lastUsbFingerprint = usb.fingerprint()
        var usbPoll = 0
        var windowStart = System.nanoTime()
        var windowBusyNs = 0L
        while (scope.isActive) {
            if (!paused.get()) {
                val t0 = System.nanoTime()
                synchronized(processLock) { tick() }
                windowBusyNs += System.nanoTime() - t0
            }
            val wall = System.nanoTime() - windowStart
            if (wall >= 2_000_000_000L) {
                loopBusyPermille.set(windowBusyNs * 1000L / wall)
                windowStart = System.nanoTime()
                windowBusyNs = 0L
            }
            usbPoll++
            // Re-scan USB ~every 2s in case attach broadcasts are missed (hubs / OTG).
            if (usbPoll >= 100) {
                usbPoll = 0
                try {
                    val fp = usb.fingerprint()
                    if (fp != lastUsbFingerprint) {
                        lastUsbFingerprint = fp
                        usb.requestAll()
                        rebuild("usb-poll")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "usb-poll failed", e)
                }
            }
            delay(5)
        }
    }

    private fun tick() {
        val cfg = store.current()
        val now = System.currentTimeMillis()
        var usedNs = 0L
        for (r in assignment.receivers.filter { it.status == "In use" }) {
            val tuner = tuners[r.receiverId] ?: continue
            val analogChans = cfg.channels.filter {
                it.enabled && !it.digital && assignment.channels.find { c -> c.channelId == it.id }?.receiverId == r.receiverId
            }
            val offsets = analogChans.associate { ch ->
                ch.id to (ch.frequencyMhz - r.centerMhz) * 1e6
            }
            val modes = analogChans.associate { ch -> ch.id to ch.mode.ifBlank { "NFM" } }
            val key = offsets.entries.sortedBy { it.key }.joinToString("|") {
                "${it.key}:${"%.1f".format(it.value)}:${modes[it.key]}"
            } + "|${cfg.opusHz}|${tuner.sampleRateHz().toInt()}"
            val multi = if (analogChans.isEmpty()) null else {
                nfmByReceiver[r.receiverId]?.takeIf { it.first == key }?.second
                    ?: MultiChannelNfm(tuner.sampleRateHz(), cfg.opusHz, offsets, modes).also {
                        nfmByReceiver[r.receiverId] = key to it
                    }
            }
            val digitalChans = if (cfg.digital.enabled) {
                cfg.channels.filter {
                    it.enabled && it.digital && assignment.channels.find { c -> c.channelId == it.id }?.receiverId == r.receiverId
                }
            } else emptyList()
            // Unique DMR sites for this stick (Paty + Milligan, etc.), built once per tick.
            val digitalByHz = linkedMapOf<Long, MutableSet<String>>()
            for (ch in digitalChans) {
                for (mhz in ch.receiveMhzList(cfg)) {
                    val hz = Math.round(mhz * 1_000_000.0)
                    if (hz <= 0L) continue
                    digitalByHz.getOrPut(hz) { linkedSetOf() }.add(ch.id)
                }
            }
            // Drain queued IQ. Paty stays on every chunk. While a DMR call is
            // actually in voice, analog gate/Opus yields so Sheriff/Detention
            // on this same stick do not delay the Police packets.
            val started = System.nanoTime()
            var chunk = 0
            val budgetUs = if (tuner.queueDepth() > 32) TICK_CATCHUP_US else TICK_BUDGET_US
            while (System.nanoTime() - started < budgetUs * 1_000L) {
                val behind = tuner.queueDepth() > 40
                val iq = tuner.readIq(if (behind) 16384 else 8192)
                if (iq.size < 4) break
                chunk++
                try {
                    val dmrVoice = digitalChans.any { ch ->
                        val heard = channelRuntime[ch.id]?.lastHeardAt ?: 0L
                        heard > 0L && now - heard < 1_500L
                    }
                    if (digitalByHz.isNotEmpty()) {
                        for ((hz, ids) in digitalByHz) {
                            val offsetHz = hz - r.centerMhz * 1e6
                            val siteKey = Math.round(offsetHz)
                            val lastActive = dmrSiteLastActiveMs[siteKey] ?: 0L
                            val hot = now - lastActive < DMR_HOT_SITE_MS
                            val everSynced = (repeaterStatus[siteKey]?.syncCount ?: 0L) > 0L
                            // Paty stays on every chunk — that full scan is what restored voice.
                            // A site that has never synced (Milligan) is sampled 1/16 so it
                            // cannot spend a second full decode on the voice budget.
                            if (!everSynced && !hot && (chunk % 16) != 1) continue
                            handleDigital(
                                iq,
                                tuner.sampleRateHz(),
                                offsetHz,
                                hz / 1e6,
                                cfg,
                                now,
                                ids,
                                captureIq = !behind && !dmrVoice && (chunk % 8 == 0),
                            )
                        }
                    }
                    val runAnalog = multi != null && !behind && !dmrVoice
                    if (runAnalog) {
                        val pcmMap = multi!!.process(iq)
                        for ((chId, db) in multi.rfLevels()) {
                            channelRuntime[chId]?.rfDb = db
                        }
                        for ((chId, pcm) in pcmMap) {
                            handleAnalog(chId, pcm, now, tuner)
                            if (chunk % 4 == 0) captureAnalog(chId, pcm)
                        }
                    } else if (multi != null && chunk % 8 == 0) {
                        // Keep RF meters alive while DMR voice or catch-up owns the tick.
                        multi.process(iq)
                        for ((chId, db) in multi.rfLevels()) {
                            channelRuntime[chId]?.rfDb = db
                        }
                    }
                } finally {
                    tuner.recycle(iq)
                }
            }
            usedNs += System.nanoTime() - started
        }
        tickUsedUs.set(usedNs / 1_000L)

        sampleTraffic(now)
    }

    /** 1 Hz traffic history: 0 idle, 1 heard recently, 2 tone-open / actively gated (Linux parity). */
    private fun sampleTraffic(now: Long) {
        val sec = now / 1000L
        channelRuntime.values.forEach { rt ->
            if (rt.lastTrafficSec == sec) return@forEach
            rt.lastTrafficSec = sec
            val v = when {
                rt.toneOpen -> 2
                rt.lastSentAt > 0 && now - rt.lastSentAt < 1000L -> 2
                rt.lastHeardAt > 0 && now - rt.lastHeardAt < 3000L -> 1
                rt.lastAudioAt > 0 && now - rt.lastAudioAt < 3000L -> 1
                else -> 0
            }
            // Oldest → left, newest → right (same as Linux feeder).
            System.arraycopy(rt.traffic, 1, rt.traffic, 0, rt.traffic.size - 1)
            rt.traffic[rt.traffic.size - 1] = v
            rt.trafficIdx = (rt.trafficIdx + 1).coerceAtMost(rt.traffic.size)
        }
    }

    private fun handleAnalog(channelId: String, pcm: FloatArray, now: Long, tuner: SdrTuner) {
        val rt = channelRuntime[channelId] ?: return
        val gate = rt.gate ?: return
        val result = gate.process(pcm, now)
        rt.toneOpen = result.open
        if (result.transmit.isNotEmpty()) {
            if (rt.lastAudioAt > 0) {
                val gap = now - rt.lastAudioAt
                if (gap > 80) {
                    if (gap > rt.gapMaxMs) rt.gapMaxMs = gap
                } else {
                    rt.gapMaxMs = (rt.gapMaxMs * 0.8).toLong()
                }
            }
            rt.lastAudioAt = now
            rt.lastHeardAt = now
            rt.airtimeSamples += result.transmit.size
            rt.airtimeMs = rt.airtimeSamples * 1000L / 16000
            val unit = rt.mdc?.process(result.transmit).orEmpty()
            if (unit.isNotBlank()) rt.lastUnitId = unit
            val opus = rt.encoder.encode(result.transmit)
            sendToChannel(channelId, opus)
            rt.quality = when {
                tuner.fault().isNotBlank() -> "No RF"
                tuner.lossPercent() > 5.0 || (tuner.sampleDrops > 500 && rt.gapMaxMs > 250) -> "Choppy"
                rt.gapMaxMs > 400 -> "Choppy"
                (rt.gate?.noiseLevel() ?: 0.0) > 0.55 -> "Noisy"
                else -> "Clear"
            }
        }
        if (result.endTalk) {
            rt.calls++
            rt.gapMaxMs = 0
        }
    }

    private fun handleDigital(
        iq: FloatArray,
        sampleRate: Double,
        offsetHz: Double,
        receiveMhz: Double,
        cfg: FeederConfig,
        now: Long,
        channelIds: Set<String>,
        captureIq: Boolean = true,
    ) {
        val routes = resolveDigitalRoutes(cfg, channelIds)
        val key = Math.round(offsetHz).toLong()
        val decoder = dmrByOffset.getOrPut(key) { DmrDecoder() }
        val decodeStarted = System.nanoTime()
        val result = decoder.scanAtOffset(iq, sampleRate, offsetHz, routes)
        val decodeUs = (System.nanoTime() - decodeStarted) / 1_000L
        val counters = result.counters
        val prev = repeaterStatus[key]
        val hadSync = prev?.sync == true
        if (result.sync || result.calls.isNotEmpty() || counters.syncCount > (prev?.syncCount ?: 0L)) {
            dmrSiteLastActiveMs[key] = now
        }
        if (result.sync && !hadSync) {
            pushAudioEvent("", "sync", "%.4f MHz sync".format(receiveMhz))
        }
        // Capture is a full-rate mixer. Data syncs stay up for 300 ms, so capturing
        // on every sync ran that mixer on most chunks and jittered the voice path.
        // Keep the 1/8 throttle, and still grab a chunk when voice PCM is released.
        val captureId = "dmr-%.4f".format(receiveMhz)
        capture.ensure(captureId, 48000, 2, 90)
        if (captureIq || result.calls.isNotEmpty()) {
            captureDmrIq(captureId, iq, sampleRate, offsetHz)
        }
        dmrCaptureAlias[captureId] = channelIds.toList()
        for (chId in channelIds) dmrCaptureByChannel[chId] = captureId

        if (result.unknownTgVoiceMs > 0 ||
            result.detail.contains("talkgroup unknown", ignoreCase = true)
        ) {
            pushAudioEvent("", "dmr-drop", "%.4f MHz voice, talkgroup unknown".format(receiveMhz))
            Log.i(TAG, "DMR voice dropped — talkgroup unknown @ %.4f MHz".format(receiveMhz))
        }

        repeaterStatus[key] = DigitalRepeaterStatus(
            key = key.toString(),
            receiveMhz = receiveMhz,
            offsetHz = offsetHz,
            sync = result.sync,
            detail = result.detail,
            lastTalkgroup = result.calls.firstOrNull()?.talkgroup
                ?: prev?.lastTalkgroup.orEmpty(),
            syncCount = counters.syncCount,
            voiceSyncCount = counters.voiceSyncCount,
            dataSyncCount = counters.dataSyncCount,
            lcHits = counters.lcHits,
            voiceErrs = counters.voiceErrs,
            sliceRejects = counters.sliceRejects,
            framesSynth = counters.framesSynth,
            meanSliceErr = Math.round(counters.meanSliceErr * 1000) / 1000.0,
            syncSpacingErr = Math.round(counters.syncSpacingErr * 100) / 100.0,
            freqOffsetHz = Math.round(counters.freqOffsetHz * 10) / 10.0,
            unknownTgVoiceMs = counters.unknownTgVoiceMs,
            decodeUs = decodeUs,
            channelEnergy = result.channelEnergy,
            rfDb = counters.rfDb,
        )
        for (chId in channelIds) {
            channelRuntime[chId]?.rfDb = counters.rfDb
        }
        // Always refresh aggregate DMR status. The old gate left "assembling voice"
        // stuck after the burst ended because idle results were ignored while receiving=true.
        val anySync = repeaterStatus.values.any { it.sync }
        val live = repeaterStatus.values.firstOrNull { it.sync }
        digitalStatus = digitalStatus.copy(
            enabled = true,
            receiving = anySync || result.calls.isNotEmpty(),
            detail = when {
                result.calls.isNotEmpty() -> result.detail
                live != null -> live.detail.ifBlank { "DMR sync" }
                else -> result.detail.ifBlank { "DMR idle" }
            },
            channelEnergy = when {
                result.calls.isNotEmpty() || result.sync -> result.channelEnergy
                live != null -> live.channelEnergy
                else -> 0.0
            },
            lastTalkgroup = result.calls.firstOrNull()?.talkgroup ?: digitalStatus.lastTalkgroup,
        )
        val activeDigitalIds = mutableSetOf<String>()
        for (call in result.calls) {
            val tg = call.talkgroup.toIntOrNull() ?: -1
            var routeChannel = routes.firstOrNull { routeMatches(it.first, tg) }?.second
            if (routeChannel == null && tg > 0) {
                // Optional per-system default channel (off by default).
                routeChannel = defaultDigitalChannel(cfg, channelIds)
            }
            if (routeChannel == null) {
                if (tg > 0) {
                    var announced = false
                    for (chId in channelIds) {
                        val rt = channelRuntime[chId] ?: continue
                        rt.digitalSync = result.sync
                        rt.unrouted = true
                        rt.lastTalkgroup = call.talkgroup
                        rt.encrypted = call.encrypted
                        if (!announced && rt.stage != "unrouted") {
                            pushAudioEvent(chId, "unrouted", "TG ${call.talkgroup} has no route")
                            Log.i(TAG, "voice, talkgroup unknown/unrouted TG$tg")
                            announced = true
                        }
                    }
                }
                continue
            }
            if (routeChannel !in channelIds && channelIds.isNotEmpty()) continue
            val rt = channelRuntime[routeChannel] ?: continue
            activeDigitalIds += routeChannel
            rt.unrouted = false
            rt.digitalSync = true
            rt.lastTalkgroup = call.talkgroup
            rt.encrypted = call.encrypted
            digitalStatus = digitalStatus.copy(
                lastTalkgroup = call.talkgroup,
                lastChannelId = routeChannel,
                receiving = true,
                detail = result.detail,
            )
            val starting = rt.lastHeardAt == 0L || now - rt.lastHeardAt > 1000L
            rt.toneOpen = true
            rt.lastHeardAt = now
            if (call.encrypted || call.pcm.isEmpty()) {
                rt.quality = "encrypted"
                if (call.encrypted) pushAudioEvent(routeChannel, "encrypted", "TG ${call.talkgroup} encrypted")
                continue
            }
            if (starting) {
                rt.calls++
                pushAudioEvent(routeChannel, "talkgroup", "TG ${call.talkgroup} clear")
            }
            rt.lastUnitId = call.radioId
            rt.airtimeMs += (call.pcm.size * 1000L / cfg.opusHz)
            val choppyUsb = tuners[rt.receiverId]?.let { t ->
                t.queueDepth() > 40 || t.sampleDrops > 200
            } == true
            rt.quality = when {
                call.voiceErrs > call.pcm.size / 320 * 3 -> "Noisy"
                choppyUsb -> "Choppy"
                else -> "Clear"
            }
            val wasSilent = rt.lastSentAt == 0L || now - rt.lastSentAt > 1500L
            val opus = rt.encoder.encode(call.pcm)
            sendToChannel(routeChannel, opus)
            rt.lastSentAt = now
            rt.lastAudioAt = now
            if (wasSilent && opus.isNotEmpty()) {
                pushAudioEvent(routeChannel, "sending", "first Opus for TG ${call.talkgroup}")
            }
        }
        // Only the routed talkgroup channel opens; bare sync does not light siblings.
        for (ch in cfg.channels.filter { it.enabled && it.digital && it.id in channelIds }) {
            val rt = channelRuntime[ch.id] ?: continue
            rt.digitalSync = result.sync
            if (ch.id in activeDigitalIds) continue
            if (rt.lastHeardAt == 0L || now - rt.lastHeardAt > 800L) {
                rt.toneOpen = false
                if (!result.sync) {
                    rt.unrouted = false
                    rt.encrypted = false
                }
                if (rt.quality == "DMR sync" || rt.quality == "encrypted") rt.quality = "—"
            } else if (result.sync && activeDigitalIds.isEmpty()) {
                rt.quality = "DMR sync"
            }
        }
    }

    /**
     * Prefer explicit digital.routes. When a digital channel has a talkgroup but no route row,
     * use the channel's own talkgroup field (Setup saves it; older configs omit routes).
     */
    private fun resolveDigitalRoutes(
        cfg: FeederConfig,
        channelIds: Set<String>,
    ): List<Pair<String, String>> {
        val routes = cfg.digital.routes
            .filter { it.talkgroup.isNotBlank() && it.channelId.isNotBlank() }
            .map { it.talkgroup to it.channelId }
            .toMutableList()
        val routedChannels = routes.map { it.second }.toSet()
        for (ch in cfg.channels.filter { it.enabled && it.digital && it.id in channelIds }) {
            if (ch.id in routedChannels) continue
            val tg = talkgroupKey(ch.talkgroup)
            if (tg.isBlank()) continue
            routes += ch.talkgroup to ch.id
        }
        return routes
    }

    private fun sendToChannel(channelId: String, frames: List<ByteArray>) {
        if (frames.isEmpty()) return
        val rt = channelRuntime[channelId]
        sessions.forEach { (key, client) ->
            if (key.contains("|$channelId|")) {
                val before = client.sent()
                for (frame in frames) client.sendOpus(frame)
                if (client.sent() > before) {
                    rt?.lastSentAt = System.currentTimeMillis()
                }
            }
        }
    }

    companion object {
        private const val TAG = "FeederEngine"
        private const val TRAFFIC_HISTORY_SEC = 600 // 10 minutes
        private const val TICK_BUDGET_US = 60_000L
        /** Extra budget when a stick's IQ queue is backing up (Airspy + DMR). */
        private const val TICK_CATCHUP_US = 100_000L
        /** Keep scanning a DMR site every chunk for this long after sync/voice. */
        private const val DMR_HOT_SITE_MS = 45_000L
        private const val AUDIO_EVENT_LIMIT = 30
        private const val USB_PERMISSION_FAULT =
            "USB permission is missing. Tap Allow on the prompt. If no prompt appears, unplug and replug the stick. On an Atlas device, set Knox USB host (OTG) to Allowed, include USB class VEN or leave the class list empty, and add USB default access for com.copix.meshrelayandroidfeeder vendor 1d50 product 60a1."
        private const val USB_OPEN_FAULT =
            "Android refused to open the SDR. Replug it and tap Allow. If Atlas manages this phone, USB host (OTG) must be Allowed and this app needs default USB access for vendor 1d50 product 60a1."
        @Volatile private var instance: FeederEngine? = null

        fun get(context: Context): FeederEngine {
            return instance ?: synchronized(this) {
                instance ?: FeederEngine(context).also { instance = it }
            }
        }
    }
}
