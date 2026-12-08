package us.copix.meshrelay.feeder.digital

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-side check of the MMDVM embedded-LC deinterleave and checksum math that
 * the native decoder now mirrors. Keeps the wrap formula from regressing.
 */
class DmrEmbeddedLcMathTest {
    @Test
    fun mmdvmDeinterleaveVisitsEveryCellOnce() {
        val seen = BooleanArray(128)
        var b = 0
        for (a in 0 until 128) {
            assertTrue("duplicate index $b", !seen[b])
            seen[b] = true
            b += 16
            if (b > 127) b -= 127
        }
        assertTrue(seen.all { it })
    }

    @Test
    fun embChecksumIsSumMod31() {
        val lc = byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x04)
        var sum = 0
        for (v in lc) sum += v.toInt() and 0xff
        assertEquals(5, sum % 31)
    }
}
