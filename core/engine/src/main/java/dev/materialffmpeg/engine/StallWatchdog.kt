package dev.materialffmpeg.engine

import android.os.Process
import android.os.SystemClock

/**
 * Detects when progress stops.
 * `-progress` blocks keep arriving even when processing is stuck, so this looks at whether
 * frame / out_time / total_size changed rather than at block arrival.
 * While stuck, [onStalled] is called every [timeoutMs]. The caller decides whether to cancel
 * (progress can legitimately stop, e.g. while waiting for network input). The CPU load
 * tells slow work from waiting. It covers the time since the last call, as a busy start must not hide a later hang.
 */
internal class StallWatchdog(
    private val timeoutMs: Long,
    private val onStalled: (idleMs: Long, load: Float) -> Unit,
) {
    @Volatile private var lastAdvance = SystemClock.elapsedRealtime()
    @Volatile private var lastCpu = 0L
    @Volatile private var lastKey: Triple<Long, Long, Long>? = null
    @Volatile private var running = false
    private var thread: Thread? = null

    fun observe(p: Progress) {
        val key = Triple(p.frame, p.outTimeUs, p.totalSize)
        if (key != lastKey) {
            lastKey = key
            advance()
        }
    }

    fun advance() {
        lastCpu = Process.getElapsedCpuTime()
        lastAdvance = SystemClock.elapsedRealtime()
    }

    fun start() {
        if (timeoutMs <= 0) return
        advance()
        running = true
        thread = Thread({
            var notifiedAt = 0L
            var notifiedCpu = 0L
            while (running) {
                try { Thread.sleep(CHECK_INTERVAL_MS) } catch (_: InterruptedException) { break }
                val idle = SystemClock.elapsedRealtime() - lastAdvance
                if (idle < timeoutMs) {
                    notifiedAt = 0L
                } else if (notifiedAt == 0L || idle - notifiedAt >= timeoutMs) {
                    val cpu = Process.getElapsedCpuTime()
                    val load = (cpu - if (notifiedAt == 0L) lastCpu else notifiedCpu).toFloat() / (idle - notifiedAt)
                    notifiedAt = idle
                    notifiedCpu = cpu
                    onStalled(idle, load)
                }
            }
        }, "mff-watchdog").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        thread?.interrupt()
    }

    private companion object {
        const val CHECK_INTERVAL_MS = 500L
    }
}
