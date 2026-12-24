package com.runpilot.app;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Vibrator;
import android.os.VibrationEffect;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 无 root 本机步数仿真多执行器调度器（v3.38 风控强化版）。
 *
 * 真机 Android 的 SensorManager 只有读接口，普通 App 无法写入加速度/陀螺仪事件；
 * 本机可软件驱动、且会被硬件 IMU 真实拾取的执行器有两类：
 *   1) 振动马达（Vibrator，满幅 255，按步频脉冲）
 *   2) 扬声器声学/低频激励（StepAcoustic，AudioTrack 合成 AM 调制低频）
 *
 * v3.38 优化：
 *   - 8 步变周期序列（StepRisk.nextInterval），马达与声学共用同一序列，
 *     消除恒定 324ms 方波的机械周期性；每步仍 >= minIntervalMs，保住检出率；
 *   - 热降额/突变降额、步幅生理一致性、自适应轮次上限；
 *   - 与 RunService 的实时速度同步：配速变化同步步频，低速/终点自动静默；
 *   - 修复 start() 先污染状态再 stop() 的顺序问题，异常时自动降级到可用通道。
 *
 * 自检按乐跑 z9.a.b 判据 + 180 样本 MAD 统计真实检出步数，
 * 每 3 秒写 /sdcard/Download/runpilot_vibe_diag.txt（保留最近 10 行）。
 */
public final class StepVibrator {

    private static final String DIAG_FILE = "/sdcard/Download/runpilot_vibe_diag.txt";
    private static final int DIAG_KEEP_LINES = 10;
    private static final int CYCLE_STEPS = 8;

    private static volatile boolean running = false;
    private static volatile boolean paused = false;
    private static long baseIntervalMs = 324L;
    private static long[] stepIntervals = new long[]{324L};
    private static double duty = 0.45;
    private static double effectiveDuty = 0.45;
    private static String channel = "both";
    private static boolean channelLocked = false;

