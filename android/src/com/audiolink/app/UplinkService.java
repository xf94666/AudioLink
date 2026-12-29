package com.audiolink.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import android.util.Log;

import java.util.Arrays;

/**
 * 前台服务（mediaProjection 类型）：把手机正在播放的声音抓下来推到电脑。
 *
 * 链路：MediaProjection + AudioPlaybackCapture -> AudioRecord(48k/立体声/16bit)
 *      -> 每 20ms 一帧 3840 字节 -> WebSocket /ws/uplink -> 电脑扬声器。
 */
public class UplinkService extends Service {

    public static final String ACTION_START = "com.audiolink.app.UP_START";
    public static final String ACTION_STOP = "com.audiolink.app.UP_STOP";
    public static final String EXTRA_HOST = "host";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_CODE = "code";
    public static final String EXTRA_DATA = "data";

    private static final int SAMPLE_RATE = 48000;
    private static final int CHUNK_BYTES = 1920; // 10ms 立体声 16bit
    private static final String CHANNEL_ID = "audiolink_uplink";
    private static final int NOTIFY_ID = 1002;

    /** 供界面轮询的状态。 */
    public static volatile boolean active = false;
    public static volatile String status = "未开始";
    public static volatile long frames = 0;
    public static volatile long bytes = 0;
    public static volatile int level = 0;

    private volatile String host = "127.0.0.1";
    private volatile int port = 8765;
    private volatile boolean stopped = true;
    private volatile boolean linkDown = false;

    private MediaProjection projection;
    private AudioRecord recorder;
    private WsClient ws;
    private Thread worker;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    private static void log(String msg) {
        Log.i("AudioLinkUp", System.currentTimeMillis() + " " + msg);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(intent.getAction())) {
            shutdown();
            return START_NOT_STICKY;
        }

        String h = intent.getStringExtra(EXTRA_HOST);
        if (h != null) {
            host = h;
        }
        port = intent.getIntExtra(EXTRA_PORT, port);

        if (Build.VERSION.SDK_INT < 29) {
            status = "需要 Android 10 及以上";
            stopSelf();
            return START_NOT_STICKY;
        }

        int code = intent.getIntExtra(EXTRA_CODE, 0);
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        if (code == 0 || data == null) {
            status = "未授权采集";
            stopSelf();
            return START_NOT_STICKY;
        }

        // Android 14 起：必须先以 mediaProjection 类型进入前台，才能取到投射令牌
        startForegroundCompat();
        acquireLocks();

