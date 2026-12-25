package dev.materialffmpeg.engine

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/** The same service in the :query process, for runs that must not wait for a job */
class QueryService : EngineService()

/**
 * Service that runs FFmpeg in the :engine process.
 *
 * - Runs only one job per process. fftools keeps global state, so the whole process
 *   exits after a job to reset it.
 * - Bound only. The client keeps the process important (a foreground service for long jobs), and when the client dies
 *   this process goes with it: nobody else could publish or delete the output.
 */
open class EngineService : Service() {

    private val used = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        NativeEnvironment.setup(applicationContext)
        FfmpegNative.nativeInit(applicationContext)
    }

    override fun onBind(intent: Intent): IBinder = binder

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
            // Throws if the client is already gone; then the tool is not started
            callback.asBinder().linkToDeath({
                Log.w(TAG, "the client died, stopping")
                Process.killProcess(Process.myPid())
            }, 0)
            // FFmpeg's main can use a lot of stack, so run it on a dedicated thread
            Thread(null, { runJob(tool, args, withProgress, stallTimeoutMs, callback) }, "mff-tool", 64L shl 20)
                .start()
        }

        override fun cancel(graceMs: Long) = this@EngineService.cancel(graceMs)
    }

    private fun cancel(graceMs: Long) {
        if (!running.get()) return
        if (graceMs <= 0) {
            Process.killProcess(Process.myPid())
            return
        }
        FfmpegNative.nativeCancel()
        main.postDelayed({ if (running.get()) Process.killProcess(Process.myPid()) }, graceMs)
    }

    private fun runJob(tool: Int, args: Array<String>, withProgress: Boolean, stallTimeoutMs: Long, cb: IJobCallback) {
        val watchdog = StallWatchdog(stallTimeoutMs) { idle, load -> safe { cb.onStalled(idle, load) } }
        var emptyOutput = false

        val out = ParcelFileDescriptor.createPipe()
        val err = ParcelFileDescriptor.createPipe()
        val redirected = FfmpegNative.nativeRedirectStdio(out[1].detachFd(), err[1].detachFd())
        // Failures of the engine itself: shown in the log as they happen and returned with onFinished
        val engineErrors = java.util.Collections.synchronizedList(mutableListOf<String>())
        val reportError = { message: String ->
            engineErrors += message
            safe { cb.onLog(LogStream.STDERR.id, arrayOf("[engine] $message")) }
        }
        val readers = mutableListOf(
            pump(out[0], "stdout", reportError) { lines ->
                if (!withProgress) watchdog.advance()
                safe { cb.onLog(LogStream.STDOUT.id, lines.toTypedArray()) }
            },
            pump(err[0], "stderr", reportError) { lines ->
                if (!withProgress) watchdog.advance()
                // The exit code can stay 0 even though nothing was encoded (MediaCodec bugs, etc.)
                if (lines.any { "Output file is empty, nothing was encoded" in it }) emptyOutput = true
                safe { cb.onLog(LogStream.STDERR.id, lines.toTypedArray()) }
            },
        )

        val argv = ArrayList<String>(args.size + 6)
        var progressWrite: ParcelFileDescriptor? = null
        if (tool == Tool.FFMPEG.id) {
            argv += "-nostdin"
            if (withProgress) {
                // Not a pipe: FFmpeg duplicates the descriptor and leaves it open when it exits early (-version, a wrong
                // option), so the reader would wait for an end that never comes. A socket can be shut down for all copies
                val pipe = ParcelFileDescriptor.createSocketPair()
                progressWrite = pipe[1]
                argv += listOf("-progress", "pipe:${pipe[1].fd}", "-nostats")
                val parser = ProgressParser { p ->
                    watchdog.observe(p)
                    safe { cb.onProgress(p.frame, p.fps, p.outTimeUs, p.totalSize, p.speed, p.end) }
                }
                readers += pump(pipe[0], "progress", reportError) { it.forEach(parser::feed) }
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

        FfmpegNative.nativeCloseStdio()
        progressWrite?.let {
            try {
                Os.shutdown(it.fileDescriptor, OsConstants.SHUT_WR)
            } catch (e: ErrnoException) {
                Log.w(TAG, "shutting down the progress socket failed", e)
            }
            it.close()
        }
        readers.forEach { it.join(READER_JOIN_MS) }
        watchdog.stop()

        running.set(false)
        val errors = (engineErrors.toList() + FfmpegNative.nativeErrors()?.toString(Charsets.UTF_8)?.lines().orEmpty()).takeIf { it.isNotEmpty() }
        safe { cb.onFinished(rc, emptyOutput, errors?.joinToString("\n")) }
        // onFinished has returned. The delay lets the main thread see the unbind first.
        // Do not wait for bound clients (they expect the process to die).
        main.postDelayed({ Process.killProcess(Process.myPid()) }, EXIT_DELAY_MS)
    }

    /**
     * Starts a thread that reads the pipe and calls [onLines] with the lines (ended by \n or \r) of each read.
     * A read error is not treated as EOF: it is logged and reported through [onError], then the reader stops.
     */
    private fun pump(read: ParcelFileDescriptor, name: String, onError: (String) -> Unit, onLines: (List<String>) -> Unit): Thread =
        Thread({
            try {
                ParcelFileDescriptor.AutoCloseInputStream(read).use { input -> readLines(input, onLines) }
            } catch (e: IOException) {
                Log.e(TAG, "reading $name failed", e)
                onError("reading $name failed: $e (the rest of $name is lost)")
            }
        }, "mff-$name").apply { start() }

    private fun readLines(input: InputStream, onLines: (List<String>) -> Unit) {
        val buf = ByteArray(8192)
        val line = java.io.ByteArrayOutputStream()
        val lines = mutableListOf<String>()
        fun endLine() {
            if (line.size() > 0) lines += line.toString(Charsets.UTF_8)
            line.reset()
        }
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            for (i in 0 until n) {
                if (buf[i] == '\n'.code.toByte() || buf[i] == '\r'.code.toByte()) endLine() else line.write(buf[i].toInt())
                if (line.size() >= MAX_LINE_BYTES) endLine() // a binder call takes 1 MB at most
            }
            if (lines.isNotEmpty()) onLines(lines.toList())
            lines.clear()
        }
        endLine()
        if (lines.isNotEmpty()) onLines(lines)
    }

    /**
     * The client can die at any moment (DeadObjectException); linkToDeath above ends this process then.
     * Only binder failures are expected here; anything else is a bug and must not be hidden.
     */
    private inline fun safe(block: () -> Unit) {
        try { block() } catch (e: RemoteException) { Log.w(TAG, "callback failed: $e") }
    }

    internal companion object {
        const val TAG = "MffEngine"
        const val ALREADY_USED = "engine process already used"
        private const val READER_JOIN_MS = 2_000L
        private const val MAX_LINE_BYTES = 64 * 1024
        private const val EXIT_DELAY_MS = 200L
    }
}
