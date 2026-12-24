package com.runpilot.app;

import android.content.Context;

import org.json.JSONObject;

/**
 * 步数参数热更新中心（v3.36）。
 *
 * 项目原有 HotAssets 只拉取 H5 / 路线 JSON（原生壳随 APK 走），
 * 本类把「步态波形 / 步频 / 震动占空比 / 自适应校准」也纳入热更白名单：
 *   app/src/main/assets/step_profile.json 作为内置兜底，
 *   在线同名文件经 HotAssets.refreshNow() 落到 getFilesDir()/hot 后自动生效。
 *
 * 这样在本机调参不必每次重装 APK：改线上 JSON + hot_manifest.json 版本号，
 * App 里点一次「检查在线更新」即可换整套参数。
 *
 * 所有读取都带默认值兜底，JSON 缺失或损坏绝不影响跑步主流程。
 */
public final class StepProfile {

    private static final String NAME = "step_profile.json";

    private static volatile JSONObject cfg = new JSONObject();
    private static volatile long loadedAt = 0L;
    private static Context appCtx;

    private StepProfile() { }

    public static void init(Context c) {
        if (c != null) appCtx = c.getApplicationContext();
        reload(c);
    }

    /** 从热更缓存 / assets 重新读取参数。 */
    public static synchronized void reload(Context c) {
        if (c != null) appCtx = c.getApplicationContext();
        Context ctx = appCtx != null ? appCtx : c;
        if (ctx == null) return;
        String text = HotAssets.readText(ctx, NAME);
        if (text == null || text.trim().isEmpty()) return;
        try {
            JSONObject o = new JSONObject(text);
            cfg = o;
            loadedAt = System.currentTimeMillis();
            TraceLog.hot(ctx, "步数参数热更新", "profile=" + describe());
        } catch (Throwable ignored) {
            // 保留上一份有效配置
        }
        // 正在运行的步数引擎立即应用新参数
        StepVibrator.applyProfile();
    }

    public static double peak() {
        return num("peak", 38.0, 18.0, 60.0);
    }

    public static double valley() {
        return num("valley", 26.0, 12.0, 55.0);
    }

    public static double duty() {
        return num("duty", 0.45, 0.30, 0.75);
    }

    /** 步频倍率：1.0 为 StepEngine 原生步频，调高/调低可对齐本机马达响应。 */
    public static double cadenceBias() {
        return num("cadenceBias", 1.0, 0.75, 1.25);
    }

    /** 相邻震动脉冲最小间隔，必须 >250ms（乐跑 z9.a.b 最小步距）。 */
    public static int minIntervalMs() {
        return (int) num("minIntervalMs", 280.0, 270.0, 500.0);
    }

    /** 自检发现 WEAK 时是否自动提高占空比 / 微调节拍 / 切换执行器通道。 */
    public static boolean autoTune() {
        return cfg.optBoolean("autoTune", true);
    }

    /** 自检目标步频（spm），用于判定是否需要缩短/延长间隔。 */
    public static double targetSpm() {
        return num("targetSpm", 185.0, 120.0, 215.0);
    }

    /**
     * 执行器通道：
     *   auto     —— 自适应，在 motor / motor+acoustic / acoustic 之间自动择优（默认）
     *   motor    —— 仅振动马达
     *   acoustic —— 仅扬声器声学/低频激励
     *   both     —— 马达 + 声学同步双通道
     */
    public static String channel() {
        String v = cfg.optString("channel", "auto");
        if (v == null) return "auto";
        v = v.trim().toLowerCase(java.util.Locale.ROOT);
        if ("motor".equals(v) || "acoustic".equals(v) || "both".equals(v)) return v;
        return "auto";
    }

    /** 声学通道增益 0.0~1.0，1.0 为满幅。 */
    public static double acousticGain() {
        return num("acousticGain", 0.85, 0.0, 1.0);
    }

    /** 声学载波频率（Hz）：180~400Hz 偏纸盆物理推动，1500~4000Hz 偏 MEMS 谐振耦合。 */
    public static int carrierHz() {
        return (int) num("carrierHz", 220.0, 100.0, 4200.0);
    }

    /** 总风控闸门开关（步幅一致性 / 步距抖动 / 热降额 / 突变降额）。 */
    public static boolean riskGuard() {
        return cfg.optBoolean("riskGuard", true);
    }

    /** 连续运行热降额开关。 */
    public static boolean thermalDerate() {
        return cfg.optBoolean("thermalDerate", true);
    }

    /** 每步步距随机抖动比例 0~0.12，打破恒定周期（默认 5.5%）。 */
    public static double jitterPct() {
        return num("jitterPct", 0.055, 0.0, 0.12);
    }

    /** auto 模式最大自适应轮次，防无限轮换。 */
    public static int maxTuneRounds() {
        return (int) num("maxTuneRounds", 12.0, 4.0, 40.0);
    }

    public static String describe() {
        return "channel=" + channel() + " duty=" + String.format(java.util.Locale.US, "%.2f", duty())
                + " spm=" + (int) targetSpm() + " carrier=" + carrierHz() + "Hz"
                + " jitter=" + String.format(java.util.Locale.US, "%.3f", jitterPct())
                + " guard=" + (riskGuard() ? "on" : "off")
                + " autoTune=" + (autoTune() ? "on" : "off")
                + (loadedAt > 0 ? " (hot)" : " (builtin)");
    }

    public static boolean isHot() {
        return appCtx != null && HotAssets.isHot(appCtx, NAME);
    }

    private static double num(String key, double def, double lo, double hi) {
        double v = def;
        try {
            if (cfg.has(key)) {
                Object raw = cfg.opt(key);
                if (raw instanceof Number) {
                    v = ((Number) raw).doubleValue();
                } else if (raw != null) {
                    v = Double.parseDouble(raw.toString().trim());
                }
            }
        } catch (Throwable ignored) { }
        if (Double.isNaN(v) || Double.isInfinite(v)) v = def;
        return Math.max(lo, Math.min(hi, v));
    }
}
