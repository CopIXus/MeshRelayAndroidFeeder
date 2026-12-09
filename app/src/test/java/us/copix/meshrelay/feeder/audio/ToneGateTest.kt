package us.copix.meshrelay.feeder.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class ToneGateTest {
    @Test
    fun hangKeepsGateOpenBriefly() {
        val g = ToneGate("none", 0.0, "", 16000, 0, 200)
        val loud = FloatArray(800) { 0.2f } // one 50 ms RMS block
        val quiet = FloatArray(800) { 0.0f }
        val t0 = 1_000L
        // Linux carrier squelch: needHits=2 on 50 ms blocks.
        assertFalse(g.process(loud, t0).open)
        assertTrue(g.process(loud, t0 + 10).open)
        // Hang keeps the gate open while the detector is still falling.
        assertTrue(g.process(quiet, t0 + 50).open)
        // needMiss=3 quiet blocks to close carrier, then hang (200 ms) must expire.
        g.process(quiet, t0 + 60)
        g.process(quiet, t0 + 70)
        assertTrue(g.process(quiet, t0 + 80).open) // still in hang after detector closed
        val afterHang = g.process(quiet, t0 + 500)
        assertFalse(afterHang.open)
        assertTrue(afterHang.endTalk)
    }

    @Test
    fun goertzelOpensOnCtcssTone() {
        val rate = 16000
        val hz = 100.0
        val det = CtcssDetector(hz, rate)
        // Sliding window needs ~2 hits; give voice + tone + a little noise.
        val rnd = java.util.Random(3)
        val tone = FloatArray(rate * 2) { i ->
            val pl = 0.12 * sin(2.0 * PI * hz * i / rate)
            val voice = 0.2 * sin(2.0 * PI * 900.0 * i / rate)
            val noise = rnd.nextGaussian() * 0.01
            (pl + voice + noise).toFloat().coerceIn(-1f, 1f)
        }
        assertTrue(det.process(tone))
    }

    @Test
    fun goertzelStaysShutOnVoiceWithoutTone() {
        val rate = 16000
        val det = CtcssDetector(146.2, rate)
        val voice = FloatArray(rate * 2) { i ->
            (0.3 * sin(2.0 * PI * 1000.0 * i / rate)).toFloat()
        }
        assertFalse(det.process(voice))
    }

    @Test
    fun noiseSquelchOpensOnQuietingCarrier() {
        val rate = 16000
        val sq = NoiseSquelch(rate)
        // Voice band + CTCSS, as a radio limits it: nothing above 3 kHz.
        val voice = FloatArray(rate / 2) { i ->
            (0.5 * sin(2.0 * PI * 1000.0 * i / rate) + 0.15 * sin(2.0 * PI * 100.0 * i / rate)).toFloat()
        }
        assertTrue(sq.process(voice))
        assertTrue(sq.level < 0.05)
    }

    @Test
    fun noiseSquelchStaysShutOnDiscriminatorNoise() {
        val rate = 16000
        val sq = NoiseSquelch(rate)
        val rnd = java.util.Random(7)
        val noise = FloatArray(rate) { (rnd.nextGaussian() * 0.6).toFloat().coerceIn(-1f, 1f) }
        assertFalse(sq.process(noise))
        assertTrue(sq.level > 0.3)
    }

    @Test
    fun gateSendsNothingWhenOnlyNoiseIsPresent() {
        val rate = 16000
        val g = ToneGate("dcs", 0.0, "023", rate, 250, 1000)
        val rnd = java.util.Random(11)
        var t = 0L
        repeat(100) {
            val chunk = FloatArray(320) { (rnd.nextGaussian() * 0.6).toFloat().coerceIn(-1f, 1f) }
            val r = g.process(chunk, t)
            assertTrue(r.transmit.isEmpty())
            t += 20
        }
    }

    @Test
    fun goertzelIgnoresNeighborTone() {
        val rate = 16000
        val det = CtcssDetector(100.0, rate)
        val block = rate * 2 / 5
        val neighbor = FloatArray(block * 3) { i ->
            (0.1 * sin(2.0 * PI * 146.2 * i / rate)).toFloat()
        }
        assertFalse(det.process(neighbor))
    }

    @Test
    fun amGateStaysShutOnEnvelopeNoise() {
        val rate = 16000
        val g = ToneGate("none", 0.0, "", rate, 0, 200, am = true)
        val rnd = java.util.Random(19)
        var t = 0L
        repeat(80) {
            // Residual AM envelope noise after DC removal (~0.03 RMS) must not open.
            val chunk = FloatArray(320) { (rnd.nextGaussian() * 0.03).toFloat().coerceIn(-1f, 1f) }
            val r = g.process(chunk, t)
            assertTrue(r.transmit.isEmpty())
            assertFalse(r.open)
            t += 20
        }
    }

    @Test
    fun amGateOpensWhenCarrierPresentAtStart() {
        // ATIS case: continuous carrier/modulation from the first sample.
        val rate = 16000
        val g = ToneGate("none", 0.0, "", rate, 0, 200, am = true)
        val voice = FloatArray(rate / 2) { i ->
            (0.2 * sin(2.0 * PI * 800.0 * i / rate)).toFloat()
        }
        var t = 0L
        var opened = false
        var i = 0
        while (i + 320 <= voice.size) {
            val chunk = voice.copyOfRange(i, i + 320)
            if (g.process(chunk, t).open) opened = true
            t += 20
            i += 320
        }
        assertTrue(opened)
    }

    @Test
    fun amGateOpensOnVoiceLevelAudio() {
        val rate = 16000
        val g = ToneGate("none", 0.0, "", rate, 0, 200, am = true)
        val voice = FloatArray(rate / 5) { i ->
            (0.25 * sin(2.0 * PI * 800.0 * i / rate)).toFloat()
        }
        var t = 0L
        var opened = false
        var i = 0
        while (i + 320 <= voice.size) {
            val chunk = voice.copyOfRange(i, i + 320)
            if (g.process(chunk, t).open) opened = true
            t += 20
            i += 320
        }
        assertTrue(opened)
    }
}
