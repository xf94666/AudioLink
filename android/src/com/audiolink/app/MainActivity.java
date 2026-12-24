package com.audiolink.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.util.List;

/** 单页界面：自动发现电脑、收音频、发文本 / 文件、下载电脑文件。支持浅色与深色。 */
public class MainActivity extends Activity {

    private static final int REQ_PICK = 1001;
    private static final int REQ_NOTIFY = 1002;
    private static final String PREFS = "audiolink";
    private static final int DEFAULT_PORT = 8765;

    private final Handler ui = new Handler(Looper.getMainLooper());

    /** 当前连接目标，由自动发现填充，界面上不再需要手输地址。 */
    private volatile String host = null;
    private volatile int port = DEFAULT_PORT;
    private volatile String route = "";
    private volatile boolean connecting = false;

    private boolean night;
    private int cBg, cCard, cText, cDim, cAccent, cLine, cSoft, cOk, cWarn, cDanger;

    private TextView tvConn;
    private TextView tvAudio;
    private TextView tvText;
    private TextView tvUpload;
    private TextView tvFiles;
    private Button btnAudio;
    private Button btnSend;
    private EditText etText;
    private LinearLayout llFiles;
    private boolean polling = false;
    private int tick = 0;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            if (++tick % 20 == 0) {   // 每 10 秒体检一次，断了就自己重连
                checkAlive();
            }
            if (polling) {
                ui.postDelayed(this, 500);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        loadPalette();
        setContentView(buildUi());
        askNotificationPermission();
        autoConnect();
    }

    @Override
    protected void onResume() {
        super.onResume();
        polling = true;
        ui.post(pollTask);
        if (host == null) {
            autoConnect();
        }
    }

