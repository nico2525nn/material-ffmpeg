package dev.materialffmpeg.engine;

/**
 * Not oneway on purpose: oneway calls are dropped when the receiver falls behind (ffprobe -show_frames, -v debug), which
 * lost log lines and could even lose onFinished. Blocking slows the tool down instead.
 */
interface IJobCallback {
    /** stream: 1 = stdout, 2 = stderr. The lines read at once, to save calls */
    void onLog(int stream, in String[] lines);

    void onProgress(long frame, double fps, long outTimeUs, long totalSize, double speed, boolean end);

    /** No progress for idleMs milliseconds (possibly hung). Repeats every stallTimeout while stuck */
    void onStalled(long idleMs);

    /**
     * emptyOutput: some output got nothing encoded, whatever the exit code.
     * errors: why it failed, one per line, oldest first (FFmpeg log lines at error level or worse, and failures
     * of the engine itself). null if nothing was reported.
     */
    void onFinished(int returnCode, boolean emptyOutput, String errors);
}
