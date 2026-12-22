package com.runpilot.app;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Vibrator;
import android.os.VibrationEffect;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 物理震动脉冲驱动器 + 真实加速度/角速度自检 + 自适应闭环校准（v3.36）。
 *
 * 为什么这是「无 Xposed 真机」唯一可软件控制的步数输入：
 *   - Android 真机 SensorManager 只有读接口，普通 App 无法写入加速度/陀螺仪事件；
 *   - Shizuku / 无障碍 / 模拟位置都没有传感器注入权限；
 *   - 振动马达是普通 App 唯一能触发、且会被本机加速度计真实拾取的执行器。
 *
 * 物理机理与判据对齐（wmuj/budao-lepao 逆向 z9.a.b / RunHelper.f43775o1）：
 *   - LRA 马达主频 150~200Hz，被 50~100Hz 加速度计采样后表现为混叠高频振荡；
 *   - 按步频节拍做「开 N% / 关 (1-N)%」的脉冲，SVM 包络就变成 ~3Hz 的周期峰谷；
 *   - 峰 ≥18、峰谷差 ≥4.3、相邻峰 ≥250ms、180 样本 MAD >5（判跑步）均可满足；
 *   - 手机握在手里或贴硬质桌面时，震动还会带出微小角速度抖动，陀螺仪不是恒 0。
 *
 * 自检 + 自适应调参（v3.36）：
 *   同时注册 TYPE_ACCELEROMETER 与 TYPE_GYROSCOPE，
 *   按 z9.a.b 判据统计 svmMax / svmMin / mad180 / gyroMax / stepsPerMin，
 *   每 3 秒写 /sdcard/Download/runpilot_vibe_diag.txt（保留最近 8 行便于看调优轨迹）。
 *   若 verdict=WEAK 且 autoTune=true，自动加大占空比并延长单次震动时长重放；
 *   若检出的 stepsPerMin 明显低于目标步频，自动缩短间隔（不低于 280ms）。
 *   参数初值来自热更 step_profile.json，后续调参不用重装 APK。
 *
 * 风险如实：持续震动耗电、有体感、波形比真跑步规整；本通道定位为本机物理执行器方案。
 */
public final class StepVibrator {

    private static final String DIAG_FILE = "/sdcard/Download/runpilot_vibe_diag.txt";
    private static final int DIAG_KEEP_LINES = 8;

    private static volatile boolean running = false;
    private static long currentIntervalMs = 324L;
    private static double duty = 0.45;
    private static int tuneRound = 0;
    private static Vibrator vibrator;
    private static SensorManager sensorManager;
    private static SensorEventListener probe;

    // 自检窗口：约 3 秒 / 180 个样本，与 RunHelper.f43775o1 对齐
    private static final List<Double> SVM_WINDOW = new ArrayList<Double>();
    private static long diagStartMs = 0L;
    private static double peakOfWindow = 0.0;
    private static double valleyOfWindow = 1000.0;
    private static double gyroMaxOfWindow = 0.0;
    private static int detSteps = 0;
    private static long lastDetStepMs = -1L;
    private static double prevSvm = -1.0;
    private static double runningPeak = -1.0;
    private static double runningValley = 1000.0;
    private static boolean rising = false;
    private static int fallStreak = 0;

    private StepVibrator() { }

    public static boolean supported(Context ctx) {
        if (ctx == null) return false;
        Object s = ctx.getSystemService(Context.VIBRATOR_SERVICE);
        return s instanceof Vibrator && ((Vibrator) s).hasVibrator();
    }

    public static synchronized boolean start(Context ctx, double speed) {
        return start(ctx, speed, StepProfile.duty());
    }

    public static synchronized boolean start(Context ctx, double speed, double dutyCycle) {
        if (ctx == null) return false;
        Object s = ctx.getSystemService(Context.VIBRATOR_SERVICE);
        if (!(s instanceof Vibrator)) return false;
        vibrator = (Vibrator) s;
        if (!vibrator.hasVibrator()) {
            appendDiag("unsupported: no vibrator");
            return false;
        }
        stop();
        duty = clampDuty(dutyCycle);
        tuneRound = 0;
        currentIntervalMs = intervalFor(speed);
        play(currentIntervalMs);
        startProbe(ctx);
        running = true;
        appendDiag("started cadence=" + fmt(60.0 * 1000.0 / currentIntervalMs)
                + " spm interval=" + currentIntervalMs + "ms duty=" + fmt(duty)
                + " profile=" + StepProfile.describe());
        return true;
    }

