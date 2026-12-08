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
)

@Serializable
data class ChannelStatus(
    val id: String = "",
    val name: String = "",
    val enabled: Boolean = false,
    val digital: Boolean = false,
    @SerialName("frequency_mhz") val frequencyMhz: Double = 0.0,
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
    @SerialName("usb_frames") val usbFrames: Long = 0,
    @SerialName("sim_fallbacks") val simFallbacks: Long = 0,
    @SerialName("iq_source") val iqSource: String = "",
    val serial: String = "",
)

@Serializable
data class UsbDeviceInfo(
    val id: String = "",
    val name: String = "",
    val serial: String = "",
    val vendorId: Int = 0,
    val productId: Int = 0,
    val profile: String = "rtlsdr",
    val supported: Boolean = true,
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
)
