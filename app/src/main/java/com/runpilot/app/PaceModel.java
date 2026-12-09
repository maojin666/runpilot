package com.runpilot.app;

import java.util.Random;

/**
 * 真实配速模型：把「设定平均速度」变成一条会起伏的瞬时速度曲线。
 *
 * 组成：
 *  1) 起步 12 秒由 55% 加速到 100%；
 *  2) 巡航期低通滤波随机游走，模拟真人步频/踏频的自然波动；
 *  3) 每 25～50 秒切换一次节奏段；
 *  4) 间歇跑模式交替 30 秒快跑 / 45 秒慢跑；
 *  5) 弯道按转角减速，接近终点 70 米收速。
 *
 * v3.10 起不再做固定倍率补偿：RunService 用「实际注入点之间的距离」闭环校准，
 * 保证乐跑看到的平均配速严格等于设定值（抖动/弯道造成的额外路程会被扣掉）。
 */
public final class PaceModel {
    public static final int MODE_CONSTANT = 0;
    public static final int MODE_LIGHT = 1;
    public static final int MODE_REAL = 2;
    public static final int MODE_INTERVAL = 3;

    private final double base;
    private final int mode;
    private final Random rnd = new Random();

    private double noise = 0;
    private double rhythm = 0;
    private long rhythmUntil = 0;
    private boolean intervalFast = true;
    private long intervalUntil = 0;

    public PaceModel(double baseSpeed, int mode) {
        this.base = Math.max(0.1, baseSpeed);
        this.mode = mode;
    }

    public int getMode() {
        return mode;
    }

    /**
     * @param elapsedSec   本次运行已进行的秒数
     * @param traveled     已跑距离（米）
     * @param targetMeters 目标距离（米）
     * @param curveFactor  弯道系数，1.0 为直线，越小弯越急
     * @return 当前瞬时速度（米/秒）
     */
    public double speedAt(long elapsedSec, double traveled, double targetMeters, double curveFactor) {
        if (mode == MODE_CONSTANT) return base;

        double intensity;
        switch (mode) {
            case MODE_LIGHT:
                intensity = 0.35;
                break;
            case MODE_REAL:
                intensity = 0.85;
                break;
            case MODE_INTERVAL:
                intensity = 1.0;
                break;
            default:
                intensity = 0.0;
        }

        // 起步加速
        double warmup = Math.min(1.0, 0.55 + 0.45 * (elapsedSec / 12.0));

        // 巡航随机游走（低通滤波，避免速度跳变）
        noise = noise * 0.82 + (rnd.nextDouble() * 2 - 1) * 0.18 * intensity;
        if (noise > 0.16) noise = 0.16;
        if (noise < -0.16) noise = -0.16;

        // 节奏段：每 25～50 秒微调一次
        if (elapsedSec >= rhythmUntil) {
            rhythm = (rnd.nextDouble() * 2 - 1) * 0.10 * intensity;
            rhythmUntil = elapsedSec + 25 + rnd.nextInt(26);
        }

        // 间歇跑：快 30 秒 / 慢 45 秒
        if (mode == MODE_INTERVAL) {
            if (elapsedSec >= intervalUntil) {
                intervalFast = !intervalFast;
                intervalUntil = elapsedSec + (intervalFast ? 30 : 45);
            }
            rhythm = intervalFast ? 0.22 : -0.22;
        }

        // 弯道减速（急弯最多减 30%）
        double curve = 1 - (1 - curveFactor) * Math.min(1.0, intensity);

        // 终点收速
        double remain = targetMeters - traveled;
        double finish = remain < 70 ? 0.85 + 0.15 * Math.max(0.0, remain / 70.0) : 1.0;

        // v3.10：这里只负责「形状」（起步/波动/弯道/收速），不再塞固定补偿倍率。
        // 平均配速由 RunService 的闭环根据真实注入里程校准，避免在真实机器上偏快。
        double v = base * warmup * (1 + noise) * (1 + rhythm) * curve * finish;
        return Math.max(base * 0.35, Math.min(base * 1.5, v));
    }
}
