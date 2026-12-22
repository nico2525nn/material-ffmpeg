package dev.materialffmpeg.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import android.os.RemoteException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Service that runs FFmpeg in the :engine process.
 *
 * - Runs only one job per process. fftools keeps global state, so the whole process
 *   exits after a job to reset it.
 * - While a job runs: foreground service + PARTIAL_WAKE_LOCK.
 */
class EngineService : Service() {

    private val used = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        NativeEnvironment.setup(applicationContext)
        FfmpegNative.nativeInit(applicationContext)
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        return START_NOT_STICKY
    }

    // Android 15+: hit the 6-hour limit of mediaProcessing / dataSync
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "foreground service timeout (type=$fgsType), cancelling")
        cancel(graceful = true)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (used.get()) {
            // Make sure the fftools global state is thrown away
            Process.killProcess(Process.myPid())
        }
    }

    private val binder = object : IEngine.Stub() {
        override fun execute(
            tool: Int, args: Array<String>, withProgress: Boolean, stallTimeoutMs: Long, callback: IJobCallback,
        ) {
            check(used.compareAndSet(false, true)) { ALREADY_USED }
            running.set(true)
            acquireWakeLock()
            // FFmpeg's main can use a lot of stack, so run it on a dedicated thread
            Thread(null, { runJob(tool, args, withProgress, stallTimeoutMs, callback) }, "mff-tool", 64L shl 20)
                .start()
        }

        override fun cancel(graceful: Boolean) = this@EngineService.cancel(graceful)

        override fun ffmpegVersion(): String = FfmpegNative.nativeVersion()
    }

    private fun cancel(graceful: Boolean) {
        if (!running.get()) return
        if (!graceful) {
            Process.killProcess(Process.myPid())
            return
        }
        FfmpegNative.nativeCancel()
        main.postDelayed({ if (running.get()) Process.killProcess(Process.myPid()) }, GRACEFUL_TIMEOUT_MS)
    }

    private fun runJob(tool: Int, args: Array<String>, withProgress: Boolean, stallTimeoutMs: Long, cb: IJobCallback) {
        val watchdog = StallWatchdog(stallTimeoutMs) { idle -> safe { cb.onStalled(idle) } }
        var emptyOutput = false

        val out = ParcelFileDescriptor.createPipe()
        val err = ParcelFileDescriptor.createPipe()
        val redirected = FfmpegNative.nativeRedirectStdio(out[1].detachFd(), err[1].detachFd())
        // Failures of the engine itself: shown in the log as they happen and returned with onFinished
        val engineErrors = java.util.Collections.synchronizedList(mutableListOf<String>())
        val reportError = { message: String ->
            engineErrors += message
            safe { cb.onLog(LogStream.STDERR.id, "[engine] $message") }
        }
        val readers = mutableListOf(
            pump(out[0], "stdout", reportError) { line ->
                if (!withProgress) watchdog.advance()
                safe { cb.onLog(LogStream.STDOUT.id, line) }
            },
            pump(err[0], "stderr", reportError) { line ->
                if (!withProgress) watchdog.advance()
                // The exit code can stay 0 even though nothing was encoded (MediaCodec bugs, etc.)
                if (line.contains("Output file is empty, nothing was encoded")) emptyOutput = true
                safe { cb.onLog(LogStream.STDERR.id, line) }
            },
        )

        val argv = ArrayList<String>(args.size + 6)
        var progressWrite: ParcelFileDescriptor? = null
        if (tool == Tool.FFMPEG.id) {
            argv += "-nostdin"
            if (withProgress) {
                val pipe = ParcelFileDescriptor.createPipe()
                progressWrite = pipe[1]
                argv += listOf("-progress", "pipe:${pipe[1].fd}", "-nostats")
                val parser = ProgressParser { p ->
                    watchdog.observe(p)
                    safe { cb.onProgress(p.frame, p.fps, p.outTimeUs, p.totalSize, p.speed, p.end) }
                }
                readers += pump(pipe[0], "progress", reportError, parser::feed)
            }
        }
        argv.addAll(args)

        val rc = if (!redirected) {
            // Without the pipes the client would get no log at all, so do not run the tool
            Log.e(TAG, "stdio redirection failed")
            reportError("could not redirect stdout/stderr to the app (see logcat MffEngine)")
            ENGINE_FAILURE
        } else {
            watchdog.start()
            try {
                FfmpegNative.nativeRun(tool, argv.toTypedArray())
            } catch (t: Throwable) {
                // Throwable on purpose: this process runs a single job and is killed right after it, so even an
                // Error (UnsatisfiedLinkError, OutOfMemoryError) must still reach the client with its cause
                // instead of surfacing as an anonymous process death
                Log.e(TAG, "nativeRun threw", t)
                reportError("nativeRun threw $t")
                ENGINE_FAILURE
            }
        }

        // The pipe: protocol dups the fd, so close the original here
        FfmpegNative.nativeCloseStdio()
        progressWrite?.close()
        readers.forEach { it.join(READER_JOIN_MS) }
        watchdog.stop()

        running.set(false)
        val errors = (engineErrors.toList() + FfmpegNative.nativeErrors()?.toString(Charsets.UTF_8)?.lines().orEmpty()).takeIf { it.isNotEmpty() }
        safe { cb.onFinished(rc, emptyOutput, errors?.joinToString("\n")) }
        releaseWakeLock()
        main.post {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            // Exit the process after onFinished (oneway) is delivered.
            // Do not wait for bound clients (they expect the process to die).
            main.postDelayed({ Process.killProcess(Process.myPid()) }, EXIT_DELAY_MS)
        }
    }

    /**
     * Starts a thread that reads the pipe and calls [onLine] for each line ended by \n or \r.
     * A read error is not treated as EOF: it is logged and reported through [onError], then the reader stops.
     */
    private fun pump(read: ParcelFileDescriptor, name: String, onError: (String) -> Unit, onLine: (String) -> Unit): Thread =
        Thread({
            try {
                ParcelFileDescriptor.AutoCloseInputStream(read).use { input -> readLines(input, onLine) }
            } catch (e: IOException) {
                Log.e(TAG, "reading $name failed", e)
                onError("reading $name failed: $e (the rest of $name is lost)")
            }
        }, "mff-$name").apply { start() }

    private fun readLines(input: InputStream, onLine: (String) -> Unit) {
        val buf = ByteArray(8192)
        val line = java.io.ByteArrayOutputStream()
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            for (i in 0 until n) {
                val b = buf[i]
                if (b == '\n'.code.toByte() || b == '\r'.code.toByte()) {
                    if (line.size() > 0) {
                        onLine(line.toString(Charsets.UTF_8))
                        line.reset()
                    }
                } else {
                    line.write(b.toInt())
                }
            }
        }
        if (line.size() > 0) onLine(line.toString(Charsets.UTF_8))
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        // Creating it again only updates the name (follows the current language)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.mff_engine_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(getString(R.string.mff_engine_running))
            .setOngoing(true)
            .setProgress(0, 0, true)
            .build()
        // mediaProcessing on Android 15+, dataSync below (minSdk 29, so the typed API is used directly)
        val type = if (Build.VERSION.SDK_INT >= 35) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        startForeground(NOTIFICATION_ID, notification, type)
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "materialffmpeg:engine").apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_MAX_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    /**
     * Keep the job running to the end even if the UI process died first (DeadObjectException).
     * Only binder failures are expected here; anything else is a bug and must not be hidden.
     */
    private inline fun safe(block: () -> Unit) {
        try { block() } catch (e: RemoteException) { Log.w(TAG, "callback failed: $e") }
    }

    internal companion object {
        const val TAG = "MffEngine"
        const val ALREADY_USED = "engine process already used"
        private const val CHANNEL_ID = "engine"
        private const val NOTIFICATION_ID = 1
        const val GRACEFUL_TIMEOUT_MS = 5_000L
        private const val READER_JOIN_MS = 2_000L
        private const val EXIT_DELAY_MS = 200L
        private const val WAKE_LOCK_MAX_MS = 6 * 60 * 60 * 1000L
    }
}
