package com.runpilot.app;

/**
 * 步数仿真引擎（v3.27，仅乐跑进程使用）。
 *
 * 为什么要独立一层：乐跑把「累计步数」和「GPS 里程」做交叉校验——
 * 只接管 GPS 但步数纹丝不动（人坐着跑完 2km），是典型的假轨迹特征。
 * 而且加速度计自己算步的 App，也需要波形频率与上报步数一致。
 *
 * 设计原则：步数、步频、加速度/陀螺仪波形三者同源，全部由「已跑距离」和
 * 「当前配速」派生，避免各算各的导致互相矛盾：
 *   - 步数 = 已跑距离 / 步幅（步幅随配速增大，走 ~0.9m、跑 ~1.3m）
 *   - 步频 = 配速 / 步幅
 *   - 加速度/陀螺仪相位由步频对墙钟积分得到（低通平滑，速度切换不跳相位）
 *
 * 系统计步器 TYPE_STEP_COUNTER 返回的是「开机以来累计步数」，App 一般取
 * 首次值当基准、算差值得到当天步数。所以这里上报 = 真实基准 + 派生步数，
 * 并保证单调不减，避免被识别成计数回退。
 *
 * 边界：native 层直接读 /dev/sensor 的 so 不经过 Java listener，覆盖不到。
 */
public final class StepEngine {

    private static final double PI2 = Math.PI * 2.0;
    private static final Object LOCK = new Object();

    private static double sBaseCounter = -1.0;   // 首次读到的真实累计步数
    private static double sLastReported = -1.0;  // 单调保护
    private static double sPhase = 0.0;          // 累积相位（弧度）
    private static double sSmoothHz = 0.0;       // 低通后的步频
    private static long sLastMs = 0L;

    private StepEngine() { }

    /** 步幅（米/步）：走路 ~0.85，慢跑 ~1.18，快跑 ~1.33。 */
    private static double stride(double speed) {
        double s = Math.max(0.0, Math.min(6.0, speed));
        return 0.78 + s * 0.11;
    }

    /** 步频（Hz）：由配速/步幅派生；静止返回 0。 */
    public static synchronized double stepHz(double speed) {
        double s = Math.max(0.0, Math.min(6.0, speed));
        if (s < 0.25) return 0.0;
        return s / stride(s);
    }

    /**
     * 相位（弧度）：由步频对墙钟积分，带低通。
     * 加速度/陀螺仪与步数共用它，保证波形频率 == 上报步频。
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
     * TYPE_STEP_COUNTER 应上报的值：真实基准 + 由已跑距离派生的步数。
     * @param real 本次事件读到的真实累计步数（用作基准）
     */
    public static synchronized float counterValue(float real, LocSource state, TrackState.Fix fix) {
        if (state == null || fix == null || !state.isActive()) return real;
        double dist = (state instanceof TrackState) ? ((TrackState) state).progress() : 0.0;
        if (dist < 0) dist = 0;
        double steps = dist / stride(Math.max(0, fix.speed));
        if (sBaseCounter < 0) sBaseCounter = real;
        double val = sBaseCounter + steps;
        // 单调不减：真实计步器不会回退，回退值一眼假
        if (sLastReported >= 0 && val < sLastReported) val = sLastReported;
        sLastReported = val;
        return (float) val;
    }

    /** 新一次跑步时由外部调用，重置基准，避免上一次的步数被带进来。 */
    public static synchronized void reset() {
        sBaseCounter = -1.0;
        sLastReported = -1.0;
        sPhase = 0.0;
        sSmoothHz = 0.0;
        sLastMs = 0L;
    }
}
