package com.runpilot.inject;

import android.hardware.SensorEvent;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 步道乐跑进程内传感器注入器（smali 静态补丁，免 root / 免 Xposed / 免 Frida）。
 *
 * 由 z9/a.smali 的 onSensorChanged 在 TYPE_ACCELEROMETER(1) 与
 * TYPE_GYROSCOPE(4) 分支入口直接调用。运行时不替换 listener 对象、
 * 不 hook 系统 API，只在乐跑自己的回调里改写 SensorEvent.values，
 * 因此 z9.a.h / z9.a.b / z9.a.c / z9.a.d 与 RunHelper 的状态机
 * 全部按真实计步链运行，最终由 z9.a$a.b() 正常上报一步。
 *
 * 配置桥复用 RunPilot 的 /sdcard/Download/runpilot_active.json
 * （running / speed / stepSim），可选 /sdcard/Download/runpilot_step_cfg.json
 * 覆盖波形参数；两者均支持热更新，无需重装 APK。
 */
public final class StepInject {

    private static final String ACTIVE_CFG = "/sdcard/Download/runpilot_active.json";
    private static final String STEP_CFG = "/sdcard/Download/runpilot_step_cfg.json";
    private static final String DIAG_FILE = "/sdcard/Download/runpilot_inject_diag.txt";
    private static final int DIAG_KEEP = 10;
    private static final double PI2 = Math.PI * 2.0;
    private static final float GRAVITY = 9.81f;

    private static volatile long cfgMtime = -1L;
    private static volatile boolean active = false;
    private static volatile double speed = 0.0;

    // 波形参数（step_cfg 可热更新覆盖）
    private static volatile float peak = 30.0f;
    private static volatile float valley = 22.0f;
    private static volatile double duty = 0.45;
    private static volatile double jitterPct = 0.055;
    private static volatile double cadenceBias = 1.0;
    private static volatile int minIntervalMs = 280;
    private static volatile double targetSpm = 185.0;
    private static volatile boolean riskGuard = true;

    private static long phaseLastMs = 0L;
    private static double phase = 0.0;
    private static double smoothHz = 0.0;
    private static long intervalMs = 324L;
    private static long nextStepMs = 0L;
    private static int stepIndex = 0;
    private static long rng = 0x9E3779B97F4A7C15L;
    private static long calls = 0L;
    private static long applied = 0L;
    private static long diagStartMs = 0L;
    private static double svmMax = 0.0;
    private static int stepsInWindow = 0;

    private StepInject() { }

    public static void fillAccel(SensorEvent event) {
        try {
            if (event == null || event.values == null || event.values.length < 3) return;
            calls++;
            refreshConfig();
            if (!active || speed < 0.25) return;
            if (advance()) {
                float a = accelAxis(phase);
                float a2 = accelAxis(phase + 0.35);
                event.values[0] = a2;
                event.values[1] = a;
                event.values[2] = GRAVITY + (a - GRAVITY) * 0.6f;
                double svm = Math.sqrt(event.values[0] * event.values[0]
                        + event.values[1] * event.values[1]
                        + event.values[2] * event.values[2]);
                if (svm > svmMax) svmMax = svm;
                applied++;
                diag();
            }
        } catch (Throwable ignored) { }
    }

    public static void fillGyro(SensorEvent event) {
        try {
            if (event == null || event.values == null || event.values.length < 3) return;
            if (!active || speed < 0.25) return;
            double shift = phase - 0.55 * Math.PI;
            event.values[0] = (float) (2.0 * Math.cos(shift) + 0.18 * Math.sin(phase * 2.0));
            event.values[1] = (float) (0.9 * Math.cos(shift + 0.4) + 0.10 * Math.sin(phase));
            event.values[2] = (float) (0.55 * Math.sin(shift + 0.9) + 0.08 * Math.cos(phase));
        } catch (Throwable ignored) { }
    }

