package com.tree0312.bhbench;

/**
 * 充电器记录匹配与合并的纯算法层（v0.5.8）。
 *
 * <p>先说清物理边界：Android 在手机作为受电端时读不到充电器的 VID/PID、
 * 序列号或机型，USB 输入侧 VBUS/IBUS 也读不到。能拿来比的只有峰值功率、
 * 稳态功率、协议档位这些电学结果。
 *
 * <p>所以「同一款充电器」只能是推测：
 * <ul>
 *   <li>同名（且不是「未命名」）→ 用户自己说它们是同一个，确定性同款；</li>
 *   <li>异名但峰值 / 稳态都落在一个较窄容差内 → 只提示「疑似同款」，
 *       由用户确认，绝不自动覆盖（同瓦数不同品牌可能长得很像）。</li>
 * </ul>
 *
 * <p>独立成纯 Java 类，可脱离 Android SDK 在 JVM 里直接验证。
 */
public final class ChargerMatch {

    private ChargerMatch() {}

    /**
     * 疑似同款的相对容差（峰值、稳态各自独立判断）。
     *
     * <p>取 6%：真机同名同款两次测的差通常在 5% 以内；设 8% 会把档案里
     * 11.0 W 与 10.2 W 的联想 / 惠普也判成「相似」（其实稳态差 10%+）。
     */
    public static final double SAME_TOL = 0.06;

    /** 有效名字：空和占位名「未命名」不参与同名合并。 */
    public static boolean validName(String name) {
        if (name == null) return false;
        String n = name.trim();
        return !n.isEmpty() && !"未命名".equals(n);
    }

    /** 同名且双方都是有效名字。 */
    public static boolean sameName(String a, String b) {
        return validName(a) && validName(b) && a.trim().equals(b.trim());
    }

    /** 单个指标是否在容差内（相对 6%，0.2 W 下限避免近零值抖动）。 */
    public static boolean close(double a, double b) {
        if (a <= 0 || b <= 0) return false;
        double max = Math.max(a, b);
        return Math.abs(a - b) <= Math.max(0.2, SAME_TOL * max);
    }

    /**
     * 是否可能是同一款充电器。峰值、稳态、档位三项都要过：
     * - 峰值和稳态各自在 6% 内；
     * - 双方档位都非空时必须完全相同（档位差得太远就不用考虑）。
     */
    public static boolean similar(double peakA, double steadyA, String tierA,
                                  double peakB, double steadyB, String tierB) {
        if (peakA <= 0 || peakB <= 0) return false;
        String ta = tierA == null ? "" : tierA.trim();
        String tb = tierB == null ? "" : tierB.trim();
        if (!ta.isEmpty() && !tb.isEmpty() && !ta.equals(tb)) return false;
        return close(peakA, peakB) && close(steadyA, steadyB);
    }

    /** 相对偏差（%），用于提示「差多少」。 */
    public static double diffPct(double a, double b) {
        double max = Math.max(Math.abs(a), Math.abs(b));
        return max <= 0 ? 0 : Math.abs(a - b) / max * 100.0;
    }

    /** 合并规则：峰值取历史最好，稳态按已有次数加权平均，次数累加。 */
    public static double mergePeak(double oldPeak, double newPeak) {
        return Math.max(oldPeak, newPeak);
    }

    public static double mergeSteady(double oldSteady, int oldRuns, double newSteady) {
        int n = Math.max(0, oldRuns);
        return n <= 0 ? newSteady : (oldSteady * n + newSteady) / (n + 1);
    }
}
