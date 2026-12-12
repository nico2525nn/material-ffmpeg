package dev.materialffmpeg.app

import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.materialffmpeg.command.CommandLine
import dev.materialffmpeg.engine.EngineClient
import dev.materialffmpeg.engine.EngineEvent
import dev.materialffmpeg.engine.Progress
import dev.materialffmpeg.engine.Tool
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 開発用コンソール: 任意の ffmpeg / ffprobe コマンドを実行してログと進捗を表示する。
 * `{cache}` `{files}` はアプリのキャッシュ / ファイルディレクトリに置き換える。
 */
class DevConsoleViewModel(app: Application) : AndroidViewModel(app) {

    data class UiState(
        val command: String = DEFAULT_COMMAND,
        val running: Boolean = false,
        val progress: Progress? = null,
        val log: List<String> = emptyList(),
        val result: String? = null,
    )

    private val engine = EngineClient.get(app)
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()
    private var job: Job? = null

    fun onCommandChange(value: String) = _state.update { it.copy(command = value) }

    fun run(commandOverride: String? = null) {
        if (_state.value.running) return
        val command = commandOverride ?: _state.value.command
        val (program, args) = try {
            CommandLine.splitProgram(CommandLine.tokenize(expand(command)))
        } catch (e: CommandLine.ParseException) {
            _state.update { it.copy(result = "構文エラー: ${e.message}") }
            return
        }
        val tool = if (program == "ffprobe") Tool.FFPROBE else Tool.FFMPEG
        _state.update { it.copy(command = command, running = true, progress = null, log = emptyList(), result = null) }
        Log.i(TAG, "RUN $tool $args")
        val started = SystemClock.elapsedRealtime()

        job = viewModelScope.launch {
            engine.execute(tool, args).collect { e ->
                when (e) {
                    is EngineEvent.Log -> {
                        Log.i(TAG, e.line)
                        _state.update { s -> s.copy(log = (s.log + e.line).takeLast(MAX_LOG_LINES)) }
                    }
                    is EngineEvent.ProgressUpdate -> _state.update { it.copy(progress = e.progress) }
                    is EngineEvent.Stalled -> _state.update { s ->
                        s.copy(log = (s.log + "⚠ 進捗が ${e.idleMs / 1000} 秒止まっています").takeLast(MAX_LOG_LINES))
                    }
                    is EngineEvent.Finished -> finish(
                        "終了コード ${e.returnCode}" + if (e.emptyOutput) " (出力が空)" else "",
                        started,
                    )
                    EngineEvent.Crashed -> finish("エンジンプロセスが終了しました (クラッシュまたは強制キャンセル)", started)
                }
            }
        }
    }

    fun cancel() = engine.cancel(graceful = true)

    private fun finish(message: String, started: Long) {
        val sec = (SystemClock.elapsedRealtime() - started) / 1000.0
        val result = "$message / %.2f 秒".format(sec)
        Log.i(TAG, "FINISHED $result")
        _state.update { it.copy(running = false, result = result) }
    }

    private fun expand(command: String): String {
        val app = getApplication<Application>()
        return command
            .replace("{cache}", app.cacheDir.absolutePath)
            .replace("{files}", app.filesDir.absolutePath)
    }

    companion object {
        const val TAG = "MffDev"
        private const val MAX_LOG_LINES = 2000
        const val DEFAULT_COMMAND =
            "ffmpeg -y -f lavfi -i testsrc2=size=1920x1080:rate=30 -t 10 " +
                "-c:v h264_mediacodec -b:v 8M {cache}/hw.mp4"
    }
}
