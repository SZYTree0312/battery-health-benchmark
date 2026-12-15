"""充电器体检的数据分析。

对应 App 侧 `ChargerProbe.java` + `ProtocolGuess.java`，公式必须一致。

⚠️ 物理边界（写在这里免得以后自己忘了）：

    手机能读到的是**电池侧**的电压电流，读不到 USB 输入侧 VBUS/IBUS。
    中间隔着充电管理芯片，效率 85–92%。
    所以「功率」是电池吃进去的功率，不是充电器输出功率。
    协议同理：Android 没有公开 API，只能从功率台阶反推档位区间。

评测充电器要的恰好就是这个：标称多少不重要，能给这台手机喂多少才重要。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Iterable, Optional, Sequence

# 采样与判据，和 Java 侧逐字对齐
INTERVAL_MS = 200
DURATION_MS = 90_000
STEP_MIN_W = 2.0
STEP_MIN_REL = 0.15
STEP_MERGE_MS = 1500
CHARGER_EFFICIENCY = 0.88

# 库仑计校验（v0.5.7）：只在连续、够长的充电段里做，避免 1 mAh 量化带偏比值
AUDIT_MIN_CC_MAH = 20.0
AUDIT_MIN_S = 30.0
AUDIT_MAX_GAP_MS = 3000.0


@dataclass
class ProbePoint:
    t_ms: float
    vbat: float          # V
    ibat: float          # A，充电为正
    temp_c: float
    soc_pct: int
    status: str = ""
    # 与 Java 侧 ChargerProbe.Point 对齐：没插充电器时 p_watt 必须是 0。
    # 默认 False —— 采集侧少填一个字段时宁可判无效，也不要凭 abs(V×I)
    # 把放电电流读成一个正的「充电功率」。
    plugged: bool = False
    p_watt: float = 0.0
    # 体检时顺手读的库仑计剩余电荷（mAh）；读不到为 -1
    counter_mah: float = -1.0

    def __post_init__(self) -> None:
        if self.p_watt == 0.0:
            self.p_watt = abs(self.vbat * self.ibat) if self.plugged else 0.0


@dataclass
class ProbeResult:
    valid: bool = False
    note: str = ""
    points: int = 0
    duration_ms: float = 0.0
    peak_w: float = 0.0
    peak_at_ms: float = 0.0
    steady_w: float = 0.0
    stability_pct: float = 0.0
    steps: int = 0
    step_events: list[tuple[float, float]] = field(default_factory=list)
    energy_wh: float = 0.0
    avg_temp: float = 0.0
    peak_temp: float = 0.0
    peak_early: bool = False
    # ---- 库仑计校验（v0.5.7）
    counter_audit_ok: bool = False
    counter_audit_note: str = ""
    counter_mah: float = 0.0      # 有效充电段内 |ΔCC|
    integral_mah: float = 0.0     # 有效充电段内 ∫|I|dt
    reading_mean_ma: float = 0.0
    counter_mean_ma: float = 0.0
    counter_ratio: float = 0.0    # ∫|I|dt / |ΔCC|


def _median(v: Sequence[float]) -> float:
    if not v:
        return 0.0
    s = sorted(v)
    n = len(s)
    return s[n // 2] if n % 2 == 1 else (s[n // 2 - 1] + s[n // 2]) / 2.0


def detect_steps(pts: Sequence[ProbePoint]) -> list[tuple[float, float]]:
    """功率台阶：相邻点 ΔP ≥ max(2W, 15%)，1.5 秒内的合并成一次。"""
    out: list[tuple[float, float]] = []
    has_pending = False
    best_delta = 0.0
    best_ts = 0.0

    for i in range(1, len(pts)):
        prev, cur = pts[i - 1].p_watt, pts[i].p_watt
        dp = cur - prev
        if abs(dp) < STEP_MIN_W or abs(dp) / max(abs(prev), 1.0) < STEP_MIN_REL:
            continue

        ts = pts[i].t_ms - pts[0].t_ms
        if has_pending and ts - best_ts <= STEP_MERGE_MS:
            if abs(dp) > abs(best_delta):
                best_delta, best_ts = dp, ts
        else:
            if has_pending:
                out.append((best_ts / 1000.0, best_delta))
            best_delta, best_ts = dp, ts
            has_pending = True

    if has_pending:
        out.append((best_ts / 1000.0, best_delta))
    return out


def is_charge_point(p: ProbePoint) -> bool:
    """能不能算「充电器在给手机喂电」。与 Java 侧 isChargePoint 逐字对齐。

    只判电流方向不行（CURRENT_NOW 正负号各厂商不统一），只判 status 也不行
    （拔线瞬间有的 ROM 还留着 charging）。EXTRA_PLUGGED 是最硬的那个信号。
    """
    if not p.plugged:
        return False
    st = (p.status or "").lower()
    return st.startswith("charg") or st.startswith("full")


def looks_charging(pts: Sequence[ProbePoint]) -> bool:
    """这组点是不是在充电。过半即算，与 Java 侧 looksCharging 一致。"""
    if not pts:
        return False
    return sum(1 for p in pts if is_charge_point(p)) > len(pts) / 2


def analyze(pts: Sequence[ProbePoint]) -> ProbeResult:
    r = ProbeResult()
    if pts is None or len(pts) < 5:
        r.note = "采样点太少，至少要有 5 个"
        return r

    # 先摘掉非充电点。旧版直接拿全部点算，p_watt 又是 abs(V×I)，
    # 放电时负电流被取绝对值，会生成一份看着很正常的充电曲线。
    use = [p for p in pts if is_charge_point(p)]
    r.points = len(use)
    if len(use) < 5:
        r.note = "这段时间没有插充电器，测不出充电器功率"
        return r
    if len(use) < len(pts) * 0.8:
        r.note = "中途断开过充电器，这次不作数，插好再测"
        return r
    r.duration_ms = use[-1].t_ms - use[0].t_ms
    if r.duration_ms < 5000:
        r.note = "有效充电时长不足 5 秒，看不到协商和稳态"
        return r

    peak, peak_at = 0.0, 0.0
    temp_sum, temp_peak = 0.0, -100.0
    for p in use:
        if p.p_watt > peak:
            peak, peak_at = p.p_watt, p.t_ms - use[0].t_ms
        temp_sum += p.temp_c
        temp_peak = max(temp_peak, p.temp_c)

    r.peak_w = peak
    r.peak_at_ms = peak_at
    r.avg_temp = temp_sum / len(use)
    r.peak_temp = temp_peak
    r.peak_early = peak_at < r.duration_ms * 0.1

    tail = sorted(p.p_watt for p in use[len(use) // 2:])
    med = _median(tail)
    r.steady_w = med
    if med > 0.5 and tail:
        n = len(tail)
        p5 = tail[max(0, int(n * 0.05))]
        p95 = tail[min(n - 1, int(n * 0.95) - 1 if int(n * 0.95) - 1 >= 0 else 0)]
        r.stability_pct = (p95 - p5) / med * 100.0

    wh = 0.0
    for i in range(1, len(use)):
        dt = (use[i].t_ms - use[i - 1].t_ms) / 1000.0
        if dt <= 0:
            continue
        wh += (use[i - 1].p_watt + use[i].p_watt) / 2.0 * dt / 3600.0
    r.energy_wh = wh

    _audit_counter(use, r)

    r.step_events = detect_steps(use)
    r.steps = len(r.step_events)

    r.valid = r.peak_w > 0.5
    if not r.valid:
        r.note = "已经充满或功率太小，测不出充电器能力"
    return r


def _audit_counter(use: Sequence[ProbePoint], r: ProbeResult) -> None:
    """库仑计交叉校验（v0.5.7），与 Java 侧 ChargerProbe.auditCounter 逐字对齐。

    充电器体检的功率来自 V × CURRENT_NOW，而真机常亮验证给出 ∫I/ΔCC ≈ 0.84。
    体检本身就是 90 秒连续充电段，顺手读 CHARGE_COUNTER 就能现场算比值。

    只做诊断，不改写 peak_w / steady_w —— 整段平均比值套到峰值上仍只是估计。
    库仑计 1 mAh 分辨率：要求时长 ≥30 秒、|ΔCC| ≥20 mAh、相邻点 ≤3 秒。
    """
    if len(use) < 2:
        r.counter_audit_note = "采样点太少"
        return
    if use[0].counter_mah < 0:
        r.counter_audit_note = "这台设备读不到库仑计（CHARGE_COUNTER）"
        return
    max_gap = 0.0
    for a, b in zip(use, use[1:]):
        if b.counter_mah < 0:
            r.counter_audit_note = "这台设备读不到库仑计（CHARGE_COUNTER）"
            return
        max_gap = max(max_gap, b.t_ms - a.t_ms)
    duration_s = (use[-1].t_ms - use[0].t_ms) / 1000.0
    if duration_s < AUDIT_MIN_S:
        r.counter_audit_note = f"有效充电时长不足 {AUDIT_MIN_S:.0f} 秒，库仑计校验样本太短"
        return
    if max_gap > AUDIT_MAX_GAP_MS:
        r.counter_audit_note = (
            f"采样有空档（最长 {max_gap / 1000.0:.1f} 秒），这次不做库仑计校验")
        return
    dcc = abs(use[-1].counter_mah - use[0].counter_mah)
    if dcc < AUDIT_MIN_CC_MAH:
        r.counter_audit_note = (
            f"库仑计只变化了 {dcc:.0f} mAh（需 ≥{AUDIT_MIN_CC_MAH:.0f}），分辨率不够校验")
        return
    q = 0.0
    for a, b in zip(use, use[1:]):
        dt = (b.t_ms - a.t_ms) / 1000.0
        if dt <= 0:
            continue
        q += (abs(a.ibat) + abs(b.ibat)) / 2.0 * dt / 3.6  # A·s → mAh
    if q <= 0:
        r.counter_audit_note = "电流读数全为 0，无法校验"
        return
    r.counter_audit_ok = True
    r.counter_audit_note = ""
    r.counter_mah = dcc
    r.integral_mah = q
    r.counter_ratio = q / dcc
    r.reading_mean_ma = q * 3600.0 / duration_s
    r.counter_mean_ma = dcc * 3600.0 / duration_s


# ---------------------------------------------------------------- 协议推断

@dataclass
class Guess:
    tier: str = ""
    candidates: str = ""
    confidence: str = "低"
    reason: str = ""
    input_w: float = 0.0
    verdict: str = ""


def guess_protocol(r: ProbeResult, charging: bool = True) -> Guess:
    """由电池侧功率反推输入档位区间。

    置信度最高只给「中」。这不是保守，是这个测量方法的上限 ——
    看不到 VBUS 就分不清 20V/2.75A 和 11V/5A。
    """
    g = Guess()
    if r is None or not r.valid:
        g.verdict = "没采到有效的充电数据，判断不了"
        return g
    if not charging:
        g.verdict = "这段时间不在充电，协议无从谈起"
        return g

    g.input_w = r.peak_w / CHARGER_EFFICIENCY
    w = g.input_w

    tiers = [
        (7.5, "5V/1.5A 级", "BC1.2 基础档 / 电脑 USB 口", "中"),
        (12.5, "5V/2A 级", "BC1.2 上限 / Apple 2.4A / 5V 直充", "中"),
        (20.0, "9V/2A 级", "QC2 / PD 15–18W", "中"),
        (30.0, "9V/3A 级", "QC3 / PD 27W", "中"),
        (45.0, "11V/3A 或 15V/2A 级", "PD 30–40W / SCP 33W", "低"),
        (65.0, "20V/2.25A 或 11V/5A 级", "PD 45W / SCP 55W", "低"),
        (100.0, "20V/3.25A 或 10V/6.5A 级", "PD 65W / SCP 66W", "低"),
    ]
    for edge, tier, cand, conf in tiers:
        if w < edge:
            g.tier, g.candidates, g.confidence = tier, cand, conf
            break
    else:
        g.tier, g.candidates, g.confidence = "20V/5A 以上", "PD 100W+ / 私有大电流协议", "低"

    why = f"电池侧峰值 {r.peak_w:.1f} W，按 88% 效率反推输入约 {g.input_w:.1f} W"
    if r.steps > 0:
        why += f"；起始阶段检测到 {r.steps} 次功率台阶，说明发生过协商"
        if g.input_w < 12.5:
            g.confidence = "中"
            why += "，但功率停在 5V 区间，可能是协商没谈成"
    else:
        why += "；没有检测到台阶，可能是 5V 基础档，或采样开始得太晚错过了协商"
        if g.input_w >= 20:
            g.confidence = "低"
    g.reason = why

    if r.peak_early:
        g.verdict = (f"峰值 {r.peak_w:.1f} W 出现在第 {r.peak_at_ms / 1000:.0f} 秒，"
                     f"之后掉到 {r.steady_w:.1f} W —— 冲得上去但压不住，"
                     "多半是温度或输入功率限制介入")
    else:
        g.verdict = f"峰值 {r.peak_w:.1f} W，稳态 {r.steady_w:.1f} W，能维持在峰值附近"
    return g


def health_note(r: ProbeResult) -> str:
    if r is None or not r.valid:
        return ""
    parts: list[str] = []
    if r.stability_pct > 0:
        if r.stability_pct < 8:
            parts.append(f"输出很稳（稳态波动 {r.stability_pct:.1f}%）")
        elif r.stability_pct < 20:
            parts.append(f"输出有起伏（稳态波动 {r.stability_pct:.1f}%）")
        else:
            parts.append(f"输出抖得厉害（稳态波动 {r.stability_pct:.1f}%），"
                         "可能是线材压降或充电器保护在反复动作")
    if r.energy_wh > 0:
        parts.append(f"{r.duration_ms / 60000:.2f} 分钟充进 {r.energy_wh:.3f} Wh")
    if r.peak_temp > 0:
        parts.append(f"电池温度 {r.avg_temp:.1f} °C（峰值 {r.peak_temp:.1f} °C）")
    return "；".join(parts)


def load_probe_csv(path: str) -> list[ProbePoint]:
    """读 App 导出的 probe_*.csv。"""
    out: list[ProbePoint] = []
    with open(path, "r", encoding="utf-8") as f:
        for i, line in enumerate(f):
            line = line.strip()
            if not line or i == 0:
                continue
            p = line.split(",")
            if len(p) < 7:
                continue
            try:
                st = p[5]
                # 旧版 CSV 没有 plugged 列：按 status 推断，别把老数据全判废。
                plugged = (int(float(p[7])) > 0 if len(p) > 7
                           else st.lower().startswith(("charg", "full")))
                temp_raw, soc_raw = p[3], p[4]
                # App 旧版把 temp_c / soc_pct 两列的值写反了：表头是
                # temp_c,soc_pct，实际却是 soc,temp。新版是 %.1f,%d，
                # 靠小数点在哪一侧就能无损认出来。
                if "." not in temp_raw and "." in soc_raw:
                    temp_raw, soc_raw = soc_raw, temp_raw
                counter_mah = float(p[8]) if len(p) > 8 else -1.0
                out.append(ProbePoint(
                    t_ms=float(p[0]) * 1000.0,
                    vbat=float(p[1]),
                    ibat=float(p[2]),
                    temp_c=float(temp_raw),
                    soc_pct=int(float(soc_raw)),
                    status=st,
                    plugged=plugged,
                    p_watt=float(p[6]),
                    counter_mah=counter_mah,
                ))
            except ValueError:
                continue
    return out
