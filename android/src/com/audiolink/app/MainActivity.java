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
import android.media.projection.MediaProjectionManager;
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
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 单页界面：选一种连接方式（自动 / USB / WiFi / 蓝牙）即可用。
 * 中间只放最关键的连接与播放状态，其余功能收在下方，弱化处理。
 */
public class MainActivity extends Activity {

    private static final int REQ_PICK = 1001;
    private static final int REQ_NOTIFY = 1002;
    private static final int REQ_PROJ = 1003;
    private static final int REQ_RECORD = 1004;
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
    private String themeMode = "auto";
    private boolean autoReconnect = true;

    private boolean night;
    private int cBg, cCard, cText, cDim, cAccent, cLine, cSoft, cOk, cWarn, cDanger, cOnAccent;

    private TextView tvChip, tvHero, tvSub, tvStats, tvUp, tvHint, tvSendStat, tvUpload, tvFiles, tvDev;
    private TextView tvThemeVal, tvScanStat, fabPerm;
    private Button btnMain, btnFix, btnSend, btnUplink, btnScan;
    private Switch swAutoReconnect;
    private ProgressBar levelBar;
    private EditText etText;
    private LinearLayout chipRow, llFiles, llDevices, contentHost;
    private View[] pages = new View[4];
    private TextView[] tabs = new TextView[4];
    private TextView[] chips = new TextView[4];
    private int tab = 0;
    private boolean scanningDevices = false;

    private boolean polling = false;
    private int tick = 0;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            if (++tick % 10 == 0) {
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
        autoReconnect = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("autoreconnect", true);
        setContentView(buildUi());
        askNotificationPermission();
        autoConnect();
    }

    @Override
    protected void onResume() {
        super.onResume();
        polling = true;
        ui.post(pollTask);
        if (host == null && autoReconnect) {
            autoConnect();
        }
        if (tab == 0) {
            refreshDeviceList();
        }
        if (tab == 3 && tvThemeVal != null) {
            tvThemeVal.setText(themeLabel());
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
        themeMode = getSharedPreferences(PREFS, MODE_PRIVATE).getString("theme", "auto");
        boolean sysNight = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        if ("dark".equals(themeMode)) {
            night = true;
        } else if ("light".equals(themeMode)) {
            night = false;
        } else {
            night = sysNight;
        }
        if (night) {
            cBg = Color.parseColor("#0B0D12");
            cCard = Color.parseColor("#141A24");
            cText = Color.parseColor("#EEF2F8");
            cDim = Color.parseColor("#8A96A8");
            cAccent = Color.parseColor("#5B8DEF");
            cLine = Color.parseColor("#232C3B");
            cSoft = Color.parseColor("#1E2735");
            cOk = Color.parseColor("#3DDC97");
            cWarn = Color.parseColor("#F6B54B");
            cDanger = Color.parseColor("#F26B63");
            cOnAccent = Color.WHITE;
        } else {
            cBg = Color.parseColor("#EEF2F8");
            cCard = Color.parseColor("#FFFFFF");
            cText = Color.parseColor("#10151D");
            cDim = Color.parseColor("#6B7688");
            cAccent = Color.parseColor("#2F6BE8");
            cLine = Color.parseColor("#E4E9F2");
            cSoft = Color.parseColor("#EEF2F8");
            cOk = Color.parseColor("#0FA66B");
            cWarn = Color.parseColor("#B87908");
            cDanger = Color.parseColor("#D24A42");
            cOnAccent = Color.WHITE;
        }
    }

    private void chooseTheme() {
        final String[] values = {"auto", "light", "dark"};
        final String[] names = {"跟随系统", "浅色", "深色"};
        int cur = "dark".equals(themeMode) ? 2 : ("light".equals(themeMode) ? 1 : 0);
        new AlertDialog.Builder(this, dialogTheme())
                .setTitle("界面主题")
                .setSingleChoiceItems(names, cur, (d, which) -> {
                    themeMode = values[which];
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("theme", themeMode).apply();
                    d.dismiss();
                    recreate();
                })
                .setNegativeButton("取消", null)
                .show();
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
        FrameLayout rootFrame = new FrameLayout(this);
        rootFrame.setBackgroundColor(cBg);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        rootFrame.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 顶部图标标签栏（参考 Wi-Fi Direct Cable 风格）
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackground(shapeStroke(cCard, cLine, 18));
        tabBar.setPadding(dp(4), dp(4), dp(4), dp(4));
        LinearLayout.LayoutParams tblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tblp.leftMargin = dp(14);
        tblp.rightMargin = dp(14);
        tblp.topMargin = dp(10);
        column.addView(tabBar, tblp);

        String[] tabGlyphs = {"⇄", "✎", "▤", "⚙"};
        String[] tabNames = {"连接", "发送", "文件", "设置"};
        tabs = new TextView[4];
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            TextView tab = new TextView(this);
            tab.setText(tabGlyphs[i] + "\n" + tabNames[i]);
            tab.setGravity(Gravity.CENTER);
            tab.setTextSize(10);
            tab.setLineSpacing(0, 0.95f);
            tab.setIncludeFontPadding(false);
            tab.setTypeface(medium());
            tab.setPadding(0, dp(7), 0, dp(7));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) {
                lp.leftMargin = dp(4);
            }
            tabBar.addView(tab, lp);
            tab.setOnClickListener(v -> switchTab(idx));
            tabs[i] = tab;
        }

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        column.addView(scroll, slp);

