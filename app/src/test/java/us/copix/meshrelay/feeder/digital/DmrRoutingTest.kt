package us.copix.meshrelay.feeder.digital

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DmrRoutingTest {
    @Test
    fun talkgroupKeysMatchLinux() {
        assertTrue(routeMatches("1", 1))
        assertTrue(routeMatches("TG1", 1))
        assertTrue(routeMatches("tg 4", 4))
        assertFalse(routeMatches("4", 1))
        assertFalse(routeMatches("TG1", 0))
        assertEquals("1", talkgroupKey("TG1"))
        assertEquals("4", talkgroupKey("talkgroup 4"))
    }

    @Test
    fun unpacksBothTimeslots() {
        val meta = intArrayOf(
            1, 1, 100, 0, 1, 4, 0,
            4, 2, 200, 0, 1, 2, 1,
        )
        val police = floatArrayOf(0.1f, 0.2f)
        val fire = floatArrayOf(0.3f)
        val rows = unpackDmrNative(arrayOf(meta, police, fire))
        assertEquals(2, rows.size)
        assertEquals(1, rows[0].talkgroup)
        assertEquals(4, rows[1].talkgroup)
        assertEquals(2, rows[0].pcm.size)
        assertEquals(1, rows[1].pcm.size)
        assertEquals(0, rows[0].voiceErrs)
        assertEquals(1, rows[1].voiceErrs)
        assertTrue(routeMatches("TG1", rows[0].talkgroup))
        assertTrue(routeMatches("4", rows[1].talkgroup))
    }
}
