package com.audiolink.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.json.JSONObject;

/**
 * 前台服务：维持 WebSocket 音频流并写入 AudioTrack。
 * 配合 PARTIAL_WAKE_LOCK 与 WifiLock，可实现息屏后继续播放。
 */
public class AudioLinkService extends Service {

    public static final String ACTION_START = "com.audiolink.app.START";
    public static final String ACTION_STOP = "com.audiolink.app.STOP";
    public static final String EXTRA_HOST = "host";
    public static final String EXTRA_PORT = "port";

    private static final int SAMPLE_RATE = 48000;
    private static final int CHUNK_BYTES = 1920; // 10ms 立体声 16bit
    private static final String CHANNEL_ID = "audiolink_playback";
    private static final int NOTIFY_ID = 1001;

    /** 供界面轮询的运行状态。 */
    public static volatile boolean active = false;
    public static volatile boolean running = false;
    public static volatile String status = "未连接";
    public static volatile long frames = 0;
    public static volatile long bytes = 0;
    public static volatile int level = 0;
    public static volatile int bufferMs = 0;
    public static volatile int latencyMs = 0;
    public static volatile int ringMs = 0;
    public static volatile int hwMs = 0;
    /** 电脑端采集 + 队列耗时（由服务端在时延上报响应中返回）。 */
    public static volatile int pcTotalMs = 0;
    /** 电脑端当前音频模式与延迟显示模式（便于手机端设置页同步显示）。 */
    public static volatile String serverAudioMode = "low";
    public static volatile String serverDelayView = "total";

    private WsClient ws;
    private AudioTrack track;
    private volatile boolean useNative = false;
    private Thread worker;
    private volatile DatagramSocket udpSocket;
    private volatile int udpPort = 0;
    private volatile boolean udpActive = false;
    private Thread udpThread;
    private Thread reporter;
    private volatile boolean stopped = true;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private volatile String host = "127.0.0.1";
    private volatile int port = 8765;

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

        String newHost = intent.getStringExtra(EXTRA_HOST);
        int newPort = intent.getIntExtra(EXTRA_PORT, port);
        boolean targetChanged = newHost != null && (!newHost.equals(host) || newPort != port);
        if (newHost != null) {
            host = newHost;
        }
        port = newPort;

