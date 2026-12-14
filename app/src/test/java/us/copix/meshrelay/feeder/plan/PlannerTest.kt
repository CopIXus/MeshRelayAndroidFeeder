package us.copix.meshrelay.feeder.plan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import us.copix.meshrelay.feeder.config.Channel
import us.copix.meshrelay.feeder.config.FeederConfig
import us.copix.meshrelay.feeder.config.RadioSystem
import us.copix.meshrelay.feeder.config.Receiver
import us.copix.meshrelay.feeder.config.UsbDeviceInfo
import us.copix.meshrelay.feeder.config.receiveMhz
import us.copix.meshrelay.feeder.config.receiveMhzList

class PlannerTest {
    @Test
    fun packsNearbyChannelsOnOneRtl() {
        val cfg = FeederConfig(
            channels = listOf(
                Channel(id = "a", name = "A", frequencyMhz = 154.1, enabled = true),
                Channel(id = "b", name = "B", frequencyMhz = 154.3, enabled = true),
                Channel(id = "c", name = "C", frequencyMhz = 154.5, enabled = true),
            )
        )
        val usb = listOf(
            UsbDeviceInfo(id = "0", name = "RTL", serial = "s0", profile = "rtlsdr"),
            UsbDeviceInfo(id = "1", name = "RTL", serial = "s1", profile = "rtlsdr"),
        )
        val a = Planner.plan(cfg, usb)
        val inUse = a.receivers.filter { it.status == "In use" }
        val spare = a.receivers.filter { it.status == "Not needed" }
        assertEquals(1, inUse.size)
        assertEquals(1, spare.size)
        assertTrue(a.channels.all { it.receiverId.isNotBlank() })
    }

    @Test
    fun reportsNeedWhenSpanTooWideForRtl() {
        val cfg = FeederConfig(
            channels = listOf(
                Channel(id = "lo", name = "Lo", frequencyMhz = 151.0, enabled = true),
                Channel(id = "hi", name = "Hi", frequencyMhz = 155.5, enabled = true),
            )
        )
        val usb = listOf(UsbDeviceInfo(id = "0", name = "RTL", serial = "s0", profile = "rtlsdr"))
        val a = Planner.plan(cfg, usb)
        assertTrue(a.moreReceiversNeeded >= 1 || a.channels.any { it.receiverId.isBlank() })
    }

    @Test
    fun digitalChannelsUseTheSystemRepeater() {
        val cfg = FeederConfig(
            channels = listOf(
                Channel(id = "city_police", name = "City Police", frequencyMhz = 154.5, digital = true, systemId = "elizabethton", enabled = true),
                Channel(id = "city_fire", name = "City Fire", frequencyMhz = 154.5, digital = true, systemId = "elizabethton", enabled = true),
            ),
            systems = listOf(
                RadioSystem(id = "elizabethton", name = "Paty Hill", protocol = "dmr", frequenciesMhz = listOf(155.415)),
            ),
        )
        assertEquals(155.415, cfg.channels[0].receiveMhz(cfg), 0.0001)
        val usb = listOf(UsbDeviceInfo(id = "0", name = "RTL", serial = "s0", profile = "rtlsdr"))
        val a = Planner.plan(cfg, usb)
        val rx = a.receivers.first { it.status == "In use" }
        assertTrue(kotlin.math.abs(rx.centerMhz - 155.415) < 1.0)
        assertEquals(listOf("city_police", "city_fire"), rx.channelIds)
    }

