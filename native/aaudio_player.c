#define _GNU_SOURCE
#include <jni.h>
#include <aaudio/AAudio.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>
#include <time.h>

// 播放端抖动缓冲：500ms 容量，预缓冲按模式 30/150/300ms，带慢速时钟漂移补偿。
// 旧实现每个回调都用“瞬时水位误差”直接调重采样步长：UDP 每 5/10ms 来一包会让水位
// 锯齿跳 240/480 帧，步长随之周期性抖动（约 100~200Hz 音高调制），听起来就是电音。
// 现在水位先做 0.4s 低通平滑，再慢速微调播放速率（最多 ±0.05%），并改用三次插值。
#define RING_FRAMES 24000         // 500ms @ 48kHz
#define FRAME_BYTES 4             // 48kHz 立体声 16bit = 4 字节/帧
#define SAMPLE_RATE 48000
#define MIN_PREFILL_FRAMES 480    // 10ms
#define MAX_PREFILL_FRAMES 14400  // 300ms

static AAudioStream *g_stream = NULL;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static uint8_t g_buf[RING_FRAMES * FRAME_BYTES];
static int64_t g_write = 0;       // 已写入帧计数
static double g_read = 0.0;       // 已消费帧位置（小数用于重采样）
static int32_t g_primed = 0;      // 已攒够预缓冲并开始出声
static int32_t g_prefill_frames = 1440;  // 当前预缓冲目标帧数（10~300ms 可调）
static int32_t g_prefill_ms = 30;       // 缓冲模式对应的预缓冲毫秒数（极速30/平衡150/稳定300）
static double g_fill_smooth = 0.0;      // 平滑后的水位（帧），避免按包到达锯齿调制步长
static double g_step = 1.0;             // 当前慢速重采样步长
static atomic_int g_running = 0;

static int32_t prefill_frames_for_ms(int32_t ms) {
    if (ms < 10) ms = 10;
    if (ms > 300) ms = 300;
    return SAMPLE_RATE * ms / 1000;
}

static int64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static const int16_t *ring_frame(int64_t idx) {
    return (const int16_t *)(g_buf + (size_t)(idx % RING_FRAMES) * FRAME_BYTES);
}

static int16_t clamp16(double v) {
    int x = (int)(v >= 0.0 ? v + 0.5 : v - 0.5);
    if (x > 32767) x = 32767;
    if (x < -32768) x = -32768;
    return (int16_t)x;
}

