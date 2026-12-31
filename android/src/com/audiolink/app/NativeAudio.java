package com.audiolink.app;

/** NDK AAudio 低延迟播放：替代 Java AudioTrack 的 80ms 级缓冲。 */
public final class NativeAudio {
    static {
        System.loadLibrary("audiolink_audio");
    }

    private NativeAudio() {
    }

    /** 返回 0 表示启动成功，负数表示 AAudio 错误码。 */
    public static native int start(int sampleRate, int channels, int capacityFrames, int callbackFrames);

    /** 设置播放预缓冲目标（毫秒，10~120），用于低延迟/平衡/稳定缓冲模式；可播放中热切换。 */
    public static native void setPrefillMs(int ms);

    public static native void write(byte[] pcm);

    public static native void stop();

    /** 环形缓冲 + AAudio 硬件排队估算总时延（毫秒），未启动返回 -1。 */
    public static native int getLatencyMs();

    /** 环形缓冲 + AAudio stream 缓冲大小（毫秒）。 */
    public static native int getBufferMs();

    /** 环形缓冲排队（毫秒）。 */
    public static native int getRingMs();

    /** AAudio 硬件/系统排队（毫秒）。 */
    public static native int getHwMs();

    public static native int getXruns();

    public static native boolean isRunning();
}