package com.tree0312.bhbench;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.util.Locale;

/**
 * v0.6.0 充电监测 —— 把实时充电状态同步到小米超级岛。
 *
 * <p>为什么需要前台服务：打游戏 / 导航 / 亮屏使用时看充电状态，人不在这个 App
 * 页面里，只有常驻通知能持续刷新；而插着电时系统不进 Doze，1 秒一次读取
 * BatteryManager 不会像息屏放电那样被 ROM 冻住（那件事见 issue #1，已经
 * 证明跟小米的省电策略硬扛没用，这里不扛：只做充电段）。
 *
 * <p>超级岛不是独立 API：给普通 Notification 的 extras 塞上
 * {@code miui.focus.param}（JSON，结构见 {@link IslandParam}）、
 * {@code miui.focus.pics}（图标 Bundle），再用同一个通知 id 更新即可。
 * 更新时 {@code enableFloat=false}，不每秒弹开大岛；没有焦点通知权限时
 * {@code filterWhenNoPermission=false}，自动退化成普通常驻通知，功能仍在。
 *
 * <p>口径：功率 = 电池侧 V × |I|（已扣掉机身负载和转换损耗），是<b>净充电
 * 功率</b>，不是充电器标称输出；CURRENT_NOW 读数本机实测系统性偏低约 16%
 * （∫I/ΔCC ≈ 0.84），所以岛上是「读数」，只当趋势看。页面文案里照实写。
 *
 * <p>刷新节奏：亮屏 1 秒、息屏 3 秒（充电时本来不进 Doze）。拔掉充电器后
 * 保留 1 分钟窗口防止误拔，超时自动停止。
 */
public class ChargeIslandService extends Service {

    private static final String TAG = "BhIsland";

    public static final String ACTION_START = "com.tree0312.bhbench.ISLAND_START";
    public static final String ACTION_STOP = "com.tree0312.bhbench.ISLAND_STOP";

    private static final int NOTIF_ID = 1003;
    private static final String CHANNEL_ID = "charging_monitor";

    /** 拔线后等待多久自动停止：给插头松动/短暂拔插留缓冲，又不至于整夜空跑。 */
    public static final long UNPLUG_STOP_MS = 60_000L;
    /** 亮屏（负载场景）与息屏的刷新间隔。 */
    public static final long INTERVAL_ACTIVE_MS = 1_000L;
    public static final long INTERVAL_IDLE_MS = 3_000L;
    /** 岛不主动消失：服务每秒续一次，停止时 cancel 通知即可。 */
    private static final int ISLAND_TIMEOUT_S = 3600;

    // ---- 供页面读取的运行态（同进程静态字段，不用 Binder）
    public static volatile boolean running = false;
    public static volatile long startedAtMs = 0L;
    public static volatile boolean lastPlugged = false;
    public static volatile boolean lastCharging = false;
    public static volatile boolean lastFull = false;
    public static volatile boolean lastScreenOn = false;
    public static volatile double lastPowerW = 0;
    public static volatile double lastCurrentMa = 0;
    public static volatile double lastVoltageV = 0;
    public static volatile double lastTempC = 0;
    public static volatile int lastSoc = -1;
    public static volatile double peakPowerW = 0;
    public static volatile double peakTempC = 0;
    public static volatile String lastState = "未开始";