    private static Vibrator vibrator;
    private static SensorManager sensorManager;
    private static SensorEventListener probe;
    private static Context appCtx;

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
        try {
            Object s = ctx.getSystemService(Context.VIBRATOR_SERVICE);
            boolean motor = s instanceof Vibrator && ((Vibrator) s).hasVibrator();
            return motor || StepAcoustic.supported(ctx);
        } catch (Throwable t) {
            return false;
        }
    }

    public static synchronized boolean start(Context ctx, double speed) {
        return start(ctx, speed, StepProfile.duty());
    }

    public static synchronized boolean start(Context ctx, double speed, double dutyCycle) {
        if (ctx == null) return false;
        // 先彻底清理旧状态，再绑定新上下文，避免 stop() 误记日志或残留监听
        stop();
        StepRisk.reset();
        StepRisk.startClock();
        appCtx = ctx.getApplicationContext();
        Object s = ctx.getSystemService(Context.VIBRATOR_SERVICE);
        vibrator = (s instanceof Vibrator && ((Vibrator) s).hasVibrator()) ? (Vibrator) s : null;
        duty = clampDuty(dutyCycle);
        String prof = StepProfile.channel();
        channelLocked = !"auto".equals(prof);
        channel = "motor".equals(prof) ? "motor"
                : "acoustic".equals(prof) ? "acoustic" : "both";
        baseIntervalMs = intervalFor(speed);
        if (speed < 0.25) {
            paused = true;
            running = true;
            appendDiag("started-paused speed=" + fmt(speed) + " profile=" + StepProfile.describe());
            return false;
        }
        buildIntervals();
        play();
        startProbe(ctx);
        running = true;
        paused = false;
        appendDiag("started channel=" + channel + " cadence="
                + fmt(60.0 * 1000.0 / baseIntervalMs) + " spm interval="
                + baseIntervalMs + "ms duty=" + fmt(effectiveDuty)
                + " motor=" + (vibrator != null) + " acoustic=" + StepAcoustic.isRunning()
                + " profile=" + StepProfile.describe());
        return vibrator != null || StepAcoustic.isRunning();
    }

    /** RunService 每秒调用：配速变化同步步频，低速/终点静默，恢复后自动续跑。 */
    public static synchronized void updateSpeed(double speed) {
        if (!running) return;
        if (!(speed >= 0.25)) {
            if (!paused) {
                paused = true;
                silence();
                appendDiag("paused speed=" + fmt(speed) + " risk=" + StepRisk.flag());
            }
            return;
        }
        long next = intervalFor(speed);
        if (paused) {
            paused = false;
            StepRisk.startClock();
            baseIntervalMs = next;
            buildIntervals();
            play();
            startProbe(appCtx);
            appendDiag("resumed speed=" + fmt(speed) + " interval=" + baseIntervalMs + "ms");
            return;
        }
        if (Math.abs(next - baseIntervalMs) < 8L) return;
        baseIntervalMs = next;
        buildIntervals();
        play();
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
        if (!paused) play();
        appendDiag("profile-reload channel=" + channel + " duty=" + fmt(effectiveDuty)
                + " profile=" + StepProfile.describe());
    }

    /** 观测器发现步数异常后调用：抬升降额档位并立即重算占空比。 */
    public static synchronized void degradeForRisk(String reason) {
        if (!running || paused) return;
        play();
        appendDiag("risk-degrade reason=" + reason + " " + StepRisk.describe());
    }

    public static synchronized void stop() {
        silence();
        if (running && !paused) {
            appendDiag("stopped " + StepRisk.describe());
        } else if (running) {
            appendDiag("stopped(paused) " + StepRisk.describe());
        }
        running = false;
        paused = false;
        appCtx = null;
        StepRisk.reset();
    }

    public static boolean isRunning() { return running && !paused; }

    public static String state() {
        return "channel=" + channel + " motor=" + (vibrator != null)
                + " acoustic=" + StepAcoustic.isRunning()
                + " " + StepRisk.describe();
    }

    private static synchronized void silence() {
        if (vibrator != null) {
            try { vibrator.cancel(); } catch (Throwable ignored) { }
        }
        StepAcoustic.stop();
        if (probe != null && sensorManager != null) {
            try { sensorManager.unregisterListener(probe); } catch (Throwable ignored) { }
            probe = null;
        }
        sensorManager = null;
    }

    private static double clampDuty(double v) {
        return Math.max(0.30, Math.min(0.75, v));
    }

    private static long intervalFor(double speed) {
        double hz = StepEngine.stepHz(speed);
        if (hz <= 0) return 324L;
        long ms = (long) Math.round(1000.0 / hz);
        // z9.a.b 要求相邻步 >=250ms；留安全余量，不低于 profile.minIntervalMs()
        return Math.max(StepProfile.minIntervalMs(), Math.min(600L, ms));
    }

    /** 生成 8 步变周期序列，马达与声学共用，保证跨执行器相位/步距一致。 */
    private static void buildIntervals() {
        long[] out = new long[CYCLE_STEPS];
        for (int i = 0; i < CYCLE_STEPS; i++) {
            out[i] = StepRisk.nextInterval(baseIntervalMs);
        }
        stepIntervals = out;
    }

    private static void play() {
        effectiveDuty = StepRisk.derateDuty(duty);
        boolean useMotor = vibrator != null && !"acoustic".equals(channel);
        boolean useAcoustic = !"motor".equals(channel) && appCtx != null;

        if (useMotor) {
            try {
                // 8 步变周期波形：一次下发一个完整循环，避免逐次 vibrator.vibrate 的 IO 抖动
                long[] pattern = new long[1 + stepIntervals.length * 2];
                int[] amplitudes = new int[pattern.length];
                int idx = 0;
                pattern[idx] = 0L;
                amplitudes[idx++] = 0;
                for (long iv : stepIntervals) {
                    long on = Math.max(60L, Math.min(iv - 120L, Math.round(iv * effectiveDuty)));
                    long off = Math.max(120L, iv - on);
                    pattern[idx] = on;
                    amplitudes[idx++] = 255;
                    pattern[idx] = off;
                    amplitudes[idx++] = 0;
                }
                if (Build.VERSION.SDK_INT >= 26) {
                    VibrationEffect effect = (Build.VERSION.SDK_INT >= 30 && vibrator.hasAmplitudeControl())
                            ? VibrationEffect.createWaveform(pattern, amplitudes, 0)
                            : VibrationEffect.createWaveform(pattern, 0);
                    vibrator.vibrate(effect);
                } else {
                    vibrator.vibrate(pattern, 0);
                }
            } catch (Throwable t) {
                // 马达异常时立刻切到声学通道，避免静默失败
                appendDiag("motor-failed=" + String.valueOf(t.getMessage()));
                useMotor = false;
                if (useAcoustic) channel = "acoustic";
            }
        } else if (vibrator != null) {
            try { vibrator.cancel(); } catch (Throwable ignored) { }
        }

        if (useAcoustic) {
            boolean ok = StepAcoustic.start(appCtx, stepIntervals, effectiveDuty,
                    StepProfile.acousticGain(), StepProfile.carrierHz());
            if (!ok) {
                appendDiag("acoustic-unavailable: " + StepAcoustic.failReason());
                if (useMotor) channel = "motor";
                else channel = "none";
            }
        } else {
            StepAcoustic.stop();
        }
    }

    /** 注册本机加速度 + 陀螺仪监听，实测物理执行器产生的峰谷、MAD 与角速度。 */
    private static void startProbe(Context ctx) {
        if (ctx == null) return;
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
                        if (event.values.length < 3) return;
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

        long span = now - diagStartMs;
        if (span >= 3000L && !SVM_WINDOW.isEmpty()) {
            double sum = 0.0;
            for (double v : SVM_WINDOW) sum += v;
            double mean = sum / SVM_WINDOW.size();
            double mad = 0.0;
            for (double v : SVM_WINDOW) mad += Math.abs(v - mean);
            mad /= SVM_WINDOW.size();
            int spm = (int) Math.round(detSteps * 60000.0 / span);
            String motion = mad > 5.0 ? "RUN" : (mad > 2.0 ? "WALK" : "STILL");
            boolean pass = spm >= StepProfile.targetSpm() * 0.55 && mad > 2.0;
            String tune = autoTune(spm, mad, pass);
            appendDiag("probe channel=" + channel
                    + " svmMax=" + fmt(peakOfWindow) + " svmMin=" + fmt(valleyOfWindow)
                    + " mad180=" + fmt(mad) + " motion=" + motion
                    + " gyroMax=" + fmt(gyroMaxOfWindow * 57.2958) + "deg/s"
                    + " steps=" + detSteps + " stepsPerMin=" + spm
                    + " duty=" + fmt(effectiveDuty) + " interval=" + baseIntervalMs + "ms"
                    + " verdict=" + (pass ? "OK" : "WEAK")
                    + " " + StepRisk.describe()
                    + (tune.isEmpty() ? "" : " autoTune=" + tune));
            resetProbe();
        }
    }

    private static synchronized String autoTune(int spm, double mad, boolean pass) {
        if (!StepProfile.autoTune() || !running) return "";
        double target = StepProfile.targetSpm();
        if (pass) {
            if (spm < target * 0.80 && baseIntervalMs > StepProfile.minIntervalMs()
                    && StepRisk.tuneRounds() < 6) {
                baseIntervalMs = Math.max(StepProfile.minIntervalMs(), baseIntervalMs - 16L);
                StepRisk.canTune();
                buildIntervals();
                play();
                return "interval-" + baseIntervalMs + "ms";
            }
            if (spm > target * 1.30 && baseIntervalMs < 560L) {
                baseIntervalMs = Math.min(560L, baseIntervalMs + 16L);
                buildIntervals();
                play();
                return "interval+" + baseIntervalMs + "ms(over-step)";
            }
            return "";
        }
        if (!StepRisk.canTune()) return "risk=TUNE_CAP";
        if (!channelLocked) {
            String next;
            if ("motor".equals(channel)) next = "both";
            else if ("both".equals(channel)) next = "acoustic";
            else {
                next = "both";
                duty = clampDuty(duty + 0.08);
            }
            channel = next;
            buildIntervals();
            play();
            return "switch=" + channel + " duty=" + fmt(effectiveDuty) + " " + StepRisk.describe();
        }
        if (duty >= 0.745) return "duty-MAX(握紧手机/贴硬桌面提高耦合)";
        duty = clampDuty(duty + 0.08);
        play();
        return "duty+" + fmt(effectiveDuty) + " " + StepRisk.describe();
    }

    private static void appendDiag(String text) {
        String line = "ts=" + System.currentTimeMillis() + " " + text;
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
        return String.format(Locale.US, "%.1f", v);
    }
}
