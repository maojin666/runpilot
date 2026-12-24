package com.runpilot.app;

/**
 * 步数仿真风险防控闸门（v3.38）。
 *
 * 物理执行器（马达/扬声器）驱动的是真实 IMU，但「恒定 324ms 方波」本身就是
 * 最典型的机械周期性特征：服务端步态画像只要做间隔方差 / 自相关检验就能
 * 把机械脉冲与真人步态区分开。另外热更参数若把 cadenceBias 调飞，会出现
 * 配速与步频不匹配（隐含步幅脱离生理区间），也是风控的高危信号。
 *
 * 本类集中提供四道闸门，StepVibrator / StepAcoustic / StepEngine /
 * LepaoStepObserver 共用：
 *   1) 生理一致性：由配速与步频反算隐含步幅，钳在 0.62~1.35m；
 *   2) 步距去周期化：每步间隔叠加有界随机抖动 + 43s 慢变节律，
 *      同时保证 >= minIntervalMs（乐跑 z9.a.b 最小步距 250ms）；
 *   3) 长时间热降额：连续运行越久逐级降低占空比，避免马达/扬声器过载与
 *      异常功耗/发热特征；
 *   4) 步数突变监测：由无障碍观测到的乐跑步数增量与理论步数比对，
 *      连续超额自动降额，并通过诊断文件回传 risk 标记。
 *
 * 所有判定都是保守的有界调节，不会把步频推到 250ms 步距以下。
 */
public final class StepRisk {

    private static volatile long startedAt = 0L;
    private static volatile double currentSpeed = 3.6;
    private static volatile int suspectStreak = 0;
    private static volatile int degradeLevel = 0;
    private static volatile int tuneRounds = 0;
    private static volatile String lastFlag = "INIT";
    private static volatile long lastFlagMs = 0L;
    private static long rngState = 0x9E3779B97F4A7C15L;

    private StepRisk() { }

    public static synchronized void reset() {
        startedAt = 0L;
        suspectStreak = 0;
        degradeLevel = 0;
        tuneRounds = 0;
        lastFlag = "INIT";
        lastFlagMs = 0L;
        rngState = 0x9E3779B97F4A7C15L ^ System.nanoTime();
    }

    public static synchronized void startClock() {
        startedAt = System.currentTimeMillis();
        lastFlag = "GUARD_ON";
        lastFlagMs = startedAt;
    }

    public static String flag() { return lastFlag; }

    public static int degradeLevel() { return degradeLevel; }

    /** RunService 每秒回传当前配速，供步数突变检测估算理论步数。 */
    public static void observeSpeed(double speed) {
        if (speed >= 0.25 && speed <= 6.0) currentSpeed = speed;
    }

    public static double currentSpeed() { return currentSpeed; }

    public static String describe() {
        long sec = startedAt > 0 ? (System.currentTimeMillis() - startedAt) / 1000L : 0L;
        return "risk=" + lastFlag + " degrade=" + degradeLevel
                + " runSec=" + sec + " tuneRounds=" + tuneRounds;
    }

    private static void mark(String flag) {
        lastFlag = flag;
        lastFlagMs = System.currentTimeMillis();
    }

    /** 隐含步幅生理钳制：speed / hz 必须在 0.62~1.35m 之间。 */
    public static double guardHz(double speed, double hz) {
        if (!StepProfile.riskGuard() || !(speed > 0.25) || !(hz > 0)) return hz;
        double stride = speed / hz;
        double lo = 0.62;
        double hi = 1.35;
        if (stride >= lo && stride <= hi) return hz;
        double fixed = Math.max(2.20, Math.min(3.40, speed / Math.max(lo, Math.min(hi, stride))));
        mark("STRIDE_CLAMP");
        return fixed;
    }

