package dev.materialffmpeg.app

import android.annotation.SuppressLint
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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Foreground service (and wake lock) that keeps the app alive for a whole job, from preparing to saving the output.
 *
 * It lives in the UI process on purpose. That process creates, publishes and deletes the outputs, so it is the one that
 * must survive when the user leaves the app; the :engine process is bound by it and shares its priority.
 */
class JobForegroundService : Service() {

    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        service = this
        lastStartId = startId
        try {
            startForeground(NOTIFICATION_ID, notification(), type)
        } catch (e: IllegalStateException) {
            // Refused, for example because the daily time limit is used up. The job goes on, but only as long as
            // Android keeps an ordinary app alive
            Log.w(TAG, "running the job without a foreground service", e)
        }
        // Already over: startForeground still had to be called once
        if (onTimeout == null) finish()
        return START_NOT_STICKY
    }

    /** Android 15+ allows 6 hours a day in the background, and kills the app if the service does not stop right away */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "foreground service time limit reached (type=$fgsType)")
        onTimeout?.invoke()
        finish()
    }

    override fun onDestroy() {
        if (service === this) service = null
        super.onDestroy()
    }

    /** Does nothing to a newer start that is still on its way (that is what the start id is for) */
    private fun finish() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId)
    }

    private fun notification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_sys_upload)
        .setContentTitle(getString(R.string.job_running))
        .setContentIntent(
            PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
        )
        .setOngoing(true)
        .setProgress(0, 0, true)
        .build()
        .also {
            // Creating it again only updates the name (follows the current language)
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.job_channel), NotificationManager.IMPORTANCE_LOW),
            )
        }

    /** The state below is only touched on the main thread, like the service callbacks */
    companion object {
        private const val TAG = "MffJobService"
        private const val CHANNEL_ID = "engine"
        private const val NOTIFICATION_ID = 1

        /** mediaProcessing on Android 15+, dataSync below */
        private val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

        private var service: JobForegroundService? = null
        /** Non-null while a job holds the service */
        private var onTimeout: (() -> Unit)? = null

        /**
         * Runs [block] with the service in the foreground and the CPU awake. [onTimeout] must stop the job. The wake lock
         * outlasts the service: after a timeout the file is still being finished. One job at a time
         */
        suspend fun <T> hold(context: Context, onTimeout: () -> Unit, block: suspend () -> T): T {
            // No timeout: a job takes as long as it takes, and Android releases the lock with the process
            @SuppressLint("WakelockTimeout")
            val wakeLock = context.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "materialffmpeg:job").apply { acquire() }
            try {
                withContext(Dispatchers.Main.immediate) {
                    this@Companion.onTimeout = onTimeout
                    try {
                        ContextCompat.startForegroundService(context, Intent(context, JobForegroundService::class.java))
                    } catch (e: IllegalStateException) { // ForegroundServiceStartNotAllowedException
                        Log.w(TAG, "running the job without a foreground service", e)
                    }
                }
                return block()
            } finally {
                wakeLock.release()
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    this@Companion.onTimeout = null
                    service?.finish()
                }
            }
        }
    }
}
