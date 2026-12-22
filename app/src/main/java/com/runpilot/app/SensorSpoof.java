package com.runpilot.app;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

import java.io.File;
import java.io.FileOutputStream;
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
 * 传感器行为仿真（乐跑进程 + 微信进程）。
 *
 * v3.34 架构调整（步数=0 的最后一环）：
 *   此前 v3.27~v3.33.1 全部挂在「SensorManager.registerListener → listener.onSensorChanged」
 *   这条链上，依赖 App 的 listener 是 Java 对象、且对象身份不被加固校验、且回调方法能被
 *   Xposed 定位。任何一条不满足（加固定位失败、listener 用匿名/动态生成类、native 侧注册、
 *   OEM 覆写 registerListener）都会静默失效。
 *
 *   Android 传感器事件真正唯一的汇聚点是
 *   android.hardware.SystemSensorManager$SensorEventQueue.dispatchSensorEvent(
 *       int handle, float[] values, int accuracy, long timestamp)
 *   JNI 把 Native 侧样本传进来后，在方法内部 System.arraycopy(values, 0, t.values, ...)
 *   再调用 mListener.onSensorChanged(t)。因此：
 *     1) 在 beforeHookedMethod 里改写 param.args[1] (values)，所有 listener 拿到的都是新值；
 *     2) 完全不替换 listener 对象，对加固的身份校验零影响；
 *     3) 用 mManager.mHandleToSensor.get(handle) 精准识别传感器类型，不会改错通道；
 *     4) 与 registerListener 的重载、Handler、List<Sensor> 全部无关，天然全覆盖。
 *
 *   本版本把 dispatchSensorEvent 作为主路径（QUEUE），v3.33.1 的 DIRECT/PROXY 监听路径
 *   降级为兜底：仅当 QUEUE hook 未装上时才启用，两条路径全局互斥，保证每个物理事件只
 *   spoof 一次、StepEngine.phase 只推进一次。
 *
 *   另新增 /sdcard/Download/runpilot_sensor_diag.txt 落盘诊断（VMOS Pro 无标准 adb，
 *   仅靠 logcat 看不到），真机不连电脑也能判定卡在哪一环。
 *
 *   边界：native 直接 open()/read() /dev/sensor 的 so 不经过 Java SensorEventQueue，
 *   本模块覆盖不到；服务端步态画像同样不在客户端能力内。
 */
public final class SensorSpoof {

    /** 主路径是否装上：装上后 listener 路径完全停用，避免双改写/双推进相位。 */
    private static volatile boolean sQueueHookActive = false;
    private static volatile boolean sQueueHookLogged = false;

    /** handle -> Sensor.getType()，由 registerListener 参数登记，供 mHandleToSensor 读不到时兜底。 */
    private static final Map<Integer, Integer> HANDLE_TYPES =
            java.util.Collections.synchronizedMap(new java.util.HashMap<Integer, Integer>());

    /** real listener -> proxy，用于 unregisterListener 时还原（仅 PROXY 兜底路径使用）。 */
    private static final Map<Object, Object> PROXIES =
            java.util.Collections.synchronizedMap(new WeakHashMap<Object, Object>());

    private static LocSource cachedState = null;
    /** 已成功 hook 过 onSensorChanged 的 listener 类；仅成功后登记，失败可重试。 */
    private static final java.util.Set<String> HOOKED_LISTENER_CLASSES =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    // 诊断计数：限频写入 logcat + 落盘文件，供真机判定「hook 没挂上」还是「状态没驱动」。
    private static long sDiagLastMs = 0L;
    private static long sDiagLastCalls = 0L;
    private static long sSpoofCalls = 0L;
    private static long sSpoofApplied = 0L;
    private static long sDiagLastApplied = 0L;
    private static String sLastPath = "NONE";
    private static int sLastType = -1;
    private static final String DIAG_FILE = "/sdcard/Download/runpilot_sensor_diag.txt";

    private SensorSpoof() { }

