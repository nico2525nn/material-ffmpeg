package dev.materialffmpeg.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Client that calls FFmpeg in the :engine process from the UI process.
 *
 * Jobs run one at a time. The engine process is recreated for every job, so
 * the next job waits for the previous process to exit.
 */
class EngineClient private constructor(context: Context) {

    private val app = context.applicationContext
    private val mutex = Mutex()
    @Volatile private var previousDeath: CompletableDeferred<Unit>? = null
    @Volatile private var current: IEngine? = null

    /** Guards [collectors], the [current] handover and [pendingCancel] so a cancel can never fall between them */
    private val cancelLock = Any()
    /** Flows being collected, including those still waiting for the mutex, the previous process or the bind */
    private var collectors = 0
    /**
     * cancel() arrived while a job was still waiting to start: the tool is then not started at all
     * ([EngineEvent.CancelledBeforeStart]) instead of the cancel being lost
     */
    private var pendingCancel = false

    /**
     * Runs a tool and emits log, progress and exit as events.
     * Cancelling the collection cancels the job gracefully (SIGINT) as well.
     *
     * @param stallTimeoutMs emit [EngineEvent.Stalled] when progress does not advance for this long (0 = off)
     * @param foreground true runs as a foreground service (continues after the app is closed).
     *   false runs only while bound (for headless runs such as instrumentation tests).
     * @param cancelled checked when the engine is ready, under the same lock as [cancel]: if it says true, the
     *   tool is not started. Lets a caller that flags its own cancellation before calling [cancel] close every gap.
     */
    fun execute(
        tool: Tool,
        args: List<String>,
        withProgress: Boolean = true,
        stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
        foreground: Boolean = true,
        cancelled: () -> Boolean = { false },
    ): Flow<EngineEvent> = callbackFlow {
        mutex.lock()
        var conn: ServiceConnection? = null
        var finished = false
        try {
            previousDeath?.let { withTimeoutOrNull(PREVIOUS_EXIT_TIMEOUT_MS) { it.await() } }
            val death = CompletableDeferred<Unit>()
            previousDeath = death

            val callback = object : IJobCallback.Stub() {
                override fun onLog(stream: Int, line: String) {
                    trySend(EngineEvent.Log(LogStream.of(stream), line))
                }

                override fun onProgress(
                    frame: Long, fps: Double, outTimeUs: Long, totalSize: Long, speed: Double, end: Boolean,
                ) {
                    trySend(EngineEvent.ProgressUpdate(Progress(frame, fps, outTimeUs, totalSize, speed, end)))
                }

                override fun onStalled(idleMs: Long) {
                    trySend(EngineEvent.Stalled(idleMs))
                }

                override fun onFinished(returnCode: Int, emptyOutput: Boolean, errors: String?) {
                    finished = true
                    trySend(EngineEvent.Finished(returnCode, emptyOutput, errors?.lines().orEmpty()))
                    close()
                }
            }

            val intent = Intent(app, EngineService::class.java)
            conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    val onDeath = IBinder.DeathRecipient {
                        death.complete(Unit)
                        current = null
                        if (!finished) {
                            trySend(EngineEvent.Crashed)
                            close()
                        }
                    }
                    try {
                        binder.linkToDeath(onDeath, 0)
                    } catch (_: RemoteException) {
                        onDeath.binderDied()
                        return
                    }
                    val engine = IEngine.Stub.asInterface(binder)
                    val cancelNow = synchronized(cancelLock) {
                        val c = pendingCancel || cancelled()
                        if (!c) current = engine
                        c
                    }
                    if (cancelNow) {
                        finished = true
                        trySend(EngineEvent.CancelledBeforeStart)
                        close()
                        return
                    }
                    try {
                        if (foreground) ContextCompat.startForegroundService(app, intent)
                        engine.execute(tool.id, args.toTypedArray(), withProgress, stallTimeoutMs, callback)
                    } catch (e: Exception) {
                        close(e)
                    }
                }

                override fun onServiceDisconnected(name: ComponentName) = Unit
            }
            if (!app.bindService(intent, conn, Context.BIND_AUTO_CREATE)) {
                close(IllegalStateException("failed to bind EngineService"))
            }
        } catch (e: Throwable) {
            close(e)
        }

        awaitClose {
            if (!finished) cancelQuietly(current, graceful = true)
            conn?.let(::unbindQuietly)
            synchronized(cancelLock) { current = null; pendingCancel = false }
            mutex.unlock()
        }
    }.buffer(Channel.UNLIMITED)
        // Counted from the moment collection starts (the producer above starts later), so a cancel() issued right
        // after collecting begins is already seen as pending
        .onStart { synchronized(cancelLock) { collectors++ } }
        .onCompletion { synchronized(cancelLock) { collectors-- } } // With the default of 64, trySend drops lines on large logs (-filters, etc.)

    private var warm: ServiceConnection? = null

    /**
     * Starts the engine process ahead of time (hides the ~1 s of process start and .so loading).
     * While bound, the OS restarts the service after a job ends the process, so it always stays warm.
     * Call only while the UI is visible (prewarm in onStart, releasePrewarm in onStop).
     */
    fun prewarm() {
        if (warm != null) return
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) = Unit
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        if (app.bindService(Intent(app, EngineService::class.java), conn, Context.BIND_AUTO_CREATE)) warm = conn
    }

    fun releasePrewarm() {
        warm?.let(::unbindQuietly)
        warm = null
    }

    /** Cancels the running job. graceful = false kills the process immediately */
    fun cancel(graceful: Boolean = true) {
        val engine = synchronized(cancelLock) {
            if (collectors > 0 && current == null) pendingCancel = true
            current
        }
        cancelQuietly(engine, graceful)
    }

    /** The engine may already be dead (job finished, crashed, killed); that is the only failure ignored */
    private fun cancelQuietly(engine: IEngine?, graceful: Boolean) {
        try {
            engine?.cancel(graceful)
        } catch (e: RemoteException) {
            Log.d(EngineService.TAG, "cancel: engine already gone ($e)")
        }
    }

    /** unbindService throws IllegalArgumentException when the connection is no longer registered */
    private fun unbindQuietly(conn: ServiceConnection) {
        try {
            app.unbindService(conn)
        } catch (e: IllegalArgumentException) {
            Log.w(EngineService.TAG, "unbindService: $e")
        }
    }

    companion object {
        private const val PREVIOUS_EXIT_TIMEOUT_MS = 3_000L
        const val DEFAULT_STALL_TIMEOUT_MS = 30_000L

        @Volatile private var instance: EngineClient? = null

        fun get(context: Context): EngineClient =
            instance ?: synchronized(this) { instance ?: EngineClient(context).also { instance = it } }
    }
}
