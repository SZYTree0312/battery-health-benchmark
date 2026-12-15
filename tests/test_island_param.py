"""超级岛参数（IslandParam.java）的回归锁。

小米超级岛靠通知 extras 里的 miui.focus.param JSON 渲染。字段少一个或拼错，
系统不是报错，而是那块区域空白或整条通知退化 —— 所以这里锁三件事：
  1. JSON 能被标准解析，param_v2 / param_island / bigIslandArea / baseInfo 齐全
  2. 文案与物理状态一致：亮屏负载充电显示功率、满电不显示假的充电功率、
     拔线显示未插电、未充电不冒充充电
  3. 所有 pic 引用同一个 miui.focus.pics key；JSON ≤ 3072 字节；
     非 #RRGGBB 的强调色回退默认值

Java 侧不依赖 Android，直接在本机 JDK 上编译运行；没有 javac 的环境跳过。
"""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
JAVA_SRC = ROOT / "app" / "java" / "com" / "tree0312" / "bhbench" / "IslandParam.java"
PROBE_SRC = ROOT / "tests" / "java" / "com" / "tree0312" / "bhbench" / "IslandParamProbe.java"
PIC_KEY = "miui.focus.pic_battery"


def _jdk_bin(name: str) -> str | None:
    """优先 JAVA_HOME，其次本机打包用的 JDK 17，再退 PATH。"""
    exe = name + (".exe" if os.name == "nt" else "")
    candidates = []
    jh = os.environ.get("JAVA_HOME")
    if jh:
        candidates.append(Path(jh) / "bin" / exe)
    candidates.append(Path("D:/android-build-tools/jdk-17.0.20.1+1/bin") / exe)
    for c in candidates:
        if c.exists():
            return str(c)
    return shutil.which(name)


class IslandParamTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls) -> None:
        javac = _jdk_bin("javac")
        java = _jdk_bin("java")
        if not javac or not java:
            raise unittest.SkipTest("没有可用的 JDK（javac/java），跳过 IslandParam JVM 验证")
        cls._tmp = tempfile.TemporaryDirectory()
        out = Path(cls._tmp.name)
        cp = subprocess.run(
            [javac, "-encoding", "UTF-8", "-d", str(out), str(JAVA_SRC), str(PROBE_SRC)],
            capture_output=True, text=True, encoding="utf-8", errors="replace",
        )
        if cp.returncode != 0:
            raise AssertionError("IslandParam 编译失败：\n" + cp.stdout + cp.stderr)
        rp = subprocess.run(
            [java, "-Dfile.encoding=UTF-8", "-cp", str(out),
             "com.tree0312.bhbench.IslandParamProbe"],
            capture_output=True, text=True, encoding="utf-8", errors="replace",
            timeout=30,
        )
        if rp.returncode != 0:
            raise AssertionError("IslandParamProbe 运行失败：\n" + rp.stdout + rp.stderr)
        cls.cases: dict[str, dict] = {}
        cur: dict = {}
        for line in rp.stdout.splitlines():
            if line == "END":
                cls.cases[cur["CASE"]] = cur
                cur = {}
            elif "=" in line:
                k, v = line.split("=", 1)
                cur[k] = v
        if len(cls.cases) != 5:
            raise AssertionError(f"探针输出解析异常，得到 {list(cls.cases)}")
        cls.parsed = {k: json.loads(v["JSON"]) for k, v in cls.cases.items()}

    @classmethod
    def tearDownClass(cls) -> None:
        tmp = getattr(cls, "_tmp", None)
        if tmp is not None:
            tmp.cleanup()

    def test_core_shape_and_pics_consistency(self) -> None:
        for name, doc in self.parsed.items():
            with self.subTest(case=name):
                v2 = doc["param_v2"]
                self.assertEqual(v2["protocol"], 1)
                self.assertEqual(v2["business"], "charging_monitor")
                self.assertTrue(v2["updatable"])
                self.assertFalse(v2["enableFloat"], "更新时不该每秒弹开大岛")
                self.assertFalse(v2["islandFirstFloat"])
                self.assertFalse(v2["filterWhenNoPermission"], "无权限要降级为普通通知")
                self.assertEqual(v2["tickerPic"], PIC_KEY)
                self.assertEqual(v2["aodPic"], PIC_KEY)

                island = v2["param_island"]
                self.assertEqual(island["islandProperty"], 1)
                self.assertTrue(island["islandOrder"])
                big = island["bigIslandArea"]
                a = big["imageTextInfoLeft"]
                self.assertEqual(a["type"], 1)
                self.assertEqual(a["picInfo"]["pic"], PIC_KEY)
                self.assertIn("frontTitle", a["textInfo"])
                self.assertIn("title", a["textInfo"])
                self.assertIn("content", a["textInfo"])
                self.assertTrue(a["textInfo"]["narrowFont"])
                b = big["textInfo"]
                self.assertIn("title", b)
                self.assertIn("content", b)
                self.assertEqual(island["smallIslandArea"]["picInfo"]["pic"], PIC_KEY)

                base = v2["baseInfo"]
                self.assertEqual(base["type"], 1)
                self.assertEqual(base["title"], "充电监测")
                self.assertTrue(base["content"])
                self.assertIn("已监测 ", base["extraTitle"])

                # 每个 pic 引用都必须有同名 miui.focus.pics key（这里只有一个固定 key）
                def walk(o):
                    if isinstance(o, dict):
                        for k, v in o.items():
                            if k == "pic" and isinstance(v, str):
                                self.assertEqual(v, PIC_KEY)
                            walk(v)
                    elif isinstance(o, list):
                        for x in o:
                            walk(x)
                walk(doc)

    def test_charging_under_screen_load(self) -> None:
        c = self.cases["charging"]
        self.assertEqual(c["STATE"], "充电中")
        self.assertEqual(c["LOAD"], "亮屏负载")
        self.assertEqual(c["TITLE"], "17.6W")
        self.assertEqual(c["TICKER"], "亮屏充电 17.6W · 64% · 38.2°C")
        self.assertTrue(c["CONTENT"].startswith("17.6W · 1.86A · 64% · 38.2°C"))
        v2 = self.parsed["charging"]["param_v2"]
        island = v2["param_island"]
        self.assertEqual(island["highlightColor"], "#00AAFF", "小写色值要规范成 #RRGGBB")
        self.assertEqual(island["islandTimeout"], 3600)
        a = island["bigIslandArea"]["imageTextInfoLeft"]["textInfo"]
        self.assertEqual(a["title"], "17.6W")
        self.assertEqual(a["content"], "64%")
        self.assertEqual(a["frontTitle"], "亮屏充电")
        b = island["bigIslandArea"]["textInfo"]
        self.assertEqual(b["title"], "1.86A")
        self.assertEqual(b["content"], "38.2°C")
        self.assertEqual(v2["baseInfo"]["specialTitle"], "亮屏负载")
        self.assertEqual(v2["baseInfo"]["extraTitle"], "已监测 01:12")
        self.assertEqual(v2["ticker"], "亮屏充电 17.6W · 64% · 38.2°C")

    def test_screen_off_charging_uses_hour_format(self) -> None:
        c = self.cases["charging_idle"]
        self.assertEqual(c["LOAD"], "息屏充电")
        self.assertEqual(c["TITLE"], "28.4W")
        v2 = self.parsed["charging_idle"]["param_v2"]
        self.assertEqual(v2["baseInfo"]["extraTitle"], "已监测 1:00:00")
        self.assertIn("息屏充电", v2["baseInfo"]["subTitle"])
        self.assertEqual(v2["param_island"]["bigIslandArea"]["textInfo"]["title"], "6.30A")

    def test_full_does_not_fake_charging_power(self) -> None:
        c = self.cases["full"]
        self.assertEqual(c["STATE"], "已充满")
        self.assertEqual(c["LOAD"], "已充满")
        self.assertEqual(c["TITLE"], "100%")
        self.assertEqual(c["CONTENT"], "100% · 16.6°C · 可拔线")
        self.assertNotIn("0.0W", c["TICKER"])
        self.assertEqual(c["TICKER"], "已充满 · 100% · 16.6°C")
        v2 = self.parsed["full"]["param_v2"]
        self.assertEqual(v2["param_island"]["highlightColor"], "#1D9E75",
                         "非法强调色必须回退默认值")
        a = v2["param_island"]["bigIslandArea"]["imageTextInfoLeft"]["textInfo"]
        self.assertEqual(a["frontTitle"], "已充满")
        self.assertEqual(a["content"], "可拔线")

    def test_unplugged_and_plugged_not_charging(self) -> None:
        u = self.cases["unplugged"]
        self.assertEqual(u["STATE"], "未插电")
        self.assertEqual(u["LOAD"], "未插电")
        self.assertEqual(u["TITLE"], "42%")
        self.assertEqual(u["TICKER"], "未插电 · 42%")
        self.assertIn("等待充电器", u["CONTENT"])
        uv = self.parsed["unplugged"]["param_v2"]
        self.assertEqual(uv["param_island"]["bigIslandArea"]["textInfo"]["title"], "等待")
        self.assertEqual(uv["baseInfo"]["subTitle"], "等待充电器 · 电池侧读数")

        p = self.cases["plugged_idle"]
        self.assertEqual(p["STATE"], "未充电")
        self.assertEqual(p["LOAD"], "已插电")
        self.assertNotIn("W", p["TITLE"], "未充电不能把电压电流算成充电功率")
        pv = self.parsed["plugged_idle"]["param_v2"]
        self.assertEqual(pv["baseInfo"]["specialTitle"], "已插电")
        self.assertIn("未充电", p["CONTENT"])

    def test_payload_size_under_limit(self) -> None:
        for name, c in self.cases.items():
            with self.subTest(case=name):
                self.assertLessEqual(int(c["BYTES"]), 3072,
                                     "miui.focus.param 官方硬上限 3072 字节")
                self.assertEqual(int(c["BYTES"]), len(c["JSON"].encode("utf-8")))


if __name__ == "__main__":
    unittest.main()
