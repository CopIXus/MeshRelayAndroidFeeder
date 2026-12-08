package us.copix.meshrelay.feeder.config

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class FeederConfig(
    @SerialName("status_listen") val statusListen: String = "0.0.0.0:8820",
    @SerialName("console_password") val consolePassword: String = "",
    @SerialName("opus_hz") val opusHz: Int = 16000,
    @SerialName("preroll_ms") val prerollMs: Int = 400,
    @SerialName("hang_ms") val hangMs: Int = 800,
    @SerialName("ui_title") val uiTitle: String = "Mesh Relay Feeder",
    val channels: List<Channel> = emptyList(),
    val servers: List<Server> = emptyList(),
    val sdr: SdrConfig = SdrConfig(),
    val digital: DigitalConfig = DigitalConfig(),
    val systems: List<RadioSystem> = emptyList(),
    val receivers: List<Receiver> = emptyList(),
    val tak: TakConfig = TakConfig(),
    @SerialName("config_source") val configSource: String = "empty",
    @SerialName("config_applied_at") val configAppliedAt: Long = 0L,
)

/**
 * Conventional DMR listens on the system repeater, not on a talkgroup row.
 * Elizabethton police (TG 1) and fire (TG 4) share Paty Hill; that frequency
 * is the first entry on the system. Analog channels keep their own frequency.
 */
fun Channel.receiveMhz(config: FeederConfig): Double {
    if (!digital) return frequencyMhz
    val sys = config.systems.find { systemId.isNotBlank() && it.id == systemId }
    val listed = sys?.frequenciesMhz?.firstOrNull { it > 0.0 } ?: 0.0
    return if (listed > 0.0) listed else frequencyMhz
}

@Serializable
data class Channel(
    val id: String = "",
    val name: String = "",
    @SerialName("frequency_mhz") val frequencyMhz: Double = 0.0,
    val mode: String = "NFM",
    @SerialName("tone_type") val toneType: String = "none",
    @SerialName("tone_hz") val toneHz: Double = 0.0,
    @SerialName("dcs_code") val dcsCode: String = "",
    val enabled: Boolean = true,
    val digital: Boolean = false,
    @SerialName("system_id") val systemId: String = "",
    val talkgroup: String = "",
    val priority: Int = 50,
    @SerialName("device_id") val deviceId: String = "",
    val lat: Double? = null,
    val lon: Double? = null,
    val address: String = "",
)

@Serializable
data class Server(
    val id: String = "",
    val host: String = "",
    val port: Int = 5000,
    val agency: String = "",
    val spk: String = "",
    val feeds: List<Feed> = emptyList(),
    val enabled: Boolean = true,
)

@Serializable
data class Feed(
    @SerialName("channel_id") val channelId: String = "",
    @SerialName("lmr_username") val lmrUsername: String = "",
    @SerialName("lmr_password") val lmrPassword: String = "",
    @SerialName("zello_username") val zelloUsername: String = "",
    @SerialName("zello_password") val zelloPassword: String = "",
    @SerialName("zello_mesh_channel") val zelloMeshChannel: Int = 0,
)

@Serializable
data class SdrConfig(
    val mode: String = "rtl",
    val devices: List<SdrDevice> = emptyList(),
    val gain: Double = 32.8,
)

@Serializable
data class SdrDevice(
    val id: String = "",
    val label: String = "",
    val serial: String = "",
    val mode: String = "rtl",
    @SerialName("center_mhz") val centerMhz: Double = 0.0,
    val gain: Double = 32.8,
    val locked: Boolean = false,
)

@Serializable
data class DigitalConfig(
    val enabled: Boolean = true,
    val routes: List<DigitalRoute> = emptyList(),
)

@Serializable
data class DigitalRoute(
    val talkgroup: String = "",
    @SerialName("channel_id") val channelId: String = "",
    val label: String = "",
    @SerialName("system_id") val systemId: String = "",
)

@Serializable
data class RadioSystem(
    val id: String = "",
    val name: String = "",
    val protocol: String = "dmr",
    val kind: String = "conventional",
    @SerialName("frequencies_mhz") val frequenciesMhz: List<Double> = emptyList(),
    @SerialName("control_mhz") val controlMhz: List<Double> = emptyList(),
    @SerialName("voice_mhz") val voiceMhz: List<Double> = emptyList(),
    val modulation: String = "",
)

@Serializable
data class Receiver(
    val serial: String = "",
    val label: String = "",
    val profile: String = "rtlsdr",
    val role: String = "",
    val gain: Double = 32.8,
    val ppm: Double = 0.0,
    @SerialName("center_mhz") val centerMhz: Double = 0.0,
    val locked: Boolean = false,
)

@Serializable
data class TakConfig(
    val enabled: Boolean = false,
    val host: String = "",
    val port: Int = 8089,
    @SerialName("cert_file") val certFile: String = "",
    @SerialName("key_file") val keyFile: String = "",
    @SerialName("ca_file") val caFile: String = "",
    @SerialName("insecure_skip_verify") val insecureSkipVerify: Boolean = false,
    val allowlist: List<String> = emptyList(),
    val callsign: String = "",
)
