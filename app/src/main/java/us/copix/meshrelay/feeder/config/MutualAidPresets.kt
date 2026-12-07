package us.copix.meshrelay.feeder.config

/**
 * Optional national interoperability receive presets (NIFOG-style names).
 * Not preloaded. The operator must choose to add them.
 * Receive uses carrier squelch; the 156.7 Hz tone is a transmit tone and is not required for RX.
 */
object MutualAidPresets {
    fun vhfChannels(): List<Channel> = listOf(
        Channel(id = "vcall10", name = "VCALL10", frequencyMhz = 155.7525, toneType = "none", enabled = true, priority = 40),
        Channel(id = "vtac11", name = "VTAC11", frequencyMhz = 151.1375, toneType = "none", enabled = true, priority = 41),
        Channel(id = "vtac12", name = "VTAC12", frequencyMhz = 154.4525, toneType = "none", enabled = true, priority = 42),
        Channel(id = "vtac13", name = "VTAC13", frequencyMhz = 158.7375, toneType = "none", enabled = true, priority = 43),
        Channel(id = "vtac14", name = "VTAC14", frequencyMhz = 159.4725, toneType = "none", enabled = true, priority = 44),
    )

    fun uhfChannels(): List<Channel> = listOf(
        Channel(id = "ucall40", name = "UCALL40", frequencyMhz = 453.2125, toneType = "none", enabled = true, priority = 50),
        Channel(id = "utac41", name = "UTAC41", frequencyMhz = 453.4625, toneType = "none", enabled = true, priority = 51),
        Channel(id = "utac42", name = "UTAC42", frequencyMhz = 453.7125, toneType = "none", enabled = true, priority = 52),
        Channel(id = "utac43", name = "UTAC43", frequencyMhz = 453.8625, toneType = "none", enabled = true, priority = 53),
    )

    fun merge(into: FeederConfig, packs: List<List<Channel>>): FeederConfig {
        val existing = into.channels.map { it.id }.toSet()
        val add = packs.flatten().filter { it.id !in existing }
        return into.copy(channels = into.channels + add)
    }
}
