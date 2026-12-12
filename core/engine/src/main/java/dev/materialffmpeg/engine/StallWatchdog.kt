package dev.materialffmpeg.engine

import android.os.SystemClock

/**
 * 進捗が止まったことを検知する。
 * `-progress` のブロックは処理が止まっていても定期的に届くので、ブロックの到着ではなく
 * frame / out_time / total_size が変化したかどうかで判定する。
 * 止まっている間は [timeoutMs] ごとに [onStalled] を繰り返し呼ぶ。キャンセルするかは呼び出し側が決める
 * (ネットワーク入力の待ちなど、正当に止まることもあるため)。
 */
internal class StallWatchdog(
    private val timeoutMs: Long,
    private val onStalled: (idleMs: Long) -> Unit,
) {
    @Volatile private var lastAdvance = SystemClock.elapsedRealtime()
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
        lastAdvance = SystemClock.elapsedRealtime()
    }

    fun start() {
        if (timeoutMs <= 0) return
        advance()
        running = true
        thread = Thread({
            var notifiedAt = 0L
            while (running) {
                try { Thread.sleep(CHECK_INTERVAL_MS) } catch (_: InterruptedException) { break }
                val idle = SystemClock.elapsedRealtime() - lastAdvance
                if (idle < timeoutMs) {
                    notifiedAt = 0L
                } else if (notifiedAt == 0L || idle - notifiedAt >= timeoutMs) {
                    notifiedAt = idle
                    onStalled(idle)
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
