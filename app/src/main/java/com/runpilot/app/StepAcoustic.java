package com.runpilot.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;

/**
 * 无 root 声学/低频物理激励通道（v3.37 新增）。
 *
 * 原理：手机扬声器与 MEMS 加速度计同处一个机身，扬声器纸盆在低频段
 * (150~400Hz) 的机械位移会直接推动机身；在高频段 (1.5~4kHz) 的声压
 * 会与加速度计敏感结构的谐振耦合。把载波按步频做「开 duty / 关 1-duty」
 * 的幅度调制，就在加速度计输出中形成 2.9~3.1Hz 的周期峰谷包络。
 *
 * 与振动马达互补：马达通常固定在主板一角、激励方向单一，扬声器在大机身
 * 另一侧且响应频段不同，两者叠加可覆盖更多机型与握持姿态。
 *
 * 权限：AudioTrack 播放不需要任何权限；start() 会临时把 STREAM_MUSIC
 * 推到最大，stop() 恢复原音量。完全无 root、无 Xposed、无框架依赖。
 */
public final class StepAcoustic {

    private static AudioTrack track;
    private static AudioManager audioManager;
    private static int originalVolume = -1;
    private static volatile boolean running = false;
    private static long currentIntervalMs = 324L;
    private static double currentDuty = 0.45;
    private static double currentGain = 0.85;
    private static int currentCarrier = 220;
    private static String failReason = "";

    private StepAcoustic() { }

    public static boolean supported(Context ctx) {
        if (ctx == null) return false;
        try {
            AudioTrack probe = new AudioTrack(
                    AudioManager.STREAM_MUSIC,
                    44100, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    AudioTrack.getMinBufferSize(44100, AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT),
                    AudioTrack.MODE_STATIC);
            boolean ok = probe.getState() == AudioTrack.STATE_INITIALIZED;
            probe.release();
            return ok;
        } catch (Throwable t) {
            failReason = String.valueOf(t.getMessage());
            return false;
        }
    }

    public static synchronized boolean start(Context ctx, long intervalMs, double duty,
                                             double gain, int carrierHz) {
        if (ctx == null) return false;
        stop();
        failReason = "";
        try {
            audioManager = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (audioManager != null) {
                originalVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                try {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0);
                } catch (Throwable ignored) { }
            }
            int sampleRate = 44100;
            if (Build.VERSION.SDK_INT >= 17 && audioManager != null) {
                try {
                    String prop = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE);
                    if (prop != null) {
                        int v = Integer.parseInt(prop.trim());
                        if (v >= 16000 && v <= 96000) sampleRate = v;
                    }
                } catch (Throwable ignored) { }
            }
            int minBuf = AudioTrack.getMinBufferSize(sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            AudioTrack t = new AudioTrack(AudioManager.STREAM_MUSIC, sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf, 65536), AudioTrack.MODE_STATIC);
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                t.release();
                failReason = "AudioTrack init failed";
                return false;
            }
            track = t;
            currentIntervalMs = intervalMs;
            currentDuty = duty;
            currentGain = gain;
            currentCarrier = carrierHz;
            render();
            t.play();
            running = true;
            return true;
        } catch (Throwable e) {
            failReason = String.valueOf(e.getMessage());
            stop();
            return false;
        }
    }

    public static synchronized void update(long intervalMs, double duty,
                                           double gain, int carrierHz) {
        if (!running || track == null) return;
        if (Math.abs(intervalMs - currentIntervalMs) < 8L
                && Math.abs(duty - currentDuty) < 0.02
                && Math.abs(gain - currentGain) < 0.02
                && carrierHz == currentCarrier) return;
        currentIntervalMs = intervalMs;
        currentDuty = duty;
        currentGain = gain;
        currentCarrier = carrierHz;
        try {
            track.stop();
            render();
            track.play();
        } catch (Throwable ignored) { }
    }

    public static synchronized void stop() {
        if (track != null) {
            try { track.stop(); } catch (Throwable ignored) { }
            try { track.release(); } catch (Throwable ignored) { }
            track = null;
        }
        if (audioManager != null && originalVolume >= 0) {
            try {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, originalVolume, 0);
            } catch (Throwable ignored) { }
        }
        audioManager = null;
        originalVolume = -1;
        running = false;
    }

    public static boolean isRunning() { return running; }

    public static String failReason() { return failReason; }

    /** 生成 6 个步周期作为一个循环缓冲，淡入淡出防爆音。 */
    private static void render() {
        if (track == null) return;
        int sampleRate = track.getSampleRate();
        double stepSec = Math.max(0.270, currentIntervalMs / 1000.0);
        int stepFrames = (int) Math.round(stepSec * sampleRate);
        int totalFrames = stepFrames * 6;
        short[] pcm = new short[totalFrames];
        double onSec = stepSec * Math.max(0.30, Math.min(0.75, currentDuty));
        int fadeFrames = Math.min((int) (0.006 * sampleRate), stepFrames / 8);
        double amp = Math.max(0.0, Math.min(1.0, currentGain)) * 30000.0;
        double f1 = currentCarrier;
        // 叠一个次谐波，增强纸盆大位移分量
        double f2 = Math.max(80.0, currentCarrier / 2.0);
        for (int i = 0; i < totalFrames; i++) {
            int inStep = i % stepFrames;
            double t = inStep / (double) sampleRate;
            if (t >= onSec) { pcm[i] = 0; continue; }
            double env = 1.0;
            if (inStep < fadeFrames) env = inStep / (double) fadeFrames;
            else if (inStep > (int) (onSec * sampleRate) - fadeFrames) {
                env = Math.max(0.0, ((onSec * sampleRate) - inStep) / (double) fadeFrames);
            }
            double wave = 0.72 * Math.sin(2.0 * Math.PI * f1 * t)
                    + 0.28 * Math.sin(2.0 * Math.PI * f2 * t);
            pcm[i] = (short) Math.max(-32768, Math.min(32767, (int) (amp * env * wave)));
        }
        track.write(pcm, 0, pcm.length);
        // 兼容各 API 的循环播放签名：API23+ 两参 setLoopPoints + setLooping；
        // API21~22 三参 setLoopPoints(start,end,loopCount=0 表示无限)
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                try {
                    AudioTrack.class.getMethod("setLoopPoints", int.class, int.class)
                            .invoke(track, 0, totalFrames - 1);
                    AudioTrack.class.getMethod("setLooping", boolean.class)
                            .invoke(track, Boolean.TRUE);
                } catch (NoSuchMethodException e) {
                    AudioTrack.class.getMethod("setLoopPoints", int.class, int.class, int.class)
                            .invoke(track, 0, totalFrames - 1, 0);
                }
            } else {
                AudioTrack.class.getMethod("setLoopPoints", int.class, int.class, int.class)
                        .invoke(track, 0, totalFrames - 1, 0);
            }
        } catch (Throwable ignored) { }
    }
}
