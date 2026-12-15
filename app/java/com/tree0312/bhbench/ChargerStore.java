package com.tree0312.bhbench;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 充电器体检记录。
 *
 * 目的很具体：**同一台手机换着充电器充，看谁真的喂得动。**
 * 标称 120W 的充电器给别的手机可能只跑 25W，反过来也一样 ——
 * 光看充电器外壳上的字没用，得看这台手机实际吃进去多少。
 *
 * 每条记录只存结论（峰值/稳态/档位/名字/累计次数），不存曲线 —— 曲线在 CSV 里，
 * SharedPreferences 存几千个点是给自己找麻烦。最多留 12 条（按充电器条目算，
 * 同款重复体检合并进一条，不再拿重复记录占槽位）。
 *
 * v0.5.8：同一款充电器的重复测试会合并更新。同名（非「未命名」）视为用户
 * 确认的同款；异名近似由 ChargerMatch 判「疑似同款」并由界面让用户确认。
 * 合并口径：峰值取历史最好、稳态按已测次数加权平均、runs 累计。
 */
public final class ChargerStore {

    private ChargerStore() {}

    private static final String KEY = "charger_probes";
    private static final int KEEP = 12;

    public static class Entry {
        public long ts;
        public String name = "未命名";
        public double peakW;
        public double steadyW;
        public String tier = "";
        public long durationS;
        /** 这条记录累计合并了多少次体检。旧记录没有该字段，读出来按 1 次算。 */
        public int runs = 1;
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("bhbench", Context.MODE_PRIVATE);
    }

    public static List<Entry> load(Context c) {
        return decode(prefs(c).getString(KEY, ""));
    }

