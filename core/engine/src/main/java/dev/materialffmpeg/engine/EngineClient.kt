package dev.materialffmpeg.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

/**
 * UI プロセスから :engine プロセスの FFmpeg を呼ぶクライアント。
 *
 * ジョブは直列に実行する。1 ジョブごとにエンジンプロセスが作り直されるので、
 * 次のジョブは前のプロセスが終了するのを待ってから開始する。
 */
class EngineClient private constructor(context: Context) {

    private val app = context.applicationContext
    private val mutex = Mutex()
    @Volatile private var previousDeath: CompletableDeferred<Unit>? = null
    @Volatile private var current: IEngine? = null

    /**
     * ツールを実行し、ログ・進捗・終了をイベントとして流す。
     * Flow の収集をキャンセルすると、ジョブも正常終了 (SIGINT) でキャンセルされる。
     *
     * @param stallTimeoutMs 進捗がこの時間進まなければ [EngineEvent.Stalled] を流す (0 = 無効)
     * @param foreground true ならフォアグラウンドサービスとして実行する (アプリを閉じても続行)。
     *   false はバインドしている間だけ動く (instrumentation テストなど、画面を出さない実行用)。
     */
    fun execute(
        tool: Tool,
        args: List<String>,
        withProgress: Boolean = true,
        stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
        foreground: Boolean = true,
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

                override fun onFinished(returnCode: Int, emptyOutput: Boolean) {
                    finished = true
                    trySend(EngineEvent.Finished(returnCode, emptyOutput))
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
                    current = engine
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
            if (!finished) try { current?.cancel(true) } catch (_: Exception) {}
            conn?.let { try { app.unbindService(it) } catch (_: Exception) {} }
            current = null
            mutex.unlock()
        }
    }.buffer(Channel.UNLIMITED) // 既定の 64 件だと大量のログ (-filters 等) で trySend が取りこぼす

    private var warm: ServiceConnection? = null

    /**
     * エンジンのプロセスを先に起動しておく (起動と .so の読み込みに約 1 秒かかるのを隠す)。
     * バインドしている間は、ジョブ終了でプロセスが終わっても OS がサービスを起こし直すので、常に温まった状態になる。
     * 画面が見えている間だけ呼ぶ (onStart で prewarm、onStop で releasePrewarm)。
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
        warm?.let { try { app.unbindService(it) } catch (_: Exception) {} }
        warm = null
    }

    /** 実行中のジョブをキャンセルする。graceful = false はプロセスを即座に kill する */
    fun cancel(graceful: Boolean = true) {
        try { current?.cancel(graceful) } catch (_: Exception) {}
    }

    companion object {
        private const val PREVIOUS_EXIT_TIMEOUT_MS = 3_000L
        const val DEFAULT_STALL_TIMEOUT_MS = 30_000L

        @Volatile private var instance: EngineClient? = null

        fun get(context: Context): EngineClient =
            instance ?: synchronized(this) { instance ?: EngineClient(context).also { instance = it } }
    }
}
