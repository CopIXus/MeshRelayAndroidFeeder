package us.copix.meshrelay.feeder

import android.app.Application
import us.copix.meshrelay.feeder.atlas.ManagedConfigReceiver
import us.copix.meshrelay.feeder.service.FeederService

class FeederApp : Application() {
        override fun onCreate() {
        super.onCreate()
        FeederLog.install(this)
        try {
            ManagedConfigReceiver.apply(this)
        } catch (_: Exception) {
        }
        // Start from MainActivity / BootReceiver; avoid racing FGS rules in Application.onCreate.
    }
}
