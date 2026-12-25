package dev.materialffmpeg.app

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.PowerManager
import android.util.Log
import dev.materialffmpeg.engine.EngineClient
import dev.materialffmpeg.preset.CommandBuilder
import dev.materialffmpeg.preset.MediaInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The user's jobs: those waiting, the one running and the results. They run one at a time, in the order they were added.
 * There is a single instance in the Application, so jobs survive screen recreation; they do not survive the process.
 * The HW self-test pauses while jobs run.
 */
class JobQueue(
    private val context: Context,
    private val engine: EngineClient,
    val builder: CommandBuilder,
    private val probe: suspend (Uri) -> MediaInfo,
    private val selfTest: HwSelfTest,
    private val scope: CoroutineScope,
) {
    private val _jobs = MutableStateFlow<List<JobEntry>>(emptyList())
    val jobs: StateFlow<List<JobEntry>> = _jobs.asStateFlow()

    /** Log of the running job, or else of the last one */
    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    /** Jobs died with the app. Shown until [dismissInterrupted] */
    private val _interrupted = MutableStateFlow(false)
    val interrupted: StateFlow<Boolean> = _interrupted.asStateFlow()

    /** Works through the queue inside one foreground service */
    private inner class Session : JobForegroundService.Owner {
        /** Android ended the service. The rest waits for the next session */
        @Volatile var timedOut = false

        override fun onTimeLimit() {
            timedOut = true
            synchronized(lock) { current }?.second?.stopForTimeLimit()
        }
    }

    /** Guards everything below, changes of [_jobs] and [grants] */
    private val lock = Any()
    private val grants = ReadGrants(context)
    private var lastId = 0L
    private var session: Session? = null
    private var worker: Job? = null
    private var current: Pair<Long, JobRun>? = null

    /**
     * Cleans up after a job that died with the app (crash, force stop). No job of this app can be running yet: the
     * engine does not outlive the process that started it.
     */
    private val recovery = scope.launch(Dispatchers.IO) {
        try {
            File(context.cacheDir, "cmd").deleteRecursively() // used until 0.2.1, which never emptied it
            val workDir = JobRun.workDir(context)
            val interrupted = MediaStoreOutput(context).deletePending() > 0 || workDir.exists()
            workDir.deleteRecursively()
            if (interrupted) _interrupted.value = true
            synchronized(lock) { grants.keepOnly(inputs(_jobs.value)) }
        } catch (e: Exception) {
            Log.e(TAG, "could not clean up after the last run", e) // must not keep new jobs from starting
        }
    }

    init {
        scope.launch(Dispatchers.Main) { _jobs.map(::status).distinctUntilChanged().collect(JobForegroundService::show) }
    }

    fun add(requests: List<JobRequest>) {
        synchronized(lock) {
            _jobs.update { it + requests.map { r -> JobEntry(++lastId, r, JobState.Waiting) } }
            grants.keepOnly(inputs(_jobs.value))
        }
        start()
    }

    /** Goes on with what is waiting. Call when the app becomes visible: after a time limit it may work again */
    fun start() {
        synchronized(lock) {
            val active = session?.takeIf { !it.timedOut }
            if (active == null && _jobs.value.none { it.state == JobState.Waiting }) return
            val s = active ?: Session().also { session = it }
            // Right now, while the app is visible. An active session may have been refused the service before
            val acquired = scope.launch(Dispatchers.Main.immediate) { JobForegroundService.acquire(context, s) }
            if (active != null) return
            val previous = worker
            worker = scope.launch {
                try {
                    keepAwake {
                        previous?.join() // may still be finishing a file after the time limit
                        acquired.join()
                        recovery.join()
                        selfTest.pausedWhile { while (true) run(next(s) ?: break) }
                    }
                } finally {
                    synchronized(lock) { if (session === s) session = null }
                    withContext(NonCancellable + Dispatchers.Main) { JobForegroundService.release(s) }
                }
            }
        }
    }

    /** Outlasts the service: after a time limit the file is still being finished */
    private suspend fun keepAwake(block: suspend () -> Unit) {
        // No timeout: a job takes as long as it takes, and Android releases the lock with the process
        @SuppressLint("WakelockTimeout")
        val wakeLock = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "materialffmpeg:job").apply { acquire() }
        try {
            block()
        } finally {
            wakeLock.release()
        }
    }

    private fun next(s: Session): JobEntry? = synchronized(lock) {
        val entry = if (s.timedOut) null else _jobs.value.firstOrNull { it.state == JobState.Waiting }
        if (entry == null) {
            if (session === s) session = null // whatever is added from here on starts a session of its own
            return null
        }
        _log.value = emptyList()
        setState(entry.id) { JobState.Running() }
        val run = JobRun(context, engine, builder, probe, entry.request, { change ->
            setState(entry.id) { if (it is JobState.Running) change(it) else it }
        }) { line -> _log.update { (it + line).takeLast(MAX_LOG) } }
        current = entry.id to run
        entry
    }

    private suspend fun run(entry: JobEntry) {
        val run = synchronized(lock) { current!!.second }
        val result = try {
            run.execute()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "job failed", e)
            JobState.Failed(context.messageOf(e))
        }
        synchronized(lock) {
            current = null // together with the state, or a cancel in between would be lost
            when (val end = if (result == JobState.Waiting && run.cancelRequested) null else result) {
                null -> drop { it.id == entry.id } // cancelled
                is JobState.Failed -> setState(entry.id) { if (end.partial) end else end.copy(log = _log.value.takeLast(LOG_TAIL)) }
                else -> setState(entry.id) { end }
            }
        }
    }

    private fun setState(id: Long, change: (JobState) -> JobState) = synchronized(lock) {
        _jobs.update { list -> list.map { if (it.id == id) it.copy(state = change(it.state)) else it } }
    }

    /** Stops a job that waits or runs. A result that came in just before stays */
    fun cancel(id: Long) = synchronized(lock) {
        val run = current?.takeIf { it.first == id }?.second
        if (run != null) run.cancel() else drop { it.id == id && it.state == JobState.Waiting }
    }

    /** Takes a waiting job (which may have started just now) or a result off the list */
    fun remove(id: Long) = synchronized(lock) {
        cancel(id)
        drop { it.id == id && !it.isPending }
    }

    fun removeWaiting() = drop { it.state == JobState.Waiting }

    fun removeFinished() = drop { !it.isPending }

    fun dismissInterrupted() { _interrupted.value = false }

    /** Puts a failed job back into the queue, with the SW encoder */
    fun retryWithSoftware(id: Long) {
        val retry = (_jobs.value.firstOrNull { it.id == id }?.state as? JobState.Failed)?.softwareRetry ?: return
        add(listOf(retry)) // before the entry goes, so the input stays readable
        remove(id)
    }

    private fun drop(which: (JobEntry) -> Boolean) = synchronized(lock) {
        _jobs.update { it.filterNot(which) }
        grants.keepOnly(inputs(_jobs.value))
    }

    private fun inputs(entries: List<JobEntry>) = entries.mapNotNullTo(mutableSetOf()) { it.request.input?.uri }

    private fun status(jobs: List<JobEntry>): JobForegroundService.Status {
        val running = jobs.firstOrNull { it.state is JobState.Running }
        return JobForegroundService.Status(
            name = running?.request?.input?.name,
            percent = (running?.state as? JobState.Running)?.fraction?.let { (it * 100).toInt() },
            waiting = jobs.count { it.state == JobState.Waiting },
        )
    }

    private companion object {
        const val TAG = "MffJobs"
        const val MAX_LOG = 2000
        const val LOG_TAIL = 8
    }
}
