package com.audiolink.app;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 语音输入：按住说话时采集手机麦克风（48k 单声道 PCM），经 /ws/voice 送给电脑；
 * 电脑端把声音放进虚拟声卡并模拟按下语音输入快捷键（默认 Ctrl+Q）。
 */
public class VoiceInput {

    public static volatile boolean active = false;
    public static volatile String status = "未开始";
    public static volatile int level = 0;
    public static volatile int frames = 0;

    private static final int SAMPLE_RATE = 48000;
    private static final int CHUNK_BYTES = 960 * 2;   // 20ms 单声道 16bit
    private static final long MAX_HOLD_MS = 60000;

    private static volatile boolean stopReq = false;
    private static volatile String linkReason = "";
    private static WsClient ws;
    private static AudioRecord recorder;
    private static Thread worker;

    public static synchronized void start(final String host, final int port, final String did,
                                          final Runnable onDone) {
        if (active) {
            return;
        }
        active = true;
        stopReq = false;
        linkReason = "";
        status = "正在连接…";
        level = 0;
        frames = 0;
        worker = new Thread(() -> run(host, port, did, onDone), "audiolink-voice");
        worker.start();
    }

    /** 松手：通知电脑松开快捷键并结束本次说话。 */
    public static synchronized void stop() {
        if (!active) {
            return;
        }
        stopReq = true;
        WsClient w = ws;
        if (w != null) {
            try {
                w.sendFrame(0x1, "{\"t\":\"release\"}".getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {
            }
        }
    }

    private static void run(String host, int port, String did, Runnable onDone) {
        boolean pressedSent = false;
        WsClient w = null;
        try {
            String path = "/ws/voice?ch=1" + (did == null || did.isEmpty() ? "" : "&did=" + did);
            w = new WsClient(host, port, path);
            ws = w;
            w.connect(6000);
            final WsClient fw = w;
            Thread rd = new Thread(() -> fw.loop(new WsClient.Listener() {
                @Override
                public void onOpen() {
                }

                @Override
                public void onAudio(byte[] msg) {
                    // 服务端回的文本帧：{"t":"ok"} 或 {"t":"err","msg":"..."}
                    try {
                        String s = new String(msg, StandardCharsets.UTF_8);
                        if (!s.startsWith("{")) {
                            return;
                        }
                        JSONObject o = new JSONObject(s);
                        if ("err".equals(o.optString("t"))) {
                            status = o.optString("msg", "电脑端出错");
                            stopReq = true;
                        } else if ("ok".equals(o.optString("t")) && !stopReq) {
                            status = "正在说话…松开结束";
                        }
                    } catch (Exception ignored) {
                    }
                }

                @Override
                public void onClosed(String reason) {
                    linkReason = reason == null ? "" : reason;
                    stopReq = true;
                }
            }), "audiolink-voice-read");
            rd.setDaemon(true);
            rd.start();

            status = "准备麦克风…";
            AudioRecord r = createRecorder();
            recorder = r;
            r.startRecording();

            byte[] buf = new byte[CHUNK_BYTES];
            long t0 = System.currentTimeMillis();
            while (!stopReq && System.currentTimeMillis() - t0 < MAX_HOLD_MS) {
                int n;
                try {
                    n = r.read(buf, 0, buf.length);
                } catch (Exception e) {
                    if (!stopReq) {
                        status = "录音中断: " + e.getMessage();
                    }
                    break;
                }
                if (n < 0) {
                    status = "录音失败 " + n;
                    break;
                }
                if (n == 0) {
                    continue;
                }
                if (!pressedSent) {
                    w.sendFrame(0x1, "{\"t\":\"press\"}".getBytes(StandardCharsets.UTF_8));
                    pressedSent = true;
                    status = "正在说话…松开结束";
                }
                frames++;
                updateLevel(buf, n);
                w.sendBinary(n == buf.length ? buf : Arrays.copyOf(buf, n));
            }
        } catch (Exception e) {
            String m = e.getMessage() == null ? "" : e.getMessage();
            if (m.contains("403")) {
                status = "电脑端未允许配对，请在电脑端确认";
            } else {
                status = "失败: " + m;
            }
        } finally {
            if (pressedSent && w != null) {
                try {
                    w.sendFrame(0x1, "{\"t\":\"release\"}".getBytes(StandardCharsets.UTF_8));
                } catch (Exception ignored) {
                }
                try {
                    Thread.sleep(30);
                } catch (InterruptedException ignored) {
                }
            }
            releaseRecorder();
            ws = null;
            if (w != null) {
                w.close();
            }
            active = false;
            if (!status.startsWith("失败") && !status.startsWith("电脑")) {
                if (linkReason != null && !linkReason.isEmpty()) {
                    status = "断开: " + linkReason;
                } else {
                    status = "已停止";
                }
            }
            if (onDone != null) {
                onDone.run();
            }
        }
    }

    private static AudioRecord createRecorder() {
        int min = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) {
            throw new IllegalStateException("麦克风不支持 48kHz 单声道采集");
        }
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build();
        AudioRecord r = new AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(Math.max(min, CHUNK_BYTES * 4))
                .build();
        if (r.getState() != AudioRecord.STATE_INITIALIZED) {
            r.release();
            throw new IllegalStateException("麦克风初始化失败（检查录音权限）");
        }
        return r;
    }

    private static void releaseRecorder() {
        AudioRecord r = recorder;
        recorder = null;
        if (r != null) {
            try {
                r.stop();
            } catch (Exception ignored) {
            }
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
    }

    private static void updateLevel(byte[] pcm, int len) {
        int peak = 0;
        for (int i = 0; i + 1 < len; i += 2) {
            int v = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
            if (v < 0) {
                v = -v;
            }
            if (v > peak) {
                peak = v;
            }
        }
        level = Math.min(100, peak * 100 / 32768);
    }
}
