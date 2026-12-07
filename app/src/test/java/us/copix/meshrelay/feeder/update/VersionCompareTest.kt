package us.copix.meshrelay.feeder.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionCompareTest {
    @Test
    fun newerMinor() {
        assertTrue(VersionCompare.isNewer("1.1", "1.0"))
        assertTrue(VersionCompare.isNewer("v1.1.0", "1.0"))
    }

    @Test
    fun sameIsNotNewer() {
        assertFalse(VersionCompare.isNewer("1.0", "1.0"))
        assertFalse(VersionCompare.isNewer("v1.0", "1.0"))
    }

    @Test
    fun olderIsNotNewer() {
        assertFalse(VersionCompare.isNewer("1.0", "1.1"))
    }

    @Test
    fun patchBeatsMinorEqual() {
        assertTrue(VersionCompare.isNewer("1.0.1", "1.0"))
    }
}
