// FFmpeg の fftools (ffmpeg / ffprobe) をアプリ内で関数として実行する JNI ブリッジ。
//
// 前提: このライブラリは専用プロセス (:engine) にだけロードされ、1 プロセスで 1 回だけ
//       ツールを実行する。fftools はグローバル状態を持つため再実行は想定しない。
#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <android/log.h>
#include <libavcodec/jni.h>
#include <libavutil/ffversion.h>

#define TAG "mffengine"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// build.sh で main からリネームされた fftools のエントリポイント
int ffmpeg_main(int argc, char **argv);
int ffprobe_main(int argc, char **argv);

enum { TOOL_FFMPEG = 0, TOOL_FFPROBE = 1 };

static jobject g_app_ctx;

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    // JVM を渡しておくと MediaCodec は Java API 経由 (安定) になり、
    // content:// プロトコルも使えるようになる。
    av_jni_set_java_vm(vm, NULL);
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL
Java_dev_materialffmpeg_engine_FfmpegNative_nativeInit(JNIEnv *env, jclass clazz, jobject app_ctx) {
    (void) clazz;
    if (g_app_ctx) return;
    g_app_ctx = (*env)->NewGlobalRef(env, app_ctx);
    av_jni_set_android_app_ctx(g_app_ctx, NULL);
}

JNIEXPORT jstring JNICALL
Java_dev_materialffmpeg_engine_FfmpegNative_nativeVersion(JNIEnv *env, jclass clazz) {
    (void) clazz;
    return (*env)->NewStringUTF(env, FFMPEG_VERSION);
}

// stdout / stderr を Kotlin 側のパイプに付け替える。fd の所有権はこちらに移る。
JNIEXPORT jboolean JNICALL
Java_dev_materialffmpeg_engine_FfmpegNative_nativeRedirectStdio(JNIEnv *env, jclass clazz,
                                                              jint out_fd, jint err_fd) {
    (void) env; (void) clazz;
    fflush(stdout);
    fflush(stderr);
    if (dup2(out_fd, STDOUT_FILENO) < 0 || dup2(err_fd, STDERR_FILENO) < 0) {
        LOGE("dup2 failed: %s", strerror(errno));
        return JNI_FALSE;
    }
    close(out_fd);
    close(err_fd);
    setvbuf(stdout, NULL, _IOLBF, 0);
    setvbuf(stderr, NULL, _IONBF, 0);
    return JNI_TRUE;
}

// パイプの書き込み側を閉じて、Kotlin 側の読み取りスレッドに EOF を届ける。
JNIEXPORT void JNICALL
Java_dev_materialffmpeg_engine_FfmpegNative_nativeCloseStdio(JNIEnv *env, jclass clazz) {
    (void) env; (void) clazz;
    fflush(stdout);
    fflush(stderr);
    int devnull = open("/dev/null", O_WRONLY | O_CLOEXEC);
    if (devnull >= 0) {
        dup2(devnull, STDOUT_FILENO);
        dup2(devnull, STDERR_FILENO);
        close(devnull);
    }
}

JNIEXPORT jint JNICALL
Java_dev_materialffmpeg_engine_FfmpegNative_nativeRun(JNIEnv *env, jclass clazz,
                                                    jint tool, jobjectArray jargs) {
    (void) clazz;
    const jsize n = (*env)->GetArrayLength(env, jargs);
    // argv[0] はプログラム名、末尾は NULL
    char **argv = calloc((size_t) n + 2, sizeof(char *));
    if (!argv) return -ENOMEM;
    argv[0] = strdup(tool == TOOL_FFPROBE ? "ffprobe" : "ffmpeg");
    for (jsize i = 0; i < n; i++) {
        jstring s = (jstring) (*env)->GetObjectArrayElement(env, jargs, i);
        const char *utf = (*env)->GetStringUTFChars(env, s, NULL);
        argv[i + 1] = strdup(utf);
        (*env)->ReleaseStringUTFChars(env, s, utf);
        (*env)->DeleteLocalRef(env, s);
    }

    int rc;
    switch (tool) {
        case TOOL_FFMPEG:  rc = ffmpeg_main(n + 1, argv); break;
        case TOOL_FFPROBE: rc = ffprobe_main(n + 1, argv); break;
        default:           rc = -EINVAL; break;
    }

    // fftools は argv を書き換えることがあるので、自分で確保した分だけ解放する
    for (jsize i = 0; i < n + 1; i++) free(argv[i]);
    free(argv);
    return rc;
}

// ffmpeg の SIGINT ハンドラを起動する ('q' キー相当)。出力ファイルは正常にファイナライズされる。
JNIEXPORT void JNICALL
Java_dev_materialffmpeg_engine_FfmpegNative_nativeCancel(JNIEnv *env, jclass clazz) {
    (void) env; (void) clazz;
    kill(getpid(), SIGINT);
}
