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
        // Hysteresis: need a short present streak before opening.
        assertFalse(g.process(loud, t0).open)
        assertFalse(g.process(loud, t0 + 10).open)
        val open = g.process(loud, t0 + 20)
        assertTrue(open.open)
        val duringHang = g.process(quiet, t0 + 50)
        assertTrue(duringHang.open)
        val afterHang = g.process(quiet, t0 + 500)
        assertFalse(afterHang.open)
        assertTrue(afterHang.endTalk)
    }
}
