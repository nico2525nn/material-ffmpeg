package dev.materialffmpeg.engine

import android.content.Context

/**
 * JNI calls into libmffengine.so.
 * Use only inside the :engine process (the native library is never loaded into the UI process).
 */
internal object FfmpegNative {
    init {
        System.loadLibrary("mffengine")
    }

    @JvmStatic external fun nativeInit(appContext: Context)
    @JvmStatic external fun nativeVersion(): String
    @JvmStatic external fun nativeRedirectStdio(stdoutFd: Int, stderrFd: Int): Boolean
    @JvmStatic external fun nativeCloseStdio()
    @JvmStatic external fun nativeRun(tool: Int, args: Array<String>): Int
    @JvmStatic external fun nativeCancel()

    /** Log lines at AV_LOG_ERROR or worse from the last run, '\n'-separated, oldest first; null if none */
    @JvmStatic external fun nativeErrors(): String?
}
