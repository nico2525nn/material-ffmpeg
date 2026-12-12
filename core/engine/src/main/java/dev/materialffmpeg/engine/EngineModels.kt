package dev.materialffmpeg.engine

enum class Tool(internal val id: Int) {
    FFMPEG(0),
    FFPROBE(1),
}

enum class LogStream(internal val id: Int) {
    STDOUT(1),
    STDERR(2);

    internal companion object {
        fun of(id: Int) = if (id == STDOUT.id) STDOUT else STDERR
    }
}

/** `-progress` の 1 ブロック分 */
data class Progress(
    val frame: Long,
    val fps: Double,
    val outTimeUs: Long,
    val totalSize: Long,
    /** 再生速度に対する倍率 (例: 2.5 = 等速の 2.5 倍)。不明なら NaN */
    val speed: Double,
    val end: Boolean,
)

sealed interface EngineEvent {
    data class Log(val stream: LogStream, val line: String) : EngineEvent
    data class ProgressUpdate(val progress: Progress) : EngineEvent

    /** 進捗が idleMs ミリ秒進んでいない (ハングの可能性)。止まっている間は繰り返し届く */
    data class Stalled(val idleMs: Long) : EngineEvent

    /**
     * ツールが終了した。returnCode 0 = 成功、255 = キャンセル (SIGINT)。
     * emptyOutput = true は、終了コードが 0 でも何もエンコードされなかった出力がある (失敗として扱うべき)。
     */
    data class Finished(val returnCode: Int, val emptyOutput: Boolean = false) : EngineEvent {
        val succeeded get() = returnCode == 0 && !emptyOutput
    }

    /** エンジンプロセスが異常終了した (ネイティブクラッシュ / 強制キャンセル) */
    data object Crashed : EngineEvent
}
