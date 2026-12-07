package us.copix.meshrelay.feeder.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import us.copix.meshrelay.feeder.R
import us.copix.meshrelay.feeder.console.ConsoleServer
import us.copix.meshrelay.feeder.ui.MainActivity
import us.copix.meshrelay.feeder.update.UpdateCoordinator
import us.copix.meshrelay.feeder.update.UpdateNotifier

class FeederService : Service() {
    private var engine: FeederEngine? = null
    private var console: ConsoleServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var updateJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        try {
            createChannel()
            UpdateNotifier.ensureChannel(this)
            promoteForeground(getString(R.string.notification_text))
            acquireLocks()
            engine = FeederEngine.get(this).also { it.start() }
            console = ConsoleServer(this, engine!!).also {
                try {
                    it.start()
                    Log.i(TAG, "console listening on :8820")
                } catch (e: Exception) {
                    Log.e(TAG, "console start failed", e)
                }
            }
            startUpdatePolling()
        } catch (e: Exception) {
            Log.e(TAG, "FeederService onCreate failed", e)
        }
    }

    private fun startUpdatePolling() {
        updateJob?.cancel()
        updateJob = scope.launch {
            // First check a minute after boot, then every 15 minutes.
            delay(60_000L)
            while (isActive) {
                try {
                    UpdateCoordinator.checkInBackground(this@FeederService)
                } catch (e: Exception) {
                    Log.w(TAG, "update poll failed", e)
                }
                delay(UpdateCoordinator.AUTO_CHECK_INTERVAL_MS)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                engine?.pause(true)
                promoteForeground(getString(R.string.notification_paused))
            }
            ACTION_RESUME -> {
                engine?.pause(false)
                promoteForeground(getString(R.string.notification_text))
            }
            else -> promoteForeground(getString(R.string.notification_text))
        }
        return START_STICKY
    }

    override fun onDestroy() {
        updateJob?.cancel()
        scope.cancel()
        try {
            console?.stop()
        } catch (_: Exception) {
        }
        try {
            engine?.stop()
        } catch (_: Exception) {
        }
        releaseLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteForeground(text: String) {
        val notification = buildNotification(text)
        val type = if (Build.VERSION.SDK_INT >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else if (Build.VERSION.SDK_INT >= 29) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed, falling back", e)
            try {
                @Suppress("DEPRECATION")
                startForeground(NOTIF_ID, notification)
            } catch (e2: Exception) {
                Log.e(TAG, "legacy startForeground failed", e2)
            }
        }
    }

    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "meshrelay:feeder").apply {
            setReferenceCounted(false)
            acquire()
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "meshrelay:wifi").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.release()
        } catch (_: Exception) {
        }
        try {
            wifiLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun createChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        mgr.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_feeder)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "FeederService"
        private const val CHANNEL_ID = "feeder"
        private const val NOTIF_ID = 8820
        const val ACTION_PAUSE = "us.copix.meshrelay.feeder.PAUSE"
        const val ACTION_RESUME = "us.copix.meshrelay.feeder.RESUME"

        fun start(context: Context) {
            val i = Intent(context, FeederService::class.java)
            try {
                context.startForegroundService(i)
            } catch (e: Exception) {
                Log.e(TAG, "startForegroundService failed", e)
                try {
                    context.startService(i)
                } catch (e2: Exception) {
                    Log.e(TAG, "startService failed", e2)
                }
            }
        }
    }
}
