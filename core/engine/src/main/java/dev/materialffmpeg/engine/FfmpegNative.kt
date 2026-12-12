package dev.materialffmpeg.engine

import android.content.Context

/**
 * libmffengine.so への JNI 呼び出し。
 * :engine プロセスの中だけで使うこと (UI プロセスにはネイティブライブラリを読み込まない)。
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
}
