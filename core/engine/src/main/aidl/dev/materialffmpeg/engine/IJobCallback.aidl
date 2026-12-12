package dev.materialffmpeg.engine;

oneway interface IJobCallback {
    /** stream: 1 = stdout, 2 = stderr */
    void onLog(int stream, String line);

    void onProgress(long frame, double fps, long outTimeUs, long totalSize, double speed, boolean end);

    /** 進捗が idleMs ミリ秒進んでいない (ハングの可能性)。進まない間、stallTimeout ごとに繰り返し通知する */
    void onStalled(long idleMs);

    /** emptyOutput: 終了コードに関わらず、何もエンコードされなかった出力がある */
    void onFinished(int returnCode, boolean emptyOutput);
}
