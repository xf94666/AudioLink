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
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.util.List;

/**
 * 单页界面：选一种连接方式（自动 / USB / WiFi / 蓝牙）即可用。
 * 中间只放最关键的连接与播放状态，其余功能收在下方，弱化处理。
 */
public class MainActivity extends Activity {

    private static final int REQ_PICK = 1001;
    private static final int REQ_NOTIFY = 1002;
    private static final String PREFS = "audiolink";
    private static final int DEFAULT_PORT = 8765;

    private static final int MODE_AUTO = 0;
    private static final int MODE_USB = 1;
    private static final int MODE_WIFI = 2;
    private static final int MODE_BT = 3;
    private static final String[] MODE_NAMES = {"自动", "USB", "WiFi", "蓝牙"};

    private final Handler ui = new Handler(Looper.getMainLooper());

    private volatile String host = null;
    private volatile int port = DEFAULT_PORT;
    private volatile String routeLabel = "";
    private volatile boolean connecting = false;
    private String deviceName = "";
    private String pcName = "";
    private int mode = MODE_AUTO;

    private boolean night;
    private int cBg, cCard, cText, cDim, cAccent, cLine, cSoft, cOk, cWarn, cDanger, cOnAccent;

    private TextView tvChip, tvHero, tvSub, tvStats, tvHint, tvSendStat, tvUpload, tvFiles, tvDev;
    private Button btnMain, btnFix, btnSend;
    private ProgressBar levelBar;
    private EditText etText;
    private LinearLayout chipRow, llFiles;
    private TextView[] chips = new TextView[4];

    private boolean polling = false;
    private int tick = 0;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            if (++tick % 20 == 0) {
                checkAlive();
                if (host != null) {
                    sendHello();
                }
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
        if (getActionBar() != null) {
            getActionBar().hide();   // 用自绘标题，去掉系统标题栏
        }
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(cBg));
        getWindow().setStatusBarColor(cBg);
        getWindow().setNavigationBarColor(cBg);
        int uiFlags = getWindow().getDecorView().getSystemUiVisibility();
        if (night) {
            uiFlags &= ~(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        } else {
            uiFlags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        getWindow().getDecorView().setSystemUiVisibility(uiFlags);
        mode = getSharedPreferences(PREFS, MODE_PRIVATE).getInt("mode", MODE_AUTO);
        deviceName = getSharedPreferences(PREFS, MODE_PRIVATE).getString("devname", Build.MODEL);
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
            cBg = Color.parseColor("#0E1014");
            cCard = Color.parseColor("#171A20");
            cText = Color.parseColor("#EDF1F7");
            cDim = Color.parseColor("#808B9B");
            cAccent = Color.parseColor("#5B93FF");
            cLine = Color.parseColor("#232833");
            cSoft = Color.parseColor("#222833");
            cOk = Color.parseColor("#37D399");
            cWarn = Color.parseColor("#F5B54A");
            cDanger = Color.parseColor("#E15B54");
            cOnAccent = Color.WHITE;
        } else {
            cBg = Color.parseColor("#F2F4F8");
            cCard = Color.parseColor("#FFFFFF");
            cText = Color.parseColor("#12161D");
            cDim = Color.parseColor("#6B7686");
            cAccent = Color.parseColor("#2C66E0");
            cLine = Color.parseColor("#E4E9F1");
            cSoft = Color.parseColor("#EDF1F7");
            cOk = Color.parseColor("#0E9E68");
            cWarn = Color.parseColor("#B87908");
            cDanger = Color.parseColor("#C6413A");
            cOnAccent = Color.WHITE;
        }
    }