    /**
     * 生成下一步的间隔（ms）：
     *   - 有界随机抖动 ±jitterPct（默认 5.5%）
     *   - 43 秒慢变节律 ±2.5%，模拟真人步频随呼吸/疲劳的缓慢漂移
     *   - 下界 >= minIntervalMs（>=270ms，满足 z9.a.b 的 250ms 最小步距）
     *   - 上界 <= 1.18 * baseMs，避免漏采与步数骤降
     */
    public static synchronized long nextInterval(long baseMs) {
        if (!StepProfile.riskGuard() || baseMs <= 0L) return baseMs;
        double jitter = StepProfile.jitterPct();
        double r = ((double) (nextRand() & 0xFFFFFFFFL)) / 4294967296.0;
        double fast = (r * 2.0 - 1.0) * jitter;
        long now = System.currentTimeMillis();
        double elapsed = startedAt > 0 ? (now - startedAt) / 1000.0 : 0.0;
        double slow = 0.025 * Math.sin(2.0 * Math.PI * elapsed / 43.0);
        double ms = baseMs * (1.0 + fast + slow);
        long floorMs = Math.max(StepProfile.minIntervalMs(), 272L);
        long ceilMs = Math.max(floorMs, Math.round(baseMs * 1.18));
        long out = Math.round(ms);
        if (out < floorMs) out = floorMs;
        if (out > ceilMs) out = ceilMs;
        mark("JITTER");
        return out;
    }

    private static long nextRand() {
        long x = rngState;
        x ^= x << 13;
        x ^= x >>> 7;
        x ^= x << 17;
        rngState = x;
        return x;
    }

    /** 连续运行热降额 + 疑似异常步数降额，返回实际使用的占空比。 */
    public static double derateDuty(double duty) {
        if (!StepProfile.riskGuard()) return duty;
        long sec = startedAt > 0 ? (System.currentTimeMillis() - startedAt) / 1000L : 0L;
        double factor = 1.0;
        if (StepProfile.thermalDerate()) {
            if (sec > 1800L) factor *= 0.76;
            else if (sec > 1200L) factor *= 0.84;
            else if (sec > 720L) factor *= 0.92;
            if (factor < 1.0) mark("THERMAL_DERATE");
        }
        if (degradeLevel > 0) {
            factor *= Math.max(0.72, 1.0 - 0.10 * degradeLevel);
            mark("SUSPECT_DERATE");
        }
        double out = duty * factor;
        return Math.max(0.32, Math.min(0.75, out));
    }

    /**
     * 乐跑步数增量超额检测。
     * 预期步数 = 窗口秒数 × 生理步频；上限 = max(8, 预期×1.45 + 5)。
     * 连续 2 个窗口超额触发降额，避免一次界面跳变误伤。
     */
    public static synchronized boolean checkStepDelta(int delta, long windowMs, double speed) {
        if (!StepProfile.riskGuard() || delta <= 0 || windowMs <= 0L) {
            suspectStreak = 0;
            return false;
        }
        double hz = guardHz(speed, StepEngine.stepHz(speed));
        double expected = hz * (windowMs / 1000.0);
        double cap = Math.max(8.0, expected * 1.45 + 5.0);
        if (delta > cap) {
            suspectStreak++;
            if (suspectStreak >= 2) {
                degradeLevel = Math.min(2, degradeLevel + 1);
                suspectStreak = 0;
                mark("SUSPECT_DERATE");
                return true;
            }
            mark("SUSPECT_WARN");
        } else {
            suspectStreak = 0;
        }
        return false;
    }

    /** 自适应轮换轮次上限，防止 auto 模式无限轮换造成耗电与异常功耗。 */
    public static synchronized boolean canTune() {
        if (tuneRounds >= StepProfile.maxTuneRounds()) {
            mark("TUNE_CAP");
            return false;
        }
        tuneRounds++;
        return true;
    }

    public static synchronized int tuneRounds() { return tuneRounds; }

    public static long lastFlagMs() { return lastFlagMs; }
}