    public static synchronized void updateSpeed(double speed) {
        if (!running) return;
        long next = intervalFor(speed);
        if (Math.abs(next - currentIntervalMs) < 8L) return;
        currentIntervalMs = next;
        play(currentIntervalMs);
    }

    public static synchronized void stop() {
        if (vibrator != null) {
            try { vibrator.cancel(); } catch (Throwable ignored) { }
        }
        if (probe != null && sensorManager != null) {
            try { sensorManager.unregisterListener(probe); } catch (Throwable ignored) { }
            probe = null;
        }
        sensorManager = null;
        if (running) {
            running = false;
            appendDiag("stopped");
        }
    }

    public static boolean isRunning() { return running; }

    private static double clampDuty(double v) {
        return Math.max(0.30, Math.min(0.75, v));
    }

    private static long intervalFor(double speed) {
        double hz = StepEngine.stepHz(speed);
        if (hz <= 0) return 324L;
        long ms = (long) Math.round(1000.0 / hz);
        // z9.a.b 要求相邻步 >=250ms；留安全余量，不低于 profile.minIntervalMs()（默认 280ms）
        return Math.max(StepProfile.minIntervalMs(), Math.min(600L, ms));
    }

    private static void play(long intervalMs) {
        long onMs = Math.max(60L, Math.round(intervalMs * duty));
        long offMs = Math.max(120L, intervalMs - onMs);
        long[] pattern = new long[]{0L, onMs, offMs};
        if (Build.VERSION.SDK_INT >= 26) {
            VibrationEffect effect;
            // 有振幅控制时强制满幅，最大化加速度计拾取强度
            if (Build.VERSION.SDK_INT >= 30 && vibrator.hasAmplitudeControl()) {
                effect = VibrationEffect.createWaveform(pattern, new int[]{0, 255, 0}, 0);
            } else {
                effect = VibrationEffect.createWaveform(pattern, 0);
            }
            vibrator.vibrate(effect);
        } else {
            vibrator.vibrate(pattern, 0);
        }
    }

