package us.copix.meshrelay.feeder.plan

data class Profile(
    val name: String,
    val sampleRateMhz: Double,
    val usableSpanMhz: Double,
    val dcNotchKhz: Double = 25.0,
    val edgeGuardKhz: Double = 50.0,
)

object Profiles {
    val RTLSDR = Profile("rtlsdr", 2.4, 2.0)
    val AIRSPY_MINI = Profile("airspy_mini", 6.0, 4.8)
    val AIRSPY_R2 = Profile("airspy_r2", 10.0, 8.0)

    fun of(name: String): Profile = when (name.lowercase()) {
        "airspy", "airspy_mini" -> AIRSPY_MINI
        "airspy_r2", "r2" -> AIRSPY_R2
        else -> RTLSDR
    }

    fun fromUsb(vendorId: Int, productId: Int): Profile = when {
        vendorId == 0x1d50 && productId == 0x60a2 -> AIRSPY_R2
        vendorId == 0x1d50 && productId == 0x60a1 -> AIRSPY_MINI
        else -> RTLSDR
    }

    fun label(profile: Profile): String = when (profile.name) {
        "airspy_r2" -> "Airspy R2"
        "airspy_mini" -> "Airspy Mini"
        else -> "RTL-SDR"
    }
}
