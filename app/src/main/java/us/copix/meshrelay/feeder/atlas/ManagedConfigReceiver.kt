package us.copix.meshrelay.feeder.atlas

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.RestrictionsManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import us.copix.meshrelay.feeder.config.ConfigSource
import us.copix.meshrelay.feeder.config.ConfigStore
import java.net.HttpURLConnection
import java.net.URL

class ManagedConfigReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED) return
        apply(context.applicationContext)
    }

    companion object {
        private const val TAG = "ManagedConfig"

        fun apply(context: Context) {
            val rm = context.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager
            val bundle = rm.applicationRestrictions ?: return
            val store = ConfigStore.get(context)
            val json = bundle.getString("feeder_config_json").orEmpty()
            val url = bundle.getString("feeder_config_url").orEmpty()
            val password = bundle.getString("console_password").orEmpty()

            CoroutineScope(Dispatchers.IO).launch {
                try {
                    when {
                        json.isNotBlank() -> {
                            store.applyJson(json, ConfigSource.ATLAS)
                            Log.i(TAG, "applied managed JSON")
                        }
                        url.isNotBlank() -> {
                            val body = fetch(url)
                            store.applyJson(body, ConfigSource.ATLAS)
                            Log.i(TAG, "applied managed URL")
                        }
                    }
                    if (password.isNotBlank()) {
                        val cur = store.current()
                        store.apply(cur.copy(consolePassword = password), ConfigSource.ATLAS)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "managed config failed", e)
                }
            }
        }

        private fun fetch(url: String): String {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 10000
            conn.readTimeout = 15000
            conn.requestMethod = "GET"
            return conn.inputStream.bufferedReader().use { it.readText() }
        }
    }
}
