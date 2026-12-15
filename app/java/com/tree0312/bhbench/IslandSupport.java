package com.tree0312.bhbench;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;

/**
 * 小米超级岛的设备能力与权限探测。
 *
 * 接口全部来自小米澎湃 OS 公开开发文档（pId=2131 / 2146）：
 *   - 是否支持岛：系统属性 persist.sys.feature.island
 *   - 焦点通知协议：Settings.System.notification_focus_protocol
 *                   1=OS1, 2=OS2, 3=OS3+ 超级岛
 *   - 应用是否被允许显示焦点通知：SystemUI 的 ContentProvider
 *     content://miui.statusbar.notification.public -> canShowFocus
 *
 * 非小米 / 旧版系统上这些接口不存在，全部 catch 后返回 false / 0，
 * 业务侧自动降级成普通常驻通知，不会崩。
 */
public final class IslandSupport {

    private IslandSupport() {}

    private static final Uri FOCUS_URI =
            Uri.parse("content://miui.statusbar.notification.public");

    public static int protocol(Context c) {
        try {
            return Settings.System.getInt(c.getContentResolver(),
                    "notification_focus_protocol", 0);
        } catch (Exception e) {
            return 0;
        }
    }

    public static boolean islandSupported() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object r = sp.getMethod("getBoolean", String.class, boolean.class)
                    .invoke(null, "persist.sys.feature.island", false);
            return r instanceof Boolean && (Boolean) r;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 应用自己查自己。用 adb shell（uid 2000）调会被 SystemUI 拒绝，
     * 必须由本应用进程执行；失败一律当作「没有权限」，走降级。
     */
    public static boolean canShowFocus(Context c) {
        try {
            Bundle extras = new Bundle();
            extras.putString("package", c.getPackageName());
            Bundle b = c.getContentResolver().call(FOCUS_URI, "canShowFocus", null, extras);
            return b != null && b.getBoolean("canShowFocus", false);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 是否配置了小米开放平台的 App ID（AndroidManifest 里
     * {@code com.xiaomi.xms.APP_ID}）。这是实际出岛的第二道硬门槛：
     * 没有它，即使本地「焦点通知」开关打开（canShowFocus=true）、
     * 协议版本 3，SystemUI 的 FocusPlugin 也会在鉴权阶段拿到
     * {@code AuthManager -300 scope mismatch} 并把焦点通知移除（实测 2026-12-15，
     * Xiaomi 25113PN0EC / HyperOS 4.0.6，scope=20032）。
     *
     * <p>平台要求：dev.mi.com 建应用 → 开通「小米超级岛」→ 上传签名指纹 →
     * 按 OAID 加设备白名单（30 天有效）→ 在 Manifest 写 App ID。
     */
    public static boolean hasXiaomiAppId(Context c) {
        try {
            ApplicationInfo ai = c.getPackageManager().getApplicationInfo(
                    c.getPackageName(), PackageManager.GET_META_DATA);
            if (ai == null || ai.metaData == null) return false;
            String id = ai.metaData.getString("com.xiaomi.xms.APP_ID");
            return id != null && !id.trim().isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 是否值得把 miui.focus.param 挂到通知上。
     *
     * 协议 ≥2 才能解析 param_v2；同时必须配了开放平台 App ID —— 实测没配时
     * 挂上去也不会出岛，系统每次 notify 都会向 XMS 发一轮鉴权（-300 scope
     * mismatch）再把焦点通知移除，白白多出每秒一次网络请求和通知重建。
     * 没配 App ID 就老老实实发普通常驻通知，功能完全一样（只是不上岛）。
     */
    public static boolean canAttachParam(Context c) {
        return protocol(c) >= 2 && hasXiaomiAppId(c);
    }

    /** 本机系统侧是否具备出岛条件（还没算平台 App ID 授权）。 */
    public static boolean localIslandReady(Context c) {
        return protocol(c) >= 3 && islandSupported() && canShowFocus(c)
                && hasXiaomiAppId(c);
    }

    /** 是否能真正出岛（协议 3 + 系统支持岛 + 焦点权限 + 平台 App ID）。 */
    public static boolean islandActive(Context c) {
        return localIslandReady(c);
    }
}
