package us.copix.meshrelay.feeder.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToneGateTest {
    @Test
    fun hangKeepsGateOpenBriefly() {
        val g = ToneGate("none", 0.0, "", 16000, 0, 200)
        val loud = FloatArray(320) { 0.2f }
        val quiet = FloatArray(320) { 0.0f }
        val t0 = 1_000L
        val open = g.process(loud, t0)
        assertTrue(open.open)
        val duringHang = g.process(quiet, t0 + 50)
        assertTrue(duringHang.open)
        val afterHang = g.process(quiet, t0 + 500)
        assertFalse(afterHang.open)
        assertTrue(afterHang.endTalk)
    }
}