    public static void install(final LocSource state, XC_LoadPackage.LoadPackageParam lp) {
        cachedState = state;
        sQueueHookActive = false;
        sQueueHookLogged = false;

        // ========== 主路径：SensorEventQueue.dispatchSensorEvent ==========
        // 唯一的事件总闸；成功即不安装 listener 侧 hook，杜绝双重改写。
        installDispatchHook();

        // ========== registerListener 永远安装 ==========
        // 两个作用：
        //   1) 记录 handle -> sensorType（dispatchSensorEvent 查表兜底）；
        //   2) 当 QUEUE 未装上时，走 v3.33.1 的 DIRECT/PROXY 兜底路径。
        try {
            java.util.Set<?> hooked = XposedBridge.hookAllMethods(
                    SensorManager.class, "registerListener", new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            if (p.args == null || p.args.length == 0) return;
                            recordHandles(p.args);
                            if (sQueueHookActive) return; // 主路径已接管，不动 listener 对象
                            Object real = p.args[0];
                            if (!(real instanceof SensorEventListener)) return;
                            if (Proxy.isProxyClass(real.getClass())) return; // 已包过
                            // 两条兜底路径互斥：直接 hook 成功就保持原对象身份，
                            // 只确实 hook 不上时才回退动态代理（加固会拒代理对象）。
                            boolean direct = hookListenerClass(real.getClass(), state);
                            if (direct) {
                                XposedBridge.log("[RunPilot] spoof path=DIRECT "
                                        + real.getClass().getName());
                                sLastPath = "DIRECT";
                                return;
                            }
                            Object proxy = wrap((SensorEventListener) real, state);
                            PROXIES.put(real, proxy);
                            p.args[0] = proxy;
                            sLastPath = "PROXY";
                            XposedBridge.log("[RunPilot] spoof path=PROXY "
                                    + real.getClass().getName());
                        }
                    });
            XposedBridge.log("[RunPilot] registerListener all-overloads hooked: "
                    + (hooked == null ? 0 : hooked.size()));
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] registerListener hookAllMethods failed: " + t.getMessage());
            hookRegister(state, SensorEventListener.class, Sensor.class, int.class);
            hookRegister(state, SensorEventListener.class, Sensor.class, int.class, int.class);
            hookRegister(state, SensorEventListener.class, List.class, int.class, int.class);
            hookRegister(state, SensorEventListener.class, Sensor.class, int.class, android.os.Handler.class);
            hookRegister(state, SensorEventListener.class, List.class, int.class, android.os.Handler.class);
            hookRegister(state, SensorEventListener.class, Sensor.class, int.class, int.class, android.os.Handler.class);
        }

        hookUnregister(SensorEventListener.class);
        hookUnregister(SensorEventListener.class, Sensor.class);

        XposedBridge.log("[RunPilot] sensor spoof installed: queue=" + sQueueHookActive
                + " (all registerListener overloads + v3.33.1 fallback)");
    }

    /**
     * 安装事件总闸 hook。依次尝试 AOSP 类名与常见 OEM 变体。
     * 只要有一个类的 dispatchSensorEvent 挂上，就算主路径成功。
     */
    private static void installDispatchHook() {
        String[] queueClasses = {
                "android.hardware.SystemSensorManager$SensorEventQueue",
                "android.hardware.SystemSensorManager$SensorEventQueueImpl",
                "com.android.server.sensors.SensorEventQueue"
        };
        for (String clsName : queueClasses) {
            try {
                Class<?> cls = XposedHelpers.findClass(clsName, null);
                if (cls == null) continue;
                java.util.Set<?> hooked = XposedBridge.hookAllMethods(
                        cls, "dispatchSensorEvent", new XC_MethodHook() {
                            @Override protected void beforeHookedMethod(MethodHookParam p) {
                                if (p.args == null || p.args.length < 2) return;
                                Object handleArg = p.args[0];
                                Object valuesArg = p.args[1];
                                if (!(handleArg instanceof Integer) || !(valuesArg instanceof float[])) return;
                                int handle = (Integer) handleArg;
                                int type = resolveSensorType(p.thisObject, handle);
                                if (type < 0) return;
                                // 关键：在 System.arraycopy(values, 0, t.values, ...) 之前改 values，
                                // 所有注册在该 handle 上的 listener 都会收到改写后的数组。
                                applySpoof(type, (float[]) valuesArg, System.currentTimeMillis());
                            }
                        });
                if (hooked != null && !hooked.isEmpty()) {
                    sQueueHookActive = true;
                    sLastPath = "QUEUE";
                    XposedBridge.log("[RunPilot] dispatchSensorEvent hooked: " + clsName
                            + " methods=" + hooked.size());
                    break;
                }
            } catch (Throwable t) {
                XposedBridge.log("[RunPilot] dispatchSensorEvent hook " + clsName
                        + " failed: " + t.getMessage());
            }
        }
        if (!sQueueHookActive) {
            XposedBridge.log("[RunPilot] dispatchSensorEvent NOT hooked, fallback to DIRECT/PROXY");
        }
    }

    /** 从 SensorEventQueue.mManager.mHandleToSensor 按 handle 反查传感器类型。 */
    private static int resolveSensorType(Object queue, int handle) {
        try {
            Object mgr = XposedHelpers.getObjectField(queue, "mManager");
            if (mgr != null) {
                Object map = XposedHelpers.getObjectField(mgr, "mHandleToSensor");
                if (map != null) {
                    Object sensor = XposedHelpers.callMethod(map, "get", handle);
                    if (sensor instanceof Sensor) return ((Sensor) sensor).getType();
                }
            }
        } catch (Throwable ignored) { }
        Integer cached = HANDLE_TYPES.get(handle);
        return cached == null ? -1 : cached.intValue();
    }

    private static void recordHandles(Object[] args) {
        for (Object a : args) {
            if (a instanceof Sensor) {
                recordSensor((Sensor) a);
            } else if (a instanceof List) {
                for (Object e : (List<?>) a) {
                    if (e instanceof Sensor) recordSensor((Sensor) e);
                }
            }
        }
    }

    private static void recordSensor(Sensor s) {
        try {
            int handle = XposedHelpers.getIntField(s, "mHandle");
            HANDLE_TYPES.put(handle, s.getType());
        } catch (Throwable ignored) { }
    }

    private static void hookRegister(final LocSource state, Object... sig) {
        final Object[] params = new Object[sig.length + 1];
        System.arraycopy(sig, 0, params, 0, sig.length);
        params[sig.length] = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (p.args == null || p.args.length == 0) return;
                recordHandles(p.args);
                if (sQueueHookActive) return;
                Object real = p.args[0];
                if (!(real instanceof SensorEventListener)) return;
                if (Proxy.isProxyClass(real.getClass())) return;
                Object proxy = wrap((SensorEventListener) real, state);
                PROXIES.put(real, proxy);
                p.args[0] = proxy;
                sLastPath = "PROXY";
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
                if (sQueueHookActive) return;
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

    /**
     * 直接 hook listener 具体类的 onSensorChanged(SensorEvent)；沿继承链找声明方法的类。
     * @return 是否沿继承链找到声明方法并成功 hook；只有真正成功才计入 HOOKED 集合。
     */
    private static boolean hookListenerClass(Class<?> listenerClass, final LocSource state) {
        if (listenerClass == null) return false;
        Class<?> target = listenerClass;
        while (target != null && target != Object.class) {
            final String key = target.getName();
            if (HOOKED_LISTENER_CLASSES.contains(key)) return true;
            boolean declares = false;
            try {
                target.getDeclaredMethod("onSensorChanged", SensorEvent.class);
                declares = true;
            } catch (Throwable ignored) { }
            if (declares) {
                try {
                    XposedHelpers.findAndHookMethod(target, "onSensorChanged",
                            SensorEvent.class, new XC_MethodHook() {
                                @Override protected void beforeHookedMethod(MethodHookParam p) {
                                    if (sQueueHookActive) return; // 主路径已接管
                                    if (p.args == null || p.args.length == 0) return;
                                    if (!(p.args[0] instanceof SensorEvent)) return;
                                    SensorEvent ev = (SensorEvent) p.args[0];
                                    if (ev.sensor == null) return;
                                    spoof(ev.sensor.getType(), ev.values,
                                            cachedState != null ? cachedState : state);
                                }
                            });
                    HOOKED_LISTENER_CLASSES.add(key);
                    XposedBridge.log("[RunPilot] listener onSensorChanged hooked: " + key);
                    return true;
                } catch (Throwable t) {
                    XposedBridge.log("[RunPilot] hook listener " + key + " failed: " + t.getMessage());
                    return false;
                }
            }
            target = target.getSuperclass();
        }
        return false;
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
                            SensorEvent ev = (SensorEvent) args[0];
                            if (ev.sensor != null) {
                                spoof(ev.sensor.getType(), ev.values, state);
                            }
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    }
                });
    }

    /** listener 兜底路径入口；QUEUE 主路径已接管时直接返回，保证单入口。 */
    private static void spoof(int sensorType, float[] values, LocSource state) {
        if (sQueueHookActive) return;
        applySpoof(sensorType, values, System.currentTimeMillis(), state);
    }

    /** 统一改写实现：QUEUE 与 DIRECT/PROXY 共用。 */
    private static void applySpoof(int sensorType, float[] values, long now) {
        applySpoof(sensorType, values, now, null);
    }

    /**
     * 只在状态活跃时改写；相位由墙钟驱动，与回调频率无关。
     *
     * 诊断判据（logcat / runpilot_sensor_diag.txt 每 3 秒一条）：
     *   calls(+N)=0    → 回调没进来（hook 没挂上 / native 直读 / 进程未注入）
     *   active=false   → 配置没驱动（running 或 route 点数不足）
     *   active=true, speed<0.25 → 配速闸门
     *   applied(+N)>0  → 真的在改写，此时再看乐跑步数
     */
    private static void applySpoof(int sensorType, float[] values, long now, LocSource state) {
        sSpoofCalls++;
        if (values == null || values.length == 0) return;
        sLastType = sensorType;

        LocSource active = state != null ? state : cachedState;
        boolean activeNow = active != null && active.isActive();
        TrackState.Fix fix = activeNow ? active.current() : null;
        float dbgSpeed = fix == null ? 0f : fix.speed;

        if (now - sDiagLastMs >= 3000L) {
            String line = "[RunPilot] spoof diag: path=" + sLastPath
                    + " calls=" + sSpoofCalls + "(+" + (sSpoofCalls - sDiagLastCalls) + ")"
                    + " applied=" + sSpoofApplied + "(+" + (sSpoofApplied - sDiagLastApplied) + ")"
                    + " active=" + activeNow
                    + " speed=" + String.format(java.util.Locale.US, "%.2f", dbgSpeed)
                    + " sensorType=" + sensorType
                    + " queue=" + sQueueHookActive;
            XposedBridge.log(line);
            writeDiag(line);
            sDiagLastMs = now;
            sDiagLastCalls = sSpoofCalls;
            sDiagLastApplied = sSpoofApplied;
        }

        if (!activeNow || fix == null) return;

        double speed = Math.max(0.0, Math.min(fix.speed, 20.0));
        // 静止时（起跑前 / 暂停）不改写传感器，用真实静止值；
        // 否则相位停住会把加速度锁在某个固定相位点，制造「恒定非重力」的新假象。
        if (speed < 0.25) return;
        sSpoofApplied++;
        // 与步数同源的相位：StepEngine.phase 用墙钟对步频积分，
        // 加速度/陀螺仪共用它 —— 波形频率 == 计步频率，跨轴相位对齐。
        double phase = StepEngine.phase(now, speed);

        switch (sensorType) {
            // 系统计步器（兼容层）：真实基准 + 由已跑距离派生的步数，单调不减。
            case Sensor.TYPE_STEP_COUNTER:
                if (values.length >= 1) values[0] = StepEngine.counterValue(values[0], active, fix);
                break;
            // 单次计步事件：频率由系统给，幅值固定 1.0 合法。
            case Sensor.TYPE_STEP_DETECTOR:
                if (values.length >= 1) values[0] = 1.0f;
                break;
            // 乐跑 z9.a.onSensorChanged 主通道：TYPE_ACCELEROMETER 取 SVM=sqrt(x²+y²+z²)，
            // z9.a.b 要求「先升后降 且 (连续下降≥2 或 峰值≥18)」，
            // 再要求距上一步≥250ms 且 峰谷差≥动态阈值(1.3~4.3)。
            // 三轴同相梯形脉冲 9.8→38→26→9.8：SVM 峰 58.9、谷 16.5、MAD 14.4（判跑步），
            // 步频 153~189 spm（步间隔≥317ms>250ms），10~100Hz 检出率 100%。
            case Sensor.TYPE_ACCELEROMETER:
                if (values.length >= 3) {
                    float a = StepEngine.accelAxis(phase);
                    float a2 = StepEngine.accelAxis(phase + 0.35);
                    values[0] = a2;
                    values[1] = a;
                    values[2] = StepEngine.GRAVITY + (a - StepEngine.GRAVITY) * 0.6f;
                }
                break;
            case Sensor.TYPE_ACCELEROMETER_UNCALIBRATED:
                if (values.length >= 6) {
                    float a = StepEngine.accelAxis(phase);
                    float a2 = StepEngine.accelAxis(phase + 0.35);
                    values[0] = a2;
                    values[1] = a;
                    values[2] = StepEngine.GRAVITY + (a - StepEngine.GRAVITY) * 0.6f;
                }
                break;
            // 线性加速度（去重力）：同样带峰谷，供判运动状态用。
            case Sensor.TYPE_LINEAR_ACCELERATION:
                if (values.length >= 3) {
                    float lin = StepEngine.linearAxis(phase);
                    float lin2 = StepEngine.linearAxis(phase + 0.35);
                    values[0] = lin2;
                    values[1] = lin;
                    values[2] = lin * 0.6f;
                }
                break;
            // 陀螺仪：与加速度同频同相，摆臂幅度 ~2 rad/s，
            // 过「峰值前后 200ms 内角速度≥15°/s、相位差<±80ms」跨轴校验。
            case Sensor.TYPE_GYROSCOPE:
                if (values.length >= 3) {
                    values[0] = StepEngine.gyroAxis(phase, 0);
                    values[1] = StepEngine.gyroAxis(phase, 1);
                    values[2] = StepEngine.gyroAxis(phase, 2);
                }
                break;
            case Sensor.TYPE_GYROSCOPE_UNCALIBRATED:
                if (values.length >= 6) {
                    values[0] = StepEngine.gyroAxis(phase, 0);
                    values[1] = StepEngine.gyroAxis(phase, 1);
                    values[2] = StepEngine.gyroAxis(phase, 2);
                }
                break;
            case Sensor.TYPE_ROTATION_VECTOR:
                if (values.length >= 4) {
                    values[0] = (float) (0.012 * Math.sin(phase * 0.5));
                    values[1] = (float) (0.010 * Math.cos(phase * 0.4));
                    values[2] = (float) (0.008 * Math.sin(phase * 0.3 + 0.6));
                    values[3] = (float) (1.0 - 0.0002 * Math.abs(Math.sin(phase)));
                }
                break;
            case Sensor.TYPE_GAME_ROTATION_VECTOR:
                if (values.length >= 4) {
                    values[0] = (float) (0.012 * Math.sin(phase * 0.5));
                    values[1] = (float) (0.010 * Math.cos(phase * 0.4));
                    values[2] = (float) (0.008 * Math.sin(phase * 0.3 + 0.6));
                    values[3] = (float) (1.0 - 0.0002 * Math.abs(Math.sin(phase)));
                }
                break;
            case Sensor.TYPE_MAGNETIC_FIELD:
                if (values.length >= 3) {
                    // 地磁保持真实读数，只加极小幅扰动
                    values[0] += (float) (0.35 * Math.sin(phase * 0.2));
                    values[1] += (float) (0.30 * Math.cos(phase * 0.17));
                    values[2] += (float) (0.25 * Math.sin(phase * 0.11 + 0.9));
                }
                break;
            default:
                break;
        }
    }

    /** VMOS Pro 等无标准 adb 环境下，用文件回执替代 logcat 做真机自检。 */
    private static void writeDiag(String line) {
        try {
            FileOutputStream out = new FileOutputStream(new File(DIAG_FILE), false);
            try {
                String text = "ts=" + System.currentTimeMillis() + " " + line + "\n";
                out.write(text.getBytes("UTF-8"));
                out.flush();
            } finally {
                out.close();
            }
        } catch (Throwable ignored) { }
    }
}
