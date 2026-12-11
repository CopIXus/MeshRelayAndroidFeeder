package us.copix.meshrelay.feeder.config

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import us.copix.meshrelay.feeder.plan.Assignment

@Serializable
data class StatusSnapshot(
    @SerialName("started_at") val startedAt: Long = 0L,
    val channels: List<ChannelStatus> = emptyList(),
    val sessions: List<SessionStatus> = emptyList(),
    val digital: DigitalStatus = DigitalStatus(),
    val receivers: List<ReceiverStatus> = emptyList(),
    val usb: List<UsbDeviceInfo> = emptyList(),
    val system: SystemStatus = SystemStatus(),
    val assignment: Assignment? = null,
    val paused: Boolean = false,
    val audio: AudioDebug = AudioDebug(),
    val tak: TakStatus = TakStatus(),
)

@Serializable
data class TakStatus(
    val enabled: Boolean = false,
    val online: Boolean = false,
    val host: String = "",
    val sent: Long = 0,
    val detail: String = "",
    @SerialName("allowlist_count") val allowlistCount: Int = 0,
    /** 1 when a TAK target is configured and reachable; 0 otherwise. */
    val connected: Int = 0,
    val configured: Int = 0,
)

@Serializable
data class ChannelStatus(
    val id: String = "",
    val name: String = "",
    val enabled: Boolean = false,
    val digital: Boolean = false,
    val mode: String = "NFM",
    @SerialName("frequency_mhz") val frequencyMhz: Double = 0.0,
    @SerialName("receive_mhz") val receiveMhz: Double = 0.0,
    @SerialName("tone_type") val toneType: String = "none",
    @SerialName("tone_hz") val toneHz: Double = 0.0,
    @SerialName("dcs_code") val dcsCode: String = "",
    @SerialName("tone_open") val toneOpen: Boolean = false,
    @SerialName("last_heard_at") val lastHeardAt: Long = 0L,
    @SerialName("last_heard_age_ms") val lastHeardAgeMs: Long = -1,
    val calls: Long = 0,
    @SerialName("airtime_ms") val airtimeMs: Long = 0,
    @SerialName("last_unit_id") val lastUnitId: String = "",
    @SerialName("receiver_id") val receiverId: String = "",
    val status: String = "Listening",
    val statusClass: String = "ok",
    val quality: String = "—",
    val traffic: List<Int> = emptyList(),
    val fault: String = "",
    /** FM noise above the voice band (1.0 = 5 kHz); low means a carrier is present. */
    @SerialName("squelch_noise") val squelchNoise: Double = -1.0,
    val carrier: Boolean = false,
    /** Why this channel is idle, gated, or sending. */
    val stage: String = "idle",
    @SerialName("stage_detail") val stageDetail: String = "",
    @SerialName("last_talkgroup") val lastTalkgroup: String = "",
    @SerialName("digital_sync") val digitalSync: Boolean = false,
    val unrouted: Boolean = false,
    val encrypted: Boolean = false,
    /** RF level in dB above the noise floor; -99 when unknown. */
    @SerialName("rf_db") val rfDb: Double = -99.0,
)

@Serializable
data class SessionStatus(
    val label: String = "",
    val server: String = "",
    @SerialName("channel_id") val channelId: String = "",
    val kind: String = "lmr",
    val online: Boolean = false,
    @SerialName("last_error") val lastError: String = "",
    val sent: Long = 0,
    val dropped: Long = 0,
)

@Serializable
data class DigitalStatus(
    val enabled: Boolean = false,
    val receiving: Boolean = false,
    val detail: String = "",
    @SerialName("last_talkgroup") val lastTalkgroup: String = "",
    @SerialName("last_channel_id") val lastChannelId: String = "",
    @SerialName("channel_energy") val channelEnergy: Double = 0.0,
    val repeaters: List<DigitalRepeaterStatus> = emptyList(),
)

@Serializable
data class DigitalRepeaterStatus(
    val key: String = "",
    @SerialName("receive_mhz") val receiveMhz: Double = 0.0,
    @SerialName("offset_hz") val offsetHz: Double = 0.0,
    val sync: Boolean = false,
    val detail: String = "",
    @SerialName("last_talkgroup") val lastTalkgroup: String = "",
    @SerialName("sync_count") val syncCount: Long = 0,
    @SerialName("voice_sync_count") val voiceSyncCount: Long = 0,
    @SerialName("data_sync_count") val dataSyncCount: Long = 0,
    @SerialName("lc_hits") val lcHits: Long = 0,
    @SerialName("voice_errs") val voiceErrs: Long = 0,
    @SerialName("slice_rejects") val sliceRejects: Long = 0,
    @SerialName("frames_synth") val framesSynth: Long = 0,
    @SerialName("mean_slice_err") val meanSliceErr: Double = 0.0,
    @SerialName("sync_spacing_err") val syncSpacingErr: Double = 0.0,
    @SerialName("freq_offset_hz") val freqOffsetHz: Double = 0.0,
    @SerialName("unknown_tg_voice_ms") val unknownTgVoiceMs: Long = 0,
    @SerialName("decode_us") val decodeUs: Long = 0,
    @SerialName("channel_energy") val channelEnergy: Double = 0.0,
    @SerialName("rf_db") val rfDb: Double = -99.0,
)

