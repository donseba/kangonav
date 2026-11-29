package com.donseba.kangonav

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
import java.io.File

/**
 * Copies offline maps from a USB stick ([MapImport.run]) in a process of its own (":kaartimport" in
 * the manifest), as a foreground service with its progress in a notification. Leaving the settings
 * page, playing music or even the launcher going down no longer stops the copy (v0.17 lost it when
 * the settings page closed). The process holds nothing but the copy.
 */
class MapImportService : Service() {
    companion object {
        private const val EXTRA_DIR = "dir"
        private const val CHANNEL = "map_import"
        private const val PROGRESS_ID = 3
        private const val RESULT_ID = 4

        /** Copies the KangooKaart folder [dir]; use [MapImport.start], which notes it first. */
        fun start(context: Context, dir: File) {
            val intent = Intent(context, MapImportService::class.java).putExtra(EXTRA_DIR, dir.path)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    @Volatile
    private var copying = false

    @Volatile
    private var percent = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 8+ wants this after every start, a repeated one too.
        goForeground()
        val dir = intent?.getStringExtra(EXTRA_DIR)
        if (copying) return START_NOT_STICKY
        if (dir == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        copying = true
        Thread({
            val result = MapImport.run(this, File(dir)) { pct ->
                percent = pct
                notifications().notify(PROGRESS_ID, progress())
            }
            finished(result)
        }, "map-import").start()
        // Not restarted by Android if this process is killed: the page then says it was interrupted.
        return START_NOT_STICKY
    }

    private fun goForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = getString(R.string.offline_usb_import)
            notifications().createNotificationChannel(NotificationChannel(CHANNEL, name, NotificationManager.IMPORTANCE_LOW))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(PROGRESS_ID, progress(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(PROGRESS_ID, progress())
        }
    }

    private fun finished(result: MapImport.Status) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        val done = result == MapImport.Status.Done
        val notification = builder()
            .setSmallIcon(if (done) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
            .setContentTitle(getString(if (done) R.string.offline_usb_done_title else R.string.offline_usb_import))
            .setContentText(MapImport.describe(this, result))
            .setAutoCancel(true)
            .setContentIntent(openSettings())
            .build()
        notifications().notify(RESULT_ID, notification)
        stopSelf()
    }

    private fun progress(): Notification = builder()
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle(getString(R.string.offline_usb_import))
        .setContentText(getString(R.string.offline_usb_copying, percent))
        .setProgress(100, percent, false)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(openSettings())
        .build()

    /** Tapping the notification opens Settings on the offline maps, where the import shows. */
    private fun openSettings(): PendingIntent {
        val intent = offlineMapsSettings(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getActivity(this, 0, intent, flags)
    }

    private fun notifications() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Suppress("DEPRECATION")
    private fun builder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
}
