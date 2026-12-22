// JNI bridge that runs the FFmpeg fftools (ffmpeg / ffprobe) as functions inside the app.
//
// Assumption: this library is loaded only into the dedicated process (:engine), which runs a tool
//             only once. fftools keeps global state, so running again is not supported.
#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <android/log.h>
#include <libavcodec/jni.h>
#include <libavutil/ffversion.h>
#include <libavutil/log.h>

#define TAG "mffengine"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// fftools entry points, renamed from main by build.sh
int ffmpeg_main(int argc, char **argv);
int ffprobe_main(int argc, char **argv);

enum { TOOL_FFMPEG = 0, TOOL_FFPROBE = 1 };

static jobject g_app_ctx;

// --- Error capture ---------------------------------------------------------------------------
// Keeps log lines at AV_LOG_ERROR or worse, so the app can say why a run failed from FFmpeg's own
// log levels instead of guessing from the text. Captured whatever -loglevel says.
// One cause is followed by many consequences ("Task finished with error", "Nothing was written"),
// so the first lines are kept for good and only the rest goes through a ring buffer.
#define ERROR_HEAD 4
#define ERROR_TAIL 4
#define ERROR_LEN 512

static pthread_mutex_t g_err_lock = PTHREAD_MUTEX_INITIALIZER;
static char g_err_head[ERROR_HEAD][ERROR_LEN];
static char g_err_tail[ERROR_TAIL][ERROR_LEN];
static int g_err_count;             // lines seen, including the ones overwritten in the tail
static char g_err_line[ERROR_LEN];  // line being assembled (messages can arrive in pieces)
static int g_err_prefix = 1;        // updated by av_log_format_line2: 1 = the last message ended its line

static void store_error_line(void) {
    size_t len = strlen(g_err_line);
    while (len > 0 && (g_err_line[len - 1] == '\n' || g_err_line[len - 1] == '\r')) g_err_line[--len] = '\0';
    if (len > 0) {
        char *slot = g_err_count < ERROR_HEAD ? g_err_head[g_err_count]
                                              : g_err_tail[(g_err_count - ERROR_HEAD) % ERROR_TAIL];
        memcpy(slot, g_err_line, len + 1);
        g_err_count++;
    }
    g_err_line[0] = '\0';
}

static void capture_log(void *avcl, int level, const char *fmt, va_list vl) {
    if (level >= AV_LOG_PANIC && level <= AV_LOG_ERROR) {
        va_list copy;
        va_copy(copy, vl);
        char part[ERROR_LEN];
        pthread_mutex_lock(&g_err_lock);
        av_log_format_line2(avcl, level, fmt, copy, part, sizeof(part), &g_err_prefix);
        size_t used = strlen(g_err_line);
        strncat(g_err_line, part, sizeof(g_err_line) - used - 1);
        // Not judged by a trailing '\n' in the buffer: a line longer than ERROR_LEN loses it
        if (g_err_prefix) store_error_line();
        pthread_mutex_unlock(&g_err_lock);
        va_end(copy);
    }
    av_log_default_callback(avcl, level, fmt, vl);
}

// Error lines of the last run as UTF-8, oldest first, separated by '\n'. NULL if there were none.
JNIEXPORT jbyteArray JNICALL
Java_dev_materialffmpeg_engine_FfmpegNative_nativeErrors(JNIEnv *env, jclass clazz) {
    (void) clazz;
    char out[(ERROR_HEAD + ERROR_TAIL) * ERROR_LEN];
    size_t len = 0;
    pthread_mutex_lock(&g_err_lock);
    if (g_err_line[0]) store_error_line(); // a last message without a newline
    int first_tail = g_err_count - ERROR_TAIL > ERROR_HEAD ? g_err_count - ERROR_TAIL : ERROR_HEAD;
    for (int i = 0; i < g_err_count; i++) {
        if (i == ERROR_HEAD) i = first_tail;
        if (i >= g_err_count) break;
        const char *line = i < ERROR_HEAD ? g_err_head[i] : g_err_tail[(i - ERROR_HEAD) % ERROR_TAIL];
        size_t n = strlen(line); // < ERROR_LEN, so with the separator every line fits its share of out
        if (len > 0) out[len++] = '\n';
        memcpy(out + len, line, n);
        len += n;
    }
    pthread_mutex_unlock(&g_err_lock);
    if (len == 0) return NULL;
    jbyteArray result = (*env)->NewByteArray(env, (jsize) len);
    if (result) (*env)->SetByteArrayRegion(env, result, 0, (jsize) len, (const jbyte *) out);
    return result;
}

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
        // We own the fds even on failure; close them so the reader threads see EOF
        close(out_fd);
        close(err_fd);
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

    // Installed per run: the tools do not replace it except for -report / ffprobe -show_log,
    // in which case errors are simply not captured (the app falls back to the exit code)
    av_log_set_callback(capture_log);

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