        startForeground(NOTIFY_ID, buildNotification("正在连接 " + host + ":" + port));
        active = true;
        acquireLocks();
        startStreaming();
        if (targetChanged) {
            // 自动发现换了地址：掐断当前连接，streamLoop 会用新地址重连
            WsClient w = ws;
            if (w != null) {
                w.close();
            }
        }
        return START_STICKY;
    }

    private void startStreaming() {
        if (worker != null && worker.isAlive()) {
            return;
        }
        stopped = false;
        frames = 0;
        bytes = 0;
        level = 0;
        bufferMs = 0;
        latencyMs = 0;
        ringMs = 0;
        hwMs = 0;
        pcTotalMs = 0;
        worker = new Thread(this::streamLoop, "audiolink-stream");
        worker.start();
    }

    private void streamLoop() {
        while (!stopped) {
            try {
                status = "连接中 " + host + ":" + port;
                ws = new WsClient(host, port, "/ws/audio");
                ws.connect(6000);
                createTrack();
                startUdpIfEnabled();
                status = "正在播放";
                running = true;
                startReporter();
                notifyText("正在播放 " + host + ":" + port);

                ws.loop(new WsClient.Listener() {
                    @Override
                    public void onOpen() {
                    }

                    @Override
                    public void onAudio(byte[] pcm) {
                        if (udpActive) {
                            return; // 已切到 UDP 收音频，WebSocket 只保留控制连接
                        }
                        handlePcm(pcm);
                    }

                    @Override
                    public void onClosed(String reason) {
                        status = "断开: " + reason;
                    }
                });
                if (!stopped) {
                    // 连接被服务端或网络断开：立刻停止播放，避免界面卡在“正在播放”
                    status = "连接已断开";
                    active = false;
                    stopped = true;
                }
            } catch (Exception e) {
                status = "连接失败: " + e.getMessage();
            } finally {
                running = false;
                releaseTrack();
                if (ws != null) {
                    ws.close();
                    ws = null;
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
        active = false;
        stopForegroundCompat();
        stopSelf();
    }

    /** 把一帧 PCM（WS 或 UDP 收到）写进播放器。 */
    private void handlePcm(byte[] pcm) {
        if (useNative) {
            try {
                NativeAudio.write(pcm);
                frames++;
                bytes += pcm.length;
                if ((frames & 15) == 0) {
                    updateLevel(pcm);
                    updateNativeLatency();
                }
                return;
            } catch (Throwable e) {
                useNative = false;
            }
        }
        AudioTrack t = track;
        if (t == null) {
            return;
        }
        try {
            t.write(pcm, 0, pcm.length);
            frames++;
            bytes += pcm.length;
            if ((frames & 15) == 0) {
                updateLevel(pcm);
                updateLatency(t);
            }
        } catch (Exception e) {
            stopped = true;
        }
    }

    /** 设置里开了「UDP 音频」时，开一个临时 UDP 端口收音频帧（4 字节序号 + PCM）。 */
    private void startUdpIfEnabled() {
        stopUdp();
        boolean enabled = getSharedPreferences("audiolink", MODE_PRIVATE).getBoolean("udp_audio", false);
        if (!enabled) {
            return;
        }
        try {
            DatagramSocket s = new DatagramSocket(0);
            s.setReceiveBufferSize(1 << 20);
            s.setSoTimeout(1000);
            udpSocket = s;
            udpPort = s.getLocalPort();
            udpActive = true;
            udpThread = new Thread(() -> udpLoop(s), "audiolink-udp");
            udpThread.setDaemon(true);
            udpThread.start();
        } catch (Exception e) {
            udpActive = false;
            udpPort = 0;
            udpSocket = null;
        }
    }

    private void udpLoop(DatagramSocket s) {
        byte[] buf = new byte[4096];
        long lastSeq = -1;
        while (!stopped && udpActive && udpSocket == s) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                int len = p.getLength();
                if (len <= 4) {
                    continue;
                }
                long seq = (buf[0] & 0xffL) | ((buf[1] & 0xffL) << 8)
                        | ((buf[2] & 0xffL) << 16) | ((buf[3] & 0xffL) << 24);
                if (lastSeq >= 0 && seq <= lastSeq) {
                    continue; // 旧包/重复包直接丢
                }
                lastSeq = seq;
                handlePcm(Arrays.copyOfRange(buf, 4, len));
            } catch (SocketTimeoutException te) {
                // 暂未收到包，继续等
            } catch (Exception e) {
                if (stopped || udpSocket != s) {
                    break;
                }
            }
        }
    }

    private void stopUdp() {
        udpActive = false;
        udpPort = 0;
        DatagramSocket s = udpSocket;
        udpSocket = null;
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
        Thread t = udpThread;
        udpThread = null;
        if (t != null) {
            t.interrupt();
        }
    }

    /** 每秒把手机端播放分项时延上报给电脑端，电脑端即可显示全链路合计。 */
    private void startReporter() {
        if (reporter != null && reporter.isAlive()) {
            return;
        }
        reporter = new Thread(() -> {
            while (running && !stopped) {
                postLatency();
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }, "audiolink-latency-report");
        reporter.setDaemon(true);
        reporter.start();
    }

    private void postLatency() {
        HttpURLConnection c = null;
        try {
            String model = Build.MODEL == null ? "Android" : Build.MODEL.replace("\\", "").replace("\"", "");
            String body = "{\"name\":\"" + model + "\",\"latency_ms\":" + latencyMs
                    + ",\"ring_ms\":" + ringMs + ",\"hw_ms\":" + hwMs
                    + ",\"buffer_ms\":" + bufferMs
                    + ",\"udp_port\":" + (udpActive ? udpPort : 0) + "}";
            URL url = new URL("http://" + host + ":" + port + "/api/client_latency");
            c = (HttpURLConnection) url.openConnection();
            c.setConnectTimeout(800);
            c.setReadTimeout(800);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            if (c.getResponseCode() == 200) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line);
                    }
                }
                JSONObject j = new JSONObject(sb.toString());
                pcTotalMs = (int) Math.round(j.optDouble("pc_total_ms", 0.0));
                serverAudioMode = j.optString("audio_mode", serverAudioMode);
                serverDelayView = j.optString("latency_view", serverDelayView);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private void createTrack() {
        releaseTrack();
        try {
            if (NativeAudio.start(SAMPLE_RATE, 2, 240, 120) == 0) {
                useNative = true;
                return;
            }
        } catch (Throwable ignored) {
        }
        useNative = false;
        int min = AudioTrack.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int size = Math.max(min, CHUNK_BYTES * 2); // 目标 20ms 超低延迟缓冲（不低于系统下限）
        AudioTrack.Builder b = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build())
                .setBufferSizeInBytes(size)
                .setTransferMode(AudioTrack.MODE_STREAM);
        if (Build.VERSION.SDK_INT >= 26) {
            b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
        }
        AudioTrack t = b.build();
        t.play();
        track = t;
    }

    private void releaseTrack() {
        stopUdp();
        if (useNative) {
            try {
                NativeAudio.stop();
            } catch (Throwable ignored) {
            }
            useNative = false;
        }
        bufferMs = 0;
        latencyMs = 0;
        ringMs = 0;
        hwMs = 0;
        pcTotalMs = 0;
        AudioTrack t = track;
        track = null;
        if (t != null) {
            try {
                t.stop();
            } catch (Exception ignored) {
            }
            try {
                t.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void updateNativeLatency() {
        try {
            int lat = NativeAudio.getLatencyMs();
            if (lat >= 0) {
                latencyMs = lat;
                bufferMs = NativeAudio.getBufferMs();
                ringMs = NativeAudio.getRingMs();
                hwMs = NativeAudio.getHwMs();
            }
        } catch (Throwable ignored) {
        }
    }

    private void updateLatency(AudioTrack t) {
        try {
            long written = bytes / 4; // 48k 立体声 16bit = 4 字节/帧
            long played = t.getPlaybackHeadPosition() & 0xffffffffL;
            long queued = Math.max(0, written - played);
            bufferMs = (int) Math.min(500, queued * 1000 / SAMPLE_RATE);
            ringMs = 0;
            hwMs = 0;
            // 播放缓冲 + 电脑采集/队列/传输固定开销约 20ms
            latencyMs = bufferMs + 20;
        } catch (Exception ignored) {
        }
    }

    private void updateLevel(byte[] pcm) {
        int peak = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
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

    private void acquireLocks() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null && wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioLink:audio");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null && wifiLock == null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "AudioLink:wifi");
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

    private void shutdown() {
        stopped = true;
        active = false;
        running = false;
        if (ws != null) {
            ws.close();
            ws = null;
        }
        releaseTrack();
        if (worker != null) {
            worker.interrupt();
            worker = null;
        }
        releaseLocks();
        status = "已停止";
        active = false;
        stopForegroundCompat();
        stopSelf();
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
                        CHANNEL_ID, "音频播放", NotificationManager.IMPORTANCE_LOW);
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
        return b.setContentTitle("AudioLink 播放电脑音频")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        stopped = true;
        running = false;
        if (ws != null) {
            ws.close();
            ws = null;
        }
        releaseTrack();
        releaseLocks();
        super.onDestroy();
    }
}
