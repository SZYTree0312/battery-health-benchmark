package com.tree0312.bhbench;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 小米超级岛（HyperOS 3/4 焦点通知）参数构造 —— 纯 Java，方便脱离 Android 验证。
 *
 * 协议来源：小米澎湃 OS 开发者平台《开发指南》pId=2131 的 param_v2 结构与
 * 《小米超级岛模板库》2026-01 版；字段组合采用真机验证过的「A 区图文组件 1 +
 * B 区普通文本组件」：
 *
 *   param_v2
 *     ├─ param_island.bigIslandArea.imageTextInfoLeft  A 区：图标 + 前小字 + 大字 + 后小字
 *     ├─ param_island.bigIslandArea.textInfo           B 区：大字 + 后小字
 *     ├─ param_island.smallIslandArea.picInfo          小岛：只放图标
 *     ├─ baseInfo                                      通知栏 / 展开态文本
 *     └─ ticker / aodTitle                             状态栏与息屏
 *
 * 这是非公开接口：少一个必传字段的后果通常是该区域空白，多一个不认识的 key
 * 可能让整条通知退化。所以这里只输出文档和真机样例里出现过的字段，不做花活。
 *
 * 文案边界：A/B 区大字建议 ≤4 个汉字，超长会被系统降级或裁切（无滚动）。
 * 本类把主数字压在 5 个 ASCII 字符以内（17.6W / 100% / 38.2°C），并标 narrowFont。
 *
 * 物理边界：功率是电池侧 V × I，已扣掉机身自身负载和充电转换损耗，不是充电器
 * 标称输出；CURRENT_NOW 读数在本机实测系统性偏低约 16%（∫I/ΔCC≈0.84），
 * 页面上必须照实说明「读数只作趋势参考」。
 */
public final class IslandParam {

    private IslandParam() {}

    /** miui.focus.pics 里的自定义图标 key，JSON 里的每个 pic 都必须叫这个。 */
    public static final String PIC_KEY = "miui.focus.pic_battery";
    public static final String BUSINESS = "charging_monitor";
    public static final String DEFAULT_HIGHLIGHT = "#1D9E75";
    /** 官方硬上限：miui.focus.param 字符串 ≤ 3072 字节。 */
    public static final int MAX_JSON_BYTES = 3072;

    /**
     * 一帧电池状态。时间轴由调用方补：{@link #buildJson} 只用 elapsedS 拼
     * baseInfo.extraTitle，不参与任何计算。
     */
    public static class Frame {
        public boolean plugged = false;
        /** status == BATTERY_STATUS_CHARGING */
        public boolean charging = false;
        /** status == BATTERY_STATUS_FULL */
        public boolean full = false;
        /** 屏幕亮着 = 用户正在使用手机，属于负载充电场景 */
        public boolean screenOn = false;
        public double voltageV = 0;
        /** CURRENT_NOW 绝对值，mA；读不到为 0 */
        public double currentMa = 0;
        /** 电池侧净充电功率 W；未插电 / 未充电时为 0 */
        public double powerW = 0;
        public int soc = -1;
        public double tempC = 0;
        /** 本次监测已持续秒数，只用于展示 */
        public double elapsedS = 0;
    }

    /** 真正在充电（状态 charging 且插着电）。 */
    public static boolean charging(Frame f) {
        return f != null && f.plugged && f.charging;
    }

    /** 插着电且在充或已充满。 */
    public static boolean active(Frame f) {
        return f != null && f.plugged && (f.charging || f.full);
    }

    /** 纯文本状态：充电中 / 已充满 / 未充电 / 未插电。 */
    public static String stateLabel(Frame f) {
        if (f == null) return "未开始";
        if (!f.plugged) return "未插电";
        if (f.full) return "已充满";
        if (f.charging) return "充电中";
        return "未充电";
    }

    /** 岛上的场景标签：亮屏负载 / 息屏充电 / 已充满 / 未插电 … */
    public static String loadLabel(Frame f) {
        if (f == null) return "未开始";
        if (!f.plugged) return "未插电";
        if (f.full) return "已充满";
        if (!f.charging) return "已插电";
        return f.screenOn ? "亮屏负载" : "息屏充电";
    }

    public static String socText(Frame f) {
        if (f == null || f.soc < 0) return "—";
        return Math.min(100, Math.max(0, f.soc)) + "%";
    }

