#define _GNU_SOURCE
#include <jni.h>
#include <aaudio/AAudio.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>
#include <time.h>

// 极简实时 PCM 环形缓冲：最多一帧（10ms=480 帧或 5ms=240 帧），满时丢最旧帧。
#define MAX_RING_FRAMES 480
#define FRAME_BYTES 4          // 48kHz 立体声 16bit = 4 字节/帧
#define SAMPLE_RATE 48000

static AAudioStream *g_stream = NULL;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static uint8_t g_buf[MAX_RING_FRAMES * FRAME_BYTES];
static int32_t g_ring_frames = MAX_RING_FRAMES;
static int64_t g_read = 0;   // 已消费帧计数
static int64_t g_write = 0;  // 已写入帧计数
static atomic_int g_running = 0;

static int64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static int32_t data_cb(AAudioStream *stream, void *userData, void *audioData, int32_t numFrames) {
    (void)stream; (void)userData;
    uint8_t *out = (uint8_t *)audioData;
    int32_t got = 0;
    pthread_mutex_lock(&g_lock);
    int32_t cap = g_ring_frames > 0 ? g_ring_frames : MAX_RING_FRAMES;
    int64_t avail = g_write - g_read;
    if (avail > 0) {
        int32_t take = avail < numFrames ? (int32_t)avail : numFrames;
        int64_t pos = g_read % cap;
        int32_t first = cap - (int32_t)pos;
        if (first > take) first = take;
        memcpy(out, g_buf + (size_t)pos * FRAME_BYTES, (size_t)first * FRAME_BYTES);
        if (take > first) {
            memcpy(out + (size_t)first * FRAME_BYTES, g_buf, (size_t)(take - first) * FRAME_BYTES);
        }
        g_read += take;
        got = take;
    }
    pthread_mutex_unlock(&g_lock);
    if (got < numFrames) {
        memset(out + (size_t)got * FRAME_BYTES, 0, (size_t)(numFrames - got) * FRAME_BYTES);
    }
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void err_cb(AAudioStream *stream, void *userData, aaudio_result_t error) {
    (void)stream; (void)userData; (void)error;
}

JNIEXPORT void JNICALL Java_com_audiolink_app_NativeAudio_stop(JNIEnv *env, jclass clazz);

JNIEXPORT jint JNICALL Java_com_audiolink_app_NativeAudio_start(
        JNIEnv *env, jclass clazz, jint sampleRate, jint channels,
        jint capacityFrames, jint callbackFrames) {
    (void)env; (void)clazz;
    if (sampleRate != SAMPLE_RATE || channels != 2) return -1000;
    if (g_stream != NULL) Java_com_audiolink_app_NativeAudio_stop(env, clazz);

    AAudioStreamBuilder *b = NULL;
    aaudio_result_t r = AAudio_createStreamBuilder(&b);
    if (r != AAUDIO_OK) return (jint)r;
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(b, 2);
    AAudioStreamBuilder_setSampleRate(b, SAMPLE_RATE);
    AAudioStreamBuilder_setDataCallback(b, data_cb, NULL);
    AAudioStreamBuilder_setErrorCallback(b, err_cb, NULL);
    if (capacityFrames > 0) AAudioStreamBuilder_setBufferCapacityInFrames(b, capacityFrames);
    if (callbackFrames > 0) AAudioStreamBuilder_setFramesPerDataCallback(b, callbackFrames);
    r = AAudioStreamBuilder_openStream(b, &g_stream);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK || g_stream == NULL) {
        g_stream = NULL;
        return (jint)(r != AAUDIO_OK ? r : -1001);
    }
    pthread_mutex_lock(&g_lock);
    g_ring_frames = MAX_RING_FRAMES;
    g_read = 0;
    g_write = 0;
    pthread_mutex_unlock(&g_lock);
    atomic_store(&g_running, 1);
    r = AAudioStream_requestStart(g_stream);
    if (r != AAUDIO_OK) {
        atomic_store(&g_running, 0);
        AAudioStream_close(g_stream);
        g_stream = NULL;
        return (jint)r;
    }
    return 0;
}

