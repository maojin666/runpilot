package com.runpilot.app;

/**
 * 步态引擎（v3.28 重写）。
 *
 * v3.27 的做法（步数=里程/步幅，只改 TYPE_STEP_COUNTER）方向错了：
 * 步道乐跑根本不读系统计步器，它监听 TYPE_ACCELEROMETER，用加速度
 * 峰谷自己数步，并用运动状态（MAD / 方差）判断「是否真的在动」。
 * 静止时加速度恒 9.81 → 计步=0 且 MAD≈0 → 直接触发 cheatMonitoringPlan
 * 判异常。所以之前把 STEP_COUNTER 改得再自洽也没用。
 *
 * 真实计步原理（通用峰值检测算法）：
 *   1) 三轴加速度 → 合成矢量 SVM 或最活跃轴
 *   2) 1~3Hz 带通滤波（人体步频区间）
 *   3) 自适应动态阈值（滑动窗口 RMS）峰值检测
 *   4) 时间窗约束：相邻峰间隔 0.2~2.0s（对应 60~300 spm）
 *   5) 连续 3~5 步确认去抖
 *   乐跑同款模拟器社区实测的有效脉冲：9.8 → 40 → 30 → 9.8 m/s²，
 *   步频 175~185 spm（≈2.9~3.1Hz）。
 *
 * 本引擎产生「生理级峰谷」：
 *   - 主峰（着地冲击）把最活跃轴从 9.8 抬到 ~38 m/s²
 *   - 次峰（蹬地）~26 m/s²
 *   - 峰间隔由步频约束在 0.2~0.4s
 *   - 陀螺仪与加速度同频、相位对齐（跨轴校验：相位差 <±80ms、相关>0.7）
 *
 * 边界：native 层直接读 /dev/sensor 的 so 不经过 Java listener，覆盖不到。
 */
public final class StepEngine {

    private static final double PI2 = Math.PI * 2.0;

    /** 静止重力基线（m/s²）。 */
    public static final float GRAVITY = 9.81f;
    /** 着地冲击主峰（m/s²）——社区实测 40，真机跑步 3~5g 均在此量级。 */
    private static final float PEAK = 38.0f;
    /** 蹬地次峰（m/s²）。 */
    private static final float VALLEY = 26.0f;

    private static double sBaseCounter = -1.0;   // 首次读到的真实累计步数
    private static double sLastReported = -1.0;  // 单调保护
    private static double sPhase = 0.0;          // 累积相位（弧度），与传感器回调解耦
    private static double sSmoothHz = 0.0;       // 低通后的步频
    private static long sLastMs = 0L;

    private StepEngine() { }

    /** 步幅（米/步）：仅用于 STEP_COUNTER 自洽。 */
    private static double stride(double speed) {
        double s = Math.max(0.0, Math.min(6.0, speed));
        return 0.78 + s * 0.11;
    }

    /**
     * 步频（Hz）。乐跑有效区间 175~185 spm ≈ 2.92~3.08Hz。
     * 这里让配速 2.4~3.4 m/s（约 5'00"~7'00"/km）都落在 2.9~3.1Hz，
     * 而不是 v3.27 的 speed/stride（那时 2.8m/s 只有 2.5Hz=150spm，偏低）。
     */
    public static synchronized double stepHz(double speed) {
        double s = Math.max(0.0, Math.min(6.0, speed));
        if (s < 0.25) return 0.0;
        double hz = Math.max(2.55, Math.min(3.15, 2.62 + s * 0.13));
        // v3.36：热更可调步频倍率，用于对齐本机马达响应，仍受 z9.a.b 最小步距约束
        double tuned = Math.max(2.20, Math.min(3.40, hz * StepProfile.cadenceBias()));
        // v3.38：步幅生理一致性闸门，防止热更参数把配速-步频拉脱节
        return StepRisk.guardHz(s, tuned);
    }

    /**
     * 步态相位（弧度）：由步频对墙钟积分，带低通。
     * 加速度/陀螺仪共用它，保证波形频率 == 计步频率、跨轴相位对齐。
     * 用墙钟而非回调计数，避免 sensor 采样率波动导致频率漂移。
     */
    public static synchronized double phase(long nowMs, double speed) {
        long dt;
        if (sLastMs <= 0) {
            sLastMs = nowMs;
            dt = 16L;
        } else {
            dt = nowMs - sLastMs;
            sLastMs = nowMs;
        }
        if (dt < 0 || dt > 1000L) dt = 16L;
        double hz = stepHz(speed);
        sSmoothHz += (hz - sSmoothHz) * 0.05;
        sPhase += PI2 * sSmoothHz * (dt / 1000.0);
        if (sPhase > 1.0e9) sPhase %= PI2; // 长时间运行防浮点精度下降
        return sPhase;
    }

