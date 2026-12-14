package com.starsyria.lionproxi\n\nimport com.star.wgauto.R

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

object Notif {
    const val CH_VPN = "lion_vpn"
    const val CH_RELAY = "lion_relay"

    fun createChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_VPN, "الاتصال", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_RELAY, "بث الشبكة", NotificationManager.IMPORTANCE_LOW))
    }

    fun build(ctx: Context, channel: String, text: String, stopService: Class<*>, stopAction: String): Notification {
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, com.star.wgauto.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            ctx, 1, Intent(ctx, stopService).setAction(stopAction),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Lion Proxi")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "إيقاف", stop)
            .build()
    }
}
