package dev.materialffmpeg.engine

import android.os.RemoteException
import android.util.Log

/**
 * One run of a tool, and the handle to cancel it. Create one per [EngineClient.execute] call.
 *
 * All state of a run lives here and changes under one lock, so a cancel can neither get lost between two steps nor
 * hit another run.
 */
class EngineRun {
    internal enum class State { WAITING, STARTED, ENDED }

    private val lock = Any()
    private var state = State.WAITING
    private var cancelRequested = false
    private var onCancelled: (() -> Unit)? = null
    private var engine: IEngine? = null

    /**
     * Cancels this run, and only this one. Works at any time: before the tool was started it is not started at all
     * ([EngineEvent.CancelledBeforeStart]), and after the end it does nothing.
     *
     * @param graceMs how long the tool may take to finalize the output after SIGINT before its process is killed;
     *   0 kills it immediately
     */
    fun cancel(graceMs: Long = DEFAULT_GRACE_MS) {
        val (target, notify) = synchronized(lock) {
            cancelRequested = true
            engine.takeIf { state == State.STARTED } to onCancelled.takeIf { state == State.WAITING }
        }
        target?.cancelQuietly(graceMs)
        notify?.invoke()
    }

    /** Calls [block] when the run is cancelled before it started, at once if that already happened */
    internal fun onCancelledBeforeStart(block: () -> Unit) {
        val now = synchronized(lock) {
            onCancelled = block
            cancelRequested && state == State.WAITING
        }
        if (now) block()
    }

    /**
     * Calls [send] (which hands the job to [engine]) unless the run was cancelled or abandoned. Returns whether it was
     * sent. The lock is held during the call: a concurrent cancel waits and then reaches a job that really runs.
     */
    internal fun start(engine: IEngine, send: () -> Unit): Boolean = synchronized(lock) {
        if (cancelRequested || state != State.WAITING) return false
        send()
        this.engine = engine
        state = State.STARTED
        true
    }

    /** Ends the run and returns the state it was in; [State.ENDED] means someone else ended it first */
    internal fun end(): State = synchronized(lock) { state.also { state = State.ENDED } }

    /** Ends the run unless it was started, in one step so it cannot start in between. Returns whether it ended it */
    internal fun giveUp(): Boolean = synchronized(lock) {
        (state == State.WAITING).also { if (it) state = State.ENDED }
    }

    /** The tool was handed to the engine, so its process exits sooner or later */
    internal val wasStarted get() = synchronized(lock) { engine != null }

    /** Nobody is listening any more: the result is worthless, so do not spend time on finalizing it */
    internal fun kill() = synchronized(lock) { engine }?.cancelQuietly(0)

    /** The engine may already be dead (job finished, crashed, killed); that is the only failure ignored */
    private fun IEngine.cancelQuietly(graceMs: Long) {
        try {
            cancel(graceMs)
        } catch (e: RemoteException) {
            Log.d(EngineService.TAG, "cancel: engine already gone ($e)")
        }
    }

    companion object {
        const val DEFAULT_GRACE_MS = 5_000L
    }
}
