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
 * 无 root 本机步数仿真多执行器调度器（v3.37 全面重写，兼容旧 StepVibrator API）。
 *
 * 真机 Android 的 SensorManager 只有读接口，普通 App 无法写入加速度/陀螺仪事件；
 * Shizuku / 无障碍 / 模拟位置都没有传感器注入权限。本机可软件驱动、且会被硬件
 * IMU 真实拾取的执行器有两类：
 *   1) 振动马达（Vibrator，满幅 255，按步频脉冲）
 *   2) 扬声器声学/低频激励（StepAcoustic，AudioTrack 合成 AM 调制低频，推动机身）
 * 两者频段、安装位置、激励方向互补，叠加后能覆盖更多机型与握持姿态。
 *
 * 自检 + 自适应闭环：
 *   同时注册 TYPE_ACCELEROMETER 与 TYPE_GYROSCOPE，按乐跑 z9.a.b 判据
 *   （先升后降 + 连续降≥2 或 峰值≥18；步距≥250ms；峰谷差≥动态阈值）
 *   与 RunHelper.f43775o1（180 样本 MAD 判运动状态）统计真实检出步数，
 *   每 3 秒写 /sdcard/Download/runpilot_vibe_diag.txt（保留最近 10 行）。
 *   auto 模式下若检出不足，自动轮换/组合执行器通道、加大占空比、微调节拍，
 *   直到 stepsPerMin 接近目标步频且 MAD 进入走/跑区间。
 *
 * 参数全部来自热更 step_profile.json，调参不用重装 APK。
 */
public final class StepVibrator {

    private static final String DIAG_FILE = "/sdcard/Download/runpilot_vibe_diag.txt";
    private static final int DIAG_KEEP_LINES = 10;

    private static volatile boolean running = false;
    private static long currentIntervalMs = 324L;
    private static double duty = 0.45;
    private static int tuneRound = 0;
    /** motor / both / acoustic */
    private static String channel = "both";
    private static boolean channelLocked = false;