    public static String powerText(Frame f) {
        if (f == null) return "—";
        double w = f.plugged && f.charging ? Math.max(0, f.powerW) : 0;
        return String.format(Locale.US, "%.1fW", w);
    }

    public static String currentText(Frame f) {
        if (f == null) return "—";
        double ma = Math.max(0, f.currentMa);
        if (ma >= 1000) return String.format(Locale.US, "%.2fA", ma / 1000.0);
        return String.format(Locale.US, "%.0fmA", ma);
    }

    public static String tempText(Frame f) {
        if (f == null) return "—";
        return String.format(Locale.US, "%.1f°C", f.tempC);
    }

    /** 状态栏 / 息屏短文案。 */
    public static String ticker(Frame f) {
        if (f == null) return "充电监测";
        if (!f.plugged) return "未插电 · " + socText(f);
        if (f.full) return "已充满 · " + socText(f) + " · " + tempText(f);
        if (!f.charging) return "未充电 · " + socText(f);
        return (f.screenOn ? "亮屏充电 " : "充电 ")
                + powerText(f) + " · " + socText(f) + " · " + tempText(f);
    }

    /**
     * 通知栏正文（也用于没有超级岛权限时的普通通知）。
     * 状态标签由 subText / island specialTitle 单独给，这里不重复写「已充满」
     * —— 真机通知卡片上标题、标签、正文各占一行，重复三遍很吵。
     */
    public static String baseContent(Frame f) {
        if (f == null) return "等待电池数据";
        if (!f.plugged) return socText(f) + " · " + tempText(f) + " · 等待充电器";
        if (f.full) return socText(f) + " · " + tempText(f) + " · 可拔线";
        if (!f.charging) return socText(f) + " · " + tempText(f) + " · 未充电";
        return powerText(f) + " · " + currentText(f) + " · " + socText(f) + " · " + tempText(f);
    }

    /** A 区前面的小字。 */
    public static String frontTitle(Frame f) {
        if (f == null) return "监测";
        if (!f.plugged) return "未插电";
        if (f.full) return "已充满";
        if (!f.charging) return "已插电";
        return f.screenOn ? "亮屏充电" : "充电中";
    }

    /** A 区大字。 */
    public static String bigTitle(Frame f) {
        if (f == null) return "—";
        if (f.plugged && f.charging) return powerText(f);
        if (f.full) return socText(f);
        if (f.plugged) return socText(f);
        return socText(f);
    }

    /** A 区后置小字。 */
    public static String bigContent(Frame f) {
        if (f == null) return "—";
        if (!f.plugged) return tempText(f);
        if (f.full) return "可拔线";
        if (!f.charging) return "未充电";
        return socText(f);
    }

    /** B 区大字。 */
    public static String sideTitle(Frame f) {
        if (f == null) return "—";
        if (!f.plugged) return "等待";
        if (f.full) return tempText(f);
        if (!f.charging) return tempText(f);
        return currentText(f);
    }

    /** B 区后置小字。 */
    public static String sideContent(Frame f) {
        if (f == null) return "";
        if (!f.plugged) return "充电";
        if (f.full) return "电池";
        if (!f.charging) return "电池";
        return tempText(f);
    }

