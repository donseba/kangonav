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

/**
 * Keeps the area downloads ([Gebieden]) going as a foreground service, with their progress in a
 * notification, so they don't stop when Settings closes (an area is hundreds of MB to GBs). Runs in
 * the launcher's own process: plain file streams, almost no memory. Like [ZoekDownloadService].
 */
class GebiedDownloadService : Service() {
    companion object {
        private const val CHANNEL = "gebieden"
        private const val PROGRESS_ID = 7
        private const val RESULT_ID = 8

        @Volatile
        private var running: GebiedDownloadService? = null

        fun start(context: Context) {
            val intent = Intent(context, GebiedDownloadService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** The notification follows the downloads. */
        fun progress(status: Gebieden.Status) {
            running?.let { s -> s.notifications().notify(PROGRESS_ID, s.notification(status)) }
        }
    }

    // Whether a worker thread runs, and the last start (so an area queued just as the worker ends
    // isn't left behind: the worker looks at the queue again, or the newer start keeps the service).
    private val lock = Any()
    private var busy = false
    private var lastStart = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = this
        goForeground()
        synchronized(lock) {
            lastStart = startId
            if (busy) return START_NOT_STICKY // the running worker takes the new area from the queue
            busy = true
        }
        work()
        return START_NOT_STICKY
    }

    private fun work() = Thread({
        Gebieden.runPending(this)
        finished()
    }, "gebied-download").start()

    private fun goForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notifications().createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.gebieden_title), NotificationManager.IMPORTANCE_LOW),
            )
        }
        val first = notification(Gebieden.status)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(PROGRESS_ID, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(PROGRESS_ID, first)
        }
    }

    private fun finished() {
        val last = synchronized(lock) {
            if (Gebieden.hasQueued()) return work()
            busy = false
            lastStart
        }
        running = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        val error = Gebieden.status.error
        notifications().notify(
            RESULT_ID,
            builder()
                .setSmallIcon(if (error == null) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
                .setContentTitle(getString(R.string.gebieden_title))
                .setContentText(error?.let { getString(R.string.gebieden_failed, it) } ?: getString(R.string.gebieden_done))
                .setAutoCancel(true)
                .setContentIntent(openSettings())
                .build(),
        )
        stopSelfResult(last)
    }

    private fun notification(status: Gebieden.Status): Notification = builder()
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle(getString(R.string.gebieden_title))
        .setContentText(getString(R.string.gebieden_busy, status.current.orEmpty(), status.percent))
        .setProgress(100, status.percent, false)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(openSettings())
        .build()

    private fun openSettings(): PendingIntent {
        val intent = navigationSettings(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getActivity(this, 2, intent, flags)
    }

    private fun notifications() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Suppress("DEPRECATION")
    private fun builder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
}
