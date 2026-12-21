package services.dovetails.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

object Notifier {
    const val CHANNEL_SERVICE = "service"
    const val SERVICE_ID = 1
    /** LocationService. A second foreground service needs its own id. */
    const val LOCATION_ID = 2

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_SERVICE, "Connection", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Shows while Dovetails Phone is connected to the FSM."
            },
        )
        // TASK-289: customer texts are one notification per conversation, on two channels.
        nm.createNotificationChannel(
            NotificationChannel(Logic.CHANNEL_ALERTS, "Customer alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "A customer text that needs you: new customer, job request, urgent, cancellation, approval, or a reminder."
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(Logic.CHANNEL_QUIET, "Customer texts", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Every text on the business line, shown quietly: no sound, no vibration, no pop-up."
                setSound(null, null)
                enableVibration(false)
            },
        )
        // 1.2.x rang once per text on this channel.
        nm.deleteNotificationChannel(Logic.CHANNEL_OLD_CUSTOMER)
    }

    fun serviceNotification(context: Context, text: String): Notification {
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_phone)
            .setContentTitle("Dovetails Phone")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }
}
