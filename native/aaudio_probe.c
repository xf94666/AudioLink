#define _GNU_SOURCE
#include <aaudio/AAudio.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

static volatile int32_t g_calls = 0;

static int32_t data_cb(AAudioStream *stream, void *userData, void *audioData, int32_t numFrames) {
    (void)stream; (void)userData;
    memset(audioData, 0, (size_t)numFrames * 2 * sizeof(int16_t));
    g_calls++;
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void err_cb(AAudioStream *stream, void *userData, aaudio_result_t error) {
    (void)stream; (void)userData;
    fprintf(stderr, "  error_cb: %d (%s)\n", error, AAudio_convertResultToText(error));
}

static int64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static void run_case(const char *name, int32_t capacity, int32_t cb_frames, int32_t set_buffer, int32_t usage) {
    AAudioStreamBuilder *b = NULL;
    AAudioStream *s = NULL;
    aaudio_result_t r;
    printf("\n=== %s: capacity=%d cbFrames=%d setBuffer=%d usage=%d ===\n", name, capacity, cb_frames, set_buffer, usage);
    r = AAudio_createStreamBuilder(&b);
    if (r != AAUDIO_OK) { printf("create builder failed: %d\n", r); return; }
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(b, 2);
    AAudioStreamBuilder_setSampleRate(b, 48000);
    AAudioStreamBuilder_setUsage(b, usage);
    AAudioStreamBuilder_setContentType(b, AAUDIO_CONTENT_TYPE_MUSIC);
    if (usage == AAUDIO_USAGE_GAME) AAudioStreamBuilder_setContentType(b, AAUDIO_CONTENT_TYPE_SONIFICATION);
    AAudioStreamBuilder_setDataCallback(b, data_cb, NULL);
    AAudioStreamBuilder_setErrorCallback(b, err_cb, NULL);
    if (capacity > 0) AAudioStreamBuilder_setBufferCapacityInFrames(b, capacity);
    if (cb_frames > 0) AAudioStreamBuilder_setFramesPerDataCallback(b, cb_frames);
    r = AAudioStreamBuilder_openStream(b, &s);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK || s == NULL) {
        printf("open failed: %d (%s)\n", r, AAudio_convertResultToText(r));
        return;
    }
    printf("opened: rate=%d ch=%d fmt=%d burst=%d bufferSize=%d capacity=%d perf=%d\n",
           AAudioStream_getSampleRate(s), AAudioStream_getChannelCount(s),
           (int)AAudioStream_getFormat(s), AAudioStream_getFramesPerBurst(s),
           AAudioStream_getBufferSizeInFrames(s), AAudioStream_getBufferCapacityInFrames(s),
           (int)AAudioStream_getPerformanceMode(s));
    r = AAudioStream_requestStart(s);
    if (r != AAUDIO_OK) {
        printf("start failed: %d (%s)\n", r, AAudio_convertResultToText(r));
        AAudioStream_close(s);
        return;
    }
    usleep(150000);
    if (set_buffer > 0) {
        aaudio_result_t sr = AAudioStream_setBufferSizeInFrames(s, set_buffer);
        printf("setBufferSizeInFrames(%d) -> %d (%s), now=%d\n", set_buffer, sr,
               AAudio_convertResultToText(sr), AAudioStream_getBufferSizeInFrames(s));
    }
    usleep(1000000);
    g_calls = 0;
    int64_t worst_ns = 0, min_ns = 0, sum_ns = 0;
    int samples = 0;
    for (int i = 0; i < 80; ++i) {
        int64_t frame_pos = 0, time_ns = 0;
        aaudio_result_t tr = AAudioStream_getTimestamp(s, CLOCK_MONOTONIC, &frame_pos, &time_ns);
        int64_t written = AAudioStream_getFramesWritten(s);
        int64_t t = now_ns();
        if (tr == AAUDIO_OK) {
            double presented = (double)frame_pos + (double)(t - time_ns) * 48000.0 / 1e9;
            double pending = (double)written - presented;
            int64_t pending_ns = (int64_t)(pending * 1e9 / 48000.0);
            if (pending_ns < 0) pending_ns = 0;
            if (samples == 0 || pending_ns > worst_ns) worst_ns = pending_ns;
            if (samples == 0 || pending_ns < min_ns) min_ns = pending_ns;
            sum_ns += pending_ns;
            samples++;
            if (i % 20 == 0) {
                printf("  sample: written=%lld framePos=%lld age=%.3fms pending=%.3fms\n",
                       (long long)written, (long long)frame_pos, (t - time_ns) / 1e6, pending_ns / 1e6);
            }
        } else if (i == 0) {
            printf("  getTimestamp failed: %d (%s)\n", tr, AAudio_convertResultToText(tr));
        }
        usleep(25000);
    }
    int64_t frame_pos = 0, time_ns = 0;
    AAudioStream_getTimestamp(s, CLOCK_MONOTONIC, &frame_pos, &time_ns);
    printf("summary: avgPending=%.2fms min=%.2fms max=%.2fms xruns=%d bufferSize=%d written=%lld framePos=%lld\n",
           samples ? (double)sum_ns / samples / 1e6 : -1,
           min_ns / 1e6, worst_ns / 1e6, AAudioStream_getXRunCount(s),
           AAudioStream_getBufferSizeInFrames(s),
           (long long)AAudioStream_getFramesWritten(s), (long long)frame_pos);
    AAudioStream_requestStop(s);
    AAudioStream_close(s);
}

int main(void) {
    printf("AAudio probe start\n");
    run_case("media_default", 0, 0, 0, AAUDIO_USAGE_MEDIA);
    run_case("media_cap240_cb120", 240, 120, 0, AAUDIO_USAGE_MEDIA);
    run_case("media_cap192_cb96", 192, 96, 0, AAUDIO_USAGE_MEDIA);
    run_case("game_default", 0, 0, 0, AAUDIO_USAGE_GAME);
    run_case("game_cap240_cb120", 240, 120, 0, AAUDIO_USAGE_GAME);
    run_case("game_cap192_cb96", 192, 96, 0, AAUDIO_USAGE_GAME);
    return 0;
}