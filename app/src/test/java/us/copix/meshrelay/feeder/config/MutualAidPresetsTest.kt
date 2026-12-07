package us.copix.meshrelay.feeder.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MutualAidPresetsTest {
    @Test
    fun mergeDoesNotDuplicate() {
        val base = FeederConfig(channels = listOf(Channel(id = "vcall10", name = "VCALL10", frequencyMhz = 155.7525)))
        val merged = MutualAidPresets.merge(base, listOf(MutualAidPresets.vhfChannels()))
        assertEquals(5, merged.channels.size)
        assertTrue(merged.channels.any { it.id == "vtac11" })
    }
}
