package com.donseba.kangonav

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder

/**
 * Keeps the music process alive and unfrozen while it plays, the way a real player does, and hosts
 * [MusicPlayer]. Start it to begin playback (the last queue, else the whole library from the
 * database; the first scan is waited for). The UI binds nothing — it talks to [MusicPlayer] directly.
 */
class MusicService : Service() {
    companion object {
        const val ACTION_PLAY = "com.donseba.kangonav.MUSIC_PLAY"
        const val ACTION_STOP = "com.donseba.kangonav.MUSIC_STOP"
        private const val CHANNEL = "music"
        private const val NOTIF_ID = 2

        fun start(context: Context) {
            val intent = Intent(context, MusicService::class.java).setAction(ACTION_PLAY)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val becomingNoisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) MusicPlayer.pause()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(becomingNoisy, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(becomingNoisy, filter)
        }
        MusicPlayer.attach(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        when (intent?.action) {
            ACTION_STOP -> {
                MusicPlayer.pause()
                stopSelf()
            }
            else -> {
                if (MusicPlayer.isReady) {
                    MusicPlayer.play()
                } else {
                    MusicLibrary.ensureScanned()
                    MusicPlayer.prepareQueue { count -> if (count > 0) MusicPlayer.play() }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun goForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL, getString(R.string.music), NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = notificationBuilder()
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.music))
            .setContentText(MusicPlayer.current?.title ?: "")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    @Suppress("DEPRECATION")
    private fun notificationBuilder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            Notification.Builder(this)
        }

    override fun onDestroy() {
        runCatching { unregisterReceiver(becomingNoisy) }
        super.onDestroy()
    }
}