    @Test
    fun lockedDmrRoleTakesOnlyDigitalChannels() {
        val cfg = FeederConfig(
            channels = listOf(
                Channel(id = "city_police", name = "City Police", frequencyMhz = 155.415, digital = true, systemId = "elizabethton", enabled = true),
                Channel(id = "sheriff", name = "Sheriff", frequencyMhz = 155.535, enabled = true),
            ),
            systems = listOf(
                RadioSystem(id = "elizabethton", name = "Elizabethton DMR", protocol = "dmr", frequenciesMhz = listOf(155.415, 155.685)),
            ),
            receivers = listOf(
                us.copix.meshrelay.feeder.config.Receiver(
                    serial = "s0",
                    label = "City DMR RTL",
                    profile = "rtlsdr",
                    role = "dmr",
                    centerMhz = 155.55,
                    locked = true,
                ),
            ),
        )
        val usb = listOf(
            UsbDeviceInfo(id = "0", name = "RTL", serial = "s0", profile = "rtlsdr"),
            UsbDeviceInfo(id = "1", name = "RTL", serial = "s1", profile = "rtlsdr"),
        )
        val a = Planner.plan(cfg, usb)
        val dmr = a.receivers.first { it.serial == "s0" }
        assertEquals(listOf("city_police"), dmr.channelIds)
        assertEquals("dmr", dmr.role)
        assertTrue(a.channels.any { it.channelId == "sheriff" && it.receiverId == "1" })
    }

    @Test
    fun lockedDmrStickClaimsBeforeWiderAirspy() {
        val cfg = FeederConfig(
            channels = listOf(
                Channel(id = "city_police", name = "City Police", frequencyMhz = 155.415, digital = true, systemId = "elizabethton", enabled = true),
                Channel(id = "city_fire", name = "City Fire", frequencyMhz = 155.415, digital = true, systemId = "elizabethton", enabled = true),
                Channel(id = "sheriff", name = "Sheriff", frequencyMhz = 155.535, enabled = true),
            ),
            systems = listOf(
                RadioSystem(id = "elizabethton", name = "Elizabethton DMR", protocol = "dmr", frequenciesMhz = listOf(155.415, 155.685)),
            ),
            receivers = listOf(
                us.copix.meshrelay.feeder.config.Receiver(
                    serial = "air",
                    label = "Airspy Mini",
                    profile = "airspy_mini",
                    role = "vhf",
                    centerMhz = 153.33625,
                    locked = true,
                ),
                us.copix.meshrelay.feeder.config.Receiver(
                    serial = "s0",
                    label = "City DMR RTL",
                    profile = "rtlsdr",
                    role = "dmr",
                    centerMhz = 155.55,
                    locked = true,
                ),
            ),
        )
        val usb = listOf(
            UsbDeviceInfo(id = "0", name = "RTL", serial = "s0", profile = "rtlsdr"),
            UsbDeviceInfo(id = "a", name = "Airspy", serial = "air", profile = "airspy_mini"),
        )
        val a = Planner.plan(cfg, usb)
        val dmr = a.receivers.first { it.serial == "s0" }
        assertEquals(listOf("city_police", "city_fire"), dmr.channelIds)
        assertEquals("dmr", dmr.role)
        assertTrue(a.channels.any { it.channelId == "sheriff" && it.receiverId == "a" })
    }

    @Test
    fun digitalDualSitePacksBothPatyAndMilligan() {
        // Linux SDRTrunk playlist: Paty 155.415 + Milligan 155.685, center ~155.55.
        val cfg = FeederConfig(
            channels = listOf(
                Channel(id = "city_police", name = "City Police", frequencyMhz = 155.415, digital = true, systemId = "elizabethton", enabled = true),
                Channel(id = "city_fire", name = "City Fire", frequencyMhz = 155.415, digital = true, systemId = "elizabethton", enabled = true),
            ),
            systems = listOf(
                RadioSystem(
                    id = "elizabethton",
                    name = "Elizabethton DMR",
                    protocol = "dmr",
                    frequenciesMhz = listOf(155.415, 155.685),
                ),
            ),
        )
        assertEquals(listOf(155.415, 155.685), cfg.channels[0].receiveMhzList(cfg))
        assertEquals(155.415, cfg.channels[0].receiveMhz(cfg), 0.0001)
        val usb = listOf(UsbDeviceInfo(id = "0", name = "RTL", serial = "s0", profile = "rtlsdr"))
        val a = Planner.plan(cfg, usb)
        val rx = a.receivers.first { it.status == "In use" }
        assertTrue("center should sit near dual-site mid", kotlin.math.abs(rx.centerMhz - 155.55) < 0.5)
        assertTrue(Planner.freqFits(Profiles.RTLSDR, rx.centerMhz, 155.415))
        assertTrue(Planner.freqFits(Profiles.RTLSDR, rx.centerMhz, 155.685))
        assertEquals(listOf("city_police", "city_fire"), rx.channelIds)
    }