    /** 注册本机加速度 + 陀螺仪监听，实测震动产生的峰谷、MAD 与角速度。 */
    private static void startProbe(Context ctx) {
        try {
            sensorManager = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
            if (sensorManager == null) return;
            final Sensor acc = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            final Sensor gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            if (acc == null) return;
            resetProbe();
            probe = new SensorEventListener() {
                @Override public void onSensorChanged(SensorEvent event) {
                    if (event == null || event.values == null) return;
                    if (event.sensor != null && event.sensor.getType() == Sensor.TYPE_GYROSCOPE) {
                        double g = Math.sqrt(event.values[0] * event.values[0]
                                + event.values[1] * event.values[1]
                                + event.values[2] * event.values[2]);
                        gyroMaxOfWindow = Math.max(gyroMaxOfWindow, g);
                        return;
                    }
                    if (event.values.length < 3) return;
                    double svm = Math.sqrt(event.values[0] * event.values[0]
                            + event.values[1] * event.values[1]
                            + event.values[2] * event.values[2]);
                    observe(svm);
                }
                @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }
            };
            sensorManager.registerListener(probe, acc, SensorManager.SENSOR_DELAY_GAME);
            if (gyro != null) {
                sensorManager.registerListener(probe, gyro, SensorManager.SENSOR_DELAY_GAME);
            }
        } catch (Throwable ignored) { }
    }

    private static synchronized void resetProbe() {
        SVM_WINDOW.clear();
        diagStartMs = System.currentTimeMillis();
        peakOfWindow = 0.0;
        valleyOfWindow = 1000.0;
        gyroMaxOfWindow = 0.0;
        detSteps = 0;
        lastDetStepMs = -1L;
        prevSvm = -1.0;
        runningPeak = -1.0;
        runningValley = 1000.0;
        rising = false;
        fallStreak = 0;
    }

    /** 复现 z9.a.b 的峰判据，并累积 180 样本 MAD 窗口。 */
    private static synchronized void observe(double svm) {
        long now = System.currentTimeMillis();
        peakOfWindow = Math.max(peakOfWindow, svm);
        valleyOfWindow = Math.min(valleyOfWindow, svm);
        SVM_WINDOW.add(svm);
        if (SVM_WINDOW.size() > 180) SVM_WINDOW.remove(0);

        if (prevSvm >= 0) {
            if (svm > prevSvm) {
                rising = true;
                fallStreak = 0;
                runningValley = Math.min(runningValley, prevSvm);
                runningPeak = Math.max(runningPeak, svm);
            } else if (svm < prevSvm) {
                if (rising) {
                    boolean ok = (fallStreak + 1 >= 2) || (runningPeak >= 18.0);
                    if (ok && (now - lastDetStepMs) >= 250L
                            && (runningPeak - runningValley) >= 1.3) {
                        detSteps++;
                        lastDetStepMs = now;
                    }
                    rising = false;
                    runningValley = svm;
                } else {
                    fallStreak++;
                    runningValley = Math.min(runningValley, svm);
                }
                runningPeak = Math.max(runningPeak, prevSvm);
            }
        }
        prevSvm = svm;

        if (now - diagStartMs >= 3000L && !SVM_WINDOW.isEmpty()) {
            double sum = 0.0;
            for (double v : SVM_WINDOW) sum += v;
            double mean = sum / SVM_WINDOW.size();
            double mad = 0.0;
            for (double v : SVM_WINDOW) mad += Math.abs(v - mean);
            mad /= SVM_WINDOW.size();
            int spm = (int) Math.round(detSteps * 60000.0 / (now - diagStartMs));
            boolean pass = peakOfWindow >= 18.0 && mad > 5.0;
            String tune = autoTune(peakOfWindow, mad, spm);
            appendDiag("probe svmMax=" + fmt(peakOfWindow)
                    + " svmMin=" + fmt(valleyOfWindow)
                    + " mad180=" + fmt(mad)
                    + " gyroMax=" + fmt(gyroMaxOfWindow * 57.2958) + "deg/s"
                    + " steps=" + detSteps + " stepsPerMin=" + spm
                    + " duty=" + fmt(duty) + " interval=" + currentIntervalMs + "ms"
                    + " verdict=" + (pass ? "OK" : "WEAK")
                    + (tune.isEmpty() ? "" : " autoTune=" + tune));
            resetProbe();
            detSteps = 0; // 跨窗口只报窗口内步数
        }
    }

    /** 自检不达标时自动加大占空比 / 微调节拍，返回本轮动作说明。 */
    private static synchronized String autoTune(double peak, double mad, int spm) {
        if (!StepProfile.autoTune() || !running || vibrator == null) return "";
        if (peak < 18.0 || mad <= 5.0) {
            if (duty >= 0.74) return "duty-MAX(握紧手机/贴硬桌面提高耦合)";
            duty = clampDuty(duty + 0.08);
            tuneRound++;
            play(currentIntervalMs);
            return "duty+" + fmt(duty) + " round=" + tuneRound;
        }
        double target = StepProfile.targetSpm();
        if (spm > 0 && spm < target * 0.80 && tuneRound < 5) {
            long next = Math.max(StepProfile.minIntervalMs(), currentIntervalMs - 16L);
            if (next < currentIntervalMs) {
                currentIntervalMs = next;
                tuneRound++;
                play(currentIntervalMs);
                return "interval-" + currentIntervalMs + "ms round=" + tuneRound;
            }
        }
        return "";
    }

    private static void appendDiag(String text) {
        String line = "ts=" + System.currentTimeMillis() + " " + text;
        try {
            File f = new File(DIAG_FILE);
            List<String> lines = new ArrayList<String>();
            if (f.isFile()) {
                java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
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
            while (lines.size() >= DIAG_KEEP_LINES) lines.remove(0);
            lines.add(line);
            FileOutputStream out = new FileOutputStream(f, false);
            try {
                for (String s : lines) {
                    out.write((s + "\n").getBytes("UTF-8"));
                }
                out.flush();
            } finally {
                out.close();
            }
        } catch (Throwable ignored) { }
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.US, "%.1f", v);
    }
}