    /**
     * 加速度主活跃轴的瞬时值（m/s²）：生理级峰谷脉冲。
     * 一个步态周期 = 2π，phase mod 2π ∈ [0,2π)：
     *   [0, 0.15π)   着地冲击：9.8 → 38（快速上升）
     *   [0.15π,0.4π) 蹬地回落：38 → 26
     *   [0.4π,2π)    摆动相：回落到 9.8 附近并微弱起伏（保方差，非零恒定）
     * 每次回调落在峰值区就产生跨阈值峰，间隔由步频约束在 0.2~0.4s，
     * 正好落进计步算法 0.2~2.0s 的时间窗。
     */
    public static float accelAxis(double phase) {
        double p = ((phase % PI2) + PI2) % PI2;
        // v3.36：峰/谷幅值由热更 profile 提供，内置兜底 38 / 26
        float peak = (float) StepProfile.peak();
        float valley = (float) Math.min(StepProfile.valley(), peak - 2.0);
        // 梯形波：陡升 → 长高位平台 → 缓降 → 摆动相。
        // v3.28 的三角窄脉冲在低采样率(≤10Hz)下会被漏采（仿真：5Hz只数出39%）。
        // 加宽「超阈值区间」到约 50% 占空比，让 10Hz 也能稳定捕获每个峰。
        if (p < 0.20 * Math.PI) {
            // 着地冲击：9.81 → peak，陡升段
            double t = p / (0.20 * Math.PI);
            return GRAVITY + (peak - GRAVITY) * (float) t;
        }
        if (p < 0.95 * Math.PI) {
            // 支撑/蹬地：peak → valley 长平台（宽峰，抗低采样漏采）
            double t = (p - 0.20 * Math.PI) / (0.75 * Math.PI);
            return peak - (peak - valley) * (float) t;
        }
        if (p < 1.25 * Math.PI) {
            // 回落：valley → 9.81
            double t = (p - 0.95 * Math.PI) / (0.30 * Math.PI);
            return valley - (valley - GRAVITY) * (float) t;
        }
        // 摆动相：重力基线 + 生理微起伏（v3.38 加确定性非谐波分量，打破机械周期）
        double biome = StepProfile.riskGuard()
                ? (0.28 * Math.sin(p * 7.0) + 0.15 * Math.cos(p * 11.0 + 0.4))
                : 0.0;
        return GRAVITY + (float) (0.4 * Math.sin(p * 3.0) + biome);
    }

    /** 线性加速度（去重力）：accelAxis - 9.81。乐跑若注册它判运动状态，同样有峰谷。 */
    public static float linearAxis(double phase) {
        return accelAxis(phase) - GRAVITY;
    }

    /**
     * 陀螺仪角速度（rad/s）：与加速度同频、相位对齐。
     * 真机摆臂峰值 1.5~3.0 rad/s；这里给 ~2.0 的确定性波形，
     * 过「加速度峰前后 200ms 内角速度 ≥15°/s 且相位差 <±80ms」的跨轴校验。
     * axis: 0=x（主摆臂轴），1=y，2=z。
     */
    public static float gyroAxis(double phase, int axis) {
        double p = ((phase % PI2) + PI2) % PI2;
        // 与加速度长平台同相：加速度主峰在 [0.20π,0.95π]，摆臂角速度峰值
        // 也落这段。用半周期正弦让峰值在 p≈0.55π（平台中段），相位差 <±80ms。
        double shift = p - 0.55 * Math.PI;
        switch (axis) {
            case 0:
                return (float) (2.0 * Math.cos(shift) + 0.18 * Math.sin(p * 2.0));
            case 1:
                return (float) (0.9 * Math.cos(shift + 0.4) + 0.10 * Math.sin(p));
            default:
                return (float) (0.55 * Math.sin(shift + 0.9) + 0.08 * Math.cos(p));
        }
    }

    /** 计步器单调值：真实基准 + 由已跑距离派生的步数（兼容层，乐跑主要不读它）。 */
    public static synchronized float counterValue(float real, LocSource state, TrackState.Fix fix) {
        if (state == null || fix == null || !state.isActive()) return real;
        double dist = (state instanceof TrackState) ? ((TrackState) state).progress() : 0.0;
        if (dist < 0) dist = 0;
        double steps = dist / stride(Math.max(0, fix.speed));
        if (sBaseCounter < 0) sBaseCounter = real;
        double val = sBaseCounter + steps;
        if (sLastReported >= 0 && val < sLastReported) val = sLastReported;
        sLastReported = val;
        return (float) val;
    }

    /** 新一次跑步时重置基准与相位。 */
    public static synchronized void reset() {
        sBaseCounter = -1.0;
        sLastReported = -1.0;
        sPhase = 0.0;
        sSmoothHz = 0.0;
        sLastMs = 0L;
    }
}
