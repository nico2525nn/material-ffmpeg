package dev.materialffmpeg.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.annotation.MainThread
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service that keeps the app alive while there are jobs, until the last output is saved.
 *
 * It lives in the UI process on purpose. That process creates, publishes and deletes the outputs, so it is the one that
 * must survive when the user leaves the app; the :engine process is bound by it and shares its priority.
 */
class JobForegroundService : Service() {

    private var lastStartId = 0
    private var inForeground = false
    /** The user has swiped the notification away. It stays away, although every update would bring it back */
    private var hidden = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        service = this
        lastStartId = startId
        if (intent?.action == ACTION_HIDE) {
            hidden = true
            if (!inForeground) stopSelf(startId) // the jobs ended just before
            return START_NOT_STICKY
        }
        hidden = false
        try {
            startForeground(NOTIFICATION_ID, notification(), type)
            inForeground = true
        } catch (e: IllegalStateException) {
            // Refused, for example because the daily time limit is used up. The jobs go on, but only as long as
            // Android keeps an ordinary app alive
            Log.w(TAG, "running jobs without a foreground service", e)
        }
        // Already over: startForeground still had to be called once
        if (owner == null) finish()
        return START_NOT_STICKY
    }

    /** Android 15+ allows 6 hours a day in the background, and kills the app if the service does not stop right away */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "foreground service time limit reached (type=$fgsType)")
        timeLimitReached()
    }

    override fun onDestroy() {
        if (service === this) service = null
        super.onDestroy()
    }

    /** Does nothing to a newer start that is still on its way (that is what the start id is for) */
    private fun finish() {
        inForeground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        stopSelf(lastStartId)
    }

    private fun notification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_sys_upload)
        .setContentTitle(status.name ?: getString(R.string.job_running))
        .setContentText(
            listOfNotNull(
                status.percent?.let { "$it%" },
                status.waiting.takeIf { it > 0 }?.let { getString(R.string.waiting_n, it) },
            ).joinToString(" · ").ifEmpty { null },
        )
        .setContentIntent(
            PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
        )
        .setDeleteIntent(
            PendingIntent.getService(this, 0, Intent(this, JobForegroundService::class.java).setAction(ACTION_HIDE), PendingIntent.FLAG_IMMUTABLE),
        )
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setProgress(100, status.percent ?: 0, status.percent == null)
        .build()
        .also {
            // Creating it again only updates the name (follows the current language)
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.job_channel), NotificationManager.IMPORTANCE_LOW),
            )
        }

    /** What the notification shows. [name] and [percent] of the running job, if known */
    data class Status(val name: String?, val percent: Int?, val waiting: Int)

    /** Who needs the service. It ends with [release] of the last one that acquired it */
    interface Owner {
        /** Has to stop the job. The service is gone when this returns */
        fun onTimeLimit()
    }

    /** Everything here is only touched on the main thread, like the service callbacks */
    companion object {
        private const val TAG = "MffJobService"
        private const val CHANNEL_ID = "engine"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_HIDE = "hide"

        /** mediaProcessing on Android 15+, dataSync below */
        private val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

        private var service: JobForegroundService? = null
        private var owner: Owner? = null
        private var status = Status(null, null, 0)

        /** Brings the service to the foreground if it is not there. Android only allows it while the app is visible */
        @MainThread
        fun acquire(context: Context, by: Owner) {
            owner = by
            if (service?.inForeground == true) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, JobForegroundService::class.java))
            } catch (e: IllegalStateException) { // ForegroundServiceStartNotAllowedException
                Log.w(TAG, "running jobs without a foreground service", e)
            }
        }

        /** Does nothing when someone else has acquired the service meanwhile */
        @MainThread
        fun release(by: Owner) {
            if (owner !== by) return
            owner = null
            service?.finish()
        }

        @MainThread
        fun show(new: Status) {
            status = new
            service?.takeIf { it.inForeground && !it.hidden }?.let {
                it.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, it.notification())
            }
        }

        @MainThread
        @VisibleForTesting
        fun timeLimitReached() {
            val stopped = owner
            owner = null
            stopped?.onTimeLimit()
            service?.finish()
        }
    }
}