    /** 读公共配置（1 秒节流）；没有任何配置时静默，恢复真实硬件传感器。 */
    private static void refreshConfig() {
        long now = System.currentTimeMillis();
        File f = new File(ACTIVE_CFG);
        if (f.isFile()) {
            long m = f.lastModified();
            if (m != cfgMtime) {
                cfgMtime = m;
                try {
                    String text = read(f);
                    JSONObject o = new JSONObject(text);
                    active = o.optBoolean("running", false);
                    speed = o.optDouble("speed", 0.0);
                    if (o.has("stepSim")) active = active && o.optBoolean("stepSim", true);
                } catch (Throwable ignored) {
                    active = false;
                }
                resetPhase();
            }
        } else {
            active = false;
            cfgMtime = -1L;
        }
        File sf = new File(STEP_CFG);
        if (sf.isFile() && sf.lastModified() != stepCfgMtime) {
            stepCfgMtime = sf.lastModified();
            try {
                JSONObject o = new JSONObject(read(sf));
                // peak 上限 31：超过后 z9.a.h 的 jerk 门限(3000)会被触发，计入异常抖动
                peak = (float) clamp(o.optDouble("peak", 30.0), 18.0, 31.0);
                valley = (float) clamp(o.optDouble("valley", 22.0), 12.0, peak - 2.0);
                duty = clamp(o.optDouble("duty", 0.45), 0.30, 0.75);
                jitterPct = clamp(o.optDouble("jitterPct", 0.055), 0.0, 0.12);
                cadenceBias = clamp(o.optDouble("cadenceBias", 1.0), 0.75, 1.25);
                minIntervalMs = (int) clamp(o.optDouble("minIntervalMs", 280.0), 270.0, 500.0);
                targetSpm = clamp(o.optDouble("targetSpm", 185.0), 120.0, 215.0);
                riskGuard = o.optBoolean("riskGuard", true);
            } catch (Throwable ignored) { }
        }
        if (now - lastSpeedRefresh > 1000L) lastSpeedRefresh = now;
    }

    private static long stepCfgMtime = -1L;
    private static long lastSpeedRefresh = 0L;

    private static void resetPhase() {
        phaseLastMs = 0L;
        phase = 0.0;
        smoothHz = 0.0;
        nextStepMs = 0L;
        stepIndex = 0;
        svmMax = 0.0;
        stepsInWindow = 0;
        diagStartMs = System.currentTimeMillis();
    }

    /** 按墙钟积分相位，并生成带生理抖动的 8 步变周期步距。 */
    private static boolean advance() {
        long now = System.currentTimeMillis();
        long dt = phaseLastMs <= 0 ? 16L : now - phaseLastMs;
        phaseLastMs = now;
        if (dt < 0 || dt > 1000L) dt = 16L;

        double hz = stepHz(speed);
        if (hz <= 0) return false;
        long base = Math.max(minIntervalMs, Math.min(600L, Math.round(1000.0 / hz)));
        if (intervalMs <= 0L || now >= nextStepMs) {
            intervalMs = nextInterval(base);
            nextStepMs = now + intervalMs;
            stepsInWindow++;
        }
        // 相位频率跟随当前步距，确保抖动真实作用于每一步峰间隔
        double hzNow = 1000.0 / intervalMs;
        smoothHz += (hzNow - smoothHz) * 0.15;
        phase += PI2 * smoothHz * (dt / 1000.0);
        if (phase > 1.0e9) phase %= PI2;
        return true;
    }

    private static double stepHz(double sp) {
        double s = Math.max(0.0, Math.min(6.0, sp));
        if (s < 0.25) return 0.0;
        double hz = Math.max(2.55, Math.min(3.15, 2.62 + s * 0.13));
        double tuned = Math.max(2.20, Math.min(3.40, hz * cadenceBias));
        if (riskGuard) {
            double stride = s / tuned;
            if (stride < 0.62 || stride > 1.35) {
                tuned = Math.max(2.20, Math.min(3.40, s / Math.max(0.62, Math.min(1.35, stride))));
            }
        }
        return tuned;
    }

