package us.copix.meshrelay.feeder.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import us.copix.meshrelay.feeder.R
import us.copix.meshrelay.feeder.ui.MainActivity

object UpdateNotifier {
    private const val CHANNEL_ID = "feeder_updates"
    private const val NOTIF_ID = 8821

    fun ensureChannel(context: Context) {
        val mgr = context.getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.update_notification_channel),
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        mgr.createNotificationChannel(ch)
    }

    fun showAvailable(context: Context, update: AvailableUpdate) {
        ensureChannel(context)
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).putExtra(EXTRA_OPEN_UPDATES, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_feeder)
            .setContentTitle(context.getString(R.string.update_available_title, update.versionName))
            .setContentText(context.getString(R.string.update_notification_body, update.versionName))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
    }

    const val EXTRA_OPEN_UPDATES = "open_updates"
}