    private GradientDrawable shape(int fill, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private GradientDrawable shapeStroke(int fill, int stroke, int radiusDp) {
        GradientDrawable g = shape(fill, radiusDp);
        g.setStroke(dp(1), stroke);
        return g;
    }

    private Typeface medium() {
        return Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    // ------------------------------------------------------------------ UI
    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(cBg);
        scroll.setFillViewport(true);

        FrameLayout frame = new FrameLayout(this);
        scroll.addView(frame, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        int screenDp = getResources().getConfiguration().screenWidthDp;
        int contentDp = Math.min(560, Math.max(280, screenDp - 32));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(0, dp(26), 0, dp(28));
        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(dp(contentDp),
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL);
        frame.addView(root, flp);

        // 标题
        TextView title = new TextView(this);
        title.setText("AudioLink");
        title.setTextColor(cText);
        title.setTextSize(24);
        title.setTypeface(medium());
        title.setLetterSpacing(0.02f);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("电脑的声音，进这副耳机");
        sub.setTextColor(cDim);
        sub.setTextSize(12);
        sub.setPadding(0, dp(3), 0, dp(16));
        root.addView(sub);

        // 主卡片：连接 + 播放
        LinearLayout hero = card(root, 20);
        hero.setPadding(dp(18), dp(18), dp(18), dp(18));

        LinearLayout chipLine = new LinearLayout(this);
        chipLine.setOrientation(LinearLayout.HORIZONTAL);
        chipLine.setGravity(Gravity.CENTER_VERTICAL);
        hero.addView(chipLine);
        chipLine.addView(label("连接状态"), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tvChip = new TextView(this);
        tvChip.setText("搜索中");
        tvChip.setTextSize(11);
        tvChip.setTextColor(cDim);
        tvChip.setPadding(dp(10), dp(4), dp(10), dp(4));
        tvChip.setBackground(shape(cSoft, 20));
        chipLine.addView(tvChip);

        tvHero = new TextView(this);
        tvHero.setText("正在搜索电脑…");
        tvHero.setTextColor(cText);
        tvHero.setTextSize(23);
        tvHero.setTypeface(medium());
        tvHero.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hp.topMargin = dp(18);
        hero.addView(tvHero, hp);

        tvSub = new TextView(this);
        tvSub.setText("自动发现，不用填地址");
        tvSub.setTextColor(cDim);
        tvSub.setTextSize(12);
        tvSub.setGravity(Gravity.CENTER_HORIZONTAL);
        tvSub.setPadding(0, dp(5), 0, 0);
        hero.addView(tvSub);

        btnMain = new Button(this);
        btnMain.setText("开始收听");
        btnMain.setTextSize(17);
        btnMain.setTextColor(cOnAccent);
        btnMain.setTypeface(medium());
        btnMain.setLetterSpacing(0.03f);
        btnMain.setBackground(shape(cAccent, 16));
        btnMain.setStateListAnimator(null);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        bp.topMargin = dp(20);
        hero.addView(btnMain, bp);
        btnMain.setOnClickListener(v -> toggleAudio());

        levelBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        levelBar.setMax(100);
        levelBar.setProgress(0);
        levelBar.setProgressTintList(android.content.res.ColorStateList.valueOf(cAccent));
        levelBar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(cSoft));
        LinearLayout.LayoutParams lbp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
        lbp.topMargin = dp(16);
        hero.addView(levelBar, lbp);

        tvStats = new TextView(this);
        tvStats.setText("48 kHz · 立体声");
        tvStats.setTextColor(cDim);
        tvStats.setTextSize(12);
        tvStats.setGravity(Gravity.CENTER_HORIZONTAL);
        tvStats.setPadding(0, dp(8), 0, 0);
        hero.addView(tvStats);

        // 连接方式选择
        chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams crp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        crp.topMargin = dp(14);
        root.addView(chipRow, crp);
        for (int i = 0; i < MODE_NAMES.length; i++) {
            final int m = i;
            TextView chip = new TextView(this);
            chip.setText(MODE_NAMES[i]);
            chip.setTextSize(13);
            chip.setTypeface(medium());
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(0, dp(9), 0, dp(9));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) {
                lp.leftMargin = dp(8);
            }
            chipRow.addView(chip, lp);
            chip.setOnClickListener(v -> pickMode(m));
            chips[i] = chip;
        }
        paintChips();

        // 设备名（电脑端就靠这个名字认出本机，不用再盯着 IP）
        LinearLayout devRow = new LinearLayout(this);
        devRow.setOrientation(LinearLayout.HORIZONTAL);
        devRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams drp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        drp.topMargin = dp(10);
        root.addView(devRow, drp);

        tvDev = new TextView(this);
        tvDev.setText("设备名：" + deviceName);
        tvDev.setTextColor(cDim);
        tvDev.setTextSize(11);
        devRow.addView(tvDev, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button rename = pill("改名", cSoft);
        rename.setTextColor(cText);
        rename.setOnClickListener(v -> renameDevice());
        devRow.addView(rename);

        // 提示 + 一键处理
        LinearLayout hintRow = new LinearLayout(this);
        hintRow.setOrientation(LinearLayout.HORIZONTAL);
        hintRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hrp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hrp.topMargin = dp(10);
        root.addView(hintRow, hrp);

        tvHint = new TextView(this);
        tvHint.setText("");
        tvHint.setTextColor(cDim);
        tvHint.setTextSize(11);
        hintRow.addView(tvHint, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        btnFix = pill("去开启", cAccent);
        btnFix.setVisibility(View.GONE);
        btnFix.setOnClickListener(v -> openTetherSettings());
        hintRow.addView(btnFix);

        // 发送卡片
        LinearLayout send = card(root, 18);
        send.addView(label("发文字到电脑"));

        etText = new EditText(this);
        etText.setHint("输入或粘贴文本…");
        etText.setHintTextColor(cDim);
        etText.setTextColor(cText);
        etText.setTextSize(14);
        etText.setGravity(Gravity.TOP | Gravity.START);
        etText.setMinLines(2);
        etText.setMaxLines(6);
        etText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etText.setBackground(shapeStroke(cBg, cLine, 12));
        etText.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams etp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        etp.topMargin = dp(10);
        send.addView(etText, etp);

        LinearLayout sendRow = new LinearLayout(this);
        sendRow.setOrientation(LinearLayout.HORIZONTAL);
        sendRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams srp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srp.topMargin = dp(10);
        send.addView(sendRow, srp);

        tvSendStat = new TextView(this);
        tvSendStat.setTextColor(cDim);
        tvSendStat.setTextSize(11);
        sendRow.addView(tvSendStat, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        btnSend = pill("发送", cAccent);
        btnSend.setOnClickListener(v -> sendText());
        sendRow.addView(btnSend);

        View div = new View(this);
        div.setBackgroundColor(cLine);
        LinearLayout.LayoutParams dp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        dp2.topMargin = dp(14);
        dp2.bottomMargin = dp(12);
        send.addView(div, dp2);

        LinearLayout fileRow = new LinearLayout(this);
        fileRow.setOrientation(LinearLayout.HORIZONTAL);
        fileRow.setGravity(Gravity.CENTER_VERTICAL);
        send.addView(fileRow);

        tvUpload = new TextView(this);
        tvUpload.setText("发文件");
        tvUpload.setTextColor(cDim);
        tvUpload.setTextSize(12);
        fileRow.addView(tvUpload, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button pick = pill("选择文件", cSoft);
        pick.setTextColor(cText);
        pick.setOnClickListener(v -> pickFile());
        fileRow.addView(pick);

        // 电脑文件
        LinearLayout listCard = card(root, 18);
        LinearLayout listHead = new LinearLayout(this);
        listHead.setOrientation(LinearLayout.HORIZONTAL);
        listHead.setGravity(Gravity.CENTER_VERTICAL);
        listCard.addView(listHead);
        listHead.addView(label("电脑里的文件"), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button refresh = pill("刷新", cSoft);
        refresh.setTextColor(cText);
        refresh.setOnClickListener(v -> refreshFiles());
        listHead.addView(refresh);

        tvFiles = new TextView(this);
        tvFiles.setTextColor(cDim);
        tvFiles.setTextSize(11);
        tvFiles.setPadding(0, dp(10), 0, 0);
        tvFiles.setText("等待连接…");
        listCard.addView(tvFiles);

        llFiles = new LinearLayout(this);
        llFiles.setOrientation(LinearLayout.VERTICAL);
        listCard.addView(llFiles);

        TextView tip = new TextView(this);
        tip.setText("开始收听后可锁屏，前台服务会保持连接。");
        tip.setTextColor(cDim);
        tip.setTextSize(11);
        tip.setGravity(Gravity.CENTER_HORIZONTAL);
        tip.setPadding(0, dp(12), 0, 0);
        root.addView(tip);

        return scroll;
    }

    private LinearLayout card(LinearLayout parent, int radiusDp) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(shapeStroke(cCard, cLine, radiusDp));
        c.setPadding(dp(16), dp(16), dp(16), dp(16));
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
        tv.setTextSize(11);
        tv.setTypeface(medium());
        tv.setLetterSpacing(0.08f);
        return tv;
    }

    private Button pill(String text, int bg) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setTypeface(medium());
        b.setTextColor(cOnAccent);
        b.setBackground(shape(bg, 20));
        b.setPadding(dp(16), 0, dp(16), 0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        b.setLayoutParams(lp);
        return b;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    // ------------------------------------------------------------------ 连接方式
    private void pickMode(int m) {
        mode = m;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt("mode", m).apply();
        paintChips();
        if (AudioLinkService.active) {
            // 换连接方式就停掉当前播放，避免"界面说没连上、耳机还在响"
            Intent it = new Intent(this, AudioLinkService.class);
            it.setAction(AudioLinkService.ACTION_STOP);
            startService(it);
        }
        host = null;
        routeLabel = "";
        setConn("搜索中", cDim);
        tvHero.setText("正在搜索电脑…");
        tvSub.setText("自动发现，不用填地址");
        autoConnect();
    }

    private void paintChips() {
        for (int i = 0; i < chips.length; i++) {
            if (chips[i] == null) {
                continue;
            }
            boolean on = i == mode;
            chips[i].setBackground(shape(on ? cAccent : cSoft, 20));
            chips[i].setTextColor(on ? cOnAccent : cText);
        }
    }

    /** 上报设备名，让电脑端能看到「谁连上来了」，并读回电脑名与选中状态。 */
    private void sendHello() {
        final String h = host;
        if (h == null) {
            return;
        }
        final int p = port;
        new Thread(() -> {
            try {
                org.json.JSONObject r = Net.hello(h, p, deviceName, linkLabel());
                final String pc = r.optString("pc", "");
                final boolean sel = r.optBoolean("selected", true);
                final String target = r.optString("target", "");
                ui.post(() -> {
                    pcName = pc;
                    if (host != null) {
                        tvSub.setText((pc.isEmpty() ? "" : pc + " · ") + host + ":" + port);
                    }
                    if (!sel && !target.isEmpty()) {
                        tvHint.setText("电脑端现在选中的是「" + target + "」");
                    }
                });
            } catch (Exception ignored) {
                // 心跳失败不用打扰用户，下一轮自动重试
            }
        }).start();
    }

    private String linkLabel() {
        String r = routeLabel;
        return (r == null || r.isEmpty()) ? "网络" : r;
    }

    private void renameDevice() {
        final EditText et = new EditText(this);
        et.setText(deviceName);
        et.setSelection(et.getText().length());
        et.setTextColor(cText);
        et.setHintTextColor(cDim);
        et.setSingleLine(true);
        et.setBackground(shapeStroke(cBg, cLine, 10));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));

        LinearLayout wrap = new LinearLayout(this);
        wrap.setPadding(dp(20), dp(10), dp(20), 0);
        wrap.addView(et, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        AlertDialog dlg = new AlertDialog.Builder(this, dialogTheme())
                .setTitle("设备名（电脑端会显示这个名字）")
                .setView(wrap)
                .setPositiveButton("保存", (d, w) -> {
                    String v = et.getText().toString().trim();
                    if (v.isEmpty()) {
                        return;
                    }
                    deviceName = v;
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("devname", v).apply();
                    if (tvDev != null) {
                        tvDev.setText("设备名：" + v);
                    }
                    sendHello();
                })
                .setNegativeButton("取消", null)
                .create();
        dlg.getWindow().setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dlg.show();
        et.requestFocus();
    }

    /** 跟随深浅色的系统对话框主题，避免浅色页面弹出纯黑对话框。 */
    private int dialogTheme() {
        return night ? android.R.style.Theme_DeviceDefault_Dialog_Alert
                : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
    }

    private void openTetherSettings() {
        try {
            startActivity(new Intent("android.settings.TETHER_SETTINGS"));
        } catch (Exception e) {
            toast("没能打开共享设置，手动去：设置 → 热点与网络共享");
        }
    }

    private void autoConnect() {
        if (connecting) {
            return;
        }
        connecting = true;
        final int m = mode;
        new Thread(() -> {
            String found = null;
            String kind = "";
            int foundPort = DEFAULT_PORT;

            if (m == MODE_AUTO || m == MODE_USB) {
                if (Net.ping("127.0.0.1", DEFAULT_PORT, 700)) {
                    found = "127.0.0.1";
                    kind = "USB";
                }
            }
            if (found == null && (m == MODE_AUTO || m == MODE_WIFI)) {
                String hint = m == MODE_WIFI ? "wlan" : null;
                if (m != MODE_WIFI || Net.hasIface("wlan")) {
                    String[] d = Net.discover(1600, hint);
                    if (d != null && Net.ping(d[0], parsePort(d[1]), 900)) {
                        found = d[0];
                        foundPort = parsePort(d[1]);
                        kind = m == MODE_WIFI ? "WiFi" : "局域网";
                    }
                }
            }
            if (found == null && (m == MODE_AUTO || m == MODE_BT)) {
                if (Net.hasIface("pan")) {
                    String[] d = Net.discover(1800, "pan");
                    if (d != null && Net.ping(d[0], parsePort(d[1]), 1200)) {
                        found = d[0];
                        foundPort = parsePort(d[1]);
                        kind = "蓝牙";
                    }
                }
            }
            if (found == null && m == MODE_AUTO) {
                String[] last = loadAddr();
                if (last != null && Net.ping(last[0], parsePort(last[1]), 900)) {
                    found = last[0];
                    foundPort = parsePort(last[1]);
                    kind = "上次地址";
                }
            }

            final String fHost = found;
            final String fKind = kind;
            final int fPort = foundPort;
            ui.post(() -> {
                connecting = false;
                if (fHost == null) {
                    host = null;
                    onConnectFailed(m);
                    ui.postDelayed(this::autoConnect, 4000);
                    return;
                }
                boolean changed = host == null || !fHost.equals(host) || fPort != port;
                host = fHost;
                port = fPort;
                routeLabel = fKind;
                if (!"127.0.0.1".equals(fHost)) {
                    saveAddr(fHost + ":" + fPort);
                }
                setConn(fKind, cOk);
                tvSub.setText((pcName.isEmpty() ? "" : pcName + " · ") + fHost + ":" + fPort);
                sendHello();
                tvHint.setText("");
                btnFix.setVisibility(View.GONE);
                tvHero.setText(AudioLinkService.active ? "正在播放" : "准备就绪");
                if (changed) {
                    if (AudioLinkService.active) {
                        startAudio();
                    }
                    refreshFiles();
                }
            });
        }).start();
    }

    /** 连接失败时给出「一句话 + 一个动作」，不让用户去猜。 */
    private void onConnectFailed(int m) {
        setConn("未连接", cWarn);
        if (m == MODE_BT) {
            if (!Net.hasIface("pan")) {
                tvHero.setText("蓝牙还没连通");
                tvSub.setText("打开「蓝牙网络共享」后会自动连上");
                tvHint.setText("需要系统开关，App 无权代开");
                btnFix.setText("去开启");
                btnFix.setVisibility(View.VISIBLE);
                return;
            }
            tvHero.setText("没找到电脑");
            tvSub.setText("蓝牙通道已就绪，正在重试…");
            tvHint.setText("确认电脑端已启动");
        } else if (m == MODE_USB) {
            tvHero.setText("USB 未就绪");
            tvSub.setText("需要开启 USB 调试，且电脑端已启动");
            tvHint.setText("插上数据线后会自动重连");
        } else if (m == MODE_WIFI) {
            if (!Net.hasIface("wlan")) {
                tvHero.setText("平板没连 WiFi");
                tvSub.setText("连上同一个 WiFi 后会自动连上");
                tvHint.setText("也可以切到「自动」试 USB");
            } else {
                tvHero.setText("没找到电脑");
                tvSub.setText("同一 WiFi 下仍在搜索…");
                tvHint.setText("确认电脑端已启动");
            }
        } else {
            tvHero.setText("正在搜索电脑…");
            tvSub.setText("USB / WiFi / 蓝牙都会试");
            tvHint.setText("电脑端启动后会自动连上");
        }
        btnFix.setVisibility(m == MODE_BT && !Net.hasIface("pan") ? View.VISIBLE : View.GONE);
    }

    private int parsePort(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return DEFAULT_PORT;
        }
    }

    private void setConn(String text, int color) {
        if (tvChip == null) {
            return;
        }
        tvChip.setText(text);
        tvChip.setTextColor(color);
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
                        host = null;
                        setConn("重连中", cWarn);
                        tvHero.setText("连接断开");
                        tvSub.setText("正在自动重连…");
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
        btnMain.setText(active ? "停止收听" : "开始收听");
        btnMain.setBackground(shape(active ? cDanger : cAccent, 16));

        if (host == null) {
            if (!connecting) {
                tvStats.setText("48 kHz · 立体声");
            }
        } else if (active) {
            tvStats.setText("48 kHz · 立体声 · 帧 " + AudioLinkService.frames
                    + " · " + (AudioLinkService.bytes / 1024) + " KB"
                    + " · 电平 " + AudioLinkService.level + "%");
        } else {
            tvStats.setText("已就绪，点上面开始收听");
        }
        levelBar.setProgress(active ? AudioLinkService.level : 0);
        if (active) {
            tvHero.setText("正在播放");
        } else if (host != null && !tvHero.getText().toString().startsWith("正在")) {
            tvHero.setText("准备就绪");
        }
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
        tvSendStat.setText("发送中…");
        new Thread(() -> {
            try {
                final String name = Net.sendText(h, p, body, "inbox");
                ui.post(() -> {
                    btnSend.setEnabled(true);
                    tvSendStat.setText("已发送 " + name);
                    etText.setText("");
                });
            } catch (Exception e) {
                ui.post(() -> {
                    btnSend.setEnabled(true);
                    tvSendStat.setText("失败: " + e.getMessage());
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
        tvUpload.setText("上传中 " + name);
        new Thread(() -> {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                Net.upload(h, p, name, in, size);
                ui.post(() -> {
                    tvUpload.setText("已上传 " + name);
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
                    tvFiles.setText(list.isEmpty() ? "电脑「发给手机」目录是空的" : list.size() + " 个文件");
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
        row.setPadding(0, dp(8), 0, dp(8));

        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        row.addView(names, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView name = new TextView(this);
        name.setText(f.name);
        name.setTextColor(cText);
        name.setTextSize(13);
        name.setSingleLine(true);
        names.addView(name);

        TextView size = new TextView(this);
        size.setText(sizeText(f.size));
        size.setTextColor(cDim);
        size.setTextSize(11);
        names.addView(size);

        if (isText(f.name) && f.size <= 256 * 1024) {
            Button view = pill("查看", cSoft);
            view.setTextColor(cText);
            view.setOnClickListener(v -> viewText(f.name));
            row.addView(view);
        }

        Button dl = pill("下载", cAccent);
        dl.setOnClickListener(v -> download(f.name));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        dlp.leftMargin = dp(8);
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
                ui.post(() -> new AlertDialog.Builder(this, dialogTheme())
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
            return n + " B";
        }
        if (n < 1048576) {
            return String.format("%.1f KB", n / 1024.0);
        }
        return String.format("%.1f MB", n / 1048576.0);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------ 配置
    private String[] loadAddr() {
        String s = getSharedPreferences(PREFS, MODE_PRIVATE).getString("addr", "");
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
