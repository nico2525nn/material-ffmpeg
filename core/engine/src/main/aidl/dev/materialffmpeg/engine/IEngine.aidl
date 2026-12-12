package dev.materialffmpeg.engine;

import dev.materialffmpeg.engine.IJobCallback;

interface IEngine {
    /**
     * ツールを実行する。1 プロセスにつき 1 回だけ呼べる (2 回目は IllegalStateException)。
     * tool: 0 = ffmpeg, 1 = ffprobe
     * stallTimeoutMs: 進捗がこの時間進まなければ onStalled を通知する (0 = 無効)
     */
    void execute(int tool, in String[] args, boolean withProgress, long stallTimeoutMs, IJobCallback callback);

    /** graceful = true なら SIGINT で正常終了させ、5 秒以内に終わらなければプロセスを kill する */
    void cancel(boolean graceful);

    String ffmpegVersion();
}
