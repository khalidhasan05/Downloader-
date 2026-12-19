package com.trigrain.webmedia

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service that keeps WebView audio/video playback alive
 * when the app is backgrounded or the device screen is turned off.
 */
class MediaPlaybackService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val appTitle = intent?.getStringExtra(EXTRA_APP_NAME)?.takeIf { it.isNotBlank() }
            ?: "Background Media"
        val pageTitle = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() }
            ?: "Playing media in background"
        val targetActivityClass = intent?.getStringExtra(EXTRA_TARGET_ACTIVITY)
        val smallIconRes = intent?.getIntExtra(EXTRA_ICON_RES, android.R.drawable.ic_media_play)
            ?: android.R.drawable.ic_media_play

        val notification = buildNotification(appTitle, pageTitle, targetActivityClass, smallIconRes)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        acquireWakeLock()
        return START_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "TrigrainWebMedia::BackgroundMediaWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Background Media Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps web videos and audio playing when minimized or screen is off"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(
        appTitle: String,
        title: String,
        targetActivityClass: String?,
        @DrawableRes smallIconRes: Int
    ): Notification {
        val openIntent = if (!targetActivityClass.isNullOrBlank()) {
            Intent().setClassName(packageName, targetActivityClass).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        } else {
            packageManager.getLaunchIntentForPackage(packageName)
        }

        val openPendingIntent = openIntent?.let {
            PendingIntent.getActivity(
                this,
                0,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val stopIntent = Intent(this, MediaPlaybackService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(smallIconRes)
            .setContentTitle(appTitle)
            .setContentText(title)
            .setOngoing(true)
            .setSilent(true)
            .apply {
                if (openPendingIntent != null) setContentIntent(openPendingIntent)
            }
            .addAction(0, "Stop", stopPendingIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "trigrain_media_playback_channel"
        private const val NOTIFICATION_ID = 2001
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_APP_NAME = "extra_app_name"
        private const val EXTRA_TARGET_ACTIVITY = "extra_target_activity"
        private const val EXTRA_ICON_RES = "extra_icon_res"
        private const val ACTION_STOP = "com.trigrain.webmedia.ACTION_STOP_MEDIA"

        fun start(
            context: Context,
            title: String,
            appName: String = "Trigrain",
            targetActivity: Class<out Activity>? = null,
            @DrawableRes smallIconRes: Int = android.R.drawable.ic_media_play
        ) {
            val intent = Intent(context, MediaPlaybackService::class.java).apply {
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_APP_NAME, appName)
                putExtra(EXTRA_ICON_RES, smallIconRes)
                if (targetActivity != null) {
                    putExtra(EXTRA_TARGET_ACTIVITY, targetActivity.name)
                }
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MediaPlaybackService::class.java))
        }
    }
}
