package com.audiolink.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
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

/** 单页界面：连接音频、上传文件、下载文件。 */
public class MainActivity extends Activity {

    private static final int REQ_PICK = 1001;
    private static final int REQ_NOTIFY = 1002;
    private static final String PREFS = "audiolink";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private EditText etHost;
    private TextView tvStatus;
    private TextView tvUpload;
    private TextView tvEmpty;
    private LinearLayout llFiles;
    private Button btnToggle;
    private Button btnDiscover;
    private boolean polling = false;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            if (polling) {
                ui.postDelayed(this, 500);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
        askNotificationPermission();
        refreshFiles();
    }

    @Override
    protected void onResume() {
        super.onResume();
        polling = true;
        ui.post(pollTask);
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

    // ------------------------------------------------------------------ UI 构建
    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0F1115"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(24), dp(20), dp(32));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("AudioLink");
        title.setTextColor(Color.parseColor("#E8ECF3"));
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("电脑音频实时转发 · 双向文件互传");
        sub.setTextColor(Color.parseColor("#8C97A8"));
        sub.setTextSize(13);
        sub.setPadding(0, dp(4), 0, dp(20));
        root.addView(sub);

        root.addView(label("电脑地址"));

        LinearLayout addrRow = new LinearLayout(this);
        addrRow.setOrientation(LinearLayout.HORIZONTAL);
        addrRow.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(addrRow);

        etHost = new EditText(this);
        etHost.setText(loadAddr());
        etHost.setSingleLine(true);
        etHost.setTextSize(15);
        etHost.setTextColor(Color.parseColor("#E8ECF3"));
        etHost.setHint("192.168.1.10:8765");
        etHost.setHintTextColor(Color.parseColor("#5A6474"));
        etHost.setInputType(InputType.TYPE_CLASS_TEXT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        addrRow.addView(etHost, lp);

        btnDiscover = new Button(this);
        btnDiscover.setText("自动发现");
        btnDiscover.setOnClickListener(v -> doDiscover());
        addrRow.addView(btnDiscover);

        btnToggle = new Button(this);
        btnToggle.setText("开始收听");
        btnToggle.setTextSize(16);
        btnToggle.setTextColor(Color.WHITE);
        btnToggle.setBackgroundColor(Color.parseColor("#4F8CFF"));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        tlp.topMargin = dp(14);
        root.addView(btnToggle, tlp);
        btnToggle.setOnClickListener(v -> toggleAudio());

        tvStatus = new TextView(this);
        tvStatus.setText("未连接");
        tvStatus.setTextColor(Color.parseColor("#8C97A8"));
        tvStatus.setTextSize(13);
        tvStatus.setPadding(0, dp(10), 0, dp(18));
        root.addView(tvStatus);

        root.addView(divider());
        root.addView(label("把文件传到电脑"));

        Button pick = new Button(this);
        pick.setText("选择文件上传");
        pick.setOnClickListener(v -> pickFile());
        root.addView(pick);

        tvUpload = new TextView(this);
        tvUpload.setTextColor(Color.parseColor("#8C97A8"));
        tvUpload.setTextSize(13);
        tvUpload.setPadding(0, dp(8), 0, dp(18));
        root.addView(tvUpload);

        root.addView(divider());

        LinearLayout fileHead = new LinearLayout(this);
        fileHead.setOrientation(LinearLayout.HORIZONTAL);
        fileHead.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(fileHead);

        TextView fileTitle = label("电脑里的文件");
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        fileHead.addView(fileTitle, flp);

        Button refresh = new Button(this);
        refresh.setText("刷新");
        refresh.setOnClickListener(v -> refreshFiles());
        fileHead.addView(refresh);

        tvEmpty = new TextView(this);
        tvEmpty.setTextColor(Color.parseColor("#6F7A8B"));
        tvEmpty.setTextSize(13);
        tvEmpty.setPadding(0, dp(10), 0, 0);
        tvEmpty.setText("把文件放到电脑的「发给手机」目录后点刷新");
        root.addView(tvEmpty);

        llFiles = new LinearLayout(this);
        llFiles.setOrientation(LinearLayout.VERTICAL);
        root.addView(llFiles);

        TextView tip = new TextView(this);
        tip.setText("提示：息屏后仍会继续播放（前台服务 + 唤醒锁）。");
        tip.setTextColor(Color.parseColor("#5A6474"));
        tip.setTextSize(12);
        tip.setPadding(0, dp(24), 0, 0);
        root.addView(tip);

        return scroll;
    }

    private TextView label(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#8C97A8"));
        tv.setTextSize(13);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(Color.parseColor("#242A35"));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(6);
        lp.bottomMargin = dp(16);
        v.setLayoutParams(lp);
        return v;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    // ------------------------------------------------------------------ 音频
    private void toggleAudio() {
        if (AudioLinkService.active) {
            Intent it = new Intent(this, AudioLinkService.class);
            it.setAction(AudioLinkService.ACTION_STOP);
            startService(it);
        } else {
            String[] a = parseAddr();
            saveAddr(a[0] + ":" + a[1]);
            Intent it = new Intent(this, AudioLinkService.class);
            it.setAction(AudioLinkService.ACTION_START);
            it.putExtra(AudioLinkService.EXTRA_HOST, a[0]);
            it.putExtra(AudioLinkService.EXTRA_PORT, Integer.parseInt(a[1]));
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(it);
            } else {
                startService(it);
            }
        }
    }

    private void refreshStatus() {
        boolean active = AudioLinkService.active;
        btnToggle.setText(active ? "停止收听" : "开始收听");
        btnToggle.setBackgroundColor(Color.parseColor(active ? "#B34747" : "#4F8CFF"));
        String s = AudioLinkService.status;
        if (active) {
            s += "\n帧数 " + AudioLinkService.frames
                    + "　数据 " + (AudioLinkService.bytes / 1024) + " KB"
                    + "　电平 " + AudioLinkService.level + "%";
        }
        tvStatus.setText(s);
    }

    private void doDiscover() {
        btnDiscover.setEnabled(false);
        tvStatus.setText("正在搜索电脑…");
        new Thread(() -> {
            String[] r = Net.discover(1800);
            ui.post(() -> {
                btnDiscover.setEnabled(true);
                if (r != null) {
                    etHost.setText(r[0] + ":" + r[1]);
                    saveAddr(r[0] + ":" + r[1]);
                    tvStatus.setText("已发现电脑 " + r[0] + ":" + r[1]);
                } else {
                    tvStatus.setText("未发现电脑：确认在同一 Wi-Fi 或蓝牙网络共享下，或手动输入 IP");
                }
            });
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
        tvUpload.setText("上传中 " + name + " …");
        String[] a = parseAddr();
        new Thread(() -> {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                Net.upload(a[0], Integer.parseInt(a[1]), name, in, size);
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
        llFiles.removeAllViews();
        tvEmpty.setVisibility(View.VISIBLE);
        tvEmpty.setText("加载中…");
        String[] a = parseAddr();
        new Thread(() -> {
            try {
                List<Net.FileItem> list = Net.listFiles(a[0], Integer.parseInt(a[1]));
                ui.post(() -> {
                    llFiles.removeAllViews();
                    tvEmpty.setVisibility(list.isEmpty() ? View.VISIBLE : View.GONE);
                    tvEmpty.setText("电脑「发给手机」目录为空");
                    for (Net.FileItem f : list) {
                        llFiles.addView(fileRow(f));
                    }
                });
            } catch (Exception e) {
                ui.post(() -> tvEmpty.setText("读取失败: " + e.getMessage()));
            }
        }).start();
    }

    private View fileRow(Net.FileItem f) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));

        TextView name = new TextView(this);
        name.setText(f.name);
        name.setTextColor(Color.parseColor("#E8ECF3"));
        name.setTextSize(14);
        name.setSingleLine(true);
        row.addView(name, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView size = new TextView(this);
        size.setText(sizeText(f.size) + "  ");
        size.setTextColor(Color.parseColor("#8C97A8"));
        size.setTextSize(12);
        row.addView(size);

        Button dl = new Button(this);
        dl.setText("下载");
        dl.setOnClickListener(v -> download(f.name));
        row.addView(dl);
        return row;
    }

    private void download(String name) {
        String[] a = parseAddr();
        toast("开始下载 " + name);
        new Thread(() -> {
            try {
                String saved = Net.download(this, a[0], Integer.parseInt(a[1]), name);
                ui.post(() -> toast("已保存到 " + saved));
            } catch (Exception e) {
                ui.post(() -> toast("下载失败: " + e.getMessage()));
            }
        }).start();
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
    private String[] parseAddr() {
        String s = etHost.getText().toString().trim();
        if (s.isEmpty()) {
            s = "127.0.0.1:8765";
        }
        String host = s;
        int port = 8765;
        int idx = s.lastIndexOf(':');
        if (idx > 0) {
            host = s.substring(0, idx);
            try {
                port = Integer.parseInt(s.substring(idx + 1));
            } catch (NumberFormatException ignored) {
            }
        }
        return new String[]{host, String.valueOf(port)};
    }

    private String loadAddr() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        return sp.getString("addr", "127.0.0.1:8765");
    }

    private void saveAddr(String addr) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("addr", addr).apply();
    }
}
