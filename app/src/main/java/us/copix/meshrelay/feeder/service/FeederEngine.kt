package us.copix.meshrelay.feeder.service

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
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
import us.copix.meshrelay.feeder.audio.MdcDecoder
import us.copix.meshrelay.feeder.audio.MultiChannelNfm
import us.copix.meshrelay.feeder.audio.OpusEncoder
import us.copix.meshrelay.feeder.audio.ToneGate
import us.copix.meshrelay.feeder.config.ChannelStatus
import us.copix.meshrelay.feeder.config.ConfigStore
import us.copix.meshrelay.feeder.config.DigitalStatus
import us.copix.meshrelay.feeder.config.FeederConfig
import us.copix.meshrelay.feeder.config.ReceiverStatus
import us.copix.meshrelay.feeder.config.SessionStatus
import us.copix.meshrelay.feeder.config.StatusSnapshot
import us.copix.meshrelay.feeder.config.SystemStatus
import us.copix.meshrelay.feeder.config.receiveMhz
import us.copix.meshrelay.feeder.digital.DmrDecoder
import us.copix.meshrelay.feeder.digital.routeMatches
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
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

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

    @Volatile private var digitalStatus = DigitalStatus()
    private var usbReceiver: android.content.BroadcastReceiver? = null

    data class ChannelRuntime(
        val id: String,
        val name: String,
        val digital: Boolean,
        val frequencyMhz: Double,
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
        closeAll()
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
        val chans = cfg.channels.map { ch ->
            val rt = channelRuntime[ch.id]
            val assigned = assignment.channels.find { it.channelId == ch.id }
            val rxAssign = assignment.receivers.find { it.receiverId == assigned?.receiverId }
            val halfMhz = (tuners[assigned?.receiverId]?.sampleRateHz() ?: 0.0) / 1e6 * 0.40
            val rfMhz = ch.receiveMhz(cfg)
            val outOfBand = rxAssign != null && halfMhz > 0.2 &&
                kotlin.math.abs(rfMhz - rxAssign.centerMhz) > halfMhz
            val status = when {
                !ch.enabled -> "disabled" to ""
                assigned != null && assigned.receiverId.isBlank() -> assigned.status to "warn"
                outOfBand -> "Out of band" to "warn"
                rt?.toneOpen == true -> "Open" to "ok"
                rt != null && rt.lastHeardAt > 0 -> "Active" to "ok"
                assigned != null -> "Listening" to "ok"
                else -> "Listening" to "ok"
            }
            ChannelStatus(
                id = ch.id,
                name = ch.name,
                enabled = ch.enabled,
                digital = ch.digital,
                frequencyMhz = ch.frequencyMhz,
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
            )
        }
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
        val rx = assignment.receivers.map { r ->
            val t = tuners[r.receiverId]
            ReceiverStatus(
                id = r.receiverId,
                label = r.label.ifBlank { r.receiverId },
                profile = r.profile,
                status = r.status,
                centerMhz = r.centerMhz,
                channelCount = r.channelIds.size,
                sampleDrops = t?.sampleDrops ?: 0,
                usbFrames = t?.usbFrames ?: 0,
                simFallbacks = t?.simFallbacks ?: 0,
                iqSource = t?.iqSource().orEmpty(),
                serial = r.serial,
            )
        }
        return StatusSnapshot(
            startedAt = startedAt,
            channels = chans,
            sessions = sess,
            digital = digitalStatus,
            receivers = rx,
            usb = usbDevices,
            system = systemStatus(cfg, rx),
            assignment = assignment,
            paused = paused.get(),
        )
    }

    private fun systemStatus(cfg: FeederConfig, receivers: List<ReceiverStatus>): SystemStatus {
        val wifi = ipv4On("wlan", "eth", "ap")
        val tail = ipv4On("tun", "tailscale", "wg")
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val charging = bm.isCharging
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val active = receivers.filter { it.status == "In use" }
        val note = when {
            active.isEmpty() -> "No SDR in use"
            active.any { it.iqSource == "blocked" || it.iqSource.startsWith("airspy-") } ->
                active.firstOrNull { it.iqSource == "blocked" || it.iqSource.startsWith("airspy-") }?.iqSource
                    ?: "USB tuner is not receiving"
            active.any { it.iqSource.startsWith("airspy") } ->
                "Receiving ${active.joinToString { it.iqSource }}"
            active.any { it.sampleDrops > 100 } ->
                "High USB sample drops (${active.sumOf { it.sampleDrops }}) — check OTG power/hub"
            else -> "IQ path ${active.joinToString { it.iqSource.ifBlank { "unknown" } }}"
        }
        return SystemStatus(
            hostname = Build.MODEL,
            version = BuildConfig.VERSION_NAME,
            wifiIp = wifi,
            tailscaleIp = tail,
            consoleUrl = "http://${wifi.ifBlank { "127.0.0.1" }}:8820/",
            batteryCharging = charging,
            batteryPct = pct,
            thermalStatus = "normal",
            configSource = cfg.configSource,
            configAppliedAt = cfg.configAppliedAt,
            transmitCapable = false,
            receiveOnly = true,
            debugNote = note,
        )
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
        val cfg = store.current()
        val devices = try {
            usb.list()
        } catch (e: Exception) {
            Log.w(TAG, "usb list failed", e)
            emptyList()
        }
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
            if (tuners.containsKey(r.receiverId)) {
                tuners[r.receiverId]?.tune(r.centerMhz, cfg.sdr.gain)
                continue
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
                continue
            }
            if (!usb.hasPermission(match)) {
                usb.requestPermission(match)
                tuners[r.receiverId] = BlockedTuner(
                    r.receiverId, profile, r.serial, r.label, USB_PERMISSION_FAULT,
                )
                continue
            }
            val conn = usb.openDevice(match)
            if (conn == null) {
                usb.requestPermission(match)
                tuners[r.receiverId] = BlockedTuner(
                    r.receiverId, profile, r.serial, r.label, USB_OPEN_FAULT,
                )
                continue
            }
            val tuner = SdrFactory.create(match, conn, r.receiverId, profile, r.serial, r.label)
            tuner.open()
            if (tuner.fault().isNotBlank()) {
                Log.w(TAG, "tuner ${r.receiverId} ${tuner.fault()}")
            }
            tuner.tune(r.centerMhz, cfg.sdr.gain)
            tuners[r.receiverId] = tuner
        }
    }

    private fun channelFault(
        ch: us.copix.meshrelay.feeder.config.Channel,
        assigned: us.copix.meshrelay.feeder.plan.ChannelOut?,
        outOfBand: Boolean,
    ): String {
        if (!ch.enabled) return ""
        val tuner = tuners[assigned?.receiverId]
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
            if (existing != null && existing.frequencyMhz == ch.frequencyMhz && existing.digital == ch.digital) {
                existing.receiverId = assignment.channels.find { it.channelId == ch.id }?.receiverId.orEmpty()
                continue
            }
            val gate = if (!ch.digital) {
                ToneGate(ch.toneType, ch.toneHz, ch.dcsCode, cfg.opusHz, cfg.prerollMs, cfg.hangMs)
            } else null
            channelRuntime[ch.id] = ChannelRuntime(
                id = ch.id,
                name = ch.name,
                digital = ch.digital,
                frequencyMhz = ch.frequencyMhz,
                gate = gate,
                mdc = if (!ch.digital) MdcDecoder(cfg.opusHz) else null,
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
        while (scope.isActive) {
            if (!paused.get()) {
                tick()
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
        for (r in assignment.receivers.filter { it.status == "In use" }) {
            val tuner = tuners[r.receiverId] ?: continue
            val analogChans = cfg.channels.filter {
                it.enabled && !it.digital && assignment.channels.find { c -> c.channelId == it.id }?.receiverId == r.receiverId
            }
            val offsets = analogChans.associate { ch ->
                ch.id to (ch.frequencyMhz - r.centerMhz) * 1e6
            }
            val key = offsets.entries.sortedBy { it.key }.joinToString("|") { "${it.key}:${"%.1f".format(it.value)}" } + "|${cfg.opusHz}|${tuner.sampleRateHz().toInt()}"
            val multi = if (analogChans.isEmpty()) null else {
                nfmByReceiver[r.receiverId]?.takeIf { it.first == key }?.second
                    ?: MultiChannelNfm(tuner.sampleRateHz(), cfg.opusHz, offsets).also {
                        nfmByReceiver[r.receiverId] = key to it
                    }
            }
            val digitalChans = if (cfg.digital.enabled) {
                cfg.channels.filter {
                    it.enabled && it.digital && assignment.channels.find { c -> c.channelId == it.id }?.receiverId == r.receiverId
                }
            } else emptyList()
            // The tuner buffers a gap-free stream; drain everything queued so the
            // channelizer always sees contiguous IQ.
            val started = System.nanoTime()
            while (System.nanoTime() - started < 60_000_000L) {
                val iq = tuner.readIq(8192)
                if (iq.size < 4) break
                try {
                    if (multi != null) {
                        val pcmMap = multi.process(iq)
                        for ((chId, pcm) in pcmMap) {
                            handleAnalog(chId, pcm, now, tuner)
                        }
                    }
                    if (digitalChans.isNotEmpty()) {
                        val groups = digitalChans.groupBy { Math.round(it.receiveMhz(cfg) * 1_000_000.0) }
                        for ((hz, group) in groups) {
                            if (hz <= 0L) continue
                            handleDigital(
                                iq,
                                tuner.sampleRateHz(),
                                hz - r.centerMhz * 1e6,
                                cfg,
                                now,
                                group.map { it.id }.toSet(),
                            )
                        }
                    }
                } finally {
                    tuner.recycle(iq)
                }
            }
        }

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
                !tuner.iqSource().startsWith("airspy") -> tuner.iqSource()
                tuner.sampleDrops > 500 && rt.gapMaxMs > 250 -> "USB drops"
                rt.gapMaxMs > 400 -> "Choppy"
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
        cfg: FeederConfig,
        now: Long,
        channelIds: Set<String>,
    ) {
        val routes = cfg.digital.routes.map { it.talkgroup to it.channelId }
        val key = Math.round(offsetHz).toLong()
        val decoder = dmrByOffset.getOrPut(key) { DmrDecoder() }
        val result = decoder.scanAtOffset(iq, sampleRate, offsetHz, routes)
        if (result.sync || result.calls.isNotEmpty() || !digitalStatus.receiving) {
            digitalStatus = digitalStatus.copy(
                enabled = true,
                receiving = result.sync,
                detail = result.detail,
                channelEnergy = result.channelEnergy,
            )
        }
        val activeDigitalIds = mutableSetOf<String>()
        for (call in result.calls) {
            val route = cfg.digital.routes.find { routeMatches(it.talkgroup, call.talkgroup.toIntOrNull() ?: -1) }
                ?: continue
            if (route.channelId !in channelIds && channelIds.isNotEmpty()) continue
            val rt = channelRuntime[route.channelId] ?: continue
            activeDigitalIds += route.channelId
            digitalStatus = digitalStatus.copy(
                lastTalkgroup = call.talkgroup,
                lastChannelId = route.channelId,
                receiving = true,
                detail = result.detail,
            )
            val starting = rt.lastHeardAt == 0L || now - rt.lastHeardAt > 1000L
            rt.toneOpen = true
            rt.lastHeardAt = now
            if (call.encrypted || call.pcm.isEmpty()) {
                rt.quality = "encrypted"
                continue
            }
            if (starting) rt.calls++
            rt.lastUnitId = call.radioId
            rt.airtimeMs += (call.pcm.size * 1000L / cfg.opusHz)
            rt.quality = if (call.voiceErrs > call.pcm.size / 320 * 3) "Noisy" else "Clear"
            val opus = rt.encoder.encode(call.pcm)
            sendToChannel(route.channelId, opus)
            rt.lastSentAt = now
            rt.lastAudioAt = now
        }
        // Only the routed talkgroup channel opens; bare sync does not light siblings.
        for (ch in cfg.channels.filter { it.enabled && it.digital && it.id in channelIds }) {
            val rt = channelRuntime[ch.id] ?: continue
            if (ch.id in activeDigitalIds) continue
            if (rt.lastHeardAt == 0L || now - rt.lastHeardAt > 800L) {
                rt.toneOpen = false
                if (rt.quality == "DMR sync" || rt.quality == "encrypted") rt.quality = "—"
            } else if (result.sync && activeDigitalIds.isEmpty()) {
                rt.quality = "DMR sync"
            }
        }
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