    /** mm:ss，超过一小时 h:mm:ss。 */
    public static String duration(double seconds) {
        long s = Math.max(0, Math.round(seconds));
        long h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, sec);
        return String.format(Locale.US, "%02d:%02d", m, sec);
    }

    /** 构造 miui.focus.param 的 JSON 字符串。 */
    public static String buildJson(Frame f, String highlightColor, int islandTimeoutS) {
        Frame x = f == null ? new Frame() : f;
        String color = normalizeColor(highlightColor);
        int timeout = Math.max(1, islandTimeoutS);

        StringBuilder sb = new StringBuilder(1536);
        sb.append("{\"param_v2\":{");
        sb.append("\"protocol\":1");
        sb.append(",\"business\":").append(q(BUSINESS));
        sb.append(",\"updatable\":true");
        // 更新时不自动展开（每一秒都弹开大岛会打断用户）；首次也不强行展开，
        // 留在状态栏胶囊里，用户想看详情自己点。
        sb.append(",\"enableFloat\":false");
        sb.append(",\"islandFirstFloat\":false");
        // 没有焦点通知权限时退化成普通常驻通知，而不是整条被系统丢掉。
        sb.append(",\"filterWhenNoPermission\":false");
        sb.append(",\"timeout\":720");
        sb.append(",\"islandTimeout\":").append(timeout);
        sb.append(",\"ticker\":").append(q(ticker(x)));
        sb.append(",\"tickerPic\":").append(q(PIC_KEY));
        sb.append(",\"aodTitle\":").append(q(ticker(x)));
        sb.append(",\"aodPic\":").append(q(PIC_KEY));

        sb.append(",\"param_island\":{");
        sb.append("\"islandProperty\":1");
        sb.append(",\"islandOrder\":true");
        sb.append(",\"islandTimeout\":").append(timeout);
        sb.append(",\"highlightColor\":").append(q(color));

        // A 区：应用图标 + 充电状态小字 + 净功率大字 + 电量小字
        sb.append(",\"bigIslandArea\":{\"imageTextInfoLeft\":{");
        sb.append("\"type\":1");
        sb.append(",\"picInfo\":{\"type\":1,\"pic\":").append(q(PIC_KEY)).append("}");
        sb.append(",\"textInfo\":{");
        sb.append("\"frontTitle\":").append(q(frontTitle(x)));
        sb.append(",\"title\":").append(q(bigTitle(x)));
        sb.append(",\"content\":").append(q(bigContent(x)));
        sb.append(",\"showHighlightColor\":true");
        sb.append(",\"narrowFont\":true");
        sb.append("}},");

        // B 区：电流大字 + 温度小字（无功率场景显示温度/提示）
        sb.append("\"textInfo\":{");
        sb.append("\"title\":").append(q(sideTitle(x)));
        sb.append(",\"content\":").append(q(sideContent(x)));
        sb.append(",\"showHighlightColor\":false");
        sb.append(",\"narrowFont\":true");
        sb.append("}},");

        // 小岛：只放图标，不塞数字 —— 胶囊宽度由系统按模板决定，塞多了会被裁
        sb.append("\"smallIslandArea\":{\"picInfo\":{\"type\":1,\"pic\":")
                .append(q(PIC_KEY)).append("}}");
        sb.append("},"); // param_island

        // 通知栏 / 展开态
        sb.append("\"baseInfo\":{");
        sb.append("\"type\":1");
        sb.append(",\"title\":").append(q("充电监测"));
        sb.append(",\"subTitle\":").append(q(subTitle(x)));
        sb.append(",\"content\":").append(q(baseContent(x)));
        sb.append(",\"specialTitle\":").append(q(loadLabel(x)));
        sb.append(",\"extraTitle\":").append(q("已监测 " + duration(x.elapsedS)));
        sb.append(",\"showDivider\":true");
        sb.append(",\"showContentDivider\":true");
        sb.append("}");
        sb.append("}}");
        return sb.toString();
    }

    private static String subTitle(Frame x) {
        if (!x.plugged) return "等待充电器 · 电池侧读数";
        if (x.full) return "充电完成 · 可拔线";
        if (!x.charging) return "已插电 · 未充电";
        return (x.screenOn ? "亮屏使用中" : "息屏充电") + " · 电池侧净功率";
    }

    /** 只接受 #RRGGBB，其他一律回退默认色，避免把脏字符串拼进 JSON。 */
    static String normalizeColor(String color) {
        if (color == null) return DEFAULT_HIGHLIGHT;
        String c = color.trim();
        if (c.length() == 7 && c.charAt(0) == '#') {
            boolean ok = true;
            for (int i = 1; i < 7; i++) {
                char ch = c.charAt(i);
                boolean hex = (ch >= '0' && ch <= '9')
                        || (ch >= 'a' && ch <= 'f') || (ch >= 'A' && ch <= 'F');
                if (!hex) { ok = false; break; }
            }
            if (ok) return c.toUpperCase(Locale.US);
        }
        return DEFAULT_HIGHLIGHT;
    }

    public static int byteLength(String s) {
        return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
    }

    /** JSON 字符串转义（本类输入都可控，仍然按规范转义，防止异常字符弄坏整条 payload）。 */
    static String q(String s) {
        if (s == null) return "\"\"";
        StringBuilder b = new StringBuilder(s.length() + 2);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (ch < 0x20) {
                        b.append(String.format(Locale.US, "\\u%04x", (int) ch));
                    } else {
                        b.append(ch);
                    }
            }
        }
        b.append('"');
        return b.toString();
    }
}