    /** 纯文本解码（与 Android 无关，方便在 JVM 里验证新旧格式兼容）。 */
    static List<Entry> decode(String raw) {
        List<Entry> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : raw.split(";;")) {
            String[] f = rec.split("\\|", -1);
            if (f.length < 6) continue;
            try {
                Entry e = new Entry();
                e.ts = Long.parseLong(f[0]);
                e.name = f[1].isEmpty() ? "未命名" : f[1];
                e.peakW = Double.parseDouble(f[2]);
                e.steadyW = Double.parseDouble(f[3]);
                e.tier = f[4];
                e.durationS = Long.parseLong(f[5]);
                // 第 7 列 runs 是 v0.5.8 才加的：老数据缺这一列时按 1 次算
                if (f.length > 6) {
                    int r = Integer.parseInt(f[6]);
                    e.runs = Math.max(1, r);
                }
                out.add(e);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    public static void add(Context c, Entry e) {
        e.runs = Math.max(1, e.runs);
        List<Entry> all = load(c);
        all.add(0, e);                       // 最新的在最前
        while (all.size() > KEEP) all.remove(all.size() - 1);
        saveAll(c, all);
    }

    /**
     * 用一次新结果更新已有记录（可同时合并多条同名旧记录）。
     *
     * @param targets    要被合并的已有记录（用 ts 定位）；可为多条同名旧记录
     * @param fresh      本次新结果（runs 应为 1）
     * @param resultName 合并后保留的名字
     */
    public static Entry mergeWithNew(Context c, List<Entry> targets, Entry fresh,
                                     String resultName) {
        return combine(c, targets, fresh, resultName);
    }

    /** 把多条已有记录手动合并成一条（无新测试）。 */
    public static Entry mergeExisting(Context c, List<Entry> targets, String resultName) {
        return combine(c, targets, null, resultName);
    }

    private static Entry combine(Context c, List<Entry> targets, Entry fresh,
                                 String resultName) {
        List<Entry> all = load(c);
        Set<Long> ids = new HashSet<>();
        if (targets != null) for (Entry t : targets) ids.add(t.ts);

        double peak = 0, steadySum = 0;
        int runs = 0;
        String tier = "";
        long durationS = 0;
        long newestTs = -1;
        for (Entry e : all) {
            if (!ids.contains(e.ts)) continue;
            int r = Math.max(1, e.runs);
            runs += r;
            steadySum += e.steadyW * r;
            peak = Math.max(peak, e.peakW);
            if (e.ts >= newestTs) {
                newestTs = e.ts;
                if (e.tier != null && !e.tier.isEmpty()) tier = e.tier;
                durationS = e.durationS;
            }
        }

        long mergedTs;
        if (fresh != null) {
            runs += 1;
            steadySum += fresh.steadyW;
            peak = Math.max(peak, fresh.peakW);
            if (fresh.tier != null && !fresh.tier.isEmpty()) tier = fresh.tier;
            durationS = fresh.durationS;
            mergedTs = fresh.ts > 0 ? fresh.ts : System.currentTimeMillis();
            if (mergedTs <= newestTs) mergedTs = newestTs + 1;
        } else {
            mergedTs = System.currentTimeMillis();
            if (mergedTs <= newestTs && newestTs > 0) mergedTs = newestTs + 1;
        }

        Entry merged = new Entry();
        merged.ts = mergedTs;
        merged.name = sanitize(resultName);
        merged.peakW = peak;
        merged.steadyW = runs > 0 ? steadySum / runs : 0;
        merged.tier = tier;
        merged.durationS = durationS;
        merged.runs = Math.max(1, runs);

        List<Entry> out = new ArrayList<>();
        out.add(merged);                    // 更新时间排到最前
        for (Entry e : all) if (!ids.contains(e.ts)) out.add(e);
        while (out.size() > KEEP) out.remove(out.size() - 1);
        saveAll(c, out);
        return merged;
    }

    public static void remove(Context c, long ts) {
        List<Entry> all = load(c);
        List<Entry> keep = new ArrayList<>();
        for (Entry x : all) {
            if (x.ts == ts) continue;
            keep.add(x);
        }
        saveAll(c, keep);
    }

    /** 改名。历史页里长按一条就能给「未命名」补上名字。 */
    public static void rename(Context c, long ts, String name) {
        List<Entry> all = load(c);
        for (Entry e : all) {
            if (e.ts == ts) e.name = sanitize(name);
        }
        saveAll(c, all);
    }

    public static void clear(Context c) {
        prefs(c).edit().remove(KEY).apply();
    }

    /** 导出用。CSV 一列一个字段，Excel / Python 都能直接读。 */
    public static String toCsv(Context c) {
        StringBuilder sb = new StringBuilder();
        sb.append("timestamp_ms,name,peak_w,steady_w,tier,duration_s,runs\n");
        for (Entry e : load(c)) {
            sb.append(e.ts).append(',')
              .append('"').append(e.name.replace("\"", "\"\"")).append('"').append(',')
              .append(String.format(Locale.US, "%.2f", e.peakW)).append(',')
              .append(String.format(Locale.US, "%.2f", e.steadyW)).append(',')
              .append('"').append(e.tier.replace("\"", "\"\"")).append('"').append(',')
              .append(e.durationS).append(',')
              .append(Math.max(1, e.runs)).append('\n');
        }
        return sb.toString();
    }

    private static String sanitize(String s) {
        String out = s == null ? "" : s.trim();
        if (out.isEmpty()) out = "未命名";
        return out.replace("|", " ").replace(";;", " ").replace("\n", " ");
    }

    private static void saveAll(Context c, List<Entry> all) {
        prefs(c).edit().putString(KEY, encode(all)).apply();
    }

    /** 纯文本编码（与 Android 无关，方便在 JVM 里验证新旧格式兼容）。 */
    static String encode(List<Entry> all) {
        StringBuilder sb = new StringBuilder();
        for (Entry x : all) {
            if (sb.length() > 0) sb.append(";;");
            sb.append(x.ts).append('|')
              .append(sanitize(x.name)).append('|')
              .append(String.format(Locale.US, "%.2f", x.peakW)).append('|')
              .append(String.format(Locale.US, "%.2f", x.steadyW)).append('|')
              .append(x.tier == null ? "" : x.tier.replace("|", " ")).append('|')
              .append(x.durationS).append('|')
              .append(Math.max(1, x.runs));
        }
        return sb.toString();
    }

    /** 和上一次不同充电器的对比，用来说明"这次和上次差多少"。 */
    public static String compareWithPrevious(Context c, Entry cur) {
        List<Entry> all = load(c);
        Entry prev = null;
        for (Entry e : all) {
            if (e.ts == cur.ts) continue;
            prev = e;
            break;
        }
        if (prev == null) return null;

        double dPeak = cur.peakW - prev.peakW;
        double dSteady = cur.steadyW - prev.steadyW;
        return String.format(Locale.US,
                "对比上次「%s」：峰值 %+.1f W（%.1f → %.1f），稳态 %+.1f W",
                prev.name, dPeak, prev.peakW, cur.peakW, dSteady);
    }
}
