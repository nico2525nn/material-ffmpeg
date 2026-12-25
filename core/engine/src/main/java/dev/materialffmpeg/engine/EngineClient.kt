package dev.materialffmpeg.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import dev.materialffmpeg.engine.EngineRun.State
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Client that calls FFmpeg in another process from the UI process.
 *
 * Each client runs one tool at a time. Its process is recreated for every run, so
 * the next one waits for the previous process to exit. The clients do not wait for each other.
 */
class EngineClient private constructor(context: Context, private val service: Class<out EngineService>) {

    private val app = context.applicationContext
    private val mutex = Mutex()
    /** Completes when the process of the last started run is gone. Only touched while holding [mutex] */
    private var previousDeath: CompletableDeferred<Unit>? = null

    /**
     * Runs a tool and emits log, progress and exit as events. To stop a run and still get its result, use [run].
     * Cancelling the collection kills the process, because nobody would receive the result.
     * The engine is only as important to Android as the calling process: hold a foreground service for long jobs.
     *
     * @param stallTimeoutMs emit [EngineEvent.Stalled] when progress does not advance for this long (0 = off)
     * @param timeoutMs end the run with [EngineTimeoutException] after this long, not counting the wait for other runs (0 = off)
     * @param run handle to cancel this run; use a new one for each call
     */
    fun execute(
        tool: Tool,
        args: List<String>,
        withProgress: Boolean = true,
        stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
        timeoutMs: Long = 0,
        run: EngineRun = EngineRun(),
    ): Flow<EngineEvent> = callbackFlow {
        mutex.lock()
        var conn: ServiceConnection? = null
        var death: CompletableDeferred<Unit>? = null
        val timers = mutableListOf<Job>()
        try {
            previousDeath?.let { withTimeoutOrNull(PREVIOUS_EXIT_TIMEOUT_MS) { it.await() } }
            val processDeath = CompletableDeferred<Unit>()
            death = processDeath
            previousDeath = processDeath

            // Does not wait for the engine, which may never answer
            run.onCancelledBeforeStart {
                if (run.giveUp()) {
                    trySend(EngineEvent.CancelledBeforeStart)
                    close()
                }
            }
            // onServiceConnected never comes when the process dies while starting (missing library, full storage)
            timers += launch {
                delay(START_TIMEOUT_MS)
                if (run.giveUp()) close(EngineStartException())
            }
            if (timeoutMs > 0) timers += launch {
                delay(timeoutMs)
                close(EngineTimeoutException())
            }

            val callback = object : IJobCallback.Stub() {
                override fun onLog(stream: Int, lines: Array<String>) {
                    lines.forEach { trySend(EngineEvent.Log(LogStream.of(stream), it)) }
                }

                override fun onProgress(
                    frame: Long, fps: Double, outTimeUs: Long, totalSize: Long, speed: Double, end: Boolean,
                ) {
                    trySend(EngineEvent.ProgressUpdate(Progress(frame, fps, outTimeUs, totalSize, speed, end)))
                }

                override fun onStalled(idleMs: Long, load: Float) {
                    trySend(EngineEvent.Stalled(idleMs, load))
                }

                override fun onFinished(returnCode: Int, emptyOutput: Boolean, errors: String?) {
                    if (run.end() == State.ENDED) return
                    trySend(EngineEvent.Finished(returnCode, emptyOutput, errors?.lines().orEmpty()))
                    close()
                }
            }

            val intent = Intent(app, service)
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
                        // Not started when it was cancelled or given up meanwhile; the flow is closed then
                        run.start(engine) {
                            engine.execute(tool.id, args.toTypedArray(), withProgress, stallTimeoutMs, callback)
                        }
                    } catch (e: Exception) {
                        close(e)
                    }
                }

                override fun onServiceDisconnected(name: ComponentName) = Unit
            }
            if (!app.bindService(intent, conn, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)) {
                close(IllegalStateException("failed to bind ${service.simpleName}"))
            }
        } catch (e: Throwable) {
            close(e)
        }

        awaitClose {
            timers.forEach { it.cancel() } // the flow only completes with them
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
        if (app.bindService(Intent(app, service), conn, Context.BIND_AUTO_CREATE)) warm = conn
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
        private const val PREVIOUS_EXIT_TIMEOUT_MS = EngineRun.DEFAULT_GRACE_MS + 2_000L
        /** Normally about a second; the first start after an update takes longer on slow devices */
        private const val START_TIMEOUT_MS = 20_000L
        const val DEFAULT_STALL_TIMEOUT_MS = 30_000L

        private val clients = ConcurrentHashMap<Class<out EngineService>, EngineClient>()

        /** For jobs, which can take hours */
        fun get(context: Context) = get(context, EngineService::class.java)

        /** For short questions such as ffprobe. They are answered while a job runs */
        fun forQueries(context: Context) = get(context, QueryService::class.java)

        private fun get(context: Context, service: Class<out EngineService>) = clients.computeIfAbsent(service) { EngineClient(context, service) }
    }
}