        try {
            if (projection == null) {
                MediaProjectionManager mpm =
                        (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
                projection = mpm.getMediaProjection(code, data);
                projection.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        // 用户从系统状态栏/系统弹窗停止投音
                        if (!stopped) {
                            status = "系统已停止投音";
                        }
                        stopped = true;
                    }
                }, new Handler(Looper.getMainLooper()));
            }
        } catch (Exception e) {
            status = "投音启动失败: " + e.getMessage();
            shutdown();
            return START_NOT_STICKY;
        }

        active = true;
        startStreaming();
        return START_STICKY;
    }

    private void startStreaming() {
        if (worker != null && worker.isAlive()) {
            return;
        }
        stopped = false;
        linkDown = false;
        frames = 0;
        bytes = 0;
        level = 0;
        worker = new Thread(this::streamLoop, "audiolink-uplink");
        worker.start();
    }

    private void streamLoop() {
        byte[] buf = new byte[CHUNK_BYTES];
        while (!stopped) {
            WsClient w = null;
            try {
                linkDown = false;
                status = "连接中 " + host + ":" + port;
                w = new WsClient(host, port, "/ws/uplink");
                w.connect(6000);
                ws = w;
                log("已连接 " + host + ":" + port);
                startReader(w);
                createRecorder();
                log("录音已启动");
                status = "正在发送手机声音";
                notifyText("已连上 " + host + ":" + port);
                while (!stopped && !linkDown) {
                    int n;
                    try {
                        n = recorder.read(buf, 0, buf.length);
                    } catch (Exception e) {
                        if (!stopped) {
                            status = "录音中断: " + e.getMessage();
                            log("录音中断 " + e);
                        }
                        break;
                    }
                    if (n < 0) {
                        status = "录音失败 " + n;
                        log("录音失败 code=" + n);
                        break;
                    }
                    if (n == 0) {
                        continue;
                    }
                    frames++;
                    bytes += n;
                    if ((frames & 15) == 0) {
                        updateLevel(buf, n);
                    }
                    try {
                        w.sendBinary(n == buf.length ? buf : Arrays.copyOf(buf, n));
                    } catch (Exception e) {
                        status = "发送中断: " + e.getMessage();
                        log("发送中断 " + e);
                        break;
                    }
                }
                log("发送循环结束 linkDown=" + linkDown + " stopped=" + stopped + " 帧=" + frames);
            } catch (Exception e) {
                status = "失败: " + e.getMessage();
                log("连接/投音失败 " + e);
            } finally {
                releaseRecorder();
                ws = null;
                if (w != null) {
                    w.close();
                }
            }
            if (!stopped) {
                try {
                    Thread.sleep(1200);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }
        status = "已停止";
        cleanup();
    }

    /** 服务端每 10 秒发一次 ping，这里必须持续读，否则连接会被判死。 */
    private void startReader(final WsClient w) {
        Thread t = new Thread(() -> w.loop(new WsClient.Listener() {
            @Override
            public void onOpen() {
            }

            @Override
            public void onAudio(byte[] pcm) {
            }

            @Override
            public void onClosed(String reason) {
                if (!stopped && reason != null) {
                    status = "断开: " + reason;
                }
                log("读取线程结束: " + reason);
                linkDown = true;   // 只断链路，服务继续重连
            }
        }), "audiolink-uplink-read");
        t.setDaemon(true);
        t.start();
    }

    private void createRecorder() {
        releaseRecorder();
        AudioPlaybackCaptureConfiguration cfg =
                new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        int min = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord r = new AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(Math.max(min, CHUNK_BYTES * 2))
                .setAudioPlaybackCaptureConfig(cfg)
                .build();
        if (r.getState() != AudioRecord.STATE_INITIALIZED) {
            r.release();
            throw new IllegalStateException("AudioRecord 初始化失败（检查录音权限）");
        }
        r.startRecording();
        recorder = r;
    }

    private void releaseRecorder() {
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

    private void updateLevel(byte[] pcm, int len) {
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

    private void cleanup() {
        stopped = true;
        active = false;
        releaseRecorder();
        MediaProjection p = projection;
        projection = null;
        if (p != null) {
            try {
                p.stop();
            } catch (Exception ignored) {
            }
        }
        releaseLocks();
        stopForegroundCompat();
        stopSelf();
    }

    private void shutdown() {
        stopped = true;
        active = false;
        if (ws != null) {
            ws.close();
            ws = null;
        }
        releaseRecorder();
        MediaProjection p = projection;
        projection = null;
        if (p != null) {
            try {
                p.stop();
            } catch (Exception ignored) {
            }
        }
        Thread t = worker;
        worker = null;
        if (t != null) {
            t.interrupt();
        }
        releaseLocks();
        status = "已停止";
        stopForegroundCompat();
        stopSelf();
    }

    private void acquireLocks() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null && wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioLink:uplink");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null && wifiLock == null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "AudioLink:uplink");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        }
    }

    private void releaseLocks() {
        if (wakeLock != null) {
            try {
                if (wakeLock.isHeld()) {
                    wakeLock.release();
                }
            } catch (Exception ignored) {
            }
            wakeLock = null;
        }
        if (wifiLock != null) {
            try {
                if (wifiLock.isHeld()) {
                    wifiLock.release();
                }
            } catch (Exception ignored) {
            }
            wifiLock = null;
        }
    }

    private void startForegroundCompat() {
        Notification n = buildNotification("准备发送手机声音");
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFY_ID, n);
        }
    }

    private void stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
    }

    private void notifyText(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIFY_ID, buildNotification(text));
            }
        } catch (Exception ignored) {
        }
    }

    private Notification buildNotification(String text) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "手机上行的音频", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("AudioLink 电脑听手机")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        stopped = true;
        active = false;
        if (ws != null) {
            ws.close();
            ws = null;
        }
        releaseRecorder();
        MediaProjection p = projection;
        projection = null;
        if (p != null) {
            try {
                p.stop();
            } catch (Exception ignored) {
            }
        }
        releaseLocks();
        super.onDestroy();
    }
}
