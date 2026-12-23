package com.kickmention.notifier

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

object NotificationHelper {
    const val CHANNEL_STATUS = "kick_monitor_status"
    const val CHANNEL_MENTION = "kick_mentions"
    const val STATUS_NOTIFICATION_ID = 1001

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val statusChannel = NotificationChannel(
            CHANNEL_STATUS,
            "Sohbet Takip Durumu",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Kick sohbetini arka planda dinlerken gösterilen sessiz durum bildirimi"
            setShowBadge(false)
        }

        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val mentionChannel = NotificationChannel(
            CHANNEL_MENTION,
            "İsim Geçti Bildirimleri",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Sohbette belirlediğiniz isim veya kelime geçtiğinde yüksek öncelikli uyarı"
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 250, 120, 250)
            setSound(soundUri, audioAttrs)
        }

        manager.createNotificationChannel(statusChannel)
        manager.createNotificationChannel(mentionChannel)
    }

    fun buildStatusNotification(
        context: Context,
        title: String,
        content: String
    ): Notification {
        val openAppIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            context,
            1,
            Intent(context, MonitorService::class.java).apply {
                action = MonitorService.ACTION_STOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Durdur", stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    fun showMentionNotification(
        context: Context,
        channelSlug: String,
        sender: String,
        message: String,
        matchedKeyword: String
    ) {
        val kickUrl = "https://kick.com/$channelSlug"
        val openChannelIntent = PendingIntent.getActivity(
            context,
            System.currentTimeMillis().toInt(),
            Intent(Intent.ACTION_VIEW, Uri.parse(kickUrl)),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notificationId = 2000 + ((System.currentTimeMillis() and 0x7FFF).toInt())

        val notification = NotificationCompat.Builder(context, CHANNEL_MENTION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("$channelSlug sohbetinde '$matchedKeyword' geçti")
            .setContentText("$sender: $message")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("$sender: $message")
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(openChannelIntent)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        } catch (_: SecurityException) {
            // Android 13+ bildirim izni verilmediyse sessizce yoksay
        }
    }
}
