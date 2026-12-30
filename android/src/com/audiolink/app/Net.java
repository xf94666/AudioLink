package com.audiolink.app;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** HTTP 文件互传 + UDP 自动发现。 */
public class Net {

    public static class FileItem {
        public final String name;
        public final long size;
        public final long mtime;

        FileItem(String name, long size, long mtime) {
            this.name = name;
            this.size = size;
            this.mtime = mtime;
        }
    }

    /** 发现到的一台电脑。 */
    public static class Computer {
        public final String host;
        public final int port;
        public final String name;

        Computer(String host, int port, String name) {
            this.host = host;
            this.port = port;
            this.name = name;
        }

        /** 电脑名（没有名字时退回 IP）。 */
        public String label() {
            return name == null || name.isEmpty() ? host : name;
        }
    }

    private static final int DISCOVER_PORT = 8766;

    public static List<FileItem> listFiles(String host, int port) throws Exception {
        String body = get("http://" + host + ":" + port + "/api/files");
        JSONArray arr = new JSONObject(body).getJSONArray("files");
        List<FileItem> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            out.add(new FileItem(o.getString("name"), o.optLong("size"), o.optLong("mtime")));
        }
        return out;
    }

    public static String upload(String host, int port, String fileName, InputStream data,
                                long size) throws Exception {
        String boundary = "----audiolink" + System.currentTimeMillis();
        byte[] head = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + fileName + "\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n").getBytes("UTF-8");
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes("UTF-8");

        HttpURLConnection c = (HttpURLConnection) new URL("http://" + host + ":" + port + "/api/upload").openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(8000);
        c.setReadTimeout(60000);
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        if (size > 0) {
            c.setFixedLengthStreamingMode(head.length + size + tail.length);
        } else {
            c.setChunkedStreamingMode(64 * 1024);
        }

        OutputStream os = c.getOutputStream();
        os.write(head);
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = data.read(buf)) > 0) {
            os.write(buf, 0, n);
        }
        os.write(tail);
        os.flush();
        os.close();

        int code = c.getResponseCode();
        String resp = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
        c.disconnect();
        if (code != 200) {
            throw new IOException("HTTP " + code + " " + resp);
        }
        return resp;
    }

    /** 设备心跳：上报「我是谁 + 走哪条链路 + 设备 ID」，拿回电脑名、是否被选中和配对状态。 */
    public static JSONObject hello(String host, int port, String name, String link, String did) throws Exception {
        JSONObject bodyObj = new JSONObject().put("name", name).put("link", link);
        if (did != null && !did.isEmpty()) {
            bodyObj.put("did", did);
        }
        byte[] body = bodyObj.toString().getBytes("UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL("http://" + host + ":" + port + "/api/hello").openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(3000);
        c.setReadTimeout(4000);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setFixedLengthStreamingMode(body.length);
        OutputStream os = c.getOutputStream();
        os.write(body);
        os.flush();
        os.close();
        int code = c.getResponseCode();
        String resp = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
        c.disconnect();
        if (code != 200) {
            throw new IOException("HTTP " + code);
        }
        return new JSONObject(resp);
    }

    /** 探测某地址是不是 AudioLink 服务端。 */
    public static boolean ping(String host, int port, int timeoutMs) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://" + host + ":" + port + "/api/state").openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestProperty("Cache-Control", "no-store");
            return c.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    /** 发一段文本过去，电脑端落成 .txt；返回落盘文件名。 */
    public static String sendText(String host, int port, String text, String target) throws Exception {
        byte[] body = new JSONObject().put("text", text).put("target", target).toString().getBytes("UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL("http://" + host + ":" + port + "/api/text").openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(6000);
        c.setReadTimeout(20000);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setFixedLengthStreamingMode(body.length);
        OutputStream os = c.getOutputStream();
        os.write(body);
        os.flush();
        os.close();
        int code = c.getResponseCode();
        String resp = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
        c.disconnect();
        if (code != 200) {
            throw new IOException(resp.isEmpty() ? "HTTP " + code : resp);
        }
        return new JSONObject(resp).getString("name");
    }

    /** 直接读出电脑上某个文本文件的内容（最多 limit 字节），用于手机上查看。 */
    public static String fetchText(String host, int port, String name, int limit) throws Exception {
        String enc = URLEncoder.encode(name, "UTF-8").replace("+", "%20");
        HttpURLConnection c = (HttpURLConnection) new URL("http://" + host + ":" + port + "/dl/" + enc).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(15000);
        try {
            int code = c.getResponseCode();
            if (code != 200) {
                throw new IOException("HTTP " + code);
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while (bo.size() < limit && (n = in.read(buf)) > 0) {
                    bo.write(buf, 0, Math.min(n, limit - bo.size()));
                }
            }
            return bo.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    public static String download(Context ctx, String host, int port, String name) throws Exception {
        String enc = URLEncoder.encode(name, "UTF-8").replace("+", "%20");
        HttpURLConnection c = (HttpURLConnection) new URL("http://" + host + ":" + port + "/dl/" + enc).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(60000);
        int code = c.getResponseCode();
        if (code != 200) {
            c.disconnect();
            throw new IOException("HTTP " + code);
        }
        String saved = saveToDownloads(ctx, name, c.getInputStream());
        c.disconnect();
        return saved;
    }

    private static String saveToDownloads(Context ctx, String name, InputStream data) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, name);
            v.put(MediaStore.Downloads.MIME_TYPE, guessMime(name));
            v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/AudioLink");
            v.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) {
                throw new IOException("无法创建下载项");
            }
            try (OutputStream os = ctx.getContentResolver().openOutputStream(uri)) {
                copy(data, os);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            ctx.getContentResolver().update(uri, done, null, null);
            return "Download/AudioLink/" + name;
        }
        File dir = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "AudioLink");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法创建目录");
        }
        File f = new File(dir, name);
        try (OutputStream os = new FileOutputStream(f)) {
            copy(data, os);
        }
        return f.getAbsolutePath();
    }

    private static String guessMime(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".txt") || n.endsWith(".md") || n.endsWith(".log")) {
            return "text/plain";
        }
        if (n.endsWith(".png")) {
            return "image/png";
        }
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (n.endsWith(".pdf")) {
            return "application/pdf";
        }
        return "application/octet-stream";
    }

    /** 本机是否存在某个可用（已连上 IP）的网卡，hint 形如 wlan / pan / rmnet。 */
    public static boolean hasIface(String hint) {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                if (!ni.getName().toLowerCase().contains(hint)) {
                    continue;
                }
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia.getAddress() instanceof Inet4Address) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** 判断 host 是否落在名字含 hint 的网卡所在子网里（例如 rndis0 = USB 网络共享）。 */
    public static boolean isOnIface(String host, String hint) {
        try {
            byte[] target = InetAddress.getByName(host).getAddress();
            if (target.length != 4) {
                return false;
            }
            int b = ((target[0] & 255) << 24) | ((target[1] & 255) << 16)
                    | ((target[2] & 255) << 8) | (target[3] & 255);
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                if (!ni.getName().toLowerCase().contains(hint)) {
                    continue;
                }
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (!(ia.getAddress() instanceof Inet4Address)) {
                        continue;
                    }
                    int prefix = ia.getNetworkPrefixLength();
                    if (prefix <= 0 || prefix > 32) {
                        continue;
                    }
                    byte[] local = ia.getAddress().getAddress();
                    int a = ((local[0] & 255) << 24) | ((local[1] & 255) << 16)
                            | ((local[2] & 255) << 8) | (local[3] & 255);
                    int mask = prefix == 32 ? -1 : (-1 << (32 - prefix));
                    if ((a & mask) == (b & mask)) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** 广播发现服务端，收集超时窗口内所有应答的电脑，失败返回空列表。 */
    public static List<Computer> discover(int timeoutMs) {
        return discover(timeoutMs, null);
    }

    /**
     * 只在名字含 ifaceHint 的网卡上广播（null 表示所有网卡）。
     * 用来区分「走 WiFi」还是「走蓝牙网络共享」。
     * 应答格式：AUDIOLINK:<port>[:<URL 编码的电脑名>]，同网多台电脑都会收进来。
     */
    public static List<Computer> discover(int timeoutMs, String ifaceHint) {
        List<Computer> result = new ArrayList<>();
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket();
            ds.setBroadcast(true);
            byte[] msg = "AUDIOLINK?".getBytes("UTF-8");
            Set<InetAddress> targets = new HashSet<>();
            if (ifaceHint == null) {
                targets.add(InetAddress.getByName("255.255.255.255"));
            }
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                if (ifaceHint != null && !ni.getName().toLowerCase().contains(ifaceHint)) {
                    continue;
                }
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress b = ia.getBroadcast();
                    if (b != null) {
                        targets.add(b);
                    }
                }
            }
            if (targets.isEmpty()) {
                return result;
            }
            for (InetAddress t : targets) {
                try {
                    ds.send(new DatagramPacket(msg, msg.length, t, DISCOVER_PORT));
                } catch (IOException ignored) {
                }
            }

            long deadline = System.currentTimeMillis() + timeoutMs;
            Map<String, Computer> found = new LinkedHashMap<>();
            while (true) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    break;
                }
                ds.setSoTimeout((int) Math.max(1, left));
                byte[] buf = new byte[256];
                DatagramPacket r = new DatagramPacket(buf, buf.length);
                try {
                    ds.receive(r);
                } catch (java.net.SocketTimeoutException e) {
                    break;
                }
                String reply = new String(buf, 0, r.getLength(), "UTF-8").trim();
                if (!reply.startsWith("AUDIOLINK:")) {
                    continue;
                }
                String rest = reply.substring("AUDIOLINK:".length());
                String portStr = rest;
                String name = "";
                int sep = rest.indexOf(':');
                if (sep >= 0) {
                    portStr = rest.substring(0, sep);
                    name = rest.substring(sep + 1);
                }
                int port;
                try {
                    port = Integer.parseInt(portStr.trim());
                } catch (Exception e) {
                    continue;
                }
                if (!name.isEmpty()) {
                    try {
                        name = URLDecoder.decode(name, "UTF-8");
                    } catch (Exception ignored) {
                    }
                }
                String host = r.getAddress().getHostAddress();
                String key = host + ":" + port;
                if (!found.containsKey(key)) {
                    found.put(key, new Computer(host, port, name));
                }
            }
            result.addAll(found.values());
            Collections.sort(result, new Comparator<Computer>() {
                @Override
                public int compare(Computer a, Computer b) {
                    int c = ipScore(a.host) - ipScore(b.host);
                    return c != 0 ? c : a.host.compareTo(b.host);
                }
            });
        } catch (Exception e) {
            // 返回已经收集到的部分
        } finally {
            if (ds != null) {
                ds.close();
            }
        }
        return result;
    }

    /** 物理网段优先，代理/虚拟网卡（198.18/198.19/100.64）排最后。 */
    private static int ipScore(String ip) {
        if (ip.startsWith("192.168.")) {
            return 0;
        }
        if (ip.startsWith("10.")) {
            return 1;
        }
        if (ip.startsWith("172.")) {
            try {
                int s = Integer.parseInt(ip.split("\\.")[1]);
                if (s >= 16 && s <= 31) {
                    return 2;
                }
            } catch (Exception ignored) {
            }
        }
        if (ip.startsWith("198.18.") || ip.startsWith("198.19.") || ip.startsWith("100.")) {
            return 9;
        }
        return 5;
    }

    private static String get(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(15000);
        c.setRequestProperty("Cache-Control", "no-store");
        try {
            int code = c.getResponseCode();
            if (code != 200) {
                throw new IOException("HTTP " + code);
            }
            return readAll(c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        copy(in, bo);
        return bo.toString("UTF-8");
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        out.flush();
    }
}
