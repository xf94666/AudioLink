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
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionConfig;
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
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.json.JSONObject;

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

    private static final int DLY_TOTAL = 0;   // 默认只显示全链路总时延
    private static final int DLY_DEVICE = 1;  // 只显示当前设备（手机）自身时延分项
    private static final int DLY_FULL = 2;    // 全过程分项 + 合计

    private final Handler ui = new Handler(Looper.getMainLooper());

    private volatile String host = null;
    private volatile int port = DEFAULT_PORT;
    private volatile String routeLabel = "";
    private volatile boolean connecting = false;
    private String deviceName = "";
    private String deviceId = "";
    private String pcName = "";
    private int mode = MODE_AUTO;
    private int pendingRecordFor = 0;   // 1=发送手机声音，2=按住说话
    private int delayMode = DLY_TOTAL;
    private String themeMode = "auto";
    private boolean autoReconnect = true;
    private int volSend = 100;   // 发送音量（手机→电脑）线性增益百分比，0~400
    private int volRecv = 100;   // 接收音量（电脑→手机）线性增益百分比，0~400
    private String bufferMode = "low";   // 传输模式：low 极速 / balanced 平衡 / stable 稳定
    private long lastBufferSetAt = 0;
    private boolean manualDisconnect = false;
    private boolean reconnecting = false;   // 连接掉线后正在自动重连：界面持续显示「连接已断开」
    private long seenAudioDrops = 0;
    private long seenUplinkDrops = 0;
    private boolean audioDropNotified = false;
    private boolean uplinkDropNotified = false;
    private long lastModeSetAt = 0;
    private long lastDelaySetAt = 0;

    /** 聊天页一轮连接内自己发出的消息/文件。 */
    private static class ChatItem {
        final boolean file;
        final String text;
        final String name;
        final long ts;
        int state; // 0=发送中，1=已发送，2=失败

        ChatItem(boolean file, String text, String name) {
            this.file = file;
            this.text = text;
            this.name = name;
            this.ts = System.currentTimeMillis();
        }
    }

    private final List<ChatItem> chatMine = new ArrayList<>();
    private List<Net.FileItem> chatIncoming = new ArrayList<>();
    private boolean chatLoading = false;

    private boolean night;
    private int cBg, cCard, cText, cDim, cAccent, cLine, cSoft, cOk, cWarn, cDanger, cOnAccent;

    private TextView tvChip, tvHero, tvSub, tvStats, tvUp, tvSendVol, tvRecvVol, tvHint, tvFiles, tvDev;
    private TextView tvThemeVal, tvDelayVal, tvAudioModeVal, tvAudioModeSetVal, tvAudioBufferVal, tvAudioBufferSetVal, tvAudioDelayVal, tvScanStat;
    private LinearLayout ovBar, audioStateBox;
    private ImageView ovIcon;
    private TextView tvOvTitle, tvOvSub, tvOvChip, tvOvRecv, tvOvSend, tvAudioState;
    private Button btnMain, btnFix, btnSend, btnUplink, btnVoice;
    private TextView tvVoice;
    private boolean paired = true;
    private boolean pairPending = false;
    private ImageView btnScan;
    private Switch swAutoReconnect;
    private ProgressBar levelBar;
    private EditText etText;
    private LinearLayout chipRow, llFiles, llDevices, contentHost;
    private View[] pages = new View[4];
    private ImageView[] tabs = new ImageView[4];
    private TextView[] chips = new TextView[4];
    private int tab = 0;
    private boolean scanningDevices = false;
    private boolean usbProbing = false, usbPresent = false;

    private boolean polling = false;
    private int tick = 0;
    /** 电脑端实时上报的上行缓冲排队毫秒数（来自 /api/hello 实测），-1 表示还没拿到。 */
    private volatile int uplinkPcBufMs = -1;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            if (++tick % 10 == 0) {
                checkAlive();
                if (host != null) {
                    sendHello();
                } else if (tab == 0) {
                    probeUsb();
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
        delayMode = getSharedPreferences(PREFS, MODE_PRIVATE).getInt("delay_view", DLY_TOTAL);
        if (delayMode < DLY_TOTAL || delayMode > DLY_FULL) delayMode = DLY_TOTAL;
        deviceName = getSharedPreferences(PREFS, MODE_PRIVATE).getString("devname", Build.MODEL);
        deviceId = getSharedPreferences(PREFS, MODE_PRIVATE).getString("did", "");
        if (deviceId.isEmpty()) {
            deviceId = UUID.randomUUID().toString();
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("did", deviceId).apply();
        }
        autoReconnect = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("autoreconnect", true);
        volSend = getSharedPreferences(PREFS, MODE_PRIVATE).getInt("vol_send", 100);
        volRecv = getSharedPreferences(PREFS, MODE_PRIVATE).getInt("vol_recv", 100);
        if (volSend < 0 || volSend > 400) volSend = 100;
        if (volRecv < 0 || volRecv > 400) volRecv = 100;
        bufferMode = AudioLinkService.normalizeBufferMode(
                getSharedPreferences(PREFS, MODE_PRIVATE).getString("audio_buffer", "low"));
        UplinkService.volume = volSend / 100f;
        AudioLinkService.volume = volRecv / 100f;
        AudioLinkService.setBufferMode(bufferMode);
        setContentView(buildUi());
        refreshStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        polling = true;
        ui.post(pollTask);
        if (tab == 0) {
            refreshDeviceList();
        }
        if (tab == 3 && tvThemeVal != null) {
            tvThemeVal.setText(themeLabel());
        }
        if (tab == 3) {
            updateModeLabels();
        }
    }

    @Override
    protected void onPause() {
        polling = false;
        super.onPause();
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
            cBg = Color.parseColor("#080C14");
            cCard = Color.parseColor("#111827");
            cText = Color.parseColor("#F3F6FC");
            cDim = Color.parseColor("#919EB5");
            cAccent = Color.parseColor("#6B8DFF");
            cLine = Color.parseColor("#222E44");
            cSoft = Color.parseColor("#1A2436");
            cOk = Color.parseColor("#34D399");
            cWarn = Color.parseColor("#FBBF24");
            cDanger = Color.parseColor("#F87171");
            cOnAccent = Color.WHITE;
        } else {
            cBg = Color.parseColor("#F3F5FA");
            cCard = Color.parseColor("#FFFFFF");
            cText = Color.parseColor("#111827");
            cDim = Color.parseColor("#6B7280");
            cAccent = Color.parseColor("#3B6EF6");
            cLine = Color.parseColor("#E5EAF2");
            cSoft = Color.parseColor("#F4F7FC");
            cOk = Color.parseColor("#10B981");
            cWarn = Color.parseColor("#F59E0B");
            cDanger = Color.parseColor("#EF4444");
            cOnAccent = Color.WHITE;
        }
        cAccent2 = night ? Color.parseColor("#A78BFA") : Color.parseColor("#7C5CFF");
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

    private GradientDrawable gradient(int c1, int c2, int radiusDp) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{c1, c2});
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private GradientDrawable accentGradient(int radiusDp) {
        return gradient(cAccent, mix(cAccent, cAccent2, 0.55f), radiusDp);
    }

    private int mix(int a, int b, float f) {
        return Color.rgb(
                (int) (Color.red(a) + (Color.red(b) - Color.red(a)) * f),
                (int) (Color.green(a) + (Color.green(b) - Color.green(a)) * f),
                (int) (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f));
    }

    private int cAccent2;

    private Typeface medium() {
        return Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    private Drawable iconDrawable(String name) {
        int id = getResources().getIdentifier("ic_al_" + name, "drawable", getPackageName());
        if (id == 0) {
            return null;
        }
        Drawable d = getResources().getDrawable(id, getTheme());
        return d == null ? null : d.mutate();
    }

    private ImageView iconView(String name, int color, int boxDp, int iconDp) {
        ImageView v = new ImageView(this);
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        v.setImageDrawable(iconDrawable(name));
        v.setColorFilter(color);
        int pad = Math.max(0, (boxDp - iconDp) / 2);
        v.setPadding(dp(pad), dp(pad), dp(pad), dp(pad));
        return v;
    }

    private ImageView iconButton(String name, int color, int bg, int wDp, int hDp, int iconDp) {
        ImageView v = iconView(name, color, Math.min(wDp, hDp), iconDp);
        v.setBackground(bg == cAccent ? accentGradient(16) : shape(bg, 16));
        v.setClickable(true);
        v.setFocusable(true);
        return v;
    }

// ------------------------------------------------------------------ UI
    private View buildUi() {
        FrameLayout rootFrame = new FrameLayout(this);
        GradientDrawable pageBg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{cBg, mix(cBg, cAccent, 0.06f)});
        rootFrame.setBackground(pageBg);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        rootFrame.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int contentW = Math.min(screenW - dp(24), dp(760));
        if (contentW < dp(240)) {
            contentW = Math.max(dp(220), screenW - dp(16));
        }

        // 顶部品牌栏
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                contentW, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.topMargin = dp(12);
        hlp.bottomMargin = dp(10);
        column.addView(header, hlp);

        TextView logo = new TextView(this);
        logo.setText("A");
        logo.setTextColor(Color.WHITE);
        logo.setTextSize(18);
        logo.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        logo.setGravity(Gravity.CENTER);
        logo.setIncludeFontPadding(false);
        logo.setBackground(accentGradient(13));
        logo.setElevation(dp(2));
        header.addView(logo, new LinearLayout.LayoutParams(dp(38), dp(38)));

        LinearLayout brandText = new LinearLayout(this);
        brandText.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams btlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        btlp.leftMargin = dp(11);
        header.addView(brandText, btlp);

        TextView brand = new TextView(this);
        brand.setText("AudioLink");
        brand.setTextColor(cText);
        brand.setTextSize(16.5f);
        brand.setTypeface(medium());
        brand.setIncludeFontPadding(false);
        brandText.addView(brand);

        TextView slogan = new TextView(this);
        slogan.setText("声音互传");
        slogan.setTextColor(cDim);
        slogan.setTextSize(10.5f);
        slogan.setIncludeFontPadding(false);
        slogan.setPadding(0, dp(3), 0, 0);
        brandText.addView(slogan);

        TextView badge = new TextView(this);
        badge.setText("本地");
        badge.setTextColor(cDim);
        badge.setTextSize(9.5f);
        badge.setTypeface(medium());
        badge.setPadding(dp(9), dp(4), dp(9), dp(4));
        badge.setBackground(shapeStroke(cCard, cLine, 12));
        header.addView(badge);

        // 顶部胶囊标签栏
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackground(shapeStroke(cCard, cLine, 18));
        tabBar.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabBar.setElevation(dp(1));
        LinearLayout.LayoutParams tblp = new LinearLayout.LayoutParams(
                contentW, ViewGroup.LayoutParams.WRAP_CONTENT);
        tblp.gravity = Gravity.CENTER_HORIZONTAL;
        column.addView(tabBar, tblp);

        // 全局连接总览（音频/消息/设置页顶部固定显示；连接页用大主卡，不重复）
        buildOverviewBar(column, contentW);

        String[] tabIcons = {"connect", "audio", "chat", "settings"};
        String[] tabNames = {"连接", "音频", "消息", "设置"};
        tabs = new ImageView[4];
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            ImageView tab = iconView(tabIcons[i], cDim, 40, 23);
            tab.setContentDescription(tabNames[i]);
            tab.setClickable(true);
            tab.setFocusable(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1f);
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
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        column.addView(scroll, slp);

        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setGravity(Gravity.CENTER_HORIZONTAL);
        shell.setPadding(0, dp(14), 0, dp(88));
        scroll.addView(shell, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        contentHost = new LinearLayout(this);
        contentHost.setOrientation(LinearLayout.VERTICAL);
        contentHost.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams chlp = new LinearLayout.LayoutParams(
                contentW, ViewGroup.LayoutParams.WRAP_CONTENT);
        shell.addView(contentHost, chlp);

        pages = new View[4];
        pages[0] = buildConnectPage();
        pages[1] = buildAudioPage();
        pages[2] = buildChatPage();
        pages[3] = buildSettingsPage();
        for (View p : pages) {
            contentHost.addView(p);
        }

        tab = getSharedPreferences(PREFS, MODE_PRIVATE).getInt("tab", 0);
        if (tab < 0 || tab > 3) {
            tab = 0;
        }
        switchTab(tab);
        return rootFrame;
    }

    private TextView overviewPill() {
        TextView t = new TextView(this);
        t.setTextSize(10.5f);
        t.setTypeface(medium());
        t.setGravity(Gravity.CENTER);
        t.setIncludeFontPadding(false);
        t.setSingleLine(true);
        t.setPadding(dp(6), dp(7), dp(6), dp(7));
        return t;
    }

    private void buildOverviewBar(LinearLayout parent, int contentW) {
        ovBar = new LinearLayout(this);
        ovBar.setOrientation(LinearLayout.VERTICAL);
        ovBar.setBackground(shapeStroke(cCard, cLine, 18));
        ovBar.setPadding(dp(13), dp(11), dp(13), dp(11));
        ovBar.setElevation(dp(1));
        ovBar.setClickable(true);
        ovBar.setFocusable(true);
        ovBar.setOnClickListener(v -> {
            if (tab != 0) switchTab(0);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                contentW, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        lp.topMargin = dp(10);
        parent.addView(ovBar, lp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ovBar.addView(top);

        ovIcon = iconView("pc", cDim, 36, 22);
        ovIcon.setBackground(shape(tint(cDim, 0.12f), 11));
        top.addView(ovIcon, new LinearLayout.LayoutParams(dp(36), dp(36)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(10);
        top.addView(texts, tlp);

        tvOvTitle = new TextView(this);
        tvOvTitle.setText("未连接电脑");
        tvOvTitle.setTextColor(cText);
        tvOvTitle.setTextSize(14.5f);
        tvOvTitle.setTypeface(medium());
        tvOvTitle.setIncludeFontPadding(false);
        tvOvTitle.setSingleLine(true);
        texts.addView(tvOvTitle);

        tvOvSub = new TextView(this);
        tvOvSub.setText("点这里前往「连接」页选择电脑");
        tvOvSub.setTextColor(cDim);
        tvOvSub.setTextSize(10.5f);
        tvOvSub.setIncludeFontPadding(false);
        tvOvSub.setPadding(0, dp(3), 0, 0);
        tvOvSub.setSingleLine(true);
        texts.addView(tvOvSub);

        tvOvChip = new TextView(this);
        tvOvChip.setText("未连接");
        tvOvChip.setTextSize(10);
        tvOvChip.setTypeface(medium());
        tvOvChip.setPadding(dp(9), dp(4), dp(9), dp(4));
        top.addView(tvOvChip);

        LinearLayout pills = new LinearLayout(this);
        pills.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(8);
        ovBar.addView(pills, plp);

        tvOvRecv = overviewPill();
        tvOvSend = overviewPill();
        pills.addView(tvOvRecv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams p2 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        p2.leftMargin = dp(8);
        pills.addView(tvOvSend, p2);
    }

    private String deviceLabel() {
        if (host == null) return "";
        return (pcName == null || pcName.isEmpty() ? "" : pcName + " · ") + host + ":" + port;
    }

    private void styleOverviewPill(TextView t, String text, int color, boolean on) {
        if (t == null) return;
        t.setText(text);
        t.setTextColor(on ? color : cDim);
        t.setBackground(shape(tint(on ? color : cDim, on ? 0.14f : 0.08f), 10));
    }

    /** 刷新页面顶部的全局连接总览：连接对象 + 接收/发送两条链路状态。 */
    private void updateOverviewBar(boolean active, boolean audioConn, boolean upOn, boolean upConn) {
        if (ovBar == null) return;
        boolean degraded = host != null && !reconnecting && !connecting
                && ((active && !audioConn) || (upOn && !upConn));
        int color;
        final String title, sub, chip;
        if (reconnecting) {
            color = cWarn;
            title = "连接已断开 · 正在重连…";
            sub = "电脑端恢复后会自动重新连接";
            chip = "已断开";
        } else if (connecting || host == null) {
            color = connecting ? cWarn : cDanger;
            title = connecting ? "正在搜索电脑…" : "未连接电脑";
            sub = connecting ? "正在查找同一网络 / USB 上的电脑" : "点这里前往「连接」页选择电脑";
            chip = "未连接";
        } else if (degraded) {
            color = cWarn;
            title = "连接正常 · 音频重连中";
            sub = deviceLabel();
            chip = "重连中";
        } else {
            color = cOk;
            title = "已连接 · " + routeLabel;
            sub = deviceLabel();
            chip = "已连接";
        }
        ovBar.setBackground(shapeStroke(mix(cCard, color, 0.08f), tint(color, 0.48f), 18));
        ovIcon.setColorFilter(color);
        ovIcon.setBackground(shape(tint(color, 0.14f), 11));
        tvOvTitle.setText(title);
        tvOvTitle.setTextColor(host != null && !reconnecting && !connecting && !degraded ? cOk : color);
        tvOvSub.setText(sub);
        tvOvChip.setText(chip);
        tvOvChip.setTextColor(color);
        tvOvChip.setBackground(shape(tint(color, 0.15f), 12));

        if (active) {
            styleOverviewPill(tvOvRecv, audioConn ? "接收 · 正在播放" : "接收 · 已断开", audioConn ? cOk : cWarn, true);
        } else {
            styleOverviewPill(tvOvRecv, "接收 · 未开启", cDim, false);
        }
        if (upOn) {
            styleOverviewPill(tvOvSend, upConn ? "发送 · 正在发送" : "发送 · 已断开", upConn ? cOk : cWarn, true);
        } else {
            styleOverviewPill(tvOvSend, "发送 · 未开启", cDim, false);
        }
    }

    // ------------------------------------------------------------------ 连接页
    private View buildConnectPage() {
        boolean wide = getResources().getConfiguration().screenWidthDp >= 600;
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        if (wide) {
            LinearLayout cols = new LinearLayout(this);
            cols.setOrientation(LinearLayout.HORIZONTAL);
            page.addView(cols, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout left = new LinearLayout(this);
            left.setOrientation(LinearLayout.VERTICAL);
            cols.addView(left, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            LinearLayout right = new LinearLayout(this);
            right.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            rlp.leftMargin = dp(12);
            cols.addView(right, rlp);

            buildHeroBlock(left);
            buildConnBlock(left);
            buildDevicesBlock(right);
        } else {
            buildHeroBlock(page);
            buildConnBlock(page);
            buildDevicesBlock(page);
        }
        return page;
    }

    // ------------------------------------------------------------------ 音频页
    private View buildAudioPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        pageTitle(page, "音频", "播放与接收");

        buildAudioBlock(page);
        buildVoiceBlock(page);

        LinearLayout modeCard = card(page, 20);
        modeCard.addView(label("设置"));
        tvAudioBufferVal = row(modeCard, "audio", "音频模式", "极速低延迟 / 平衡 / 稳定不断音 · 双端同步", bufferModeLabel(), cAccent,
                true, v -> chooseBufferMode());
        addDivider(modeCard);
        tvAudioDelayVal = row(modeCard, "delay", "时延显示", "默认只显示总时延", delayModeLabel(), cAccent,
                true, v -> chooseDelayView());
        return page;
    }

    private void buildHeroBlock(LinearLayout parent) {
        // 状态主卡
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable heroBg = gradient(mix(cCard, cAccent, 0.16f),
                mix(cCard, cAccent2, 0.12f), 22);
        heroBg.setStroke(dp(1), tint(cAccent, 0.26f));
        hero.setBackground(heroBg);
        hero.setPadding(dp(15), dp(15), dp(15), dp(15));
        hero.setElevation(dp(1));
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hp.bottomMargin = dp(12);
        parent.addView(hero, hp);

        ImageView heroIcon = iconView("connect", Color.WHITE, 44, 24);
        heroIcon.setBackground(accentGradient(14));
        hero.addView(heroIcon, new LinearLayout.LayoutParams(dp(44), dp(44)));

        LinearLayout heroText = new LinearLayout(this);
        heroText.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams htlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        htlp.leftMargin = dp(12);
        hero.addView(heroText, htlp);

        tvHero = new TextView(this);
        tvHero.setText("未连接");
        tvHero.setTextColor(cText);
        tvHero.setTextSize(18);
        tvHero.setTypeface(medium());
        tvHero.setIncludeFontPadding(false);
        tvHero.setLineSpacing(0, 1.05f);
        heroText.addView(tvHero);

        tvSub = new TextView(this);
        tvSub.setText("选择电脑连接");
        tvSub.setTextColor(cDim);
        tvSub.setTextSize(11);
        tvSub.setIncludeFontPadding(false);
        tvSub.setPadding(0, dp(4), 0, 0);
        heroText.addView(tvSub);

        tvChip = new TextView(this);
        tvChip.setText("未连接");
        tvChip.setTextSize(10);
        tvChip.setTextColor(cWarn);
        tvChip.setTypeface(medium());
        tvChip.setPadding(dp(9), dp(4), dp(9), dp(4));
        tvChip.setBackground(shape(tint(cWarn, 0.14f), 12));
        hero.addView(tvChip);
    }

    private void buildAudioBlock(LinearLayout parent) {
        LinearLayout audioCard = card(parent, 20);

        // 顶部大状态条：未连接白/红，已连接绿；接收/发送/重连状态一眼可见
        audioStateBox = new LinearLayout(this);
        audioStateBox.setOrientation(LinearLayout.VERTICAL);
        audioStateBox.setBackground(shapeStroke(cCard, tint(cDanger, 0.4f), 16));
        audioStateBox.setPadding(dp(13), dp(11), dp(13), dp(11));
        LinearLayout.LayoutParams aslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        aslp.bottomMargin = dp(10);
        audioCard.addView(audioStateBox, aslp);

        tvAudioState = new TextView(this);
        tvAudioState.setText("未连接电脑");
        tvAudioState.setTextColor(cDanger);
        tvAudioState.setTextSize(15f);
        tvAudioState.setTypeface(medium());
        tvAudioState.setIncludeFontPadding(false);
        audioStateBox.addView(tvAudioState);

        tvStats = new TextView(this);
        tvStats.setText("请先在「连接」页连接电脑");
        tvStats.setTextColor(cDim);
        tvStats.setTextSize(10.5f);
        tvStats.setIncludeFontPadding(false);
        tvStats.setPadding(0, dp(5), 0, 0);
        audioStateBox.addView(tvStats);

        tvUp = new TextView(this);
        tvUp.setText("");
        tvUp.setTextColor(cDim);
        tvUp.setTextSize(10.5f);
        tvUp.setIncludeFontPadding(false);
        tvUp.setVisibility(View.GONE);
        tvUp.setPadding(0, dp(3), 0, 0);
        audioStateBox.addView(tvUp);

        audioCard.addView(label("接收 / 发送"));

        // 接收 / 发送 两个音频按钮
        LinearLayout audioRow = new LinearLayout(this);
        audioRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams arlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arlp.topMargin = dp(4);
        audioCard.addView(audioRow, arlp);

        btnMain = new Button(this);
        btnMain.setText("接收");
        btnMain.setTextSize(14.5f);
        btnMain.setTextColor(cOnAccent);
        btnMain.setTypeface(medium());
        btnMain.setLetterSpacing(0.03f);
        btnMain.setBackground(accentGradient(25));
        btnMain.setStateListAnimator(null);
        btnMain.setElevation(dp(2));
        btnMain.setOnClickListener(v -> toggleAudio());
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        audioRow.addView(btnMain, bp);

        btnUplink = new Button(this);
        btnUplink.setText("发送");
        btnUplink.setTextSize(14.5f);
        btnUplink.setTextColor(cOnAccent);
        btnUplink.setTypeface(medium());
        btnUplink.setLetterSpacing(0.03f);
        btnUplink.setBackground(accentGradient(25));
        btnUplink.setStateListAnimator(null);
        btnUplink.setElevation(dp(2));
        btnUplink.setOnClickListener(v -> toggleUplink());
        LinearLayout.LayoutParams uplp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        uplp.leftMargin = dp(8);
        audioRow.addView(btnUplink, uplp);

        levelBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        levelBar.setMax(100);
        levelBar.setProgress(0);
        levelBar.setProgressTintList(android.content.res.ColorStateList.valueOf(cAccent));
        levelBar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(cSoft));
        LinearLayout.LayoutParams lbp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(4));
        lbp.topMargin = dp(10);
        audioCard.addView(levelBar, lbp);

        // 两路独立音量：发送（手机→电脑）和接收（电脑→手机）互不影响，可同时生效
        addDivider(audioCard);
        tvSendVol = volumeSlider(audioCard, "发送音量（手机 → 电脑）", volSend, v -> {
            volSend = v;
            UplinkService.volume = v / 100f;
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt("vol_send", v).apply();
        });
        tvRecvVol = volumeSlider(audioCard, "接收音量（电脑 → 手机）", volRecv, v -> {
            volRecv = v;
            AudioLinkService.volume = v / 100f;
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt("vol_recv", v).apply();
        });
        TextView volNote = new TextView(this);
        volNote.setText("按 dB 均匀调节：0 dB 为原始音量，+6 dB 约 200%，+12 dB 约 400%；往左可衰减到静音。");
        volNote.setTextColor(cDim);
        volNote.setTextSize(10.5f);
        volNote.setIncludeFontPadding(false);
        volNote.setPadding(0, dp(6), 0, 0);
        audioCard.addView(volNote);
    }

    /** 把音量百分比（0~400，100=0dB）换算成 dB 滑条进度（0=静音，1=-40dB，401=0dB，521=+12dB）。 */
    private int volProgressFromPct(int pct) {
        if (pct <= 0) return 0;
        double db = 20.0 * Math.log10(Math.max(1, pct) / 100.0);
        int prog = (int) Math.round((db + 40.0) * 10.0) + 1;
        return Math.max(1, Math.min(521, prog));
    }

    /** 把 dB 滑条进度换算回线性增益百分比（0~400），供音频服务使用。 */
    private int volPctFromProgress(int progress) {
        if (progress <= 0) return 0;
        if (progress >= 521) return 400;
        double db = -40.0 + (progress - 1) * 0.1;
        double gain = Math.pow(10.0, db / 20.0);
        return Math.max(0, Math.min(400, (int) Math.round(gain * 100.0)));
    }

    private String volDbLabel(int progress) {
        if (progress <= 0) return "静音";
        double db = -40.0 + (progress - 1) * 0.1;
        if (Math.abs(db) < 0.05) return "0 dB";
        return (db > 0 ? "+" : "") + String.format(java.util.Locale.US, "%.1f dB", db);
    }

    /** 一行标题 + dB 数值 + 滑条（按 dB 均匀调节，0 dB=原始音量，最高约 +12 dB≈400%）。 */
    private TextView volumeSlider(LinearLayout parent, String title, int initial,
                                  java.util.function.IntConsumer onChange) {
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(10);
        parent.addView(head, hlp);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(cText);
        t.setTextSize(12.5f);
        t.setTypeface(medium());
        t.setIncludeFontPadding(false);
        head.addView(t, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView val = new TextView(this);
        final int initProg = volProgressFromPct(initial);
        val.setText(volDbLabel(initProg));
        val.setTextColor(cAccent);
        val.setTextSize(11.5f);
        val.setTypeface(medium());
        val.setIncludeFontPadding(false);
        head.addView(val);

        SeekBar sb = new SeekBar(this);
        sb.setMax(521);
        sb.setProgress(initProg);
        sb.setProgressTintList(android.content.res.ColorStateList.valueOf(cAccent));
        sb.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(cSoft));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(2);
        parent.addView(sb, slp);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                val.setText(volDbLabel(progress));
                if (fromUser) {
                    onChange.accept(volPctFromProgress(progress));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        return val;
    }

    /** 语音输入：按住手机说话，电脑端像麦克风一样收到声音并自动按下语音输入快捷键。 */
    private void buildVoiceBlock(LinearLayout parent) {
        LinearLayout voiceCard = card(parent, 20);
        voiceCard.addView(label("语音输入（对电脑说话）"));

        btnVoice = new Button(this);
        btnVoice.setText("按住说话");
        btnVoice.setTextSize(15f);
        btnVoice.setTextColor(cOnAccent);
        btnVoice.setTypeface(medium());
        btnVoice.setLetterSpacing(0.03f);
        btnVoice.setBackground(accentGradient(25));
        btnVoice.setStateListAnimator(null);
        btnVoice.setElevation(dp(2));
        btnVoice.setOnTouchListener((v, ev) -> {
            int a = ev.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                startVoice();
                return true;
            }
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                stopVoice();
                return true;
            }
            return true;
        });
        LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        vp.topMargin = dp(4);
        voiceCard.addView(btnVoice, vp);

        tvVoice = new TextView(this);
        tvVoice.setText("按住说话，电脑端自动开始语音输入");
        tvVoice.setTextColor(cDim);
        tvVoice.setTextSize(10.5f);
        tvVoice.setIncludeFontPadding(false);
        tvVoice.setPadding(0, dp(8), 0, 0);
        voiceCard.addView(tvVoice);
    }

    private void buildConnBlock(LinearLayout parent) {
        // 连接方式卡片
        LinearLayout connCard = card(parent, 20);
        connCard.addView(label("连接"));

        chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams crp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        crp.topMargin = dp(7);
        connCard.addView(chipRow, crp);
        for (int i = 0; i < MODE_NAMES.length; i++) {
            final int m = i;
            TextView chip = new TextView(this);
            chip.setText(MODE_NAMES[i]);
            chip.setTextSize(11);
            chip.setTypeface(medium());
            chip.setGravity(Gravity.CENTER);
            chip.setIncludeFontPadding(false);
            chip.setPadding(0, 0, 0, 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(34), 1f);
            if (i > 0) {
                lp.leftMargin = dp(6);
            }
            chipRow.addView(chip, lp);
            chip.setOnClickListener(v -> pickMode(m));
            chips[i] = chip;
        }
        paintChips();

        LinearLayout actRow = new LinearLayout(this);
        actRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams arp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arp.topMargin = dp(9);
        connCard.addView(actRow, arp);

        Button switchPc = pill("扫描电脑", cSoft);
        switchPc.setTextColor(cText);
        switchPc.setTextSize(11.5f);
        switchPc.setOnClickListener(v -> refreshDeviceList());
        LinearLayout.LayoutParams swlp = new LinearLayout.LayoutParams(0, dp(34), 1f);
        actRow.addView(switchPc, swlp);

        Button manual = pill("手动", cSoft);
        manual.setTextColor(cText);
        manual.setTextSize(11.5f);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, dp(34), 1f);
        mlp.leftMargin = dp(8);
        actRow.addView(manual, mlp);
        manual.setOnClickListener(v -> showManualDialog());

        LinearLayout hintRow = new LinearLayout(this);
        hintRow.setOrientation(LinearLayout.HORIZONTAL);
        hintRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hrp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hrp.topMargin = dp(7);
        connCard.addView(hintRow, hrp);

        tvHint = new TextView(this);
        tvHint.setText("");
        tvHint.setTextColor(cDim);
        tvHint.setTextSize(10.5f);
        tvHint.setIncludeFontPadding(false);
        hintRow.addView(tvHint, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        btnFix = pill("开启", cAccent);
        btnFix.setTextSize(11);
        btnFix.setVisibility(View.GONE);
        btnFix.setOnClickListener(v -> openTetherSettings());
        hintRow.addView(btnFix);
    }

    private void buildDevicesBlock(LinearLayout parent) {
        // 可用电脑列表
        LinearLayout listHead = new LinearLayout(this);
        listHead.setOrientation(LinearLayout.HORIZONTAL);
        listHead.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lhlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lhlp.topMargin = dp(1);
        lhlp.bottomMargin = dp(2);
        parent.addView(listHead, lhlp);

        tvScanStat = new TextView(this);
        tvScanStat.setText("电脑");
        tvScanStat.setTextColor(cDim);
        tvScanStat.setTextSize(11);
        tvScanStat.setTypeface(medium());
        tvScanStat.setLetterSpacing(0.05f);
        listHead.addView(tvScanStat, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        btnScan = iconButton("sync", cDim, cSoft, 36, 32, 16);
        btnScan.setContentDescription("刷新");
        btnScan.setOnClickListener(v -> refreshDeviceList());
        listHead.addView(btnScan, new LinearLayout.LayoutParams(dp(36), dp(32)));

        llDevices = new LinearLayout(this);
        llDevices.setOrientation(LinearLayout.VERTICAL);
        parent.addView(llDevices);
    }

    private void pageTitle(LinearLayout page, String title, String sub) {
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(cText);
        t.setTextSize(17);
        t.setTypeface(medium());
        t.setIncludeFontPadding(false);
        t.setPadding(dp(2), dp(2), 0, 0);
        page.addView(t);

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(cDim);
        s.setTextSize(10.5f);
        s.setIncludeFontPadding(false);
        s.setPadding(dp(2), dp(4), 0, dp(10));
        page.addView(s);
    }

    // ------------------------------------------------------------------ 消息页（文字 + 文件，聊天对话框样式）
    private View buildChatPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        pageTitle(page, "消息", "文字与文件");

        LinearLayout chatCard = card(page, 20);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        chatCard.addView(head);

        tvFiles = new TextView(this);
        tvFiles.setTextColor(cDim);
        tvFiles.setTextSize(10.5f);
        tvFiles.setIncludeFontPadding(false);
        tvFiles.setText("未连接");
        head.addView(tvFiles, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView refresh = iconButton("sync", cText, cSoft, 36, 30, 16);
        refresh.setContentDescription("刷新电脑发来的文件");
        refresh.setOnClickListener(v -> refreshFiles());
        head.addView(refresh, new LinearLayout.LayoutParams(dp(36), dp(30)));

        llFiles = new LinearLayout(this);
        llFiles.setOrientation(LinearLayout.VERTICAL);
        llFiles.setPadding(0, dp(6), 0, dp(2));
        chatCard.addView(llFiles);
        renderChat();

        LinearLayout composer = card(page, 20);
        LinearLayout inputRow = new LinearLayout(this);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.BOTTOM | Gravity.CENTER_VERTICAL);
        composer.addView(inputRow);

        ImageView attach = iconButton("add", cAccent, cSoft, 40, 40, 18);
        attach.setContentDescription("发送文件");
        attach.setOnClickListener(v -> pickFile());
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(dp(40), dp(40));
        inputRow.addView(attach, alp);

        etText = new EditText(this);
        etText.setHint("发消息或文件…");
        etText.setHintTextColor(cDim);
        etText.setTextColor(cText);
        etText.setTextSize(12.5f);
        etText.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        etText.setMinLines(1);
        etText.setMaxLines(4);
        etText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etText.setBackground(shapeStroke(cSoft, cLine, 16));
        etText.setPadding(dp(12), dp(9), dp(12), dp(9));
        LinearLayout.LayoutParams etp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        etp.leftMargin = dp(8);
        etp.rightMargin = dp(8);
        inputRow.addView(etText, etp);

        btnSend = pill("发送", cAccent);
        btnSend.setTextSize(12);
        btnSend.setOnClickListener(v -> sendText());
        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(dp(64), dp(40));
        inputRow.addView(btnSend, sblp);

        TextView tip = new TextView(this);
        tip.setText("消息和文件会出现在一轮对话里，电脑发来的文件会实时同步");
        tip.setTextColor(cDim);
        tip.setTextSize(10.5f);
        tip.setPadding(dp(4), dp(2), dp(4), 0);
        page.addView(tip);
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
        GradientDrawable hg = gradient(mix(cAccent, cBg, 0.18f),
                mix(cAccent2, cBg, 0.22f), 22);
        hero.setBackground(hg);
        hero.setElevation(dp(2));
        hero.setPadding(dp(16), dp(16), dp(16), dp(16));
        page.addView(hero);

        ImageView heroIcon = iconView("settings", Color.WHITE, 42, 22);
        heroIcon.setBackground(shape(0x33FFFFFF, 13));
        hero.addView(heroIcon, new LinearLayout.LayoutParams(dp(42), dp(42)));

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
        heroSub.setText("外观 · 音频 · 连接 · 权限");
        heroSub.setTextColor(0xCCFFFFFF);
        heroSub.setTextSize(10.5f);
        heroSub.setIncludeFontPadding(false);
        heroSub.setPadding(0, dp(3), 0, 0);
        heroText.addView(heroSub);

        // 外观
        LinearLayout look = card(page, 20);
        look.addView(label("外观"));
        tvThemeVal = row(look, "theme", "主题", "系统 / 浅 / 深", themeLabel(), cAccent,
                true, v -> chooseTheme());
        addDivider(look);
        tvDev = row(look, "edit", "设备名", "电脑端显示", deviceName, cDim,
                true, v -> renameDevice());
        addDivider(look);
        tvDelayVal = row(look, "delay", "时延显示", "默认只显示最关键的合计", delayModeLabel(), cAccent,
                true, v -> chooseDelayView());

        // 连接
        LinearLayout conn = card(page, 20);
        conn.addView(label("连接"));
        LinearLayout autoRow = settingRow(conn, "sync", "自动重连", "断线后自动重连");
        swAutoReconnect = new Switch(this);
        swAutoReconnect.setChecked(autoReconnect);
        swAutoReconnect.setPadding(0, 0, 0, 0);
        autoRow.addView(swAutoReconnect);
        swAutoReconnect.setOnCheckedChangeListener((b, checked) -> {
            autoReconnect = checked;
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("autoreconnect", checked).apply();
        });
        addDivider(conn);
        tvAudioBufferSetVal = row(conn, "audio", "音频模式", "极速 30ms / 平衡 150ms / 稳定 300ms · 双端同步", bufferModeLabel(), cAccent,
                true, v -> chooseBufferMode());
        addDivider(conn);
        row(conn, "battery", "后台保活", "电池优化", "", cDim,
                true, v -> openSystem("android.settings.IGNORE_BATTERY_OPTIMIZATION_SETTINGS"));
        addDivider(conn);
        row(conn, "connect", "链路", MODE_NAMES[mode], "", cDim,
                true, v -> switchTab(0));

        // 权限与授权
        LinearLayout perms = card(page, 20);
        perms.addView(label("权限与授权"));
        row(perms, "warning", "权限助手", "连接/发送/说话无法使用时点这里检查", "", cAccent,
                true, v -> showPermissionDialog());
        addDivider(perms);
        row(perms, "usb", "USB 网络共享", "普通 USB 免调试 · 自动走 UDP", "", cDim,
                true, v -> openTetherSettings());
        addDivider(perms);
        row(perms, "cast", "投音授权", "系统弹窗授权", "", cDim,
                true, v -> toast("点「发送」开启并允许投音"));

        // 关于
        LinearLayout about = card(page, 20);
        about.addView(label("关于"));
        row(about, "sync", "检查更新", "当前 v" + currentVersion(), "", cDim,
                true, v -> checkUpdate());
        addDivider(about);
        row(about, "info", "关于项目", "打开 GitHub 页面", "", cAccent,
                true, v -> openGithub());
        addDivider(about);
        row(about, "info", "AudioLink", "声音互传", "v" + currentVersion(), cDim, false, null);
        return page;
    }

    private String themeLabel() {
        return "dark".equals(themeMode) ? "深色" : ("light".equals(themeMode) ? "浅色" : "跟随系统");
    }

    private String delayModeLabel() {
        if (delayMode == DLY_DEVICE) return "本机时延";
        if (delayMode == DLY_FULL) return "完整分项";
        return "总时延";
    }

    private String delayModeValue() {
        if (delayMode == DLY_DEVICE) return "device";
        if (delayMode == DLY_FULL) return "full";
        return "total";
    }

    private int delayModeFromValue(String v) {
        if ("device".equals(v)) return DLY_DEVICE;
        if ("full".equals(v)) return DLY_FULL;
        return DLY_TOTAL;
    }

    private String audioModeLabel() {
        String m = AudioLinkService.serverAudioMode;
        if ("fast".equals(m) || "ultra".equals(m)) return "极速模式";
        return "普通模式";
    }

    private String bufferModeLabel() {
        if ("stable".equals(bufferMode)) return "稳定";
        if ("balanced".equals(bufferMode)) return "平衡";
        return "极速";
    }

    private void updateModeLabels() {
        if (tvDelayVal != null) tvDelayVal.setText(delayModeLabel());
        if (tvAudioDelayVal != null) tvAudioDelayVal.setText(delayModeLabel());
        if (tvAudioModeVal != null) tvAudioModeVal.setText(audioModeLabel());
        if (tvAudioModeSetVal != null) tvAudioModeSetVal.setText(audioModeLabel());
        if (tvAudioBufferVal != null) tvAudioBufferVal.setText(bufferModeLabel());
        if (tvAudioBufferSetVal != null) tvAudioBufferSetVal.setText(bufferModeLabel());
    }

    /** 电脑端或其它端改了播放缓冲模式时，同步到本机并立即调整本地预缓冲。 */
    private void applyRemoteBuffer(String mode) {
        if (mode == null || mode.isEmpty()) return;
        String m = AudioLinkService.normalizeBufferMode(mode);
        if (m.equals(bufferMode) || System.currentTimeMillis() - lastBufferSetAt <= 1500) {
            return;
        }
        bufferMode = m;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("audio_buffer", m).apply();
        AudioLinkService.setBufferMode(m);
        updateModeLabels();
        refreshStatus();
    }

    /** 电脑端改动了音频模式或延迟显示模式时，同步到手机端设置与界面。 */
    private void applyRemoteModes(String am, String dv) {
        boolean changed = false;
        long now = System.currentTimeMillis();
        if (am != null && !am.isEmpty() && now - lastModeSetAt > 1500
                && !am.equals(AudioLinkService.serverAudioMode)) {
            AudioLinkService.serverAudioMode = am;
            changed = true;
        }
        if (dv != null && !dv.isEmpty() && now - lastDelaySetAt > 1500) {
            AudioLinkService.serverDelayView = dv;
            int dm = delayModeFromValue(dv);
            if (dm != delayMode) {
                delayMode = dm;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt("delay_view", delayMode).apply();
                changed = true;
            }
        }
        if (changed) {
            updateModeLabels();
            refreshStatus();
        }
    }

    private interface JsonCallback {
        void done(JSONObject resp, Exception err);
    }

    private void postJson(final String path, final JSONObject body, final JsonCallback cb) {
        final String h = host;
        if (h == null) {
            cb.done(null, new Exception("未连接"));
            return;
        }
        final int p = port;
        new Thread(() -> {
            HttpURLConnection c = null;
            Exception err = null;
            JSONObject resp = null;
            try {
                URL url = new URL("http://" + h + ":" + p + path);
                c = (HttpURLConnection) url.openConnection();
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setConnectTimeout(4000);
                c.setReadTimeout(6000);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(bytes);
                }
                int code = c.getResponseCode();
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                String s = "";
                if (in != null) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[2048];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        bo.write(buf, 0, n);
                    }
                    in.close();
                    s = bo.toString("UTF-8");
                }
                if (code != 200) {
                    throw new Exception(s.isEmpty() ? ("HTTP " + code) : s);
                }
                resp = s.isEmpty() ? new JSONObject() : new JSONObject(s);
            } catch (Exception e) {
                err = e;
            } finally {
                if (c != null) {
                    c.disconnect();
                }
            }
            final JSONObject fr = resp;
            final Exception fe = err;
            ui.post(() -> cb.done(fr, fe));
        }).start();
    }

    private void chooseDelayView() {
        final String[] names = {"总时延（只显示全链路合计）", "本机时延（仅当前设备）", "完整分项（各部分 + 合计）"};
        new AlertDialog.Builder(this, dialogTheme())
                .setTitle("时延显示")
                .setSingleChoiceItems(names, delayMode, (d, which) -> {
                    d.dismiss();
                    delayMode = which;
                    lastDelaySetAt = System.currentTimeMillis();
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt("delay_view", delayMode).apply();
                    AudioLinkService.serverDelayView = delayModeValue();
                    updateModeLabels();
                    refreshStatus();
                    if (host != null) {
                        try {
                            postJson("/api/latency_view", new JSONObject().put("view", delayModeValue()),
                                    (resp, err) -> {
                                        if (err == null && resp != null) {
                                            AudioLinkService.serverDelayView = resp.optString("latency_view", delayModeValue());
                                        }
                                    });
                        } catch (Exception ignored) {
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void chooseAudioMode() {
        if (host == null) {
            toast("先连接电脑");
            return;
        }
        final String[] values = {"fast", "normal"};
        final String[] names = {"极速模式（5ms，延迟更低）", "普通模式（10ms，默认）"};
        int cur = 1;
        String m = AudioLinkService.serverAudioMode;
        if ("fast".equals(m) || "ultra".equals(m)) cur = 0;
        new AlertDialog.Builder(this, dialogTheme())
                .setTitle("音频模式")
                .setSingleChoiceItems(names, cur, (d, which) -> {
                    d.dismiss();
                    applyAudioMode(values[which]);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void chooseBufferMode() {
        if (host == null) {
            toast("先连接电脑");
            return;
        }
        final String[] values = {"low", "balanced", "stable"};
        final String[] names = {
                "极速（上行 30ms 缓冲，丢包预测补偿，默认）",
                "平衡（150ms 缓冲，兼顾延迟与稳定）",
                "稳定（300ms 大缓冲，尽量不断音、不丢字）"
        };
        int cur = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(AudioLinkService.normalizeBufferMode(bufferMode))) cur = i;
        }
        new AlertDialog.Builder(this, dialogTheme())
                .setTitle("音频模式（越稳延迟略高）")
                .setSingleChoiceItems(names, cur, (d, which) -> {
                    d.dismiss();
                    applyBufferMode(values[which]);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void applyBufferMode(final String mode) {
        lastBufferSetAt = System.currentTimeMillis();
        bufferMode = mode;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("audio_buffer", mode).apply();
        AudioLinkService.setBufferMode(mode);
        updateModeLabels();
        try {
            postJson("/api/audio_buffer", new JSONObject().put("mode", mode), (resp, err) -> {
                if (err == null && resp != null) {
                    bufferMode = resp.optString("audio_buffer", mode);
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("audio_buffer", bufferMode).apply();
                    AudioLinkService.setBufferMode(bufferMode);
                    updateModeLabels();
                    refreshStatus();
                    toast("音频模式：" + bufferModeLabel());
                    AudioLinkService.serverAudioMode = "low".equals(bufferMode) ? "fast" : "normal";
                } else {
                    toast("切换失败" + (err != null ? "：" + err.getMessage() : ""));
                }
            });
        } catch (Exception e) {
            toast("切换失败：" + e.getMessage());
        }
    }

    private void applyAudioMode(final String mode) {
        lastModeSetAt = System.currentTimeMillis();
        AudioLinkService.serverAudioMode = mode;
        updateModeLabels();
        try {
            postJson("/api/mode", new JSONObject().put("mode", mode), (resp, err) -> {
                if (err == null && resp != null) {
                    AudioLinkService.serverAudioMode = resp.optString("audio_mode", mode);
                    updateModeLabels();
                    refreshStatus();
                    toast("音频模式：" + audioModeLabel());
                } else {
                    toast("切换失败" + (err != null ? "：" + err.getMessage() : ""));
                }
            });
        } catch (Exception e) {
            toast("切换失败：" + e.getMessage());
        }
    }

    private TextView row(LinearLayout parent, String iconName, String title, String sub,
                         String rightText, int rightColor, boolean arrow, View.OnClickListener click) {
        LinearLayout r = settingRow(parent, iconName, title, sub);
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
            ImageView ar = iconView("chevron", cDim, 18, 14);
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(dp(18), dp(18));
            alp.leftMargin = dp(2);
            r.addView(ar, alp);
        }
        if (click != null) {
            r.setOnClickListener(click);
        }
        return right;
    }

    private LinearLayout settingRow(LinearLayout parent, String iconKey, String title, String sub) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(9), 0, dp(9));
        r.setClickable(true);
        r.setBackground(null);
        parent.addView(r);

        ImageView icon = iconView(iconKey, cAccent, 32, 18);
        icon.setBackground(shape(tint(cAccent, 0.12f), 10));
        r.addView(icon, new LinearLayout.LayoutParams(dp(32), dp(32)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(11);
        r.addView(texts, tlp);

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
        s.setPadding(0, dp(3), 0, 0);
        texts.addView(s);
        return r;
    }

    private void addDivider(LinearLayout parent) {
        View v = new View(this);
        v.setBackgroundColor(cLine);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.leftMargin = dp(43);
        lp.topMargin = dp(2);
        lp.bottomMargin = dp(2);
        parent.addView(v, lp);
    }

    private void addDeviceRow(final Net.Computer c, final String kind) {
        final boolean here = host != null && host.equals(c.host) && port == c.port;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(shapeStroke(here ? tint(cAccent, 0.06f) : cCard,
                here ? tint(cAccent, 0.45f) : cLine, 16));
        row.setPadding(dp(12), dp(10), dp(10), dp(10));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(8);
        llDevices.addView(row, rlp);

        ImageView icon = iconView("pc", here ? cAccent : cDim, 38, 20);
        icon.setBackground(shape(tint(here ? cAccent : cDim, 0.13f), 11));
        row.addView(icon, new LinearLayout.LayoutParams(dp(38), dp(38)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(11);
        row.addView(texts, tlp);

        final String n = c.label();
        TextView name = new TextView(this);
        name.setText(n);
        name.setTextColor(cText);
        name.setTextSize(12.5f);
        name.setTypeface(medium());
        name.setIncludeFontPadding(false);
        name.setSingleLine(true);
        texts.addView(name);

        TextView addr = new TextView(this);
        addr.setText(c.host + ":" + c.port);
        addr.setTextColor(cDim);
        addr.setTextSize(10.5f);
        addr.setIncludeFontPadding(false);
        addr.setPadding(0, dp(3), 0, 0);
        texts.addView(addr);

        Button b = pill(here ? "断开" : "连接", here ? cSoft : cAccent);
        b.setTextColor(here ? cDanger : cOnAccent);
        if (here) {
            b.setBackground(shapeStroke(tint(cDanger, 0.08f), tint(cDanger, 0.35f), 16));
        }
        b.setTextSize(11);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        blp.leftMargin = dp(8);
        row.addView(b, blp);
        if (here) {
            b.setOnClickListener(v -> confirmDisconnect());
        } else {
            b.setOnClickListener(v -> connectTo(c.host, c.port, kind));
        }
    }

    private void refreshDeviceList() {
        if (scanningDevices || llDevices == null) {
            return;
        }
        scanningDevices = true;
        tvScanStat.setText("扫描中…");
        new Thread(() -> {
            final List<Net.Computer> found = new ArrayList<>();
            try {
                for (Net.Computer c : Net.discover(1000, null)) {
                    if (Net.ping(c.host, c.port, 600)) {
                        boolean dup = false;
                        for (Net.Computer x : found) {
                            if (x.host.equals(c.host) && x.port == c.port) {
                                dup = true;
                                break;
                            }
                        }
                        if (!dup) {
                            found.add(c);
                        }
                    }
                }
                // 普通 USB 网络共享优先；只有没发现 USB 共享网段里的电脑时，才把 USB 调试端口当备用
                boolean hasUsbNet = false;
                for (Net.Computer c : found) {
                    if (Net.isOnIface(c.host, "rndis")) {
                        hasUsbNet = true;
                        break;
                    }
                }
                if (!hasUsbNet && Net.ping("127.0.0.1", DEFAULT_PORT, 500)) {
                    found.add(new Net.Computer("127.0.0.1", DEFAULT_PORT, "USB 电脑"));
                }
            } catch (Exception ignored) {
            }
            ui.post(() -> {
                scanningDevices = false;
                if (tvScanStat == null || llDevices == null) {
                    return;
                }
                llDevices.removeAllViews();
                tvScanStat.setText(found.isEmpty() ? "未找到电脑" : "电脑 · " + found.size());
                for (Net.Computer c : found) {
                    boolean usb = "127.0.0.1".equals(c.host) || Net.isOnIface(c.host, "rndis");
                    addDeviceRow(c, usb ? "USB" : "局域网");
                }
            });
        }).start();
    }

    private void probeUsb() {
        if (usbProbing || scanningDevices) {
            return;
        }
        usbProbing = true;
        new Thread(() -> {
            boolean ok = Net.ping("127.0.0.1", DEFAULT_PORT, 350) || Net.hasIface("rndis");
            ui.post(() -> {
                usbProbing = false;
                if (ok) {
                    if (!usbPresent && host == null && tab == 0) {
                        usbPresent = true;
                        refreshDeviceList();
                    }
                } else {
                    usbPresent = false;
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
                tabs[k].setColorFilter(on ? cOnAccent : cDim);
                tabs[k].setBackground(on ? accentGradient(14) : null);
            }
        }
        if (ovBar != null) {
            // 连接页有自己的大状态主卡；其他页顶部固定显示连接总览
            ovBar.setVisibility(i == 0 ? View.GONE : View.VISIBLE);
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt("tab", i).apply();
        if (i == 0) {
            refreshDeviceList();
        } else if (i == 2) {
            refreshFiles();
        }
        refreshStatus();
    }

    private int tint(int color, float alpha) {
        return Color.argb((int) (alpha * 255), Color.red(color), Color.green(color), Color.blue(color));
    }

    // ------------------------------------------------------------------ 权限助手
    private void showRecordPermissionDialog(final int forWhat) {
        String msg = forWhat == 2
                ? "「按住说话」需要使用麦克风，请允许「录音」权限。"
                : "「发送」需要采集手机正在播放的声音，请允许「录音」权限；下一步系统还会弹出投音授权。";
        new AlertDialog.Builder(this, dialogTheme())
                .setTitle("需要录音权限")
                .setMessage(msg)
                .setPositiveButton("去授权", (d, w) -> {
                    pendingRecordFor = forWhat;
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD);
                })
                .setNeutralButton("打开设置", (d, w) -> openSystem(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS))
                .setNegativeButton("取消", null)
                .show();
    }

    private void showRecordDeniedDialog(int forWhat) {
        String what = forWhat == 2 ? "麦克风用不了" : "采不到手机正在播放的声音";
        new AlertDialog.Builder(this, dialogTheme())
                .setTitle("录音权限未开启")
                .setMessage("没有录音权限，" + what + "。可以在系统设置里为本应用开启「录音」权限后再试。")
                .setPositiveButton("去设置", (d, w) -> openSystem(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS))
                .setNegativeButton("取消", null)
                .show();
    }

    private void showProjectionDeniedDialog() {
        new AlertDialog.Builder(this, dialogTheme())
                .setTitle("未授权投音")
                .setMessage("需要允许系统投射/采集手机播放的声音，才能把手机声音发送到电脑。")
                .setPositiveButton("重新授权", (d, w) -> askProjection())
                .setNegativeButton("取消", null)
                .show();
    }

    private void showConnectFailedDialog(String addr) {
        new AlertDialog.Builder(this, dialogTheme())
                .setTitle("连接失败")
                .setMessage("连不上 " + addr + "。请确认电脑端已启动、连接的是同一网络/USB；如果发送声音或按住说话没反应，也可以先检查一下权限。")
                .setPositiveButton("权限检查", (d, w) -> showPermissionDialog())
                .setNegativeButton("关闭", null)
                .show();
    }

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
                (notif ? "✓ " : "○ ") + "通知",
                (rec ? "✓ " : "○ ") + "录音",
                (overlay ? "✓ " : "○ ") + "悬浮窗",
                (battery ? "✓ " : "○ ") + "电池优化",
                "› USB 网络共享",
                "› 投音说明"
        };
        new AlertDialog.Builder(this, dialogTheme())
                .setTitle("权限检查")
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
                            openTetherSettings();
                            break;
                        default:
                            toast("点「手机声音→电脑」并允许投音");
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
        c.setPadding(dp(15), dp(13), dp(15), dp(13));
        c.setElevation(dp(1));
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
        tv.setTextSize(10.5f);
        tv.setTypeface(medium());
        tv.setLetterSpacing(0.05f);
        tv.setIncludeFontPadding(false);
        tv.setPadding(0, dp(2), 0, dp(4));
        return tv;
    }

    private Button pill(String text, int bg) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(11);
        b.setTypeface(medium());
        b.setTextColor(cOnAccent);
        b.setBackground(bg == cAccent ? accentGradient(16) : shape(bg, 16));
        b.setPadding(dp(13), 0, dp(13), 0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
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
        VoiceInput.stop();
        manualDisconnect = true;
        reconnecting = false;
        host = null;
        routeLabel = "";
        setConn("未连接", cWarn);
        tvHero.setText("未连接");
        tvSub.setText("点击下方电脑连接");
        refreshDeviceList();
    }

    private void paintChips() {
        for (int i = 0; i < chips.length; i++) {
            if (chips[i] == null) {
                continue;
            }
            boolean on = i == mode;
            chips[i].setBackground(on ? accentGradient(14) : shapeStroke(cSoft, cLine, 14));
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
                org.json.JSONObject r = Net.hello(h, p, deviceName, linkLabel(), deviceId);
                final String pc = r.optString("pc", "");
                final boolean sel = r.optBoolean("selected", true);
                final String target = r.optString("target", "");
                final String am = r.optString("audio_mode", "");
                final String dv = r.optString("latency_view", "");
                final String ab = r.optString("audio_buffer", "");
                final boolean upAct = r.optBoolean("uplink_active", false);
                final int upBuf = r.optInt("uplink_buffer_ms", -1);
                final boolean isPaired = r.optBoolean("paired", true);
                final boolean isPending = r.optBoolean("pair_pending", false);
                ui.post(() -> {
                    applyRemoteModes(am, dv);
                    applyRemoteBuffer(ab);
                    uplinkPcBufMs = (upAct && upBuf >= 0) ? upBuf : -1;
                    paired = isPaired;
                    pairPending = isPending;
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
                .setTitle("设备名")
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
            final boolean[] usbCands = {false};

            if (m == MODE_AUTO || m == MODE_USB) {
                // 普通 USB：优先走「USB 网络共享」(rndis0)，可直接用 UDP，不依赖 USB 调试
                if (Net.hasIface("rndis")) {
                    for (Net.Computer c : Net.discover(900, "rndis")) {
                        if (Net.ping(c.host, c.port, 600)) {
                            cands.add(c);
                        }
                    }
                    usbCands[0] = !cands.isEmpty();
                }
                // USB 调试 / adb reverse 仅作为普通 USB 共享不可用时的备用通道
                if (cands.isEmpty() && Net.ping("127.0.0.1", DEFAULT_PORT, 700)) {
                    found = "127.0.0.1";
                    kind = "USB";
                }
            }
            if (found == null && cands.isEmpty() && m == MODE_AUTO) {
                // 优先上次选过的电脑，连得上就直接用，不再广播抢答
                String[] last = loadAddr();
                if (last != null && !"127.0.0.1".equals(last[0])) {
                    int lp = parsePort(last[1]);
                    if (Net.ping(last[0], lp, 700)) {
                        found = last[0];
                        foundPort = lp;
                        kind = Net.isOnIface(last[0], "rndis") ? "USB" : "上次地址";
                    }
                }
            }
            if (found == null && cands.isEmpty() && (m == MODE_AUTO || m == MODE_WIFI)) {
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
                    String linkKind = m == MODE_BT ? "蓝牙" : (usbCands[0] ? "USB" : "局域网");
                    if (cands.size() == 1) {
                        Net.Computer c = cands.get(0);
                        connectTo(c.host, c.port, linkKind);
                    } else {
                        // 多台电脑：让用户选，不替用户猜
                        host = null;
                        reconnecting = false;
                        showPicker(cands, linkKind);
                    }
                    return;
                }
                if (reconnecting) {
                    // 掉线自动重连中：持续显示「连接已断开 / 正在重连…」，不要改成搜索提示
                    setConn("已断开", cWarn);
                    tvHero.setText("连接已断开");
                    tvSub.setText("正在重连…");
                    if (autoReconnect && !manualDisconnect) {
                        ui.postDelayed(this::autoConnect, 4000);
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
        manualDisconnect = false;
        reconnecting = false;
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
        tvHero.setText("已连接");
        if (changed && UplinkService.active) {
            // 换了电脑，手机上行音频要停掉，避免继续推给旧地址
            Intent it = new Intent(this, UplinkService.class);
            it.setAction(UplinkService.ACTION_STOP);
            startService(it);
        }
        sendHello();
        if (changed) {
            chatMine.clear();
            chatIncoming.clear();
            chatLoading = false;
            renderChat();
            if (AudioLinkService.active) {
                startAudio();
            }
            refreshFiles();
        }
        refreshStatus();
        refreshDeviceList();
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
                    toast("没找到：确认电脑端已启动、同网络");
                    if (host == null) {
                        setConn("未连接", cWarn);
                        tvHero.setText("没找到电脑");
                        tvSub.setText("点「手动地址」可直接填 IP");
                    } else {
                        setConn(routeLabel, cOk);
                        tvHero.setText("已连接");
                    }
                    return;
                }
                if (cands.size() == 1) {
                    Net.Computer c = cands.get(0);
                    String k = Net.isOnIface(c.host, "rndis") ? "USB" : "局域网";
                    connectTo(c.host, c.port, k);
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
                        tvSub.setText("点击下方电脑连接");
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
        et.setHint("IP:8765");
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
                .setTitle("电脑地址")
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
                    toast("正在连接 " + fh + ":" + fp);
                    new Thread(() -> {
                        if (Net.ping(fh, fp, 1200)) {
                            ui.post(() -> connectTo(fh, fp, "手动"));
                        } else {
                            ui.post(() -> showConnectFailedDialog(fh + ":" + fp));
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
                tvHero.setText("蓝牙未连通");
                tvSub.setText("开启「蓝牙网络共享」");
                tvHint.setText("系统开关");
                btnFix.setText("开启");
                btnFix.setVisibility(View.VISIBLE);
                return;
            }
            tvHero.setText("未找到电脑");
            tvSub.setText("蓝牙通道就绪，重试中…");
            tvHint.setText("确认电脑端已启动");
        } else if (m == MODE_USB) {
            tvHero.setText("USB 未就绪");
            tvSub.setText(Net.hasIface("rndis") ? "USB共享已开，搜索中…" : "开启「USB 网络共享」");
            tvHint.setText("插线后重试");
        } else if (m == MODE_WIFI) {
            if (!Net.hasIface("wlan")) {
                tvHero.setText("未连接 WiFi");
                tvSub.setText("连接同一 WiFi");
                tvHint.setText("可切到「自动」");
            } else {
                tvHero.setText("未找到电脑");
                tvSub.setText("搜索中…");
                tvHint.setText("确认电脑端已启动");
            }
        } else {
            tvHero.setText("未找到电脑");
            tvSub.setText("搜索中…");
            tvHint.setText("确认电脑端已启动");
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
            return;
        }
        final int p = port;
        new Thread(() -> {
            if (!Net.ping(h, p, 1500)) {
                ui.post(() -> {
                    if (h.equals(host)) {
                        VoiceInput.stop();
                        setConn("已断开", cWarn);
                        tvHero.setText("连接已断开");
                        boolean willReconnect = autoReconnect && !manualDisconnect;
                        tvSub.setText(willReconnect ? "正在重连…" : "点击下方电脑重新连接");
                        reconnecting = willReconnect;
                        if (!willReconnect) {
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
                        } else {
                            // 服务自己会持续重连（界面显示「已断开 · 重连中」）；同时继续找可用的电脑地址
                            autoConnect();
                        }
                    }
                });
            }
        }).start();
    }

    /** 断开前先确认，避免误触把正在接收/发送/语音中的连接断掉。 */
    private void confirmDisconnect() {
        if (host == null) {
            disconnectAll();
            return;
        }
        String target = (pcName == null || pcName.isEmpty() ? "" : pcName + "（") + host + ":" + port
                + (pcName == null || pcName.isEmpty() ? "" : "）");
        new AlertDialog.Builder(this, dialogTheme())
                .setTitle("确认断开连接？")
                .setMessage("将断开与 " + target + " 的连接，并停止正在进行的接收、发送和语音输入。")
                .setPositiveButton("断开连接", (d, w) -> disconnectAll())
                .setNegativeButton("取消", null)
                .show();
    }

    /** 断开当前电脑：停止双向音频并清空选中，本次不自动重连。 */
    private void disconnectAll() {
        manualDisconnect = true;
        reconnecting = false;
        host = null;
        port = DEFAULT_PORT;
        pcName = "";
        routeLabel = "";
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
        VoiceInput.stop();
        setConn("未连接", cWarn);
        tvHero.setText("未连接");
        tvSub.setText("点击下方电脑连接");
        tvHint.setText("");
        btnFix.setVisibility(View.GONE);
        refreshStatus();
        refreshDeviceList();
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
            toast("先连接电脑");
            return;
        }
        Intent it = new Intent(this, AudioLinkService.class);
        it.setAction(AudioLinkService.ACTION_START);
        it.putExtra(AudioLinkService.EXTRA_HOST, host);
        it.putExtra(AudioLinkService.EXTRA_PORT, port);
        it.putExtra(AudioLinkService.EXTRA_DID, deviceId);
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
            toast("先连接电脑");
            return;
        }
        if (Build.VERSION.SDK_INT < 29) {
            toast("需 Android 10+");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingRecordFor = 1;
            showRecordPermissionDialog(1);
            return;
        }
        askProjection();
    }

    // ------------------------------------------------------------------ 语音输入
    private void startVoice() {
        if (host == null) {
            toast("先连接电脑");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingRecordFor = 2;
            showRecordPermissionDialog(2);
            return;
        }
        if (!paired) {
            toast(pairPending ? "等待电脑端允许配对（电脑网页或面板点允许）" : "电脑端还没允许这台设备配对");
        }
        VoiceInput.start(host, port, deviceId, () -> ui.post(this::refreshStatus));
        refreshVoice();
    }

    private void stopVoice() {
        if (VoiceInput.active) {
            VoiceInput.stop();
        }
    }

    private void refreshVoice() {
        if (btnVoice == null) {
            return;
        }
        boolean on = VoiceInput.active;
        btnVoice.setText(on ? "松开结束" : "按住说话");
        btnVoice.setBackground(on ? shape(cDanger, 25) : accentGradient(25));
        String s = VoiceInput.status == null ? "" : VoiceInput.status;
        if (on) {
            tvVoice.setText("语音输入：" + s + " · 电平 " + VoiceInput.level + "%");
        } else if (!paired && host != null) {
            tvVoice.setText(pairPending ? "等待电脑端确认配对…在电脑网页或面板点「允许」" : "电脑端还没允许这台设备配对");
        } else if (s.isEmpty() || "未开始".equals(s) || "已停止".equals(s)) {
            tvVoice.setText("按住说话，电脑端自动开始语音输入");
        } else {
            tvVoice.setText("语音输入：" + s);
        }
        tvVoice.setTextColor(on ? cAccent : cDim);
    }

    /** 系统投音授权弹窗：给的是「允许采集手机播放的声音」的一次性令牌。 */
    private void askProjection() {
        try {
            MediaProjectionManager mpm =
                    (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            Intent it;
            if (Build.VERSION.SDK_INT >= 34) {
                // Android 14+ 默认弹窗会要求先挑一个应用；指定「整个屏幕」后系统直接授权，
                // 自动采集当前在放声音的应用，不用每次手动选应用。
                it = mpm.createScreenCaptureIntent(
                        MediaProjectionConfig.createConfigForDefaultDisplay());
            } else {
                it = mpm.createScreenCaptureIntent();
            }
            startActivityForResult(it, REQ_PROJ);
        } catch (Exception e) {
            toast("无法发起投音授权: " + e.getMessage());
        }
    }

    private void startUplink(int resultCode, Intent data) {
        Intent it = new Intent(this, UplinkService.class);
        it.setAction(UplinkService.ACTION_START);
        it.putExtra(UplinkService.EXTRA_HOST, host);
        it.putExtra(UplinkService.EXTRA_PORT, port);
        it.putExtra(UplinkService.EXTRA_DID, deviceId);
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
                if (pendingRecordFor == 2) {
                    toast("已允许录音，请再按住说话");
                } else {
                    askProjection();
                }
            } else {
                showRecordDeniedDialog(pendingRecordFor);
            }
            pendingRecordFor = 0;
        }
    }

    private void refreshUplink() {
        boolean on = UplinkService.active;
        if (!on) uplinkPcBufMs = -1;
        btnUplink.setText(on ? "停止发送" : "发送");
        btnUplink.setTextColor(cOnAccent);
        btnUplink.setBackground(on ? shape(cDanger, 25) : accentGradient(25));
        boolean hasMsg = on || (UplinkService.status != null
                && !UplinkService.status.isEmpty()
                && !"未开始".equals(UplinkService.status)
                && !"已停止".equals(UplinkService.status));
        tvUp.setVisibility(hasMsg ? View.VISIBLE : View.GONE);
        if (on) {
            tvUp.setText("发送：" + UplinkService.status + " · 帧 " + UplinkService.frames
                    + " · " + (UplinkService.bytes / 1024) + " KB"
                    + " · 电平 " + UplinkService.level + "%");
        } else if (hasMsg) {
            tvUp.setText("发送：" + UplinkService.status);
        }
    }

    /** 音频页顶部大状态条：未连接白底红字，已连接/播放绿底，重连中橙黄底。 */
    private void updateAudioStateBox(boolean active, boolean audioConn, boolean upOn, boolean upConn) {
        if (audioStateBox == null || tvAudioState == null) return;
        int color;
        String title;
        String st = AudioLinkService.status == null ? "" : AudioLinkService.status;
        if (active && !audioConn) {
            color = cWarn;
            title = st.startsWith("连接中") ? "正在连接电脑…" : "接收已断开 · 重连中…";
        } else if (upOn && !upConn) {
            color = cWarn;
            title = "发送已断开 · 重连中…";
        } else if (active && upOn) {
            color = cOk;
            title = "正在接收 · 正在发送";
        } else if (active) {
            color = cOk;
            title = "正在接收 · 正在播放";
        } else if (upOn) {
            color = cOk;
            title = "正在发送手机声音";
        } else if (reconnecting) {
            color = cWarn;
            title = "连接已断开 · 重连中…";
        } else if (connecting) {
            color = cWarn;
            title = "正在搜索电脑…";
        } else if (host == null) {
            color = cDanger;
            title = "未连接电脑";
        } else {
            color = cOk;
            title = "已连接 · 已就绪";
        }
        audioStateBox.setBackground(shapeStroke(mix(cCard, color, 0.08f), tint(color, 0.48f), 16));
        tvAudioState.setText(title);
        tvAudioState.setTextColor(color);
        if (active && audioConn) {
            tvStats.setText(delayStatsText());
        } else if (active) {
            tvStats.setText(st.isEmpty() ? "等待重新连接" : st);
        } else if (upOn && !upConn) {
            String ust = UplinkService.status == null ? "" : UplinkService.status;
            tvStats.setText(ust.startsWith("连接中") ? "正在连接电脑…" : "发送连接已断开，正在自动重连");
        } else if (upOn) {
            tvStats.setText(uplinkDelayStatsText());
        } else if (host == null) {
            tvStats.setText(connecting ? "正在查找同一网络 / USB 上的电脑" : "请先在「连接」页连接电脑");
        } else if (reconnecting) {
            tvStats.setText("正在自动重连…");
        } else {
            tvStats.setText("48 kHz · " + bufferModeLabel() + " · 选择「接收」或「发送」");
        }
    }

    /** 发送状态的时延显示：同样遵守「时延显示」三档设置（总时延 / 本机 / 完整分项）。 */
    private String uplinkDelayStatsText() {
        int q = Math.max(0, UplinkService.queueWaitMs);
        int pc = uplinkPcBufMs;
        boolean hasPc = pc >= 0;
        String level = "电平 " + UplinkService.level + "%";
        if (delayMode == DLY_DEVICE) {
            return "48 kHz · " + bufferModeLabel() + " · 本机时延 ~" + q + "ms（发送排队 " + q + "ms）· " + level;
        }
        if (delayMode == DLY_FULL) {
            String s = "48 kHz · " + bufferModeLabel() + " · "
                    + (hasPc ? "总时延 ~" + (q + pc) + "ms" : "总时延 —")
                    + " · 本机 " + q + "ms（发送排队）";
            s += hasPc ? " · 电脑 " + pc + "ms（缓冲）" : " · 电脑 —（等待上报）";
            return s + " · " + level;
        }
        return "48 kHz · " + bufferModeLabel() + " · "
                + (hasPc ? "总时延 ~" + (q + pc) + "ms" : "总时延 —")
                + " · " + level;
    }

    /** 连接页主卡只显示“连没连、连了哪台”，不再被音频播放状态覆盖。 */
    private void updateConnectHero() {
        if (tvHero == null || connecting) return;
        if (reconnecting) {
            setConn("已断开", cWarn);
            tvHero.setText("连接已断开");
            tvSub.setText("正在重连…");
            return;
        }
        if (host == null) return;
        setConn(routeLabel, cOk);
        tvHero.setText("已连接");
        tvSub.setText(deviceLabel());
    }

    private void refreshStatus() {
        updateModeLabels();
        boolean active = AudioLinkService.active;
        boolean audioConn = active && AudioLinkService.connected;
        boolean upOn = UplinkService.active;
        boolean upConn = upOn && UplinkService.connected;

        // 真实掉线时弹一次明显提示；重连期间反复重试不刷屏
        if (active) {
            if (AudioLinkService.dropCount > seenAudioDrops) {
                seenAudioDrops = AudioLinkService.dropCount;
                audioDropNotified = true;
                toast("连接已断开，正在自动重连…");
            }
            if (audioConn && audioDropNotified) {
                audioDropNotified = false;
                toast("连接已重新建立");
            }
        } else {
            seenAudioDrops = AudioLinkService.dropCount;
            audioDropNotified = false;
        }
        if (upOn) {
            if (UplinkService.dropCount > seenUplinkDrops) {
                seenUplinkDrops = UplinkService.dropCount;
                uplinkDropNotified = true;
                toast("发送连接已断开，正在自动重连…");
            }
            if (upConn && uplinkDropNotified) {
                uplinkDropNotified = false;
                toast("发送连接已重新建立");
            }
        } else {
            seenUplinkDrops = UplinkService.dropCount;
            uplinkDropNotified = false;
        }

        refreshUplink();
        refreshVoice();
        btnMain.setText(active ? "停止接收" : "接收");
        btnMain.setBackground(active ? shape(cDanger, 25) : accentGradient(25));

        updateOverviewBar(active, audioConn, upOn, upConn);
        updateAudioStateBox(active, audioConn, upOn, upConn);
        updateConnectHero();
        levelBar.setProgress(active && audioConn ? AudioLinkService.level : 0);
    }

    private String delayStatsText() {
        int own = AudioLinkService.latencyMs;
        int ring = AudioLinkService.ringMs;
        int hw = AudioLinkService.hwMs;
        int buffer = AudioLinkService.bufferMs;
        int pc = AudioLinkService.pcTotalMs;
        int total = pc > 0 ? pc + own : 0;
        String level = "电平 " + AudioLinkService.level + "%";
        String ownDetail = hw > 0 ? ("环形 " + ring + "ms + 系统 " + hw + "ms")
                : ("缓冲 " + buffer + "ms");
        if (delayMode == DLY_DEVICE) {
            return "48 kHz · 本机时延 ~" + own + "ms（" + ownDetail + "）· " + level;
        }
        if (delayMode == DLY_FULL) {
            String s = "48 kHz · " + (total > 0 ? "总时延 ~" + total + "ms" : "总时延 —")
                    + " · 本机 " + own + "ms（" + ownDetail + "）";
            if (pc > 0) s += " · 电脑 " + pc + "ms";
            return s + " · " + level;
        }
        if (total > 0) return "48 kHz · 总时延 ~" + total + "ms · " + level;
        return "48 kHz · 时延 ~" + own + "ms · " + level;
    }

    // ------------------------------------------------------------------ 消息（文字 + 文件）
    private void sendText() {
        if (host == null) {
            toast("先连接电脑");
            return;
        }
        final String body = etText.getText().toString();
        if (body.trim().isEmpty()) {
            toast("先输入内容");
            return;
        }
        final String h = host;
        final int p = port;
        final ChatItem item = new ChatItem(false, body, null);
        chatMine.add(item);
        etText.setText("");
        btnSend.setEnabled(false);
        renderChat();
        new Thread(() -> {
            try {
                Net.sendText(h, p, body, "inbox");
                ui.post(() -> {
                    item.state = 1;
                    btnSend.setEnabled(true);
                    renderChat();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    item.state = 2;
                    btnSend.setEnabled(true);
                    renderChat();
                    toast("发送失败: " + e.getMessage());
                });
            }
        }).start();
    }

    private String clockText(long ts) {
        if (ts <= 0) return "";
        if (ts < 100000000000L) ts *= 1000;
        return new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                .format(new java.util.Date(ts));
    }

    private void renderChat() {
        if (llFiles == null) {
            return;
        }
        llFiles.removeAllViews();
        boolean empty = chatIncoming.isEmpty() && chatMine.isEmpty();
        if (tvFiles != null) {
            if (host == null) {
                tvFiles.setText(empty ? "未连接" : "本机 " + chatMine.size() + " 条");
            } else if (empty) {
                tvFiles.setText("本轮还没有消息");
            } else {
                tvFiles.setText("本轮对话 · 电脑 " + chatIncoming.size() + " 条 · 本机 " + chatMine.size() + " 条");
            }
        }
        if (empty) {
            TextView hint = new TextView(this);
            hint.setText(host == null ? "连接电脑后，可以在这里发消息或文件" : "还没有消息\n在下方输入文字，或点 + 发文件");
            hint.setTextColor(cDim);
            hint.setTextSize(11.5f);
            hint.setGravity(Gravity.CENTER);
            hint.setPadding(0, dp(70), 0, dp(70));
            hint.setLineSpacing(0, 1.3f);
            llFiles.addView(hint, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return;
        }
        for (Net.FileItem f : chatIncoming) {
            llFiles.addView(incomingBubble(f));
        }
        for (ChatItem it : chatMine) {
            llFiles.addView(outgoingBubble(it));
        }
    }

    private View incomingBubble(final Net.FileItem f) {
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.HORIZONTAL);
        outer.setGravity(Gravity.START);
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        olp.topMargin = dp(8);
        outer.setLayoutParams(olp);

        LinearLayout bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.HORIZONTAL);
        bubble.setGravity(Gravity.CENTER_VERTICAL);
        bubble.setBackground(shapeStroke(cSoft, cLine, 16));
        bubble.setPadding(dp(10), dp(8), dp(8), dp(8));

        ImageView icon = iconView("file", cAccent, 32, 18);
        icon.setBackground(shape(tint(cAccent, 0.12f), 10));
        bubble.addView(icon, new LinearLayout.LayoutParams(dp(32), dp(32)));

        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.leftMargin = dp(9);
        bubble.addView(names, nlp);

        TextView name = new TextView(this);
        name.setText(f.name);
        name.setTextColor(cText);
        name.setTextSize(12);
        name.setTypeface(medium());
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setMaxWidth(dp(190));
        names.addView(name);

        TextView sub = new TextView(this);
        String t = clockText(f.mtime);
        sub.setText("电脑 · " + sizeText(f.size) + (t.isEmpty() ? "" : " · " + t));
        sub.setTextColor(cDim);
        sub.setTextSize(9.5f);
        sub.setPadding(0, dp(2), 0, 0);
        names.addView(sub);

        if (isText(f.name) && f.size <= 256 * 1024) {
            Button view = pill("查看", cSoft);
            view.setTextColor(cText);
            view.setTextSize(10.5f);
            view.setOnClickListener(v -> viewText(f.name));
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
            vlp.leftMargin = dp(6);
            bubble.addView(view, vlp);
        }

        ImageView dl = iconButton("download", Color.WHITE, cAccent, 34, 30, 16);
        dl.setContentDescription("下载");
        dl.setOnClickListener(v -> download(f.name));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(34), dp(30));
        dlp.leftMargin = dp(5);
        bubble.addView(dl, dlp);

        outer.addView(bubble, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return outer;
    }

    private View outgoingBubble(final ChatItem it) {
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.HORIZONTAL);
        outer.setGravity(Gravity.END);
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        olp.topMargin = dp(8);
        outer.setLayoutParams(olp);

        LinearLayout bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.VERTICAL);
        bubble.setBackground(accentGradient(16));
        bubble.setPadding(dp(12), dp(8), dp(12), dp(8));

        int maxW = Math.min(dp(320), (int) (getResources().getDisplayMetrics().widthPixels * 0.72f));
        TextView title = new TextView(this);
        title.setText(it.file ? "文件 · " + it.name : it.text);
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(12.5f);
        title.setLineSpacing(0, 1.15f);
        title.setMaxWidth(maxW);
        bubble.addView(title);

        TextView sub = new TextView(this);
        String state = it.state == 0 ? "发送中…" : (it.state == 1 ? "已发送" : "发送失败");
        sub.setText("我 · " + clockText(it.ts) + " · " + state);
        sub.setTextColor(0xCCFFFFFF);
        sub.setTextSize(9.5f);
        sub.setPadding(0, dp(3), 0, 0);
        bubble.addView(sub);

        outer.addView(bubble, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return outer;
    }

    // ------------------------------------------------------------------ 文件
    private void pickFile() {
        if (host == null) {
            toast("先连接电脑");
            return;
        }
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
                    toast("先连接电脑");
                    return;
                }
                startUplink(resultCode, data);
            } else {
                showProjectionDeniedDialog();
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
            toast("先连接电脑");
            return;
        }
        final String h = host;
        final int p = port;
        final ChatItem item = new ChatItem(true, null, name);
        chatMine.add(item);
        renderChat();
        new Thread(() -> {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                Net.upload(h, p, name, in, size);
                ui.post(() -> {
                    item.state = 1;
                    renderChat();
                    toast("已发送 " + name);
                });
            } catch (Exception e) {
                ui.post(() -> {
                    item.state = 2;
                    renderChat();
                    toast("上传失败: " + e.getMessage());
                });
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
        if (host == null) {
            chatIncoming = new ArrayList<>();
            renderChat();
            return;
        }
        if (chatLoading) {
            return;
        }
        chatLoading = true;
        if (tvFiles != null) {
            tvFiles.setText("正在同步电脑消息…");
        }
        final String h = host;
        final int p = port;
        new Thread(() -> {
            try {
                final List<Net.FileItem> list = Net.listFiles(h, p);
                ui.post(() -> {
                    chatLoading = false;
                    chatIncoming = list;
                    renderChat();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    chatLoading = false;
                    renderChat();
                    if (tvFiles != null) {
                        tvFiles.setText("同步失败: " + e.getMessage());
                    }
                });
            }
        }).start();
    }

    private void viewText(String fileName) {
        if (host == null) {
            toast("先连接电脑");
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
            toast("先连接电脑");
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

    // ------------------------------------------------------------------ 更新
    private String currentVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "1.0.0";
        }
    }

    private static int compareVersion(String a, String b) {
        String[] x = a.split("\\.");
        String[] y = b.split("\\.");
        int n = Math.max(x.length, y.length);
        for (int i = 0; i < n; i++) {
            int xi = i < x.length ? parseIntSafe(x[i]) : 0;
            int yi = i < y.length ? parseIntSafe(y[i]) : 0;
            if (xi != yi) {
                return xi > yi ? 1 : -1;
            }
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9].*$", ""));
        } catch (Exception e) {
            return 0;
        }
    }

    private void openGithub() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://github.com/xf94666/AudioLink")));
        } catch (Exception e) {
            toast("没能打开浏览器：" + e.getMessage());
        }
    }

    private void checkUpdate() {
        final String current = currentVersion();
        toast("正在检查更新…");
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL("https://api.github.com/repos/xf94666/AudioLink/releases/latest");
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(6000);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "AudioLink");
                int code = conn.getResponseCode();
                if (code == 404) {
                    ui.post(() -> toast("暂无发布版本"));
                    return;
                }
                if (code != 200) {
                    final int c = code;
                    ui.post(() -> toast("检查更新失败：HTTP " + c));
                    return;
                }
                InputStream in = conn.getInputStream();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bo.write(buf, 0, n);
                }
                in.close();
                JSONObject o = new JSONObject(bo.toString("UTF-8"));
                final String tag = o.optString("tag_name", "").replaceFirst("^[vV]", "");
                final String page = o.optString("html_url", "");
                if (tag.isEmpty()) {
                    ui.post(() -> toast("暂无发布版本"));
                    return;
                }
                if (compareVersion(tag, current) > 0) {
                    ui.post(() -> new AlertDialog.Builder(this)
                            .setTitle("发现新版本 v" + tag)
                            .setMessage("当前版本 v" + current + "，是否打开下载页面？")
                            .setPositiveButton("去下载", (d, w) -> {
                                if (!page.isEmpty()) {
                                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(page)));
                                }
                            })
                            .setNegativeButton("取消", null)
                            .show());
                } else {
                    ui.post(() -> toast("已是最新版本 v" + current));
                }
            } catch (Exception e) {
                ui.post(() -> toast("检查更新失败：" + e.getMessage()));
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }).start();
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
