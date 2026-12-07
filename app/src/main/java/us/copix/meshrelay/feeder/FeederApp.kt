package us.copix.meshrelay.feeder

import android.app.Application
import us.copix.meshrelay.feeder.atlas.ManagedConfigReceiver
import us.copix.meshrelay.feeder.service.FeederService

class FeederApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ManagedConfigReceiver.apply(this)
        FeederService.start(this)
    }
}