static int32_t data_cb(AAudioStream *stream, void *userData, void *audioData, int32_t numFrames) {
    (void)stream; (void)userData;
    uint8_t *out = (uint8_t *)audioData;
    int32_t got = 0;
    pthread_mutex_lock(&g_lock);
    double avail = (double)g_write - g_read;
    if (!g_primed && avail >= (double)g_prefill_frames) {
        g_primed = 1;
    }
    if (g_primed && avail >= 2.0) {
        // 水位一阶低通（时间常数约 0.4s），滤掉每 5/10ms 来一包 ±240/480 帧的锯齿；
        // 只有长期平均水位偏离目标时才慢慢改步长，用来抵消手机与电脑的时钟差。
        double alpha = (double)numFrames / (SAMPLE_RATE * 0.4);
        if (alpha > 0.2) alpha = 0.2;
        if (g_fill_smooth <= 0.0) g_fill_smooth = avail;
        g_fill_smooth += (avail - g_fill_smooth) * alpha;
        double err = g_fill_smooth - (double)g_prefill_frames;
        double target_step = 1.0 + err * 1.5e-6;
        if (target_step < 0.9995) target_step = 0.9995;
        if (target_step > 1.0005) target_step = 1.0005;
        g_step += (target_step - g_step) * 0.05;   // 步长本身也平滑，避免突变
        double step = g_step;
        int16_t *out16 = (int16_t *)out;
        for (int32_t f = 0; f < numFrames; f++) {
            if (g_read + 2.0 >= (double)g_write) {
                break;
            }
            int64_t i0 = (int64_t)g_read;
            double frac = g_read - (double)i0;
            if (i0 >= 1) {
                // Catmull-Rom 三次插值，比线性插值少高频毛刺
                const int16_t *m1 = ring_frame(i0 - 1);
                const int16_t *a = ring_frame(i0);
                const int16_t *b = ring_frame(i0 + 1);
                const int16_t *c = ring_frame(i0 + 2);
                const int16_t *p[4] = {m1, a, b, c};
                for (int ch = 0; ch < 2; ch++) {
                    double y0 = p[0][ch], y1 = p[1][ch], y2 = p[2][ch], y3 = p[3][ch];
                    double c0 = y1;
                    double c1 = 0.5 * (y2 - y0);
                    double c2 = y0 - 2.5 * y1 + 2.0 * y2 - 0.5 * y3;
                    double c3 = 0.5 * (y3 - y0) + 1.5 * (y1 - y2);
                    double v = ((c3 * frac + c2) * frac + c1) * frac + c0;
                    out16[f * 2 + ch] = clamp16(v);
                }
            } else {
                const int16_t *a = ring_frame(i0);
                const int16_t *b = ring_frame(i0 + 1);
                for (int ch = 0; ch < 2; ch++) {
                    double v = (double)a[ch] + ((double)b[ch] - (double)a[ch]) * frac;
                    out16[f * 2 + ch] = clamp16(v);
                }
            }
            g_read += step;
            got++;
        }
        if (got < numFrames) {
            // 欠载：剩余部分补零，并重新等待预缓冲，避免碎音
            g_primed = 0;
            g_fill_smooth = 0.0;
            g_step = 1.0;
        }
    } else if (g_primed) {
        g_primed = 0;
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
    g_write = 0;
    g_read = 0.0;
    g_primed = 0;
    g_fill_smooth = 0.0;
    g_step = 1.0;
    g_prefill_frames = prefill_frames_for_ms(g_prefill_ms);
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
    const uint8_t *src = (const uint8_t *)bytes;
    int32_t inFrames = len / FRAME_BYTES;
    if (inFrames > RING_FRAMES) {
        // 超大帧：只保留最后 500ms，且只移动 src，不移动用于释放的 bytes 指针
        src += (size_t)(inFrames - RING_FRAMES) * FRAME_BYTES;
        inFrames = RING_FRAMES;
    }
    if (inFrames > 0) {
        pthread_mutex_lock(&g_lock);
        double avail = (double)g_write - g_read;
        if (avail + (double)inFrames > (double)RING_FRAMES) {
            // 只有缓冲真正堆满（>500ms）时才丢最旧数据，避免正常播放时被频繁切掉
            g_read = (double)(g_write + inFrames - RING_FRAMES);
            if (g_read < 0.0) g_read = 0.0;
            if ((double)g_write - g_read < 2.0) {
                g_primed = 0;
            }
        }
        int64_t pos = g_write % RING_FRAMES;
        int32_t first = RING_FRAMES - (int32_t)pos;
        if (first > inFrames) first = inFrames;
        memcpy(g_buf + (size_t)pos * FRAME_BYTES, src, (size_t)first * FRAME_BYTES);
        if (inFrames > first) {
            memcpy(g_buf, src + (size_t)first * FRAME_BYTES, (size_t)(inFrames - first) * FRAME_BYTES);
        }
        g_write += inFrames;
        pthread_mutex_unlock(&g_lock);
    }
    // 必须传入 GetByteArrayElements 返回的原始指针，传偏移后的指针会触发 Scudo 崩溃
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
}

JNIEXPORT void JNICALL Java_com_audiolink_app_NativeAudio_setPrefillMs(JNIEnv *env, jclass clazz, jint ms) {
    (void)env; (void)clazz;
    pthread_mutex_lock(&g_lock);
    if (ms < 10) ms = 10;
    if (ms > 300) ms = 300;
    int32_t old = g_prefill_frames;
    g_prefill_ms = ms;
    g_prefill_frames = prefill_frames_for_ms(ms);
    g_fill_smooth = 0.0;
    g_step = 1.0;
    // 调大缓冲时重新攒预缓冲，避免立刻把旧水位吃空后又断音；调小则保持当前播放不打断
    if (g_prefill_frames > old) {
        g_primed = 0;
    }
    pthread_mutex_unlock(&g_lock);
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
    g_write = 0;
    g_read = 0.0;
    g_primed = 0;
    g_fill_smooth = 0.0;
    g_step = 1.0;
    g_prefill_frames = prefill_frames_for_ms(g_prefill_ms);
    pthread_mutex_unlock(&g_lock);
}

static int32_t ring_ms(void) {
    pthread_mutex_lock(&g_lock);
    int64_t avail = (int64_t)((double)g_write - g_read);
    pthread_mutex_unlock(&g_lock);
    if (avail < 0) avail = 0;
    if (avail > RING_FRAMES) avail = RING_FRAMES;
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