@Serializable
data class ReceiverStatus(
    val id: String = "",
    val label: String = "",
    val profile: String = "",
    val status: String = "Not needed",
    @SerialName("center_mhz") val centerMhz: Double = 0.0,
    @SerialName("channel_count") val channelCount: Int = 0,
    @SerialName("sample_drops") val sampleDrops: Long = 0,
    @SerialName("drops_per_sec") val dropsPerSec: Double = 0.0,
    @SerialName("usb_frames") val usbFrames: Long = 0,
    @SerialName("sim_fallbacks") val simFallbacks: Long = 0,
    @SerialName("iq_source") val iqSource: String = "",
    @SerialName("live_msps") val liveMsps: Double = 0.0,
    @SerialName("rate_msps") val rateMsps: Double = 0.0,
    @SerialName("queue_depth") val queueDepth: Int = 0,
    @SerialName("loss_pct") val lossPct: Double = 0.0,
    val serial: String = "",
)

@Serializable
data class UsbDeviceInfo(
    val id: String = "",
    val name: String = "",
    val serial: String = "",
    val vendorId: Int = 0,
    val productId: Int = 0,
    @SerialName("vendor_hex") val vendorHex: String = "",
    @SerialName("product_hex") val productHex: String = "",
    val profile: String = "rtlsdr",
    val supported: Boolean = true,
    @SerialName("has_permission") val hasPermission: Boolean = false,
)

@Serializable
data class SystemStatus(
    val hostname: String = "",
    val version: String = "",
    @SerialName("wifi_ip") val wifiIp: String = "",
    @SerialName("tailscale_ip") val tailscaleIp: String = "",
    @SerialName("console_url") val consoleUrl: String = "",
    @SerialName("battery_charging") val batteryCharging: Boolean = false,
    @SerialName("battery_pct") val batteryPct: Int = -1,
    @SerialName("thermal_status") val thermalStatus: String = "normal",
    @SerialName("config_source") val configSource: String = "",
    @SerialName("config_applied_at") val configAppliedAt: Long = 0L,
    @SerialName("transmit_capable") val transmitCapable: Boolean = false,
    val receiveOnly: Boolean = true,
    @SerialName("debug_note") val debugNote: String = "",
    @SerialName("cpu_pct") val cpuPct: Double = -1.0,
    @SerialName("ram_used_mb") val ramUsedMb: Long = -1,
    @SerialName("ram_avail_mb") val ramAvailMb: Long = -1,
    @SerialName("tick_budget_us") val tickBudgetUs: Long = 60_000,
    @SerialName("tick_used_us") val tickUsedUs: Long = 0,
    @SerialName("tick_used_pct") val tickUsedPct: Double = 0.0,
    @SerialName("app_log") val appLog: List<AppLogLine> = emptyList(),
)

@Serializable
data class AppLogLine(
    val at: Long = 0,
    val level: String = "",
    val source: String = "",
    val message: String = "",
    val hint: String = "",
)

/** Live audio decision trail for #live and GET /api/audio. */
@Serializable
data class AudioDebug(
    val channels: List<AudioChannelStage> = emptyList(),
    val events: List<AudioEvent> = emptyList(),
    val repeaters: List<DigitalRepeaterStatus> = emptyList(),
    val phone: PhoneStats = PhoneStats(),
    val receivers: List<ReceiverStatus> = emptyList(),
    val usb: List<UsbDeviceInfo> = emptyList(),
)

@Serializable
data class AudioChannelStage(
    val id: String = "",
    val name: String = "",
    val enabled: Boolean = true,
    val digital: Boolean = false,
    val mode: String = "NFM",
    @SerialName("frequency_mhz") val frequencyMhz: Double = 0.0,
    @SerialName("receive_mhz") val receiveMhz: Double = 0.0,
    @SerialName("tone_type") val toneType: String = "none",
    @SerialName("tone_hz") val toneHz: Double = 0.0,
    @SerialName("dcs_code") val dcsCode: String = "",
    @SerialName("receiver_id") val receiverId: String = "",
    val status: String = "",
    val fault: String = "",
    val stage: String = "idle",
    val detail: String = "",
    @SerialName("tone_open") val toneOpen: Boolean = false,
    val carrier: Boolean = false,
    @SerialName("squelch_noise") val squelchNoise: Double = -1.0,
    @SerialName("last_talkgroup") val lastTalkgroup: String = "",
    @SerialName("digital_sync") val digitalSync: Boolean = false,
    val unrouted: Boolean = false,
    val encrypted: Boolean = false,
    @SerialName("session_online") val sessionOnline: Boolean = false,
    @SerialName("session_error") val sessionError: String = "",
    @SerialName("frames_sent") val framesSent: Long = 0,
    @SerialName("frames_dropped") val framesDropped: Long = 0,
    @SerialName("last_sent_age_ms") val lastSentAgeMs: Long = -1,
    @SerialName("rf_db") val rfDb: Double = -99.0,
)

@Serializable
data class AudioEvent(
    val at: Long = 0L,
    val channel: String = "",
    val kind: String = "",
    val message: String = "",
)

@Serializable
data class PhoneStats(
    @SerialName("cpu_pct") val cpuPct: Double = -1.0,
    @SerialName("ram_used_mb") val ramUsedMb: Long = -1,
    @SerialName("ram_avail_mb") val ramAvailMb: Long = -1,
    @SerialName("thermal_status") val thermalStatus: String = "normal",
    @SerialName("tick_budget_us") val tickBudgetUs: Long = 60_000,
    @SerialName("tick_used_us") val tickUsedUs: Long = 0,
    @SerialName("tick_used_pct") val tickUsedPct: Double = 0.0,
    @SerialName("battery_pct") val batteryPct: Int = -1,
    @SerialName("battery_charging") val batteryCharging: Boolean = false,
)