        contentHost = new LinearLayout(this);
        contentHost.setOrientation(LinearLayout.VERTICAL);
        contentHost.setPadding(dp(14), dp(10), dp(14), dp(88));
        scroll.addView(contentHost, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        pages = new View[4];
        pages[0] = buildConnectPage();
        pages[1] = buildSendPage();
        pages[2] = buildFilesPage();
        pages[3] = buildSettingsPage();
        for (View p : pages) {
            contentHost.addView(p);
        }

        fabPerm = new TextView(this);
        fabPerm.setText("权限助手");
        fabPerm.setTextColor(cOnAccent);
        fabPerm.setTextSize(11);
        fabPerm.setTypeface(medium());
        fabPerm.setGravity(Gravity.CENTER);
        fabPerm.setBackground(shape(cAccent, 22));
        fabPerm.setElevation(dp(4));
        fabPerm.setPadding(dp(14), 0, dp(14), 0);
        FrameLayout.LayoutParams fabLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(42));
        fabLp.gravity = Gravity.BOTTOM | Gravity.END;
        fabLp.rightMargin = dp(16);
        fabLp.bottomMargin = dp(18);
        rootFrame.addView(fabPerm, fabLp);
        fabPerm.setOnClickListener(v -> showPermissionDialog());

        tab = getSharedPreferences(PREFS, MODE_PRIVATE).getInt("tab", 0);
        if (tab < 0 || tab > 3) {
            tab = 0;
        }
        switchTab(tab);
        return rootFrame;
    }

    // ------------------------------------------------------------------ 连接页
    private View buildConnectPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        // 状态横幅
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setBackground(shapeStroke(tint(cAccent, 0.16f), tint(cAccent, 0.35f), 16));
        hero.setPadding(dp(14), dp(13), dp(14), dp(13));
        page.addView(hero);

        LinearLayout heroText = new LinearLayout(this);
        heroText.setOrientation(LinearLayout.VERTICAL);
        hero.addView(heroText, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tvHero = new TextView(this);
        tvHero.setText("正在搜索电脑…");
        tvHero.setTextColor(cText);
        tvHero.setTextSize(17);
        tvHero.setTypeface(medium());
        tvHero.setIncludeFontPadding(false);
        tvHero.setLineSpacing(0, 1.0f);
        heroText.addView(tvHero);

        tvSub = new TextView(this);
        tvSub.setText("自动发现，不用填地址");
        tvSub.setTextColor(cDim);
        tvSub.setTextSize(10.5f);
        tvSub.setIncludeFontPadding(false);
        tvSub.setPadding(0, dp(4), 0, 0);
        heroText.addView(tvSub);

        tvChip = new TextView(this);
        tvChip.setText("搜索中");
        tvChip.setTextSize(10);
        tvChip.setTextColor(cDim);
        tvChip.setTypeface(medium());
        tvChip.setPadding(dp(8), dp(3), dp(8), dp(3));
        tvChip.setBackground(shape(cSoft, 12));
        hero.addView(tvChip);

        // 主按钮：开始 / 停止收听
        btnMain = new Button(this);
        btnMain.setText("开始收听");
        btnMain.setTextSize(14);
        btnMain.setTextColor(cOnAccent);
        btnMain.setTypeface(medium());
        btnMain.setLetterSpacing(0.03f);
        btnMain.setBackground(shape(cAccent, 23));
        btnMain.setStateListAnimator(null);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        bp.topMargin = dp(12);
        page.addView(btnMain, bp);
        btnMain.setOnClickListener(v -> toggleAudio());

        levelBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        levelBar.setMax(100);
        levelBar.setProgress(0);
        levelBar.setProgressTintList(android.content.res.ColorStateList.valueOf(cAccent));
        levelBar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(cSoft));
        LinearLayout.LayoutParams lbp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3));
        lbp.topMargin = dp(10);
        page.addView(levelBar, lbp);

        tvStats = new TextView(this);
        tvStats.setText("48 kHz · 立体声");
        tvStats.setTextColor(cDim);
        tvStats.setTextSize(10.5f);
        tvStats.setIncludeFontPadding(false);
        tvStats.setPadding(0, dp(5), 0, 0);
        page.addView(tvStats);

        // 反向音频按钮
        btnUplink = new Button(this);
        btnUplink.setText("让电脑听手机");
        btnUplink.setTextSize(12.5f);
        btnUplink.setTypeface(medium());
        btnUplink.setTextColor(cText);
        btnUplink.setBackground(shapeStroke(cBg, cLine, 14));
        btnUplink.setStateListAnimator(null);
        LinearLayout.LayoutParams up = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
        up.topMargin = dp(12);
        page.addView(btnUplink, up);
        btnUplink.setOnClickListener(v -> toggleUplink());

        tvUp = new TextView(this);
        tvUp.setText("手机在放的声音，可以从电脑扬声器出来");
        tvUp.setTextColor(cDim);
        tvUp.setTextSize(10.5f);
        tvUp.setIncludeFontPadding(false);
        tvUp.setPadding(0, dp(5), 0, 0);
        page.addView(tvUp);

        // 换电脑 / 手动地址
        LinearLayout actRow = new LinearLayout(this);
        actRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams arp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arp.topMargin = dp(12);
        page.addView(actRow, arp);

        Button switchPc = pill("换电脑 / 重新搜索", cSoft);
        switchPc.setTextColor(cText);
        switchPc.setTextSize(11.5f);
        switchPc.setOnClickListener(v -> choosePc());
        LinearLayout.LayoutParams swlp = new LinearLayout.LayoutParams(0, dp(34), 1f);
        actRow.addView(switchPc, swlp);

        Button manual = pill("手动地址", cSoft);
        manual.setTextColor(cText);
        manual.setTextSize(11.5f);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, dp(34), 1f);
        mlp.leftMargin = dp(8);
        actRow.addView(manual, mlp);
        manual.setOnClickListener(v -> showManualDialog());

        // 提示 + 一键处理
        LinearLayout hintRow = new LinearLayout(this);
        hintRow.setOrientation(LinearLayout.HORIZONTAL);
        hintRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hrp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hrp.topMargin = dp(8);
        page.addView(hintRow, hrp);

        tvHint = new TextView(this);
        tvHint.setText("");
        tvHint.setTextColor(cDim);
        tvHint.setTextSize(10.5f);
        tvHint.setIncludeFontPadding(false);
        hintRow.addView(tvHint, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        btnFix = pill("去开启", cAccent);
        btnFix.setTextSize(11);
        btnFix.setVisibility(View.GONE);
        btnFix.setOnClickListener(v -> openTetherSettings());
        hintRow.addView(btnFix);

        // 连接方式
        chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams crp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        crp.topMargin = dp(12);
        page.addView(chipRow, crp);
        for (int i = 0; i < MODE_NAMES.length; i++) {
            final int m = i;
            TextView chip = new TextView(this);
            chip.setText(MODE_NAMES[i]);
            chip.setTextSize(11);
            chip.setTypeface(medium());
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(0, dp(7), 0, dp(7));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) {
                lp.leftMargin = dp(6);
            }
            chipRow.addView(chip, lp);
            chip.setOnClickListener(v -> pickMode(m));
            chips[i] = chip;
        }
        paintChips();

        // 可用电脑列表（多台电脑时可明确选择）
        LinearLayout listHead = new LinearLayout(this);
        listHead.setOrientation(LinearLayout.HORIZONTAL);
        listHead.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lhlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lhlp.topMargin = dp(16);
        page.addView(listHead, lhlp);

        tvScanStat = new TextView(this);
        tvScanStat.setText("可用电脑");
        tvScanStat.setTextColor(cDim);
        tvScanStat.setTextSize(10.5f);
        tvScanStat.setTypeface(medium());
        tvScanStat.setLetterSpacing(0.06f);
        listHead.addView(tvScanStat, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        btnScan = pill("重新扫描", cSoft);
        btnScan.setTextColor(cDim);
        btnScan.setTextSize(10.5f);
        btnScan.setOnClickListener(v -> refreshDeviceList());
        listHead.addView(btnScan);

        llDevices = new LinearLayout(this);
        llDevices.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(8);
        page.addView(llDevices, dlp);
        return page;
    }

    // ------------------------------------------------------------------ 发送页
    private View buildSendPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        LinearLayout send = card(page, 16);
        send.addView(label("发文字到电脑"));

        etText = new EditText(this);
        etText.setHint("输入或粘贴文本…");
        etText.setHintTextColor(cDim);
        etText.setTextColor(cText);
        etText.setTextSize(12.5f);
        etText.setGravity(Gravity.TOP | Gravity.START);
        etText.setMinLines(3);
        etText.setMaxLines(8);
        etText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etText.setBackground(shapeStroke(cBg, cLine, 12));
        etText.setPadding(dp(10), dp(9), dp(10), dp(9));
        LinearLayout.LayoutParams etp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        etp.topMargin = dp(8);
        send.addView(etText, etp);

        LinearLayout sendRow = new LinearLayout(this);
        sendRow.setOrientation(LinearLayout.HORIZONTAL);
        sendRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams srp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srp.topMargin = dp(8);
        send.addView(sendRow, srp);

        tvSendStat = new TextView(this);
        tvSendStat.setTextColor(cDim);
        tvSendStat.setTextSize(10.5f);
        sendRow.addView(tvSendStat, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        btnSend = pill("发送", cAccent);
        btnSend.setTextSize(12);
        btnSend.setOnClickListener(v -> sendText());
        sendRow.addView(btnSend);

        LinearLayout fileCard = card(page, 16);
        fileCard.addView(label("发文件到电脑"));

        LinearLayout fileRow = new LinearLayout(this);
        fileRow.setOrientation(LinearLayout.HORIZONTAL);
        fileRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams frp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        frp.topMargin = dp(8);
        fileCard.addView(fileRow, frp);

        tvUpload = new TextView(this);
        tvUpload.setText("把手机里的文件传到电脑「手机上传」目录");
        tvUpload.setTextColor(cDim);
        tvUpload.setTextSize(11);
        tvUpload.setIncludeFontPadding(false);
        fileRow.addView(tvUpload, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button pick = pill("选择文件", cSoft);
        pick.setTextColor(cText);
        pick.setTextSize(12);
        pick.setOnClickListener(v -> pickFile());
        fileRow.addView(pick);

        TextView tip = new TextView(this);
        tip.setText("同一 WiFi / USB / 蓝牙均可连接；开始收听后可锁屏，前台服务会保持连接。");
        tip.setTextColor(cDim);
        tip.setTextSize(10.5f);
        tip.setLineSpacing(0, 1.1f);
        tip.setPadding(dp(2), dp(4), dp(2), 0);
        page.addView(tip);
        return page;
    }

    // ------------------------------------------------------------------ 文件页
    private View buildFilesPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        LinearLayout listCard = card(page, 16);
        LinearLayout listHead = new LinearLayout(this);
        listHead.setOrientation(LinearLayout.HORIZONTAL);
        listHead.setGravity(Gravity.CENTER_VERTICAL);
        listCard.addView(listHead);
        listHead.addView(label("电脑里的文件"), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button refresh = pill("刷新", cSoft);
        refresh.setTextColor(cText);
        refresh.setTextSize(11);
        refresh.setOnClickListener(v -> refreshFiles());
        listHead.addView(refresh);

        tvFiles = new TextView(this);
        tvFiles.setTextColor(cDim);
        tvFiles.setTextSize(10.5f);
        tvFiles.setPadding(0, dp(8), 0, 0);
        tvFiles.setText("等待连接…");
        listCard.addView(tvFiles);

        llFiles = new LinearLayout(this);
        llFiles.setOrientation(LinearLayout.VERTICAL);
        listCard.addView(llFiles);
        return page;
    }

    // ------------------------------------------------------------------ 设置页
    private View buildSettingsPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        // 渐变标题卡（参考 Wi-Fi Direct Cable）
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable hg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{cAccent, 0xFF8F7BFF});
        hg.setCornerRadius(dp(18));
        hero.setBackground(hg);
        hero.setPadding(dp(16), dp(16), dp(16), dp(16));
        page.addView(hero);

        TextView heroIcon = new TextView(this);
        heroIcon.setText("⚙");
        heroIcon.setTextColor(Color.WHITE);
        heroIcon.setTextSize(20);
        heroIcon.setGravity(Gravity.CENTER);
        heroIcon.setBackground(shape(0x33FFFFFF, 12));
        hero.addView(heroIcon, new LinearLayout.LayoutParams(dp(40), dp(40)));

        LinearLayout heroText = new LinearLayout(this);
        heroText.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams htlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        htlp.leftMargin = dp(12);
        hero.addView(heroText, htlp);

        TextView heroTitle = new TextView(this);
        heroTitle.setText("设置");
        heroTitle.setTextColor(Color.WHITE);
        heroTitle.setTextSize(16);
        heroTitle.setTypeface(medium());
        heroTitle.setIncludeFontPadding(false);
        heroText.addView(heroTitle);

        TextView heroSub = new TextView(this);
        heroSub.setText("自定义你的 AudioLink 体验");
        heroSub.setTextColor(0xCCFFFFFF);
        heroSub.setTextSize(10.5f);
        heroSub.setIncludeFontPadding(false);
        heroSub.setPadding(0, dp(3), 0, 0);
        heroText.addView(heroSub);

        // 外观
        LinearLayout look = card(page, 16);
        look.addView(label("外观"));
        tvThemeVal = row(look, "◐", "主题", "跟随系统 / 浅色 / 深色", themeLabel(), cAccent,
                true, v -> chooseTheme());
        addDivider(look);
        tvDev = row(look, "✎", "设备名", "电脑端显示的名字", deviceName, cDim,
                true, v -> renameDevice());

        // 连接
        LinearLayout conn = card(page, 16);
        conn.addView(label("连接"));
        LinearLayout autoRow = settingRow(conn, "⟳", "自动重连", "断开后自动重新搜索并连接电脑");
        swAutoReconnect = new Switch(this);
        swAutoReconnect.setChecked(autoReconnect);
        swAutoReconnect.setPadding(0, 0, 0, 0);
        autoRow.addView(swAutoReconnect);
        swAutoReconnect.setOnCheckedChangeListener((b, checked) -> {
            autoReconnect = checked;
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("autoreconnect", checked).apply();
        });
        addDivider(conn);
        row(conn, "⏻", "后台保活", "前往系统电池优化，设为不限制", "", cDim,
                true, v -> openSystem("android.settings.IGNORE_BATTERY_OPTIMIZATION_SETTINGS"));
        addDivider(conn);
        row(conn, "⌁", "连接方式", "当前：" + MODE_NAMES[mode], "", cDim,
                true, v -> switchTab(0));

        // 权限与授权
        LinearLayout perms = card(page, 16);
        perms.addView(label("权限与授权"));
        row(perms, "!", "权限助手", "通知 / 录音 / 悬浮窗 / 电池优化一键检查", "", cAccent,
                true, v -> showPermissionDialog());
        addDivider(perms);
        row(perms, "⌘", "开发者选项 / USB 调试", "USB 连接需要开启 USB 调试", "", cDim,
                true, v -> openSystem(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        addDivider(perms);
        row(perms, "◉", "屏幕投音授权", "点「让电脑听手机」时由系统弹窗授权", "", cDim,
                true, v -> toast("点「让电脑听手机」并允许投音，手机正在播放的声音就会从电脑扬声器出来"));

        // 关于
        LinearLayout about = card(page, 16);
        about.addView(label("关于"));
        row(about, "i", "AudioLink", "电脑声音转发 · 双向音频与文件互传", "", cDim, false, null);
        return page;
    }

    private String themeLabel() {
        return "dark".equals(themeMode) ? "深色" : ("light".equals(themeMode) ? "浅色" : "跟随系统");
    }

    private TextView row(LinearLayout parent, String glyph, String title, String sub,
                         String rightText, int rightColor, boolean arrow, View.OnClickListener click) {
        LinearLayout r = settingRow(parent, glyph, title, sub);
        TextView right = new TextView(this);
        right.setText(rightText);
        right.setTextColor(rightColor);
        right.setTextSize(11);
        right.setIncludeFontPadding(false);
        right.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.leftMargin = dp(8);
        r.addView(right, rlp);
        if (arrow) {
            TextView ar = new TextView(this);
            ar.setText("›");
            ar.setTextColor(cDim);
            ar.setTextSize(15);
            ar.setIncludeFontPadding(false);
            ar.setPadding(dp(5), 0, 0, 0);
            r.addView(ar);
        }
        if (click != null) {
            r.setOnClickListener(click);
        }
        return right;
    }

    private LinearLayout settingRow(LinearLayout parent, String glyph, String title, String sub) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(9), 0, dp(9));
        r.setClickable(true);
        r.setBackground(null);
        parent.addView(r);

        TextView icon = new TextView(this);
        icon.setText(glyph);
        icon.setTextColor(cAccent);
        icon.setTextSize(14);
        icon.setGravity(Gravity.CENTER);
        icon.setIncludeFontPadding(false);
        r.addView(icon, new LinearLayout.LayoutParams(dp(26),
                ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        r.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(cText);
        t.setTextSize(13);
        t.setTypeface(medium());
        t.setIncludeFontPadding(false);
        texts.addView(t);

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(cDim);
        s.setTextSize(10.5f);
        s.setIncludeFontPadding(false);
        s.setPadding(0, dp(2), 0, 0);
        texts.addView(s);
        return r;
    }

    private void addDivider(LinearLayout parent) {
        View v = new View(this);
        v.setBackgroundColor(cLine);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(2);
        lp.bottomMargin = dp(2);
        parent.addView(v, lp);
    }

    private void addDeviceRow(final Net.Computer c, final String kind) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(shapeStroke(cCard, cLine, 14));
        row.setPadding(dp(12), dp(10), dp(8), dp(10));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(8);
        llDevices.addView(row, rlp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final String n = c.label();
        TextView name = new TextView(this);
        name.setText(n);
        name.setTextColor(cText);
        name.setTextSize(12.5f);
        name.setTypeface(medium());
        name.setIncludeFontPadding(false);
        texts.addView(name);

        TextView addr = new TextView(this);
        addr.setText(c.host + ":" + c.port);
        addr.setTextColor(cDim);
        addr.setTextSize(10.5f);
        addr.setIncludeFontPadding(false);
        addr.setPadding(0, dp(3), 0, 0);
        texts.addView(addr);

        final boolean here = host != null && host.equals(c.host) && port == c.port;
        Button b = pill(here ? "已连接" : "连接", here ? cSoft : cAccent);
        b.setTextColor(here ? cDim : cOnAccent);
        b.setTextSize(11);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
        blp.leftMargin = dp(8);
        row.addView(b, blp);
        if (!here) {
            b.setOnClickListener(v -> connectTo(c.host, c.port, kind));
        }
    }

    private void refreshDeviceList() {
        if (scanningDevices || llDevices == null) {
            return;
        }
        scanningDevices = true;
        tvScanStat.setText("正在扫描附近电脑…");
        new Thread(() -> {
            final List<Net.Computer> found = new ArrayList<>();
            try {
                for (Net.Computer c : Net.discover(1000, null)) {
                    if (Net.ping(c.host, c.port, 600)) {
                        found.add(c);
                    }
                }
            } catch (Exception ignored) {
            }
            ui.post(() -> {
                scanningDevices = false;
                if (tvScanStat == null || llDevices == null) {
                    return;
                }
                llDevices.removeAllViews();
                if (found.isEmpty()) {
                    tvScanStat.setText("没搜到电脑，确认电脑端已启动");
                } else {
                    tvScanStat.setText("可用电脑 · " + found.size() + " 台");
                }
                for (Net.Computer c : found) {
                    addDeviceRow(c, "局域网");
                }
            });
        }).start();
    }

    private void switchTab(int i) {
        tab = i;
        if (pages != null) {
            for (int k = 0; k < pages.length; k++) {
                if (pages[k] != null) {
                    pages[k].setVisibility(k == i ? View.VISIBLE : View.GONE);
                }
            }
        }
        if (tabs != null) {
            for (int k = 0; k < tabs.length; k++) {
                if (tabs[k] == null) {
                    continue;
                }
                boolean on = k == i;
                tabs[k].setTextColor(on ? cAccent : cDim);
                tabs[k].setBackground(on ? shape(tint(cAccent, 0.18f), 14) : null);
            }
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt("tab", i).apply();
        if (i == 0) {
            refreshDeviceList();
        } else if (i == 2) {
            refreshFiles();
        }
    }

    private int tint(int color, float alpha) {
        return Color.argb((int) (alpha * 255), Color.red(color), Color.green(color), Color.blue(color));
    }

    // ------------------------------------------------------------------ 权限助手
    private boolean isIgnoringBattery() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    private void showPermissionDialog() {
        boolean notif = Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        boolean rec = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        boolean overlay = Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(this);
        boolean battery = isIgnoringBattery();
        final String[] items = {
                (notif ? "✓ " : "○ ") + "通知权限（后台播放通知）",
                (rec ? "✓ " : "○ ") + "录音权限（手机声音传给电脑）",
                (overlay ? "✓ " : "○ ") + "悬浮窗权限（其他应用上层显示）",
                (battery ? "✓ " : "○ ") + "电池优化（设为不限制）",
                "› 开发者选项 / USB 调试",
                "› 屏幕投音说明"
        };
        new AlertDialog.Builder(this, dialogTheme())
                .setTitle("权限助手")
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0:
                            if (Build.VERSION.SDK_INT < 33) {
                                toast("当前系统不需要通知权限");
                            } else if (notif) {
                                toast("通知权限已开启");
                            } else {
                                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
                            }
                            break;
                        case 1:
                            if (rec) {
                                toast("录音权限已开启");
                            } else {
                                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD);
                            }
                            break;
                        case 2:
                            try {
                                startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:" + getPackageName())));
                            } catch (Exception e) {
                                openSystem(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                            }
                            break;
                        case 3:
                            openSystem("android.settings.IGNORE_BATTERY_OPTIMIZATION_SETTINGS");
                            break;
                        case 4:
                            openSystem(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
                            break;
                        default:
                            toast("点「让电脑听手机」并允许系统投音授权，手机声音就会从电脑扬声器出来");
                            break;
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void openSystem(String action) {
        try {
            Intent it = new Intent(action);
            if (android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS.equals(action)) {
                it.setData(Uri.parse("package:" + getPackageName()));
            }
            startActivity(it);
        } catch (Exception e) {
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {
                toast("没能打开系统设置：" + action);
            }
        }
    }

    private LinearLayout card(LinearLayout parent, int radiusDp) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(shapeStroke(cCard, cLine, radiusDp));
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        parent.addView(c, lp);
        return c;
    }

    private TextView label(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(cDim);
        tv.setTextSize(10.5f);
        tv.setTypeface(medium());
        tv.setLetterSpacing(0.06f);
        tv.setIncludeFontPadding(false);
        tv.setPadding(0, dp(2), 0, dp(2));
        return tv;
    }

    private Button pill(String text, int bg) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(11);
        b.setTypeface(medium());
        b.setTextColor(cOnAccent);
        b.setBackground(shape(bg, 15));
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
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
        if (UplinkService.active) {
            Intent it = new Intent(this, UplinkService.class);
            it.setAction(UplinkService.ACTION_STOP);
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
            chips[i].setBackground(on ? shape(cAccent, 15) : shapeStroke(cCard, cLine, 15));
            chips[i].setTextColor(on ? cOnAccent : cDim);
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
                        tvHint.setText("电脑端现在选中的是「" + target + "」，本机暂不参与音频");
                    } else if (sel && tvHint.getText().toString().startsWith("电脑端现在选中的是")) {
                        tvHint.setText("");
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
                        tvDev.setText(v);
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
            final List<Net.Computer> cands = new ArrayList<>();

            if (m == MODE_AUTO || m == MODE_USB) {
                if (Net.ping("127.0.0.1", DEFAULT_PORT, 700)) {
                    found = "127.0.0.1";
                    kind = "USB";
                }
            }
            if (found == null && m == MODE_AUTO) {
                // 优先上次选过的电脑，连得上就直接用，不再广播抢答
                String[] last = loadAddr();
                if (last != null && !"127.0.0.1".equals(last[0])) {
                    int lp = parsePort(last[1]);
                    if (Net.ping(last[0], lp, 700)) {
                        found = last[0];
                        foundPort = lp;
                        kind = "上次地址";
                    }
                }
            }
            if (found == null && (m == MODE_AUTO || m == MODE_WIFI)) {
                String hint = m == MODE_WIFI ? "wlan" : null;
                if (m != MODE_WIFI || Net.hasIface("wlan")) {
                    for (Net.Computer c : Net.discover(900, hint)) {
                        if (Net.ping(c.host, c.port, 600)) {
                            cands.add(c);
                        }
                    }
                }
            }
            if (found == null && cands.isEmpty() && (m == MODE_AUTO || m == MODE_BT)) {
                if (Net.hasIface("pan")) {
                    for (Net.Computer c : Net.discover(900, "pan")) {
                        if (Net.ping(c.host, c.port, 800)) {
                            cands.add(c);
                        }
                    }
                }
            }

            final String fHost = found;
            final String fKind = kind;
            final int fPort = foundPort;
            ui.post(() -> {
                connecting = false;
                if (fHost != null) {
                    connectTo(fHost, fPort, fKind);
                    return;
                }
                if (!cands.isEmpty()) {
                    String linkKind = m == MODE_BT ? "蓝牙" : "局域网";
                    if (cands.size() == 1) {
                        Net.Computer c = cands.get(0);
                        connectTo(c.host, c.port, linkKind);
                    } else {
                        // 多台电脑：让用户选，不替用户猜
                        host = null;
                        showPicker(cands, linkKind);
                    }
                    return;
                }
                host = null;
                onConnectFailed(m);
                if (autoReconnect) {
                    ui.postDelayed(this::autoConnect, 4000);
                }
            });
        }).start();
    }

    /** 真正连接某台电脑：记住地址、更新界面、必要时切换正在播放的服务。 */
    private void connectTo(String h, int p, String kind) {
        String old = host;
        int oldPort = port;
        boolean changed = old == null || !h.equals(old) || p != oldPort;
        if (changed) {
            pcName = "";
        }
        host = h;
        port = p;
        routeLabel = kind;
        saveAddr(h + ":" + p);
        setConn(kind, cOk);
        tvSub.setText((pcName.isEmpty() ? "" : pcName + " · ") + h + ":" + p);
        tvHint.setText("");
        btnFix.setVisibility(View.GONE);
        tvHero.setText(AudioLinkService.active ? "正在播放" : "准备就绪");
        if (changed && UplinkService.active) {
            // 换了电脑，手机上行音频要停掉，避免继续推给旧地址
            Intent it = new Intent(this, UplinkService.class);
            it.setAction(UplinkService.ACTION_STOP);
            startService(it);
        }
        sendHello();
        if (changed) {
            if (AudioLinkService.active) {
                startAudio();
            }
            refreshFiles();
        }
    }

    /** 「换电脑」：重新扫描并弹出电脑列表（只有一台也提示一下结果）。 */
    private void choosePc() {
        if (connecting) {
            toast("正在搜索，请稍候…");
            return;
        }
        connecting = true;
        setConn("搜索中", cDim);
        tvHero.setText("正在搜索电脑…");
        new Thread(() -> {
            final List<Net.Computer> cands = new ArrayList<>();
            for (Net.Computer c : Net.discover(1100, null)) {
                if (Net.ping(c.host, c.port, 700)) {
                    cands.add(c);
                }
            }
            ui.post(() -> {
                connecting = false;
                if (cands.isEmpty()) {
                    toast("没搜到电脑：确认电脑端已启动、手机和电脑在同一网络");
                    if (host == null) {
                        setConn("未连接", cWarn);
                        tvHero.setText("没找到电脑");
                        tvSub.setText("点「手动地址」可直接填 IP");
                    } else {
                        setConn(routeLabel, cOk);
                        tvHero.setText(AudioLinkService.active ? "正在播放" : "准备就绪");
                    }
                    return;
                }
                if (cands.size() == 1) {
                    Net.Computer c = cands.get(0);
                    connectTo(c.host, c.port, "局域网");
                    toast("已连接到 " + c.label());
                } else {
                    showPicker(cands, "局域网");
                }
            });
        }).start();
    }

    /** 多台电脑时的单选列表；取消后不自动重试，避免弹窗反复出现。 */
    private void showPicker(final List<Net.Computer> list, final String kind) {
        final String[] items = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            Net.Computer c = list.get(i);
            String n = c.label();
            items[i] = (n.equals(c.host) ? "" : n + "  ·  ") + c.host + ":" + c.port;
        }
        final int[] chosen = {0};
        new AlertDialog.Builder(this, dialogTheme())
                .setTitle("选择要连接的电脑")
                .setSingleChoiceItems(items, 0, (d, which) -> chosen[0] = which)
                .setPositiveButton("连接", (d, w) -> {
                    if (chosen[0] >= 0 && chosen[0] < list.size()) {
                        Net.Computer c = list.get(chosen[0]);
                        connectTo(c.host, c.port, kind);
                    }
                })
                .setNeutralButton("手动地址", (d, w) -> showManualDialog())
                .setNegativeButton("取消", (d, w) -> {
                    if (host == null) {
                        setConn("未连接", cWarn);
                        tvHero.setText("未选择电脑");
                        tvSub.setText("点「换电脑 / 重新搜索」可再选");
                    }
                })
                .show();
    }

    /** 手动填写电脑 IP（局域网广播被拦、跨网段时兜底）。 */
    private void showManualDialog() {
        String cur = "";
        String[] last = loadAddr();
        if (last != null) {
            cur = last[0] + ":" + last[1];
        } else if (host != null) {
            cur = host + ":" + port;
        }
        final EditText et = new EditText(this);
        et.setText(cur);
        et.setHint("192.168.31.10:8765");
        et.setHintTextColor(cDim);
        et.setTextColor(cText);
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        et.setBackground(shapeStroke(cBg, cLine, 10));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));

        LinearLayout wrap = new LinearLayout(this);
        wrap.setPadding(dp(20), dp(10), dp(20), 0);
        wrap.addView(et, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this, dialogTheme())
                .setTitle("手动填写电脑地址（IP:端口）")
                .setView(wrap)
                .setPositiveButton("连接", (d, w) -> {
                    String s = et.getText().toString().trim();
                    if (s.isEmpty()) {
                        return;
                    }
                    String h = s;
                    int p = DEFAULT_PORT;
                    int idx = s.lastIndexOf(':');
                    if (idx > 0 && idx < s.length() - 1) {
                        h = s.substring(0, idx).trim();
                        p = parsePort(s.substring(idx + 1).trim());
                    }
                    final String fh = h;
                    final int fp = p;
                    toast("正在连接 " + fh + ":" + fp + " …");
                    new Thread(() -> {
                        if (Net.ping(fh, fp, 1200)) {
                            ui.post(() -> connectTo(fh, fp, "手动"));
                        } else {
                            ui.post(() -> toast("连不上 " + fh + ":" + fp + "，检查电脑端是否启动、是否同一网络"));
                        }
                    }).start();
                })
                .setNegativeButton("取消", null)
                .show();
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
        tvChip.setBackground(shape(tint(color, 0.16f), 12));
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
                        if (AudioLinkService.active) {
                            Intent it = new Intent(this, AudioLinkService.class);
                            it.setAction(AudioLinkService.ACTION_STOP);
                            startService(it);
                        }
                        if (UplinkService.active) {
                            Intent it = new Intent(this, UplinkService.class);
                            it.setAction(UplinkService.ACTION_STOP);
                            startService(it);
                        }
                        setConn("已断开", cWarn);
                        tvHero.setText("连接已断开");
                        tvSub.setText(autoReconnect ? "正在重新搜索电脑…" : "已停止自动重连，可手动重试");
                        if (autoReconnect) {
                            autoConnect();
                        }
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

    // ------------------------------------------------------------------ 反向音频
    private void toggleUplink() {
        if (UplinkService.active) {
            Intent it = new Intent(this, UplinkService.class);
            it.setAction(UplinkService.ACTION_STOP);
            startService(it);
            return;
        }
        if (host == null) {
            toast("还没连上电脑");
            autoConnect();
            return;
        }
        if (Build.VERSION.SDK_INT < 29) {
            toast("双向音频需要 Android 10 及以上");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD);
            return;
        }
        askProjection();
    }

    /** 系统投音授权弹窗：给的是「允许采集手机播放的声音」的一次性令牌。 */
    private void askProjection() {
        try {
            MediaProjectionManager mpm =
                    (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ);
        } catch (Exception e) {
            toast("无法发起投音授权: " + e.getMessage());
        }
    }

    private void startUplink(int resultCode, Intent data) {
        Intent it = new Intent(this, UplinkService.class);
        it.setAction(UplinkService.ACTION_START);
        it.putExtra(UplinkService.EXTRA_HOST, host);
        it.putExtra(UplinkService.EXTRA_PORT, port);
        it.putExtra(UplinkService.EXTRA_CODE, resultCode);
        it.putExtra(UplinkService.EXTRA_DATA, data);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(it);
        } else {
            startService(it);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                askProjection();
            } else {
                toast("没有录音权限，采不到手机声音");
            }
        }
    }

    private void refreshUplink() {
        boolean on = UplinkService.active;
        btnUplink.setText(on ? "停止发送手机声音" : "让电脑听手机");
        btnUplink.setTextColor(on ? cDanger : cText);
        btnUplink.setBackground(shapeStroke(on ? tint(cDanger, 0.25f) : cBg, on ? cDanger : cLine, 14));
        if (on) {
            tvUp.setText(UplinkService.status + " · 帧 " + UplinkService.frames
                    + " · " + (UplinkService.bytes / 1024) + " KB"
                    + " · 电平 " + UplinkService.level + "%");
        } else if ("已停止".equals(UplinkService.status) || "未开始".equals(UplinkService.status)) {
            tvUp.setText("手机在放的声音，可以从电脑扬声器出来");
        } else {
            tvUp.setText(UplinkService.status);
        }
    }

    private void refreshStatus() {
        boolean active = AudioLinkService.active;
        refreshUplink();
        btnMain.setText(active ? "停止收听" : "开始收听");
        btnMain.setBackground(shape(active ? cDanger : cAccent, 23));

        if (host == null) {
            if (!connecting) {
                tvStats.setText("48 kHz · 立体声");
            }
        } else if (active) {
            tvStats.setText("48 kHz · 立体声 · 帧 " + AudioLinkService.frames
                    + " · " + (AudioLinkService.bytes / 1024) + " KB"
                    + " · 电平 " + AudioLinkService.level + "%");
        } else if (!connecting) {
            String hs = tvHero.getText().toString();
            if (!hs.contains("断开") && !hs.contains("未") && !hs.contains("没") && !hs.startsWith("正在")) {
                tvStats.setText("已就绪，点上面开始收听");
            }
        }
        levelBar.setProgress(active ? AudioLinkService.level : 0);
        if (active) {
            tvHero.setText("正在播放");
        } else if (host != null && !connecting) {
            String hs = tvHero.getText().toString();
            if (!hs.contains("断开") && !hs.contains("未") && !hs.contains("没") && !hs.startsWith("正在")) {
                tvHero.setText("准备就绪");
            }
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
        if (requestCode == REQ_PROJ) {
            if (resultCode == RESULT_OK && data != null) {
                if (host == null) {
                    toast("还没连上电脑");
                    autoConnect();
                    return;
                }
                startUplink(resultCode, data);
            } else {
                toast("未授权，采不到手机声音");
            }
            return;
        }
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
