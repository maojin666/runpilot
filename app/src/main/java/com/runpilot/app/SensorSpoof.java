package com.runpilot.app;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 传感器行为仿真（仅微信进程内生效）。
 *
 * 为什么需要：微信安全组件与「秒应」小程序会把 Location 与 IMU 做交叉验证。
 * 典型假定位特征是「经纬度在变，但加速度计恒定 9.8 / 陀螺仪全 0 / 线性加速度全 0」。
 * 那时即便 isFromMockProvider() 被洗白，行为一致性校验仍然过不了。
 *
 * 做法：hook SensorManager.registerListener 的 Java 层入口，用动态代理包住真实
 * listener；在 onSensorChanged 回调前，按当前定位速度生成步态频率和加速度幅值，
 * 改写 SensorEvent.values（数组内容可改，无需构造 SensorEvent）。
 * 未注册的传感器不动；非运动类传感器（光线/气压/温度）不动。
 *
 * 边界：native 层直接读 /dev/sensor 的 so 不经过 Java listener，本模块覆盖不到；
 * 这类需要定制框架，不在单 APK 能力内。
 */
public final class SensorSpoof {

    // real listener -> proxy，用于 unregisterListener 时还原
    private static final Map<Object, Object> PROXIES =
            java.util.Collections.synchronizedMap(new WeakHashMap<Object, Object>());

    private static final long CHECK_INTERVAL_MS = 400L;
    private static long lastCheckMs = 0L;
    private static LocSource cachedState = null;

    private SensorSpoof() { }

    public static void install(final LocSource state, XC_LoadPackage.LoadPackageParam lp) {
        cachedState = state;
        // registerListener(listener, sensor, rate)
        hookRegister(state, SensorEventListener.class, Sensor.class, int.class);
        // registerListener(listener, sensor, rate, latency)
        hookRegister(state, SensorEventListener.class, Sensor.class, int.class, int.class);
        // registerListener(listener, List<Sensor>, rate, latency)
        hookRegister(state, SensorEventListener.class, List.class, int.class, int.class);

        // unregisterListener 还原代理，避免微信取消监听失败
        hookUnregister(SensorEventListener.class);
        hookUnregister(SensorEventListener.class, Sensor.class);

        XposedBridge.log("[RunPilot] sensor spoof installed");
    }