    private static Vibrator vibrator;
    private static SensorManager sensorManager;
    private static SensorEventListener probe;
    private static Context appCtx;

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
        boolean motor = s instanceof Vibrator && ((Vibrator) s).hasVibrator();
        return motor || StepAcoustic.supported(ctx);
    }

    public static synchronized boolean start(Context ctx, double speed) {
        return start(ctx, speed, StepProfile.duty());
    }

    public static synchronized boolean start(Context ctx, double speed, double dutyCycle) {
        if (ctx == null) return false;
        appCtx = ctx.getApplicationContext();
        Object s = ctx.getSystemService(Context.VIBRATOR_SERVICE);
        vibrator = (s instanceof Vibrator && ((Vibrator) s).hasVibrator()) ? (Vibrator) s : null;
        stop();
        duty = clampDuty(dutyCycle);
        tuneRound = 0;
        String prof = StepProfile.channel();
        channelLocked = !"auto".equals(prof);
        channel = "motor".equals(prof) ? "motor"
                : "acoustic".equals(prof) ? "acoustic" : "both";
        currentIntervalMs = intervalFor(speed);
        play(currentIntervalMs);
        startProbe(ctx);
        running = true;
        appendDiag("started channel=" + channel + " cadence="
                + fmt(60.0 * 1000.0 / currentIntervalMs) + " spm interval="
                + currentIntervalMs + "ms duty=" + fmt(duty)
                + " motor=" + (vibrator != null) + " acoustic=" + StepAcoustic.isRunning()
                + " profile=" + StepProfile.describe());
        return vibrator != null || StepAcoustic.isRunning();
    }

    public static synchronized void updateSpeed(double speed) {
        if (!running) return;
        long next = intervalFor(speed);
        if (Math.abs(next - currentIntervalMs) < 8L) return;
        currentIntervalMs = next;
        play(currentIntervalMs);
    }

    /** 热更参数落地后立即生效，无需停止/重新开始跑步。 */
    public static synchronized void applyProfile() {
        if (!running || appCtx == null) return;
        String prof = StepProfile.channel();
        channelLocked = !"auto".equals(prof);
        if ("motor".equals(prof) || "acoustic".equals(prof)) {
            channel = prof;
        } else if (channelLocked) {
            channel = "both";
        }
        duty = clampDuty(StepProfile.duty());
        play(currentIntervalMs);
        appendDiag("profile-reload channel=" + channel + " duty=" + fmt(duty)
                + " profile=" + StepProfile.describe());
    }

    public static synchronized void stop() {
        if (vibrator != null) {
            try { vibrator.cancel(); } catch (Throwable ignored) { }
        }
        StepAcoustic.stop();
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

    public static String state() {
        return "channel=" + channel + " motor=" + (vibrator != null)
                + " acoustic=" + StepAcoustic.isRunning();
    }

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
        boolean useMotor = vibrator != null && !"acoustic".equals(channel);
        boolean useAcoustic = !"motor".equals(channel);
        long onMs = Math.max(60L, Math.round(intervalMs * duty));
        long offMs = Math.max(120L, intervalMs - onMs);
        if (useMotor) {
            long[] pattern = new long[]{0L, onMs, offMs};
            if (Build.VERSION.SDK_INT >= 26) {
                VibrationEffect effect = (Build.VERSION.SDK_INT >= 30 && vibrator.hasAmplitudeControl())
                        ? VibrationEffect.createWaveform(pattern, new int[]{0, 255, 0}, 0)
                        : VibrationEffect.createWaveform(pattern, 0);
                vibrator.vibrate(effect);
            } else {
                vibrator.vibrate(pattern, 0);
            }
        } else if (vibrator != null) {
            try { vibrator.cancel(); } catch (Throwable ignored) { }
        }
        if (useAcoustic) {
            boolean ok = StepAcoustic.start(appCtx, intervalMs, duty,
                    StepProfile.acousticGain(), StepProfile.carrierHz());
            if (!ok) {
                appendDiag("acoustic-unavailable: " + StepAcoustic.failReason());
                if (useMotor) channel = "motor";
            }
        } else {
            StepAcoustic.stop();
        }
    }

    /** 注册本机加速度 + 陀螺仪监听，实测物理执行器产生的峰谷、MAD 与角速度。 */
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
            String motion = mad > 5.0 ? "RUN" : (mad > 2.0 ? "WALK" : "STILL");
            // 与乐跑判据对齐：检出步数达目标 55% 且 MAD 进入走/跑区间即算达标
            boolean pass = spm >= StepProfile.targetSpm() * 0.55 && mad > 2.0;
            String tune = autoTune(spm, mad, pass);
            appendDiag("probe channel=" + channel
                    + " svmMax=" + fmt(peakOfWindow) + " svmMin=" + fmt(valleyOfWindow)
                    + " mad180=" + fmt(mad) + " motion=" + motion
                    + " gyroMax=" + fmt(gyroMaxOfWindow * 57.2958) + "deg/s"
                    + " steps=" + detSteps + " stepsPerMin=" + spm
                    + " duty=" + fmt(duty) + " interval=" + currentIntervalMs + "ms"
                    + " verdict=" + (pass ? "OK" : "WEAK")
                    + (tune.isEmpty() ? "" : " autoTune=" + tune));
            resetProbe();
            detSteps = 0; // 跨窗口只报窗口内步数
        }
    }

    /**
     * 自适应闭环：
     *   auto 模式按 motor → both → acoustic → both(高占空比) 轮换，
     *   找到达标组合后锁定，仅微调步频；
     *   固定通道模式只调占空比与间隔。
     */
    private static synchronized String autoTune(int spm, double mad, boolean pass) {
        if (!StepProfile.autoTune() || !running) return "";
        if (pass) {
            double target = StepProfile.targetSpm();
            if (spm < target * 0.80 && tuneRound < 6) {
                long next = Math.max(StepProfile.minIntervalMs(), currentIntervalMs - 16L);
                if (next < currentIntervalMs) {
                    currentIntervalMs = next;
                    tuneRound++;
                    play(currentIntervalMs);
                    return "interval-" + currentIntervalMs + "ms";
                }
            }
            return "";
        }
        if (!channelLocked) {
            String next;
            if ("motor".equals(channel)) next = "both";
            else if ("both".equals(channel)) next = "acoustic";
            else {
                next = "both";
                duty = clampDuty(duty + 0.08);
            }
            channel = next;
            tuneRound++;
            play(currentIntervalMs);
            return "switch=" + channel + " duty=" + fmt(duty) + " round=" + tuneRound;
        }
        if (duty >= 0.74) return "duty-MAX(握紧手机/贴硬桌面提高耦合)";
        duty = clampDuty(duty + 0.08);
        tuneRound++;
        play(currentIntervalMs);
        return "duty+" + fmt(duty) + " round=" + tuneRound;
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
