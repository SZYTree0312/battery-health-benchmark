"""充电器体检的库仑计校验（v0.5.7）。

真机常亮验证给出 ∫I/ΔCC ≈ 0.84，说明 CURRENT_NOW 读数系统性偏低约 16%。
充电器体检的功率由 V×CURRENT_NOW 算出，同样带这个比例偏差。体检本来就是
90 秒连续充电段，顺手读 CHARGE_COUNTER 就能现场算出这次的 ratio。

锁住的边界：
  - 读数 / 库仑计一致与固定偏低都能算出正确比值
  - 读不到库仑计、时长太短、库仑计变化太小、采样有空档 → 不给比值，但不影响体检有效
  - 新 9 列 CSV 读回 counter_mah；旧 7/8 列 CSV 兼容（counter=-1）
"""

from __future__ import annotations

import math
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from analyzer.probe import (  # noqa: E402
    AUDIT_MAX_GAP_MS, ProbePoint, analyze, load_probe_csv,
)


def series(seconds: float, read_a: float, true_a: float, *,
           with_counter: bool = True, gap_after: float | None = None,
           gap_s: float = 0.0, step_ms: float = 200.0,
           vbat: float = 4.0) -> list[ProbePoint]:
    """造一段连续充电数据。

    库仑计按 true_a 累计，并以 1 mAh 整数台阶变化（真机就是这样）；
    read_a 是 App 记录到的 CURRENT_NOW（可能偏低）。gap_after 秒后插一段
    没有采样点的空档，库仑计照常按 true_a 累计。
    """
    out: list[ProbePoint] = []
    n = int(round(seconds * 1000.0 / step_ms))
    for i in range(n + 1):
        nominal = i * step_ms / 1000.0
        t_s = nominal
        if gap_after is not None and nominal > gap_after + 1e-9:
            t_s = nominal + gap_s
        counter = (math.floor(true_a * t_s / 3.6 + 1e-9)
                   if with_counter else -1.0)
        out.append(ProbePoint(
            t_ms=t_s * 1000.0, vbat=vbat, ibat=-read_a, temp_c=30.0,
            soc_pct=50, status="charging", plugged=True,
            counter_mah=float(counter),
        ))
    return out


class CounterAuditTest(unittest.TestCase):

    def test_matching_reading_gives_ratio_one(self) -> None:
        r = analyze(series(90, 2.0, 2.0))
        self.assertTrue(r.valid)
        self.assertTrue(r.counter_audit_ok)
        self.assertEqual(r.counter_audit_note, "")
        self.assertAlmostEqual(r.integral_mah, 50.0, delta=0.1)
        self.assertAlmostEqual(r.counter_mah, 50.0, delta=0.1)
        self.assertAlmostEqual(r.counter_ratio, 1.0, delta=0.01)
        self.assertAlmostEqual(r.reading_mean_ma, 2000.0, delta=2.0)
        self.assertAlmostEqual(r.counter_mean_ma, 2000.0, delta=2.0)

    def test_low_reading_matches_device_bias_direction(self) -> None:
        # 读数 2.0 A，真实（库仑计）2.4 A → ratio 0.833，与真机 0.84 同向
        r = analyze(series(90, 2.0, 2.4))
        self.assertTrue(r.counter_audit_ok)
        self.assertAlmostEqual(r.counter_ratio, 50.0 / 60.0, delta=0.02)
        self.assertAlmostEqual(r.reading_mean_ma, 2000.0, delta=2.0)
        self.assertAlmostEqual(r.counter_mean_ma, 2400.0, delta=3.0)
        # 功率字段仍是原始读数口径，不偷偷改
        self.assertAlmostEqual(r.peak_w, 8.0, delta=0.01)

    def test_missing_counter_is_supplementary_only(self) -> None:
        r = analyze(series(90, 2.0, 2.0, with_counter=False))
        self.assertTrue(r.valid, "没有库仑计不代表体检无效")
        self.assertFalse(r.counter_audit_ok)
        self.assertIn("库仑计", r.counter_audit_note)

    def test_too_little_counter_change_skips_audit(self) -> None:
        # 60 秒 × 0.5 A = 8.3 mAh < 20 mAh；成果有效但不够做校验
        r = analyze(series(60, 0.5, 0.5))
        self.assertTrue(r.valid)
        self.assertFalse(r.counter_audit_ok)
        self.assertIn("分辨率不够", r.counter_audit_note)

    def test_too_short_skips_audit(self) -> None:
        r = analyze(series(20, 2.0, 2.0))
        self.assertTrue(r.valid)
        self.assertFalse(r.counter_audit_ok)
        self.assertIn("不足", r.counter_audit_note)

    def test_gap_skips_audit(self) -> None:
        r = analyze(series(90, 2.0, 2.0, gap_after=30.0, gap_s=5.0))
        self.assertTrue(r.valid)
        self.assertFalse(r.counter_audit_ok)
        self.assertIn("空档", r.counter_audit_note)
        self.assertGreater(AUDIT_MAX_GAP_MS, 3000.0 - 1e-9)

    def test_no_power_still_invalid(self) -> None:
        r = analyze(series(90, 0.0, 0.0))
        self.assertFalse(r.valid)


class CounterCsvTest(unittest.TestCase):

    def _load(self, text: str) -> list[ProbePoint]:
        with tempfile.TemporaryDirectory() as d:
            f = Path(d) / "probe.csv"
            f.write_text(text, encoding="utf-8")
            return load_probe_csv(str(f))

    def test_new_nine_column_csv_roundtrip(self) -> None:
        lines = ["t_s,vbat_v,ibat_a,temp_c,soc_pct,status,p_watt,plugged,counter_mah"]
        lines += [f"{i * 0.2:.1f},4.000,-2.000,30.0,50,charging,8.00,1,{1000 + i // 9}"
                  for i in range(451)]
        pts = self._load("\n".join(lines) + "\n")
        self.assertEqual(len(pts), 451)
        self.assertAlmostEqual(pts[0].counter_mah, 1000.0, delta=0.01)
        r = analyze(pts)
        self.assertTrue(r.counter_audit_ok)
        self.assertGreater(r.counter_ratio, 0.5)

    def test_old_eight_column_csv_has_no_counter(self) -> None:
        lines = ["t_s,vbat_v,ibat_a,temp_c,soc_pct,status,p_watt,plugged"]
        lines += [f"{i * 0.2:.1f},4.0,-2.0,30.0,50,charging,8.0,1"
                  for i in range(451)]
        pts = self._load("\n".join(lines) + "\n")
        self.assertEqual(len(pts), 451)
        self.assertTrue(all(p.counter_mah == -1.0 for p in pts))
        r = analyze(pts)
        self.assertTrue(r.valid)
        self.assertFalse(r.counter_audit_ok)

    def test_old_seven_column_csv_compatible(self) -> None:
        lines = ["t_s,vbat_v,ibat_a,temp_c,soc_pct,status,p_watt"]
        lines += [f"{i * 0.2:.1f},4.0,-2.0,30.0,50,charging,8.0"
                  for i in range(451)]
        pts = self._load("\n".join(lines) + "\n")
        self.assertTrue(all(p.plugged for p in pts))
        self.assertTrue(all(p.counter_mah == -1.0 for p in pts))


if __name__ == "__main__":
    unittest.main()