    @Override
    protected void onPause() {
        polling = false;
        super.onPause();
    }

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
        }
    }

    // ------------------------------------------------------------------ 配色
    private void loadPalette() {
        night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        if (night) {
            cBg = Color.parseColor("#0F1115");
            cCard = Color.parseColor("#171A21");
            cText = Color.parseColor("#E8ECF3");
            cDim = Color.parseColor("#8C97A8");
            cAccent = Color.parseColor("#4F8CFF");
            cLine = Color.parseColor("#242A35");
            cSoft = Color.parseColor("#232A36");
            cOk = Color.parseColor("#39D98A");
            cWarn = Color.parseColor("#FFB648");
            cDanger = Color.parseColor("#C0504D");
        } else {
            cBg = Color.parseColor("#F4F6FA");
            cCard = Color.parseColor("#FFFFFF");
            cText = Color.parseColor("#151A22");
            cDim = Color.parseColor("#65707E");
            cAccent = Color.parseColor("#2F6FE4");
            cLine = Color.parseColor("#E3E8F1");
            cSoft = Color.parseColor("#EEF2F8");
            cOk = Color.parseColor("#0F9D63");
            cWarn = Color.parseColor("#B87400");
            cDanger = Color.parseColor("#C0392B");
        }
    }

    private GradientDrawable round(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private GradientDrawable roundStroke(int fill, int stroke, int radiusDp) {
        GradientDrawable g = round(fill, radiusDp);
        g.setStroke(dp(1), stroke);
        return g;
    }

    // ------------------------------------------------------------------ UI 构建
    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(cBg);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(22), dp(16), dp(30));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("AudioLink");
        title.setTextColor(cText);
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("电脑音频实时转发 · 双向文字与文件互传");
        sub.setTextColor(cDim);
        sub.setTextSize(13);
        sub.setPadding(0, dp(4), 0, dp(18));
        root.addView(sub);

        // -- 连接卡片 -------------------------------------------------------
        LinearLayout conn = card(root);
        tvConn = new TextView(this);
        tvConn.setText("正在搜索电脑…");
        tvConn.setTextColor(cDim);
        tvConn.setTextSize(14);
        conn.addView(tvConn);

        LinearLayout connRow = new LinearLayout(this);
        connRow.setOrientation(LinearLayout.HORIZONTAL);
        connRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams crp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        crp.topMargin = dp(10);
        conn.addView(connRow, crp);

        TextView connHint = new TextView(this);
        connHint.setText("自动发现，无需填写 IP");
        connHint.setTextColor(cDim);
        connHint.setTextSize(12);
        connRow.addView(connHint, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button research = small("重新搜索");
        research.setOnClickListener(v -> autoConnect());
        connRow.addView(research);

        // -- 音频卡片 -------------------------------------------------------
        LinearLayout audio = card(root);
        audio.addView(label("电脑声音 → 这副耳机"));

        btnAudio = new Button(this);
        btnAudio.setText("开始收听");
        btnAudio.setTextSize(16);
        btnAudio.setTextColor(Color.WHITE);
        btnAudio.setTypeface(Typeface.DEFAULT_BOLD);
        btnAudio.setBackground(round(cAccent, 12));
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(50));
        alp.topMargin = dp(10);
        audio.addView(btnAudio, alp);
        btnAudio.setOnClickListener(v -> toggleAudio());

        tvAudio = new TextView(this);
        tvAudio.setText("未开始");
        tvAudio.setTextColor(cDim);
        tvAudio.setTextSize(12);
        tvAudio.setPadding(0, dp(8), 0, 0);
        audio.addView(tvAudio);

        // -- 发文本卡片 -----------------------------------------------------
        LinearLayout text = card(root);
        text.addView(label("发文字到电脑"));

        etText = new EditText(this);
        etText.setHint("输入或粘贴文本，点发送后存成 .txt 落到电脑「手机上传」");
        etText.setHintTextColor(cDim);
        etText.setTextColor(cText);
        etText.setTextSize(15);
        etText.setGravity(Gravity.TOP | Gravity.START);
        etText.setMinLines(3);
        etText.setMaxLines(8);
        etText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etText.setBackground(roundStroke(cBg, cLine, 10));
        etText.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams etp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        etp.topMargin = dp(10);
        text.addView(etText, etp);

        btnSend = new Button(this);
        btnSend.setText("发送文本");
        btnSend.setTextSize(15);
        btnSend.setTextColor(Color.WHITE);
        btnSend.setBackground(round(cAccent, 12));
        LinearLayout.LayoutParams bsp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        bsp.topMargin = dp(10);
        text.addView(btnSend, bsp);
        btnSend.setOnClickListener(v -> sendText());

        tvText = new TextView(this);
        tvText.setTextColor(cDim);
        tvText.setTextSize(12);
        tvText.setPadding(0, dp(8), 0, 0);
        text.addView(tvText);

        // -- 发文件卡片 -----------------------------------------------------
        LinearLayout files = card(root);
        files.addView(label("发文件到电脑"));

        Button pick = new Button(this);
        pick.setText("选择文件上传");
        pick.setTextSize(15);
        pick.setTextColor(cText);
        pick.setBackground(round(cSoft, 12));
        LinearLayout.LayoutParams pkp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        pkp.topMargin = dp(10);
        files.addView(pick, pkp);
        pick.setOnClickListener(v -> pickFile());

        tvUpload = new TextView(this);
        tvUpload.setTextColor(cDim);
        tvUpload.setTextSize(12);
        tvUpload.setPadding(0, dp(8), 0, 0);
        files.addView(tvUpload);

        // -- 电脑文件卡片 ---------------------------------------------------
        LinearLayout list = card(root);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        list.addView(head);

        head.addView(label("电脑里的文件"), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button refresh = small("刷新");
        refresh.setOnClickListener(v -> refreshFiles());
        head.addView(refresh);

        tvFiles = new TextView(this);
        tvFiles.setTextColor(cDim);
        tvFiles.setTextSize(12);
        tvFiles.setPadding(0, dp(9), 0, 0);
        tvFiles.setText("等待连接…");
        list.addView(tvFiles);

        llFiles = new LinearLayout(this);
        llFiles.setOrientation(LinearLayout.VERTICAL);
        list.addView(llFiles);

        TextView tip = new TextView(this);
        tip.setText("提示：开始收听后可锁屏，前台服务会保持连接（系统设置里允许自启动 / 无限制后台更稳）。");
        tip.setTextColor(cDim);
        tip.setTextSize(12);
        tip.setPadding(dp(4), dp(6), dp(4), 0);
        root.addView(tip);

        return scroll;
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(roundStroke(cCard, cLine, 16));
        c.setPadding(dp(15), dp(15), dp(15), dp(15));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        parent.addView(c, lp);
        return c;
    }

    private TextView label(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(cDim);
        tv.setTextSize(12);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private Button small(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setTextColor(cText);
        b.setBackground(round(cSoft, 10));
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        return b;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    // ------------------------------------------------------------------ 自动连接
    private void autoConnect() {
        if (connecting) {
            return;
        }
        connecting = true;
        setConn(host == null ? "正在搜索电脑…" : "正在重新连接…", cDim);
        new Thread(() -> {
            String found = null;
            String kind = "";
            int foundPort = DEFAULT_PORT;

            // 1) USB：adb reverse 把电脑端口映射到手机本地 127.0.0.1
            if (Net.ping("127.0.0.1", DEFAULT_PORT, 700)) {
                found = "127.0.0.1";
                kind = "USB";
            }
            // 2) UDP 广播自动发现（局域网 / 蓝牙网络共享 / USB 网络共享都能被扫到）
            if (found == null) {
                String[] d = Net.discover(1600);
                if (d != null) {
                    int p = DEFAULT_PORT;
                    try {
                        p = Integer.parseInt(d[1]);
                    } catch (NumberFormatException ignored) {
                    }
                    if (Net.ping(d[0], p, 900)) {
                        found = d[0];
                        foundPort = p;
                        kind = d[0].startsWith("192.168.42.") ? "USB 共享" : "局域网";
                    }
                }
            }
            // 3) 上次成功过的地址（换了网段也能兜底）
            if (found == null) {
                String[] last = loadAddr();
                if (last != null) {
                    int p;
                    try {
                        p = Integer.parseInt(last[1]);
                    } catch (NumberFormatException e) {
                        p = DEFAULT_PORT;
                    }
                    if (Net.ping(last[0], p, 900)) {
                        found = last[0];
                        foundPort = p;
                        kind = "上次地址";
                    }
                }
            }

            final String fHost = found;
            final String fKind = kind;
            final int fPort = foundPort;
            ui.post(() -> {
                connecting = false;
                if (fHost == null) {
                    setConn("没找到电脑，正在自动重试…（确认电脑端已启动）", cWarn);
                    ui.postDelayed(this::autoConnect, 3000);
                    return;
                }
                boolean changed = host == null || !fHost.equals(host) || fPort != port;
                host = fHost;
                port = fPort;
                route = fKind;
                if (!"127.0.0.1".equals(fHost)) {
                    saveAddr(fHost + ":" + fPort);
                }
                setConn("已连接 " + fHost + ":" + fPort + " · " + fKind, cOk);
                if (changed) {
                    if (AudioLinkService.active) {
                        startAudio();   // 换了地址，用新地址重连音频
                    }
                    refreshFiles();
                }
            });
        }).start();
    }

    private void setConn(String text, int color) {
        if (tvConn != null) {
            tvConn.setText(text);
            tvConn.setTextColor(color);
        }
    }

    private void checkAlive() {
        final String h = host;
        if (h == null) {
            autoConnect();
            return;
        }
        final int p = port;
        new Thread(() -> {
            if (!Net.ping(h, p, 1500)) {
                ui.post(() -> {
                    if (h.equals(host)) {
                        setConn("连接断开，正在自动重连…", cWarn);
                        autoConnect();
                    }
                });
            }
        }).start();
    }

    // ------------------------------------------------------------------ 音频
    private void toggleAudio() {
        if (AudioLinkService.active) {
            Intent it = new Intent(this, AudioLinkService.class);
            it.setAction(AudioLinkService.ACTION_STOP);
            startService(it);
        } else {
            startAudio();
        }
    }

    private void startAudio() {
        if (host == null) {
            toast("还没连上电脑");
            autoConnect();
            return;
        }
        Intent it = new Intent(this, AudioLinkService.class);
        it.setAction(AudioLinkService.ACTION_START);
        it.putExtra(AudioLinkService.EXTRA_HOST, host);
        it.putExtra(AudioLinkService.EXTRA_PORT, port);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(it);
        } else {
            startService(it);
        }
    }

    private void refreshStatus() {
        boolean active = AudioLinkService.active;
        btnAudio.setText(active ? "停止收听" : "开始收听");
        btnAudio.setBackground(round(active ? cDanger : cAccent, 12));
        String s = AudioLinkService.status;
        if (active) {
            s += "\n帧数 " + AudioLinkService.frames
                    + "　数据 " + (AudioLinkService.bytes / 1024) + " KB"
                    + "　电平 " + AudioLinkService.level + "%";
        }
        tvAudio.setText(s);
    }

    // ------------------------------------------------------------------ 文本
    private void sendText() {
        final String body = etText.getText().toString();
        if (body.trim().isEmpty()) {
            toast("先输入或粘贴内容");
            return;
        }
        if (host == null) {
            toast("还没连上电脑");
            autoConnect();
            return;
        }
        final String h = host;
        final int p = port;
        btnSend.setEnabled(false);
        tvText.setText("发送中…");
        new Thread(() -> {
            try {
                final String name = Net.sendText(h, p, body, "inbox");
                ui.post(() -> {
                    btnSend.setEnabled(true);
                    tvText.setText("已发送，电脑端「手机上传/" + name + "」");
                    etText.setText("");
                });
            } catch (Exception e) {
                ui.post(() -> {
                    btnSend.setEnabled(true);
                    tvText.setText("发送失败: " + e.getMessage());
                });
            }
        }).start();
    }

    // ------------------------------------------------------------------ 文件
    private void pickFile() {
        Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        it.addCategory(Intent.CATEGORY_OPENABLE);
        it.setType("*/*");
        startActivityForResult(it, REQ_PICK);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        String name = queryName(uri);
        long size = querySize(uri);
        if (host == null) {
            tvUpload.setText("还没连上电脑");
            autoConnect();
            return;
        }
        final String h = host;
        final int p = port;
        tvUpload.setText("上传中 " + name + " …");
        new Thread(() -> {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                Net.upload(h, p, name, in, size);
                ui.post(() -> {
                    tvUpload.setText("已上传 " + name + " 到电脑「手机上传」目录");
                    toast("上传成功");
                });
            } catch (Exception e) {
                ui.post(() -> tvUpload.setText("上传失败: " + e.getMessage()));
            }
        }).start();
    }

    private String queryName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) {
                    return c.getString(i);
                }
            }
        } catch (Exception ignored) {
        }
        String p = uri.getLastPathSegment();
        return p == null ? "upload.bin" : p;
    }

    private long querySize(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.SIZE);
                if (i >= 0 && !c.isNull(i)) {
                    return c.getLong(i);
                }
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    private void refreshFiles() {
        if (llFiles == null) {
            return;
        }
        llFiles.removeAllViews();
        if (host == null) {
            tvFiles.setText("等待连接…");
            return;
        }
        tvFiles.setText("加载中…");
        final String h = host;
        final int p = port;
        new Thread(() -> {
            try {
                final List<Net.FileItem> list = Net.listFiles(h, p);
                ui.post(() -> {
                    llFiles.removeAllViews();
                    tvFiles.setText(list.isEmpty() ? "电脑「发给手机」目录为空" : list.size() + " 个文件");
                    for (Net.FileItem f : list) {
                        llFiles.addView(fileRow(f));
                    }
                });
            } catch (Exception e) {
                ui.post(() -> tvFiles.setText("读取失败: " + e.getMessage()));
            }
        }).start();
    }

    private View fileRow(final Net.FileItem f) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(7), 0, dp(7));

        TextView name = new TextView(this);
        name.setText(f.name);
        name.setTextColor(cText);
        name.setTextSize(14);
        name.setSingleLine(true);
        row.addView(name, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView size = new TextView(this);
        size.setText(sizeText(f.size) + "  ");
        size.setTextColor(cDim);
        size.setTextSize(12);
        row.addView(size);

        if (isText(f.name) && f.size <= 256 * 1024) {
            Button view = small("查看");
            view.setOnClickListener(v -> viewText(f.name));
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
            vlp.leftMargin = dp(4);
            row.addView(view, vlp);
        }

        Button dl = small("下载");
        dl.setTextColor(cAccent);
        dl.setOnClickListener(v -> download(f.name));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        dlp.leftMargin = dp(4);
        row.addView(dl, dlp);
        return row;
    }

    private void viewText(String fileName) {
        if (host == null) {
            toast("还没连上电脑");
            return;
        }
        final String h = host;
        final int p = port;
        new Thread(() -> {
            try {
                final String body = Net.fetchText(h, p, fileName, 256 * 1024);
                ui.post(() -> new AlertDialog.Builder(this)
                        .setTitle(fileName)
                        .setMessage(body)
                        .setPositiveButton("关闭", null)
                        .show());
            } catch (Exception e) {
                ui.post(() -> toast("读取失败: " + e.getMessage()));
            }
        }).start();
    }

    private void download(String name) {
        if (host == null) {
            toast("还没连上电脑");
            return;
        }
        final String h = host;
        final int p = port;
        toast("开始下载 " + name);
        new Thread(() -> {
            try {
                final String saved = Net.download(this, h, p, name);
                ui.post(() -> toast("已保存到 " + saved));
            } catch (Exception e) {
                ui.post(() -> toast("下载失败: " + e.getMessage()));
            }
        }).start();
    }

    private boolean isText(String name) {
        String n = name.toLowerCase();
        return n.endsWith(".txt") || n.endsWith(".md") || n.endsWith(".log")
                || n.endsWith(".json") || n.endsWith(".csv");
    }

    private String sizeText(long n) {
        if (n < 1024) {
            return n + "B";
        }
        if (n < 1048576) {
            return String.format("%.1fKB", n / 1024.0);
        }
        return String.format("%.1fMB", n / 1048576.0);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------ 配置
    /** 只用来兜底记住上一次成功的地址，界面上不再暴露输入框。 */
    private String[] loadAddr() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        String s = sp.getString("addr", "");
        if (s.isEmpty()) {
            return null;
        }
        int idx = s.lastIndexOf(':');
        if (idx <= 0) {
            return new String[]{s, String.valueOf(DEFAULT_PORT)};
        }
        return new String[]{s.substring(0, idx), s.substring(idx + 1)};
    }

    private void saveAddr(String addr) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("addr", addr).apply();
    }
}
