package us.copix.meshrelay.feeder.tak

import us.copix.meshrelay.feeder.config.TakConfig

data class TakSnapshot(
    val enabled: Boolean = false,
    val online: Boolean = false,
    val host: String = "",
    val sent: Long = 0,
    val detail: String = "",
    val allowlistCount: Int = 0,
)

/** TAK CoT enrollment placeholder. Cert material is required before streaming. */
class TakClient {
    @Volatile private var cfg = TakConfig()
    @Volatile private var detail = "client cert missing — enroll or place cert.pem, key.pem, and ca.pem"
    private var sent = 0L

    fun apply(config: TakConfig) {
        cfg = config
        detail = when {
            !config.enabled -> "off"
            config.host.isBlank() -> "host required"
            config.certFile.isBlank() -> "client cert missing — enroll or place cert.pem, key.pem, and ca.pem"
            else -> "ready"
        }
    }

    fun snapshot(): TakSnapshot = TakSnapshot(
        enabled = cfg.enabled,
        online = cfg.enabled && detail == "ready",
        host = cfg.host,
        sent = sent,
        detail = detail,
        allowlistCount = cfg.allowlist.size,
    )
}
