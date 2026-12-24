package com.amandiofr.photocompressor

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.amandiofr.photocompressor.worker.CompressionController

class PhotoCompressorApp : Application() {

    companion object {
        const val CHANNEL_PROGRESS = "compression_progress"
        const val CHANNEL_ACTION   = "action_needed"

        fun openAppIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 0,
            // Même intention que l'icône de l'appli : ramène l'écran existant au lieu d'en ouvrir un second
            Intent(context, MainActivity::class.java)
                .setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    val controller by lazy { CompressionController(this) }

    override fun onCreate() {
        super.onCreate()
        val progress = NotificationChannel(
            CHANNEL_PROGRESS, getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_LOW
        ).apply { description = getString(R.string.notif_channel_description) }
        val action = NotificationChannel(
            CHANNEL_ACTION, getString(R.string.notif_action_channel_name), NotificationManager.IMPORTANCE_DEFAULT
        )
        getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(progress, action))
    }
}