    private static long nextInterval(long base) {
        if (!riskGuard) return base;
        double r = ((double) (nextRand() & 0xFFFFFFFFL)) / 4294967296.0;
        double fast = (r * 2.0 - 1.0) * jitterPct;
        double slow = 0.025 * Math.sin(2.0 * Math.PI * (System.currentTimeMillis() / 1000.0) / 43.0);
        long out = Math.round(base * (1.0 + fast + slow));
        long floor = Math.max(minIntervalMs, 272L);
        long ceil = Math.max(floor, Math.round(base * 1.18));
        if (out < floor) out = floor;
        if (out > ceil) out = ceil;
        stepIndex++;
        return out;
    }

    private static long nextRand() {
        long x = rng;
        x ^= x << 13;
        x ^= x >>> 7;
        x ^= x << 17;
        rng = x;
        return x;
    }

    /**
     * 缓升梯形波（verify_inject_wave.py 仿真确认）：
     *   peak=30 / valley=22 / 3.08Hz / 50Hz 采样
     *   → 185 spm 100% 检出、MAD=9.0(判 RUN)、maxJerk=2734 < 3000(z9.a.h 抖动门限)
     *   连续 60s 异常抖动计数 0，步距 299~349ms > z9.a.s=250ms。
     */
    private static float accelAxis(double ph) {
        double p = ((ph % PI2) + PI2) % PI2;
        if (p < 0.72 * Math.PI) {
            return GRAVITY + (peak - GRAVITY) * (float) (p / (0.72 * Math.PI));
        }
        if (p < 1.00 * Math.PI) {
            return peak - (peak - valley) * (float) ((p - 0.72 * Math.PI) / (0.28 * Math.PI));
        }
        if (p < 1.42 * Math.PI) {
            return valley - (valley - GRAVITY) * (float) ((p - 1.00 * Math.PI) / (0.42 * Math.PI));
        }
        double biome = riskGuard ? (0.28 * Math.sin(p * 7.0) + 0.15 * Math.cos(p * 11.0 + 0.4)) : 0.0;
        return GRAVITY + (float) (0.4 * Math.sin(p * 3.0) + biome);
    }

    private static void diag() {
        long now = System.currentTimeMillis();
        long span = now - diagStartMs;
        if (span < 3000L) return;
        int spm = (int) Math.round(stepsInWindow * 60000.0 / span);
        append("state=INJECTED calls=" + calls + " applied=" + applied
                + " speed=" + fmt(speed) + " hz=" + fmt(smoothHz)
                + " interval=" + intervalMs + "ms jitter=" + fmt(jitterPct)
                + " peak=" + fmt(peak) + " svmMax=" + fmt(svmMax)
                + " stepsInWindow=" + stepsInWindow + " stepsPerMin=" + spm
                + " verdict=" + (spm >= targetSpm * 0.55 ? "OK" : "WEAK"));
        diagStartMs = now;
        svmMax = 0.0;
        stepsInWindow = 0;
    }

    private static void append(String text) {
        try {
            File f = new File(DIAG_FILE);
            List<String> lines = new ArrayList<String>();
            if (f.isFile()) {
                BufferedReader r = new BufferedReader(
                        new InputStreamReader(new FileInputStream(f), "UTF-8"));
                try {
                    String s;
                    while ((s = r.readLine()) != null) {
                        if (s.trim().isEmpty()) continue;
                        lines.add(s);
                    }
                } finally {
                    r.close();
                }
            }
            while (lines.size() >= DIAG_KEEP) lines.remove(0);
            lines.add("ts=" + System.currentTimeMillis() + " " + text);
            FileOutputStream out = new FileOutputStream(f, false);
            try {
                for (String s : lines) out.write((s + "\n").getBytes("UTF-8"));
                out.flush();
            } finally {
                out.close();
            }
        } catch (Throwable ignored) { }
    }

    private static String read(File f) throws Exception {
        BufferedReader r = new BufferedReader(
                new InputStreamReader(new FileInputStream(f), "UTF-8"));
        try {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            return sb.toString();
        } finally {
            r.close();
        }
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static String fmt(double v) {
        return String.format(Locale.US, "%.2f", v);
    }
}
