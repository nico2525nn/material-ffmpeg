package dev.materialffmpeg.engine;

oneway interface IJobCallback {
    /** stream: 1 = stdout, 2 = stderr */
    void onLog(int stream, String line);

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
