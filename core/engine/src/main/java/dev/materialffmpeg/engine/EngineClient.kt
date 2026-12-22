package dev.materialffmpeg.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import androidx.core.content.ContextCompat
import dev.materialffmpeg.engine.EngineRun.State
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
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
    /** Completes when the process of the last started run is gone. Only touched while holding [mutex] */
    private var previousDeath: CompletableDeferred<Unit>? = null

    /**
     * Runs a tool and emits log, progress and exit as events. To stop a run and still get its result, use [run].
     * Cancelling the collection kills the process, because nobody would receive the result.
     *
     * @param stallTimeoutMs emit [EngineEvent.Stalled] when progress does not advance for this long (0 = off)
     * @param foreground true runs as a foreground service (continues after the app is closed).
     *   false runs only while bound (for headless runs such as instrumentation tests).
     * @param run handle to cancel this run; use a new one for each call
     */
    fun execute(
        tool: Tool,
        args: List<String>,
        withProgress: Boolean = true,
        stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
        foreground: Boolean = true,
        run: EngineRun = EngineRun(),
    ): Flow<EngineEvent> = callbackFlow {
        mutex.lock()
        var conn: ServiceConnection? = null
        var death: CompletableDeferred<Unit>? = null
        try {
            previousDeath?.let { withTimeoutOrNull(PREVIOUS_EXIT_TIMEOUT_MS) { it.await() } }
            val processDeath = CompletableDeferred<Unit>()
            death = processDeath
            previousDeath = processDeath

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
                    if (run.end() == State.ENDED) return
                    trySend(EngineEvent.Finished(returnCode, emptyOutput, errors?.lines().orEmpty()))
                    close()
                }
            }

            val intent = Intent(app, EngineService::class.java)
            conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    val onDeath = IBinder.DeathRecipient {
                        processDeath.complete(Unit)
                        if (run.end() != State.ENDED) {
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
                    try {
                        val started = run.start(engine) {
                            if (foreground) ContextCompat.startForegroundService(app, intent)
                            engine.execute(tool.id, args.toTypedArray(), withProgress, stallTimeoutMs, callback)
                        }
                        if (!started && run.end() != State.ENDED) {
                            trySend(EngineEvent.CancelledBeforeStart)
                            close()
                        }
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
            if (run.end() == State.STARTED) run.kill()
            // The process only exits after a job. Without one, the next run must not wait for its death
            if (!run.wasStarted) death?.complete(Unit)
            conn?.let(::unbindQuietly)
            mutex.unlock()
        }
    }.buffer(Channel.UNLIMITED) // With the default of 64, trySend drops lines on large logs (-filters, etc.)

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

    /** unbindService throws IllegalArgumentException when the connection is no longer registered */
    private fun unbindQuietly(conn: ServiceConnection) {
        try {
            app.unbindService(conn)
        } catch (e: IllegalArgumentException) {
            Log.w(EngineService.TAG, "unbindService: $e")
        }
    }

    companion object {
        /** Longer than a graceful cancel can take, or the next run would bind to a process that is already used */
        private const val PREVIOUS_EXIT_TIMEOUT_MS = EngineService.GRACEFUL_TIMEOUT_MS + 2_000L
        const val DEFAULT_STALL_TIMEOUT_MS = 30_000L

        @Volatile private var instance: EngineClient? = null

        fun get(context: Context): EngineClient =
            instance ?: synchronized(this) { instance ?: EngineClient(context).also { instance = it } }
    }
}