JNIEXPORT void JNICALL Java_com_audiolink_app_NativeAudio_write(JNIEnv *env, jclass clazz, jbyteArray data) {
    (void)clazz;
    if (!atomic_load(&g_running) || data == NULL) return;
    jsize len = (*env)->GetArrayLength(env, data);
    if (len < FRAME_BYTES) return;
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (bytes == NULL) return;
    int32_t inFrames = len / FRAME_BYTES;
    pthread_mutex_lock(&g_lock);
    // 自动跟随服务器发来的帧长：5ms(240 帧) 时环形缓冲缩到 5ms；10ms(480 帧) 时保持 10ms。
    int32_t cap = g_ring_frames;
    if (inFrames >= 120 && inFrames <= MAX_RING_FRAMES && inFrames != cap) {
        cap = inFrames;
        g_ring_frames = cap;
        g_read = 0;
        g_write = 0;
    }
    if (inFrames > cap) {
        bytes += (inFrames - cap) * FRAME_BYTES;
        inFrames = cap;
    }
    int64_t avail = g_write - g_read;
    if (avail + inFrames > cap) {
        // 满时丢最旧帧，保证实时性
        g_read = g_write + inFrames - cap;
    }
    int64_t pos = g_write % cap;
    int32_t first = cap - (int32_t)pos;
    if (first > inFrames) first = inFrames;
    memcpy(g_buf + (size_t)pos * FRAME_BYTES, bytes, (size_t)first * FRAME_BYTES);
    if (inFrames > first) {
        memcpy(g_buf, bytes + (size_t)first * FRAME_BYTES, (size_t)(inFrames - first) * FRAME_BYTES);
    }
    g_write += inFrames;
    pthread_mutex_unlock(&g_lock);
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
}

JNIEXPORT void JNICALL Java_com_audiolink_app_NativeAudio_stop(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    atomic_store(&g_running, 0);
    AAudioStream *s = g_stream;
    g_stream = NULL;
    if (s != NULL) {
        AAudioStream_requestStop(s);
        AAudioStream_close(s);
    }
    pthread_mutex_lock(&g_lock);
    g_ring_frames = MAX_RING_FRAMES;
    g_read = 0;
    g_write = 0;
    pthread_mutex_unlock(&g_lock);
}

static int32_t ring_ms(void) {
    pthread_mutex_lock(&g_lock);
    int64_t avail = g_write - g_read;
    int32_t cap = g_ring_frames > 0 ? g_ring_frames : MAX_RING_FRAMES;
    pthread_mutex_unlock(&g_lock);
    if (avail < 0) avail = 0;
    if (avail > cap) avail = cap;
    return (int32_t)(avail * 1000 / SAMPLE_RATE);
}

static int32_t hw_ms(void) {
    AAudioStream *s = g_stream;
    if (s == NULL) return -1;
    int64_t framePos = 0, timeNs = 0;
    aaudio_result_t tr = AAudioStream_getTimestamp(s, CLOCK_MONOTONIC, &framePos, &timeNs);
    if (tr != AAUDIO_OK) return 0;
    int64_t written = AAudioStream_getFramesWritten(s);
    int64_t now = now_ns();
    double presented = (double)framePos + (double)(now - timeNs) * SAMPLE_RATE / 1e9;
    double pending = (double)written - presented;
    if (pending < 0) pending = 0;
    return (int32_t)(pending * 1000.0 / SAMPLE_RATE);
}

JNIEXPORT jint JNICALL Java_com_audiolink_app_NativeAudio_getLatencyMs(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    if (g_stream == NULL) return -1;
    int32_t h = hw_ms();
    if (h < 0) return -1;
    return ring_ms() + h;
}

JNIEXPORT jint JNICALL Java_com_audiolink_app_NativeAudio_getRingMs(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return ring_ms();
}

JNIEXPORT jint JNICALL Java_com_audiolink_app_NativeAudio_getHwMs(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return hw_ms();
}

JNIEXPORT jint JNICALL Java_com_audiolink_app_NativeAudio_getBufferMs(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    AAudioStream *s = g_stream;
    int32_t bufMs = 0;
    if (s != NULL) {
        bufMs = AAudioStream_getBufferSizeInFrames(s) * 1000 / SAMPLE_RATE;
    }
    return ring_ms() + bufMs;
}

JNIEXPORT jint JNICALL Java_com_audiolink_app_NativeAudio_getXruns(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    AAudioStream *s = g_stream;
    return s == NULL ? -1 : AAudioStream_getXRunCount(s);
}

JNIEXPORT jboolean JNICALL Java_com_audiolink_app_NativeAudio_isRunning(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return atomic_load(&g_running) ? JNI_TRUE : JNI_FALSE;
}