    @Test
    fun airspyR2CoversWideVhfCluster() {
        val cfg = FeederConfig(
            channels = listOf(
                Channel(id = "a", frequencyMhz = 151.2, enabled = true, name = "A"),
                Channel(id = "b", frequencyMhz = 154.3, enabled = true, name = "B"),
                Channel(id = "c", frequencyMhz = 155.5, enabled = true, name = "C"),
                Channel(id = "d", frequencyMhz = 158.7, enabled = true, name = "D"),
            )
        )
        val usb = listOf(UsbDeviceInfo(id = "r2", name = "Airspy R2", serial = "air", profile = "airspy_r2"))
        val a = Planner.plan(cfg, usb)
        assertEquals(1, a.receivers.count { it.status == "In use" })
        assertTrue(a.channels.all { it.receiverId == "r2" })
    }

    @Test
    fun loneChannelSitsInsideThePassbandNotAtTheEdge() {
        val cfg = FeederConfig(
            channels = listOf(
                Channel(id = "rescue", name = "Rescue", frequencyMhz = 453.3625, enabled = true),
            ),
        )
        val usb = listOf(UsbDeviceInfo(id = "0", name = "RTL", serial = "s0", profile = "rtlsdr"))
        val a = Planner.plan(cfg, usb)
        val rx = a.receivers.first { it.status == "In use" }
        val off = kotlin.math.abs(rx.centerMhz - 453.3625)
        assertTrue("offset $off MHz should clear the DC notch and the band edge", off in 0.3..0.7)
    }

    @Test
    fun pinKeepsChannelOnThatStick() {
        val cfg = FeederConfig(
            channels = listOf(
                Channel(id = "pd", name = "Police", frequencyMhz = 155.415, enabled = true, stickSerial = "dmr"),
                Channel(id = "sh", name = "Sheriff", frequencyMhz = 155.535, enabled = true),
            ),
            receivers = listOf(
                Receiver(serial = "dmr", label = "City DMR RTL", profile = "rtlsdr", locked = true, centerMhz = 155.55),
            ),
        )
        val usb = listOf(
            UsbDeviceInfo(id = "rtl", name = "RTL", serial = "dmr", profile = "rtlsdr"),
            UsbDeviceInfo(id = "air", name = "Airspy", serial = "air", profile = "airspy_mini"),
        )
        val a = Planner.plan(cfg, usb)
        val pd = a.channels.first { it.channelId == "pd" }
        assertEquals("rtl", pd.receiverId)
        assertEquals("Listening", pd.status)
        assertEquals("air", a.channels.first { it.channelId == "sh" }.receiverId)
    }

    @Test
    fun pinOutsideTheStickIsOutOfBounds() {
        val cfg = FeederConfig(
            channels = listOf(
                Channel(id = "uhf", name = "Rescue", frequencyMhz = 453.3625, enabled = true, stickSerial = "dmr"),
            ),
            receivers = listOf(
                Receiver(serial = "dmr", label = "City DMR RTL", profile = "rtlsdr", locked = true, centerMhz = 155.55),
            ),
        )
        val usb = listOf(UsbDeviceInfo(id = "rtl", name = "RTL", serial = "dmr", profile = "rtlsdr"))
        val a = Planner.plan(cfg, usb)
        val ch = a.channels.first()
        assertEquals("", ch.receiverId)
        assertEquals("Out of bounds", ch.status)
        assertTrue(ch.reason.contains("453.3625"))
    }
}
