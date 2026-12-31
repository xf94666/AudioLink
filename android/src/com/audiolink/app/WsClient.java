package com.audiolink.app;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.SecureRandom;

/**
 * 极简 WebSocket 客户端：只实现二进制接收与 ping/pong。
 * 音频流场景下无需分片、扩展与文本消息，因此不引入第三方库。
 */
public class WsClient {

    public interface Listener {
        void onOpen();

        void onAudio(byte[] pcm);

        void onClosed(String reason);
    }

    private final String host;
    private final int port;
    private final String path;
    private final int readTimeoutMs;
    private final SecureRandom rnd = new SecureRandom();

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private volatile boolean closed = false;

    public WsClient(String host, int port, String path) {
        this(host, port, path, 3000);
    }

    /**
     * @param readTimeoutMs 读超时。接收端 3 秒收不到数据即可判死；上行是单向通道，
     *                      服务端只有稀疏心跳，必须给足余量，否则会把正常连接误判成断开。
     */
    public WsClient(String host, int port, String path, int readTimeoutMs) {
        this.host = host;
        this.port = port;
        this.path = path;
        this.readTimeoutMs = readTimeoutMs;
    }

    public void connect(int connectTimeoutMs) throws IOException {
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
        s.setSoTimeout(readTimeoutMs);
        socket = s;
        in = s.getInputStream();
        out = s.getOutputStream();

        byte[] nonce = new byte[16];
        rnd.nextBytes(nonce);
        String key = Base64.encodeToString(nonce, Base64.NO_WRAP);
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + ":" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        out.write(req.getBytes("UTF-8"));
        out.flush();

        String status = readLine();
        if (status == null || !status.contains("101")) {
            throw new IOException("握手失败: " + status);
        }
        while (true) {
            String line = readLine();
            if (line == null) {
                throw new IOException("响应头不完整");
            }
            if (line.isEmpty()) {
                break;
            }
        }
    }

    /** 阻塞式读循环，需在独立线程调用。onAudio 的阻塞会自然形成背压。 */
    public void loop(Listener listener) {
        String reason = "已断开";
        try {
            while (!closed) {
                int b0 = in.read();
                if (b0 < 0) {
                    break;
                }
                int b1 = in.read();
                if (b1 < 0) {
                    break;
                }
                int opcode = b0 & 0x0f;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7f;
                if (len == 126) {
                    len = ((long) readByte() << 8) | readByte();
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) {
                        len = (len << 8) | readByte();
                    }
                }
                byte[] mask = null;
                if (masked) {
                    mask = new byte[4];
                    readFully(mask, 4);
                }
                if (len > 4L * 1024 * 1024) {
                    reason = "帧过大";
                    break;
                }
                byte[] payload = new byte[(int) len];
                readFully(payload, payload.length);
                if (mask != null) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] ^= mask[i & 3];
                    }
                }

                if (opcode == 0x9) {
                    sendFrame(0xA, payload);
                } else if (opcode == 0x2 || opcode == 0x1) {
                    listener.onAudio(payload);
                } else if (opcode == 0x8) {
                    reason = "服务端关闭";
                    break;
                }
            }
        } catch (Exception e) {
            reason = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        if (!closed) {
            listener.onClosed(reason);
        }
    }

    private int readByte() throws IOException {
        int v = in.read();
        if (v < 0) {
            throw new EOFException();
        }
        return v;
    }

    private void readFully(byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                throw new EOFException();
            }
            off += n;
        }
    }

    private String readLine() throws IOException {
        StringBuilder sb = new StringBuilder();
        while (true) {
            int c = in.read();
            if (c < 0) {
                return sb.length() == 0 ? null : sb.toString();
            }
            if (c == '\n') {
                int n = sb.length();
                if (n > 0 && sb.charAt(n - 1) == '\r') {
                    sb.setLength(n - 1);
                }
                return sb.toString();
            }
            sb.append((char) c);
        }
    }

    /** 发送一个二进制帧（上行音频用）。 */
    public void sendBinary(byte[] data) throws IOException {
        sendFrame(0x2, data);
    }

    public synchronized void sendFrame(int opcode, byte[] data) throws IOException {
        if (out == null) {
            return;
        }
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(0x80 | opcode);
        int len = data.length;
        if (len < 126) {
            f.write(0x80 | len);
        } else if (len < 65536) {
            f.write(0x80 | 126);
            f.write((len >> 8) & 0xff);
            f.write(len & 0xff);
        } else {
            f.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) {
                f.write((int) (((long) len >> (8 * i)) & 0xff));
            }
        }
        byte[] mask = new byte[4];
        rnd.nextBytes(mask);
        f.write(mask, 0, 4);
        for (int i = 0; i < len; i++) {
            f.write(data[i] ^ mask[i & 3]);
        }
        out.write(f.toByteArray());
        out.flush();
    }

    public void close() {
        closed = true;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}
