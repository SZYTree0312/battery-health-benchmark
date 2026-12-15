package com.tree0312.bhbench;

/**
 * JVM 侧探针：不依赖 Android，把 IslandParam 的几组典型状态输出成
 * 可被 tests/test_island_param.py 解析的文本，验证 JSON 可解析、字段齐全、
 * 文案与字节数在上限内。
 */
public final class IslandParamProbe {

    private IslandParamProbe() {}

    private static void dump(String name, IslandParam.Frame f, String color) {
        String json = IslandParam.buildJson(f, color, 3600);
        System.out.println("CASE=" + name);
        System.out.println("STATE=" + IslandParam.stateLabel(f));
        System.out.println("LOAD=" + IslandParam.loadLabel(f));
        System.out.println("TICKER=" + IslandParam.ticker(f));
        System.out.println("TITLE=" + IslandParam.bigTitle(f));
        System.out.println("CONTENT=" + IslandParam.baseContent(f));
        System.out.println("BYTES=" + IslandParam.byteLength(json));
        System.out.println("JSON=" + json);
        System.out.println("END");
    }

    public static void main(String[] args) {
        IslandParam.Frame charging = new IslandParam.Frame();
        charging.plugged = true;
        charging.charging = true;
        charging.screenOn = true;
        charging.voltageV = 4.42;
        charging.currentMa = 1860;
        charging.powerW = 17.64;
        charging.soc = 64;
        charging.tempC = 38.2;
        charging.elapsedS = 72;
        dump("charging", charging, "#00aaff");

        IslandParam.Frame idle = new IslandParam.Frame();
        idle.plugged = true;
        idle.charging = true;
        idle.screenOn = false;
        idle.voltageV = 4.50;
        idle.currentMa = 6300;
        idle.powerW = 28.4;
        idle.soc = 50;
        idle.tempC = 35.0;
        idle.elapsedS = 3600;
        dump("charging_idle", idle, "#1D9E75");

        IslandParam.Frame full = new IslandParam.Frame();
        full.plugged = true;
        full.full = true;
        full.screenOn = true;
        full.voltageV = 4.48;
        full.currentMa = 4;
        full.powerW = 0;
        full.soc = 100;
        full.tempC = 16.6;
        full.elapsedS = 39;
        dump("full", full, "not-a-color");

        IslandParam.Frame unplugged = new IslandParam.Frame();
        unplugged.plugged = false;
        unplugged.screenOn = true;
        unplugged.voltageV = 4.10;
        unplugged.currentMa = 350;
        unplugged.soc = 42;
        unplugged.tempC = 30.5;
        unplugged.elapsedS = 5;
        dump("unplugged", unplugged, "#1D9E75");

        IslandParam.Frame pluggedIdle = new IslandParam.Frame();
        pluggedIdle.plugged = true;
        pluggedIdle.charging = false;
        pluggedIdle.screenOn = false;
        pluggedIdle.voltageV = 4.30;
        pluggedIdle.soc = 80;
        pluggedIdle.tempC = 29.0;
        pluggedIdle.elapsedS = 10;
        dump("plugged_idle", pluggedIdle, "#1D9E75");
    }
}
