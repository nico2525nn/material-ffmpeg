package dev.materialffmpeg.engine;

import dev.materialffmpeg.engine.IJobCallback;

interface IEngine {
    /**
     * Runs a tool. Can be called only once per process (the second call throws IllegalStateException).
     * tool: 0 = ffmpeg, 1 = ffprobe
     * stallTimeoutMs: report onStalled when progress does not advance for this long (0 = off)
     */
    void execute(int tool, in String[] args, boolean withProgress, long stallTimeoutMs, IJobCallback callback);

    /** Stops cleanly with SIGINT and kills the process if it has not exited within graceMs. 0 kills it at once */
    void cancel(long graceMs);
}
