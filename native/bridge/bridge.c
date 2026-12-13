// JNI bridge that runs the FFmpeg fftools (ffmpeg / ffprobe) as functions inside the app.
//
// Assumption: this library is loaded only into the dedicated process (:engine), which runs a tool
//             only once. fftools keeps global state, so running again is not supported.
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

// fftools entry points, renamed from main by build.sh
int ffmpeg_main(int argc, char **argv);
int ffprobe_main(int argc, char **argv);

enum { TOOL_FFMPEG = 0, TOOL_FFPROBE = 1 };

static jobject g_app_ctx;

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    // Handing over the JVM makes MediaCodec go through the Java API (stable)
    // content:// and enables the content:// protocol.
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

// Redirects stdout / stderr to the pipes on the Kotlin side. Takes ownership of the fds.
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

// Closes the write ends of the pipes so the Kotlin reader threads see EOF.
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
    // argv[0] is the program name; the array ends with NULL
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

    // fftools may rewrite argv, so free only what we allocated
    for (jsize i = 0; i < n + 1; i++) free(argv[i]);
    free(argv);
    return rc;
}

// Triggers ffmpeg's SIGINT handler (like pressing 'q'). The output files are finalized properly.
JNIEXPORT void JNICALL
Java_dev_materialffmpeg_engine_FfmpegNative_nativeCancel(JNIEnv *env, jclass clazz) {
    (void) env; (void) clazz;
    kill(getpid(), SIGINT);
}