    private static void hookRegister(final LocSource state, Object... sig) {
        final Object[] params = new Object[sig.length + 1];
        System.arraycopy(sig, 0, params, 0, sig.length);
        params[sig.length] = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (p.args == null || p.args.length == 0) return;
                Object real = p.args[0];
                if (!(real instanceof SensorEventListener)) return;
                if (Proxy.isProxyClass(real.getClass())) return; // 已包过
                Object proxy = wrap((SensorEventListener) real, state);
                PROXIES.put(real, proxy);
                p.args[0] = proxy;
            }
        };
        try {
            XposedHelpers.findAndHookMethod(SensorManager.class, "registerListener", params);
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] registerListener hook skipped: " + t.getMessage());
        }
    }

    private static void hookUnregister(Object... sig) {
        final Object[] params = new Object[sig.length + 1];
        System.arraycopy(sig, 0, params, 0, sig.length);
        params[sig.length] = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (p.args == null || p.args.length == 0) return;
                Object proxy = PROXIES.get(p.args[0]);
                if (proxy != null) p.args[0] = proxy;
            }
        };
        try {
            XposedHelpers.findAndHookMethod(SensorManager.class, "unregisterListener", params);
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] unregisterListener hook skipped: " + t.getMessage());
        }
    }

    private static Object wrap(final SensorEventListener real, final LocSource state) {
        ClassLoader cl = real.getClass().getClassLoader();
        if (cl == null) cl = SensorEventListener.class.getClassLoader();
        return Proxy.newProxyInstance(
                cl,
                new Class<?>[]{SensorEventListener.class},
                new InvocationHandler() {
                    @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        if ("onSensorChanged".equals(method.getName())
                                && args != null && args.length > 0
                                && args[0] instanceof SensorEvent) {
                            spoof((SensorEvent) args[0], state);
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    }
                });
    }

    /** 只在状态活跃时改写；相位由墙钟驱动，与回调频率无关。 */
    private static void spoof(SensorEvent event, LocSource state) {
        if (event == null || event.values == null) return;
        Sensor sensor = event.sensor;
        if (sensor == null) return;

        long now = System.currentTimeMillis();
        if (now - lastCheckMs > CHECK_INTERVAL_MS) {
            lastCheckMs = now;
        }
        LocSource active = state != null ? state : cachedState;
        if (active == null || !active.isActive()) return;
        TrackState.Fix fix = active.current();
        if (fix == null) return;

        double speed = Math.max(0.0, Math.min(fix.speed, 20.0));
        // v3.28：静止时（起跑前 / 暂停）不改写传感器，用真实静止值。
        // 否则相位停住会把加速度锁在某个固定相位点（可能是峰值 38），
        // 制造「恒定非重力」的新的假象 —— 静止就该让 MAD 判静止。
        if (speed < 0.25) return;
        // v3.28：与步数同源的相位。StepEngine.phase 用墙钟对步频积分，
        // 加速度/陀螺仪共用它 —— 波形频率 == 计步频率，跨轴相位对齐。
        double phase = StepEngine.phase(now, speed);

        float[] v = event.values;
        switch (sensor.getType()) {
            // 系统计步器（兼容层）：真实基准 + 由已跑距离派生的步数，单调不减。
            // 注意：步道乐跑主要读加速度自己数步，这个只作补充。
            case Sensor.TYPE_STEP_COUNTER:
                if (v.length >= 1) v[0] = StepEngine.counterValue(v[0], state, fix);
                break;
            // 单次计步事件：频率由系统给，幅值固定 1.0 合法。
            case Sensor.TYPE_STEP_DETECTOR:
                if (v.length >= 1) v[0] = 1.0f;
                break;
            // v3.28 核心：加速度计生理级峰谷。
            // 乐跑监听 TYPE_ACCELEROMETER 数步 + 判 MAD 运动状态。v3.27 幅值
            // 只有 ~0.6m/s²、y 轴恒 9.78 → MAD≈0 → 判静止 → cheatMonitoringPlan
            // 异常。这里把「最活跃轴」做成 9.8→38→26→9.8 的真实跑步脉冲。
            // 三轴都注入同相峰谷：算法无论是取合成矢量 SVM 还是最活跃轴，
            // 都能看到跨阈值的周期性峰，且峰间隔由步频锁在 0.2~0.4s。
            case Sensor.TYPE_ACCELEROMETER:
                if (v.length >= 3) {
                    float a = StepEngine.accelAxis(phase);      // 9.8~38，主活跃轴
                    float a2 = StepEngine.accelAxis(phase + 0.35); // 次轴，相位略错开
                    v[0] = a2;
                    v[1] = a;                                   // 竖直主峰（握持时最活跃）
                    v[2] = StepEngine.GRAVITY + (a - StepEngine.GRAVITY) * 0.6f;
                }
                break;
            // 线性加速度（去重力）：同样带峰谷，供判运动状态用。
            case Sensor.TYPE_LINEAR_ACCELERATION:
                if (v.length >= 3) {
                    float lin = StepEngine.linearAxis(phase);
                    float lin2 = StepEngine.linearAxis(phase + 0.35);
                    v[0] = lin2;
                    v[1] = lin;
                    v[2] = lin * 0.6f;
                }
                break;
            // v3.28 陀螺仪：与加速度同频同相，径向摆臂幅度 2.0 rad/s，
            // 过「加速度峰前后 200ms 内角速度≥15°/s、相位差<±80ms」跨轴校验。
            case Sensor.TYPE_GYROSCOPE:
                if (v.length >= 3) {
                    v[0] = StepEngine.gyroAxis(phase, 0);
                    v[1] = StepEngine.gyroAxis(phase, 1);
                    v[2] = StepEngine.gyroAxis(phase, 2);
                }
                break;
            case Sensor.TYPE_ROTATION_VECTOR:
                if (v.length >= 4) {
                    v[0] = (float) (0.012 * Math.sin(phase * 0.5));
                    v[1] = (float) (0.010 * Math.cos(phase * 0.4));
                    v[2] = (float) (0.008 * Math.sin(phase * 0.3 + 0.6));
                    v[3] = (float) (1.0 - 0.0002 * Math.abs(Math.sin(phase)));
                }
                break;
            case Sensor.TYPE_MAGNETIC_FIELD:
                if (v.length >= 3) {
                    // 地磁保持真实读数，只加极小幅扰动
                    v[0] += (float) (0.35 * Math.sin(phase * 0.2));
                    v[1] += (float) (0.30 * Math.cos(phase * 0.17));
                    v[2] += (float) (0.25 * Math.sin(phase * 0.11 + 0.9));
                }
                break;
            default:
                break;
        }
    }
}
