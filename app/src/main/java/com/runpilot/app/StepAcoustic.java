package com.runpilot.app;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

/**
 * 无 root 声学/低频物理激励通道（v3.38 优化）。
 *
 * 扬声器纸盆在低频段 (150~400Hz) 的机械位移会推动机身，被 MEMS 加速度计/
 * 陀螺仪拾取；按步频做「开 duty / 关 1-duty」的幅度调制即形成步态包络。
 *
 * v3.38 修复与增强：
 *   1) MODE_STATIC 的 bufferSizeInBytes 按实际 PCM 长度分配（v3.37 固定 65536B
 *      小于 6 步 PCM ~171KB，write 会被截断或静音）；
 *   2) 支持与振动马达共享同一组 8 步变周期 intervals，打破恒定周期特征；
 *   3) 每步 6ms 淡入淡出防爆音、软限幅防削波，supported() 结果缓存减少探针开销。
 *
 * 权限：AudioTrack 播放不需要任何权限；start() 临时把 STREAM_MUSIC 推到最大，
 * stop() 恢复原音量。完全无 root、无 Xposed、无框架依赖。
 */
public final class StepAcoustic {

    private static AudioTrack track;
    private static AudioManager audioManager;
    private static Context appCtx;
    private static int bufferBytes = 0;
    private static int originalVolume = -1;
    private static volatile boolean running = false;
    private static volatile Boolean supportedCache = null;
    private static long[] currentIntervals = new long[]{324L};
    private static double currentDuty = 0.45;
    private static double currentGain = 0.85;
    private static int currentCarrier = 220;
    private static String failReason = "";

    private StepAcoustic() { }

    public static boolean supported(Context ctx) {
        if (ctx == null) return false;
        if (supportedCache != null) return supportedCache.booleanValue();
        try {
            AudioTrack probe = new AudioTrack(
                    AudioManager.STREAM_MUSIC,
                    44100, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    AudioTrack.getMinBufferSize(44100, AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT),
                    AudioTrack.MODE_STATIC);
            boolean ok = probe.getState() == AudioTrack.STATE_INITIALIZED;
            probe.release();
            supportedCache = Boolean.valueOf(ok);
            if (!ok) failReason = "AudioTrack init failed";
            return ok;
        } catch (Throwable t) {
            supportedCache = Boolean.FALSE;
            failReason = String.valueOf(t.getMessage());
            return false;
        }
    }

    public static synchronized boolean start(Context ctx, long intervalMs, double duty,
                                             double gain, int carrierHz) {
        return start(ctx, new long[]{intervalMs}, duty, gain, carrierHz);
    }