    /** 能力快照，页面也读它，省得每次重查。 */
    public static volatile int focusProtocol = 0;
    public static volatile boolean focusPermission = false;
    public static volatile boolean islandSupported = false;
    /** 是否在 Manifest 配了小米开放平台 App ID —— 决定系统是否会放行出岛鉴权。 */
    public static volatile boolean xmsConfigured = false;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private BatteryManager bm;
    private PowerManager pm;
    private NotificationManager nm;
    private boolean foregroundStarted = false;
    private long unpluggedSinceMs = 0L;
    private long lastCapabilityCheckMs = 0L;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            long now = System.currentTimeMillis();
            try {
                maybeRefreshCapability(now);
                IslandParam.Frame f = readFrame(ChargeIslandService.this, bm, pm);
                if (!f.plugged) {
                    if (unpluggedSinceMs == 0L) unpluggedSinceMs = now;
                    if (now - unpluggedSinceMs >= UNPLUG_STOP_MS) {
                        Log.d(TAG, "拔线超过 " + (UNPLUG_STOP_MS / 1000) + " 秒，自动停止");
                        stopMonitor();
                        return;
                    }
                } else {
                    unpluggedSinceMs = 0L;
                }
                updateStats(f, now);
                showNotification(f);
            } catch (Exception e) {
                Log.w(TAG, "采样/通知刷新失败：" + e);
            }
            long delay = (lastScreenOn ? INTERVAL_ACTIVE_MS : INTERVAL_IDLE_MS);
            handler.postDelayed(this, delay);
        }
    };

    // ------------------------------------------------------------ 生命周期

    @Override public void onCreate() {
        super.onCreate();
        bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
        pm = (PowerManager) getSystemService(POWER_SERVICE);
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        createChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopMonitor();
            return START_NOT_STICKY;
        }
        if (!running) startMonitor();
        // 被系统重启时不自动续：用户没点开始就不要再发一条常驻通知
        return START_NOT_STICKY;
    }

    private void startMonitor() {
        long now = System.currentTimeMillis();
        startedAtMs = now;
        unpluggedSinceMs = 0L;
        peakPowerW = 0;
        peakTempC = 0;
        lastCapabilityCheckMs = 0L;
        running = true;

        refreshCapability();
        IslandParam.Frame f = readFrame(this, bm, pm);
        updateStats(f, now);
        f.elapsedS = 0;
        showNotification(f);
        Log.d(TAG, "监测开始 islandSupported=" + islandSupported
                + " protocol=" + focusProtocol
                + " canShowFocus=" + focusPermission
                + " xmsAppId=" + xmsConfigured
                + " state=" + lastState);
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, lastScreenOn ? INTERVAL_ACTIVE_MS : INTERVAL_IDLE_MS);
    }

    private void stopMonitor() {
        running = false;
        handler.removeCallbacks(tick);
        if (nm != null) nm.cancel(NOTIF_ID);
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            foregroundStarted = false;
        }
        stopSelf();
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(tick);
        if (running) {
            running = false;
            if (nm != null) nm.cancel(NOTIF_ID);
            if (foregroundStarted) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                foregroundStarted = false;
            }
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------ 入口

    public static void start(Context c) {
        Intent i = new Intent(c, ChargeIslandService.class).setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            c.startForegroundService(i);
        } else {
            c.startService(i);
        }
    }

    public static void stop(Context c) {
        // stopService 直接触发 onDestroy，通知和前台态在 onDestroy 里收干净；
        // 服务没在跑时返回 false，无副作用。
        try {
            c.stopService(new Intent(c, ChargeIslandService.class));
        } catch (Exception e) {
            Log.w(TAG, "stopService 失败：" + e);
        }
    }

    public static void refreshCapability(Context c) {
        focusProtocol = IslandSupport.protocol(c);
        focusPermission = IslandSupport.canShowFocus(c);
        islandSupported = IslandSupport.islandSupported();
        xmsConfigured = IslandSupport.hasXiaomiAppId(c);
    }

    private void refreshCapability() {
        refreshCapability(this);
    }

    private void maybeRefreshCapability(long now) {
        // 用户可能中途去系统设置打开「焦点通知」，每 10 秒重查一次，变化时重打日志
        if (lastCapabilityCheckMs == 0L || now - lastCapabilityCheckMs >= 10_000L) {
            boolean before = focusPermission;
            refreshCapability();
            lastCapabilityCheckMs = now;
            if (before != focusPermission) {
                Log.d(TAG, "焦点通知权限变化：" + focusPermission);
            }
        }
    }

    // ------------------------------------------------------------ 采样

    /**
     * 读一帧电池状态。同一份实现给服务和页面用，页面没开监测时也能实时预览。
     * 全部来自公开 API，不需要 root / adb。
     */
    public static IslandParam.Frame readFrame(Context c) {
        BatteryManager bm = c == null ? null
                : (BatteryManager) c.getSystemService(Context.BATTERY_SERVICE);
        PowerManager pm = c == null ? null
                : (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        return readFrame(c, bm, pm);
    }

    private static IslandParam.Frame readFrame(Context c, BatteryManager bm, PowerManager pm) {
        IslandParam.Frame f = new IslandParam.Frame();
        if (c == null) return f;
        Intent b;
        try {
            b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        } catch (Exception e) {
            b = null;
        }
        if (b == null) return f;

        int plugged = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        int st = b.getIntExtra(BatteryManager.EXTRA_STATUS,
                BatteryManager.BATTERY_STATUS_UNKNOWN);
        int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int mv = b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
        int tempTenth = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 250);

        f.plugged = plugged > 0;
        f.charging = st == BatteryManager.BATTERY_STATUS_CHARGING;
        f.full = st == BatteryManager.BATTERY_STATUS_FULL;
        f.screenOn = pm != null && pm.isInteractive();
        f.voltageV = mv / 1000.0;
        f.soc = (level >= 0 && scale > 0)
                ? Math.round(level * 100f / scale) : -1;
        f.tempC = tempTenth / 10.0;

        int curUa = bm != null
                ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
                : Integer.MIN_VALUE;
        boolean curOk = curUa != Integer.MIN_VALUE;
        f.currentMa = curOk ? Math.abs(curUa) / 1000.0 : 0;
        // 只在真充电时算功率：放电时 CURRENT_NOW 也是非零（符号各厂不同），
        // 不判 status 会把机身耗电当成「充电功率」—— 这是 v0.5.3 修过的老 bug。
        if (f.plugged && f.charging && curOk && mv > 0) {
            f.powerW = Math.abs((mv / 1000.0) * (curUa / 1_000_000.0));
        } else {
            f.powerW = 0;
        }
        return f;
    }

    private void updateStats(IslandParam.Frame f, long now) {
        lastPlugged = f.plugged;
        lastCharging = f.charging;
        lastFull = f.full;
        lastScreenOn = f.screenOn;
        lastPowerW = (f.plugged && f.charging) ? f.powerW : 0;
        lastCurrentMa = f.currentMa;
        lastVoltageV = f.voltageV;
        lastSoc = f.soc;
        lastTempC = f.tempC;
        lastState = IslandParam.stateLabel(f);
        if (lastPowerW > peakPowerW) peakPowerW = lastPowerW;
        if (f.tempC > peakTempC) peakTempC = f.tempC;
    }

    // ------------------------------------------------------------ 通知 / 岛

    private void createChannel() {
        if (nm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "充电监测", NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription("在通知栏和小米超级岛动态显示充电功率、电量与温度");
        ch.setSound(null, null);
        ch.enableVibration(false);
        ch.setShowBadge(false);
        ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(ch);
    }

    private void showNotification(IslandParam.Frame f) {
        if (nm == null) return;
        long now = System.currentTimeMillis();
        f.elapsedS = startedAtMs > 0 ? (now - startedAtMs) / 1000.0 : 0;

        int accent = Palette.of(this).accent;
        String highlight = String.format(Locale.US, "#%06X", accent & 0xFFFFFF);
        String islandJson = IslandParam.buildJson(f, highlight, ISLAND_TIMEOUT_S);

        Intent open = new Intent(this, ChargeIslandActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder nb = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("充电监测")
                .setContentText(IslandParam.baseContent(f)
                        + " · 已监测 " + IslandParam.duration(f.elapsedS))
                .setSubText(IslandParam.loadLabel(f))
                .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
                .setColor(accent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(pi);

        // 挂载超级岛参数：非小米 / 协议 <2 不挂，避免未知 extra 影响普通通知。
        if (IslandSupport.canAttachParam(this)) {
            Bundle extras = new Bundle();
            extras.putString("miui.focus.param", islandJson);
            Bundle pics = new Bundle();
            pics.putParcelable(IslandParam.PIC_KEY,
                    Icon.createWithResource(this, R.drawable.ic_battery));
            extras.putBundle("miui.focus.pics", pics);
            nb.addExtras(extras);
        }

        Notification n = nb.build();
        if (!foregroundStarted) {
            // 首帧必须走 startForeground，否则算「起了服务没挂前台」
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, n);
            }
            foregroundStarted = true;
        } else {
            nm.notify(NOTIF_ID, n);
        }
    }
}
