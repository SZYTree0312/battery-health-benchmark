package com.tree0312.bhbench;

import static com.tree0312.bhbench.Ui.*;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/**
 * v0.6.0 充电监测（小米超级岛）。
 *
 * 这一页只做三件事：看当前充电状态（电池侧净功率 / 电流 / 电量 / 温度）、
 * 开关超级岛监测、显示本机的超级岛能力与焦点通知权限。采样和刷新全在
 * {@link ChargeIslandService}，页面关闭后退到后台，岛和常驻通知继续更新。
 *
 * 「负载下」指亮屏使用手机时：打游戏 / 导航 / 热点会让机身自身耗电上升，
 * 净充入功率下降、温度上升。页头和说明都把口径写清楚 —— 这里读的是电池侧
 * 净功率，不是充电器输出；CURRENT_NOW 读数本机实测系统性偏低约 16%。
 */
public class ChargeIslandActivity extends Activity {

    private Palette pal;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextView tvPower;
    private TextView tvPowerHint;
    private TextView tvDetail;
    private TextView tvMeta;
    private TextView tvState;
    private TextView tvPermNote;
    private Ui.PrefRow rowIsland;
    private Ui.PrefRow rowProtocol;
    private Ui.PrefRow rowPermission;
    private Ui.PrefRow rowXms;
    private Ui.PrefRow rowChannel;
    private Button btnStart;
    private Button btnStop;
    private Button btnSettings;
    private long lastCapabilityMs = 0L;

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            long now = System.currentTimeMillis();
            if (now - lastCapabilityMs >= 5000L) {
                ChargeIslandService.refreshCapability(ChargeIslandActivity.this);
                lastCapabilityMs = now;
            }
            render();
            ui.postDelayed(this, 500);
        }
    };

    @Override protected void onCreate(Bundle saved) {
        ThemeMode.apply(this);
        super.onCreate(saved);
        pal = Palette.of(this);
        setContentView(buildUi());
        Ui.applySystemBars(this, pal);
        ChargeIslandService.refreshCapability(this);
    }

    @Override protected void onResume() {
        super.onResume();
        ChargeIslandService.refreshCapability(this);
        lastCapabilityMs = System.currentTimeMillis();
        ui.removeCallbacks(refresh);
        ui.post(refresh);
    }

    @Override protected void onPause() {
        ui.removeCallbacks(refresh);
        super.onPause();
    }

    @Override protected void onDestroy() {
        ui.removeCallbacks(refresh);
        super.onDestroy();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private int statusBarH() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : dp(24);
    }

    // ------------------------------------------------------------ 界面

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(pal.bg);
        scroll.setClipToPadding(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(14) + statusBarH(), dp(20), dp(S6));
        scroll.addView(root);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(head);
        TextView back = new TextView(this);
        back.setText("←");
        back.setTextSize(22);
        back.setTextColor(pal.textPrimary);
        back.setGravity(Gravity.CENTER);
        back.setPadding(0, 0, dp(S3), 0);
        back.setOnClickListener(v -> finish());
        head.addView(back);
        head.addView(Ui.title(this, pal, "充电监测"));
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        chipLp.leftMargin = dp(S3);
        head.addView(Ui.chip(this, pal, "超级岛"), chipLp);

        TextView sub = Ui.subtitle(this, pal,
                "插着充电器时，把电池侧净充电功率、电量、温度实时放进小米超级岛 —— "
                        + "打游戏、导航、亮屏用手机时不用切回来也能看。");
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.bottomMargin = dp(S2);
        root.addView(sub, subLp);

        // ---- 实时
        root.addView(Ui.section(this, pal, "实时充电状态"));
        LinearLayout live = Ui.card(this, pal);

        tvPower = new TextView(this);
        tvPower.setText("—");
        tvPower.setTextSize(40);
        tvPower.setTypeface(Typeface.DEFAULT_BOLD);
        tvPower.setTextColor(pal.textPrimary);
        tvPower.setGravity(Gravity.CENTER);
        live.addView(tvPower);

        tvPowerHint = new TextView(this);
        tvPowerHint.setText("电池侧净功率（读数）");
        tvPowerHint.setTextSize(12);
        tvPowerHint.setTextColor(pal.textTertiary);
        tvPowerHint.setGravity(Gravity.CENTER);
        live.addView(tvPowerHint);

        tvDetail = new TextView(this);
        tvDetail.setText("电压 —   电流 —   电量 —   温度 —");
        tvDetail.setTextSize(13);
        tvDetail.setTextColor(pal.textSecondary);
        tvDetail.setGravity(Gravity.CENTER);
        tvDetail.setPadding(0, dp(10), 0, 0);
        live.addView(tvDetail);

        tvMeta = new TextView(this);
        tvMeta.setText("未开启监测");
        tvMeta.setTextSize(12);
        tvMeta.setTextColor(pal.textTertiary);
        tvMeta.setGravity(Gravity.CENTER);
        tvMeta.setPadding(0, dp(6), 0, 0);
        tvMeta.setLineSpacing(dp(2), 1f);
        live.addView(tvMeta);

        root.addView(live);

        btnStart = Ui.primary(this, pal, "开启充电监测");
        btnStart.setOnClickListener(v -> doStart());
        btnStop = Ui.secondary(this, pal, "停止");
        btnStop.setEnabled(false);
        btnStop.setOnClickListener(v -> doStop());
        root.addView(Ui.buttonRow(this, S2, btnStart, btnStop));

        tvState = new TextView(this);
        tvState.setText("监测开启后可退出本页，前台服务会继续刷新岛和通知");
        tvState.setTextSize(11);
        tvState.setTextColor(pal.textTertiary);
        tvState.setLineSpacing(dp(3), 1f);
        tvState.setPadding(dp(S2), dp(S3), dp(S2), 0);
        root.addView(tvState);

        // ---- 本机能力
        root.addView(Ui.section(this, pal, "本机超级岛能力"));
        LinearLayout cap = Ui.card(this, pal);
        rowIsland = Ui.prefRow(this, pal, "系统超级岛");
        cap.addView(rowIsland.view);
        cap.addView(Ui.divider(this, pal));
        rowProtocol = Ui.prefRow(this, pal, "焦点通知协议");
        cap.addView(rowProtocol.view);
        cap.addView(Ui.divider(this, pal));
        rowPermission = Ui.prefRow(this, pal, "焦点通知权限");
        cap.addView(rowPermission.view);
        cap.addView(Ui.divider(this, pal));
        rowXms = Ui.prefRow(this, pal, "开放平台 App ID");
        cap.addView(rowXms.view);
        cap.addView(Ui.divider(this, pal));
        rowChannel = Ui.prefRow(this, pal, "当前显示通道");
        cap.addView(rowChannel.view);

        tvPermNote = new TextView(this);
        tvPermNote.setTextSize(11);
        tvPermNote.setTextColor(pal.warn);
        tvPermNote.setLineSpacing(dp(3), 1f);
        tvPermNote.setPadding(0, dp(S3), 0, 0);
        cap.addView(tvPermNote);

        btnSettings = Ui.secondary(this, pal, "打开本应用通知设置");
        btnSettings.setOnClickListener(v -> openNotificationSettings());
        LinearLayout.LayoutParams settingsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        settingsLp.topMargin = dp(S3);
        cap.addView(btnSettings, settingsLp);
        root.addView(cap);

        // ---- 口径说明
        root.addView(Ui.section(this, pal, "口径与边界"));
        LinearLayout notes = Ui.card(this, pal);
        addPara(notes,
                "净功率 = 电池侧电压 × 电流读数。手机读不到 USB 输入侧，也测不到充电器"
                        + "实际输出；充电管理芯片的转换损耗和机身自身耗电都已经扣掉，"
                        + "所以亮屏负载越大，这个数掉得越明显。");
        addPara(notes,
                "电流读数这台机器上实测系统性偏低约 16%（同段充电 ∫I/ΔCC ≈ 0.84），"
                        + "所以绝对值只作趋势参考，不要拿它当充电器标称功率；"
                        + "相对变化（掉功率、升温度）是可靠的。");
        addPara(notes,
                "插着充电器时系统不会进 Doze，亮屏每 1 秒刷新、息屏每 3 秒刷新。"
                        + "拔掉充电器 1 分钟后自动停止，不会常驻空跑。");
        addPara(notes,
                "超级岛不是独立 API，是系统给带 miui.focus.param 参数的常驻通知渲染的形态。"
                        + "没有焦点通知权限、或不是 HyperOS 3+ 的小米设备时，"
                        + "自动降级成普通常驻通知，功率/电量/温度照常刷新。"
                        + "另外第三方应用真正出岛还要过小米开放平台的鉴权（App ID / 签名 / 设备白名单），"
                        + "少这一环系统会静默退回普通通知 —— 上面能力卡会直接写出缺哪一项。");
        root.addView(notes);

        render();
        return scroll;
    }

    private void addPara(LinearLayout parent, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTextColor(pal.textSecondary);
        tv.setLineSpacing(dp(3), 1f);
        tv.setPadding(0, 0, 0, dp(S3));
        parent.addView(tv);
    }

    // ------------------------------------------------------------ 状态渲染

    private void render() {
        boolean run = ChargeIslandService.running;
        IslandParam.Frame f;
        if (run) {
            f = new IslandParam.Frame();
            f.plugged = ChargeIslandService.lastPlugged;
            f.charging = ChargeIslandService.lastCharging;
            f.full = ChargeIslandService.lastFull;
            f.screenOn = ChargeIslandService.lastScreenOn;
            f.voltageV = ChargeIslandService.lastVoltageV;
            f.currentMa = ChargeIslandService.lastCurrentMa;
            f.powerW = ChargeIslandService.lastPowerW;
            f.soc = ChargeIslandService.lastSoc;
            f.tempC = ChargeIslandService.lastTempC;
            f.elapsedS = ChargeIslandService.startedAtMs > 0
                    ? (System.currentTimeMillis() - ChargeIslandService.startedAtMs) / 1000.0 : 0;
        } else {
            f = ChargeIslandService.readFrame(this);
            f.elapsedS = 0;
        }

        String big;
        String hint;
        if (!f.plugged) {
            big = "—";
            hint = "未插电 · 等待充电器";
        } else if (f.full) {
            big = IslandParam.socText(f);
            hint = "已充满 · 可拔线";
        } else if (f.charging) {
            big = String.format(Locale.US, "%.1f W", f.powerW);
            hint = "电池侧净功率 · " + (f.screenOn ? "亮屏负载" : "息屏充电");
        } else {
            big = "未充电";
            hint = "已插电 · 状态 " + IslandParam.stateLabel(f);
        }
        tvPower.setText(big);
        tvPowerHint.setText(hint);

        tvDetail.setText(String.format(Locale.US,
                "电压 %.2f V   电流 %.0f mA   电量 %s   温度 %.1f °C",
                f.voltageV, f.currentMa, IslandParam.socText(f), f.tempC));

        if (run) {
            tvMeta.setText(String.format(Locale.US,
                    "监测中 %s  ·  %s\n峰值 %.1f W  ·  峰值温度 %.1f °C  ·  %s",
                    IslandParam.duration(f.elapsedS), IslandParam.loadLabel(f),
                    ChargeIslandService.peakPowerW, ChargeIslandService.peakTempC,
                    IslandParam.stateLabel(f)));
        } else {
            tvMeta.setText("未开启监测  ·  当前 " + IslandParam.loadLabel(f));
        }

        // ---- 能力与权限
        int proto = ChargeIslandService.focusProtocol;
        boolean supported = ChargeIslandService.islandSupported;
        boolean perm = ChargeIslandService.focusPermission;
        boolean xms = ChargeIslandService.xmsConfigured;
        rowIsland.value.setText(supported ? "支持" : "不支持");
        rowProtocol.value.setText(proto >= 3 ? "v" + proto + " · 超级岛"
                : proto == 2 ? "v" + proto + " · 焦点通知"
                : proto == 1 ? "v" + proto + " · OS1"
                : "未检测到");
        rowPermission.value.setText(perm ? "已开启" : "未开启");
        rowXms.value.setText(xms ? "已配置" : "未配置");
        boolean islandActive = proto >= 3 && supported && perm && xms;
        rowChannel.value.setText(run ? (islandActive ? "超级岛 + 常驻通知" : "普通常驻通知")
                : "未开启");

        if (run) {
            tvState.setText(islandActive
                    ? "超级岛刷新中：" + (f.screenOn ? "亮屏 1 秒" : "息屏 3 秒")
                            + " 一次 · 拔线 1 分钟后自动停止"
                    : "监测中：" + (f.screenOn ? "亮屏 1 秒" : "息屏 3 秒")
                            + " 一次 · 岛未获平台授权，当前显示普通常驻通知"
                            + " · 拔线 1 分钟后自动停止");
        } else {
            tvState.setText("监测开启后可退出本页，前台服务会继续刷新岛和通知");
        }

        if (!supported || proto < 3) {
            tvPermNote.setText("这台设备没有可用的超级岛（需要小米 HyperOS 3+ 且系统开启岛特性）。"
                    + "开启后仍会显示普通常驻通知，一样能看实时充电状态。");
            tvPermNote.setTextColor(pal.textTertiary);
        } else if (!perm) {
            tvPermNote.setText("系统还没给本应用「焦点通知 / 超级岛」权限，现在开启只会显示普通常驻通知。"
                    + "到 设置 → 通知与状态栏 → 应用通知 → 电池体检 里打开「焦点通知 / 超级岛」，"
                    + "再回到本页即可。");
            tvPermNote.setTextColor(pal.warn);
        } else if (!xms) {
            tvPermNote.setText("本地三项都就绪（协议 v3 / 系统支持岛 / 焦点通知开关开），"
                    + "但应用没在小米开放平台开通「小米超级岛」并配置 App ID"
                    + "（AndroidManifest 的 com.xiaomi.xms.APP_ID）。实测这种状态下系统会在"
                    + "鉴权阶段拒绝（AuthManager -300 scope mismatch，scope 20032），"
                    + "焦点通知被移除、实际只显示普通常驻通知。"
                    + "到 dev.mi.com 建应用 → 开通服务 → 按 OAID 加设备白名单 → 填入 App ID "
                    + "重新打包后即可出岛。");
            tvPermNote.setTextColor(pal.warn);
        } else {
            tvPermNote.setText("本地开关和开放平台 App ID 都已配置。开放平台还需该签名与设备"
                    + "（OAID 白名单或正式上线）通过鉴权，出岛后这里会显示「超级岛 + 常驻通知」。"
                    + "若日志仍有 AuthManager 鉴权失败，检查签名指纹、白名单有效期（30 天）与场景审核。");
            tvPermNote.setTextColor(pal.good);
        }
        btnSettings.setVisibility((proto >= 2 && !perm) ? View.VISIBLE : View.GONE);

        btnStart.setEnabled(!run);
        btnStop.setEnabled(run);
    }

    // ------------------------------------------------------------ 动作

    private void doStart() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 61);
        }
        ChargeIslandService.refreshCapability(this);
        boolean active = ChargeIslandService.focusProtocol >= 3
                && ChargeIslandService.islandSupported
                && ChargeIslandService.focusPermission
                && ChargeIslandService.xmsConfigured;
        ChargeIslandService.start(this);
        if (active) {
            toast("充电监测已开启，超级岛开始刷新");
        } else if (ChargeIslandService.focusProtocol >= 3
                && ChargeIslandService.islandSupported
                && ChargeIslandService.focusPermission) {
            toast("已开启；未配开放平台 App ID，显示为普通常驻通知");
        } else if (ChargeIslandService.focusProtocol >= 2) {
            toast("已开启；没有焦点通知权限，先显示普通常驻通知");
        } else {
            toast("已开启常驻通知；本机没有超级岛，仍可看实时充电状态");
        }
        ui.removeCallbacks(refresh);
        ui.postDelayed(refresh, 300);
    }

    private void doStop() {
        ChargeIslandService.stop(this);
        toast("充电监测已停止");
        ui.removeCallbacks(refresh);
        ui.postDelayed(refresh, 300);
    }

    private void openNotificationSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            startActivity(i);
        } catch (Exception e) {
            try {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception ignored) {
                toast("打不开系统设置，请手动进入应用通知设置");
            }
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