    /** 按 8 步变周期序列启动；与马达共用同一组 intervals 保证跨通道同步。 */
    public static synchronized boolean start(Context ctx, long[] intervals, double duty,
                                             double gain, int carrierHz) {
        if (ctx == null) return false;
        appCtx = ctx.getApplicationContext();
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
            if (android.os.Build.VERSION.SDK_INT >= 17 && audioManager != null) {
                try {
                    String prop = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE);
                    if (prop != null) {
                        int v = Integer.parseInt(prop.trim());
                        if (v >= 16000 && v <= 96000) sampleRate = v;
                    }
                } catch (Throwable ignored) { }
            }
            long[] norm = normalize(intervals);
            short[] pcm = render(sampleRate, norm, duty, gain, carrierHz);
            int bytes = pcm.length * 2;
            int minBuf = AudioTrack.getMinBufferSize(sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = bytes;
            AudioTrack t = new AudioTrack(AudioManager.STREAM_MUSIC, sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf, bytes), AudioTrack.MODE_STATIC);
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                t.release();
                failReason = "AudioTrack init failed";
                return false;
            }
            track = t;
            bufferBytes = Math.max(minBuf, bytes);
            currentIntervals = norm;
            currentDuty = clampDuty(duty);
            currentGain = Math.max(0.0, Math.min(1.0, gain));
            currentCarrier = Math.max(80, Math.min(5000, carrierHz));
            int written = t.write(pcm, 0, pcm.length);
            if (written != pcm.length) {
                failReason = "AudioTrack write " + written + "/" + pcm.length;
                stop();
                return false;
            }
            setLoop(t, pcm.length);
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
        update(new long[]{intervalMs}, duty, gain, carrierHz);
    }

    public static synchronized void update(long[] intervals, double duty,
                                           double gain, int carrierHz) {
        if (!running || track == null) return;
        long[] norm = normalize(intervals);
        double d = clampDuty(duty);
        double g = Math.max(0.0, Math.min(1.0, gain));
        int c = Math.max(80, Math.min(5000, carrierHz));
        if (same(norm, currentIntervals) && Math.abs(d - currentDuty) < 0.02
                && Math.abs(g - currentGain) < 0.02 && c == currentCarrier) return;
        try {
            track.stop();
            short[] pcm = render(track.getSampleRate(), norm, d, g, c);
            if (pcm.length * 2 > bufferBytes) {
                // 缓冲不足时重建，避免静音降级
                start(appCtx, norm, d, g, c);
                return;
            }
            track.write(pcm, 0, pcm.length);
            setLoop(track, pcm.length);
            track.play();
            currentIntervals = norm;
            currentDuty = d;
            currentGain = g;
            currentCarrier = c;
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
        bufferBytes = 0;
        running = false;
    }

    public static boolean isRunning() { return running; }

    public static String failReason() { return failReason; }

    private static double clampDuty(double v) {
        return Math.max(0.30, Math.min(0.75, v));
    }

    private static long[] normalize(long[] intervals) {
        if (intervals == null || intervals.length == 0) return new long[]{324L};
        long floor = Math.max(StepProfile.minIntervalMs(), 272L);
        long[] out = new long[intervals.length];
        for (int i = 0; i < intervals.length; i++) {
            long v = intervals[i];
            if (v < floor) v = floor;
            if (v > 600L) v = 600L;
            out[i] = v;
        }
        return out;
    }

    private static boolean same(long[] a, long[] b) {
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    /** 生成完整变周期序列的 PCM；每步 6ms 淡入淡出，正弦组合无直流偏置。 */
    private static short[] render(int sampleRate, long[] intervals, double duty,
                                  double gain, int carrierHz) {
        double d = clampDuty(duty);
        double amp = Math.max(0.0, Math.min(1.0, gain)) * 30000.0;
        double f1 = carrierHz;
        double f2 = Math.max(80.0, carrierHz / 2.0);
        int fadeFrames = Math.max(1, (int) (0.006 * sampleRate));
        int totalFrames = 0;
        for (long iv : intervals) totalFrames += (int) Math.round((iv / 1000.0) * sampleRate);
        short[] pcm = new short[totalFrames];
        int cursor = 0;
        for (long iv : intervals) {
            int stepFrames = (int) Math.round((iv / 1000.0) * sampleRate);
            int onFrames = Math.min(stepFrames, Math.max(1, (int) Math.round(stepFrames * d)));
            int localFade = Math.min(fadeFrames, onFrames / 3);
            for (int i = 0; i < onFrames; i++) {
                double t = i / (double) sampleRate;
                double env = 1.0;
                if (i < localFade) env = i / (double) localFade;
                else if (i > onFrames - localFade) {
                    env = Math.max(0.0, (onFrames - i) / (double) localFade);
                }
                double wave = 0.72 * Math.sin(2.0 * Math.PI * f1 * t)
                        + 0.28 * Math.sin(2.0 * Math.PI * f2 * t);
                int v = (int) (amp * env * wave);
                if (v > 32767) v = 32767;
                if (v < -32768) v = -32768;
                pcm[cursor + i] = (short) v;
            }
            cursor += stepFrames;
        }
        return pcm;
    }

    private static void setLoop(AudioTrack t, int frames) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                try {
                    AudioTrack.class.getMethod("setLoopPoints", int.class, int.class)
                            .invoke(t, 0, frames - 1);
                    AudioTrack.class.getMethod("setLooping", boolean.class)
                            .invoke(t, Boolean.TRUE);
                } catch (NoSuchMethodException e) {
                    AudioTrack.class.getMethod("setLoopPoints", int.class, int.class, int.class)
                            .invoke(t, 0, frames - 1, 0);
                }
            } else {
                AudioTrack.class.getMethod("setLoopPoints", int.class, int.class, int.class)
                        .invoke(t, 0, frames - 1, 0);
            }
        } catch (Throwable ignored) { }
    }
}
