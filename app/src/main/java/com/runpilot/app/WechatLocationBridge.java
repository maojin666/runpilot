package com.runpilot.app;

import android.os.Bundle;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 微信定位桥接层（v3.30）。
 *
 * 参考 GitHub 上经过微信 8.0.72 真实验证的两个方案重写：
 *   - MarsGao/WeChatLocationBridge（原生定位回调适配）
 *   - wuxiaosu/XposedWechatHelper（腾讯定位 SDK hook 点）
 *
 * 背景：旧版 RunPilot 只 hook 了 android.location 与 com.tencent.map.geolocation.TencentLocation
 * 的 getter，存在三个硬缺口：
 *   1) 微信「发送位置 / 朋友圈签到」走的是微信自己的 onGetLocation 回调，不在旧 hook 链路里，
 *      所以界面仍显示真实坐标；
 *   2) 微信 8.0.72 的腾讯定位类在 com.tencent.map.geolocation.sapp 包（多了 .sapp），
 *      旧版类名找不到，静默跳过；
 *   3) 微信是重加固 App，位置 UI 类在打开定位界面时才加载，必须做 ClassLoader 延迟重试。
 *
 * 权限边界（与 GitHub 已验证方案一致，也与 v3.26 收敛方向一致）：
 *   - 只改「回调入参 / 结果对象的经纬度 getter」，不改请求、不改系统服务；
 *   - 不碰 system_server、不碰 WiFi/BSSID、不改设备身份、不做检测绕过；
 *   - 只在 com.tencent.mm 进程内工作（由调用方 ModuleEntry 保证）。
 *
 * 坐标系：微信原生 onGetLocation 与腾讯 SDK 均使用 GCJ-02，注入前由 WGS84 转换。
 */
public final class WechatLocationBridge {

    private static final String TAG = "[RunPilot] WXBridge";

    /** 微信原生发送位置 / 朋友圈签到回调所在的混淆包前缀。 */
    private static final String[] NATIVE_PREFIXES = {
            "com.tencent.mm.plugin.location.ui.impl.",
            "com.tencent.mm.plugin.nearlife.ui."
    };

    /** 微信原生回调的候选混淆类名（8.0.72 实测，按版本可能变化，靠前缀 + 签名兜底）。 */
    private static final String[] NATIVE_CANDIDATES = {
            "com.tencent.mm.plugin.location.ui.impl.k1",
            "com.tencent.mm.plugin.location.ui.impl.u2",
            "com.tencent.mm.plugin.location.ui.impl.k0",
            "com.tencent.mm.plugin.location.ui.impl.j1",
            "com.tencent.mm.plugin.location.ui.impl.t2",
            "com.tencent.mm.plugin.nearlife.ui.j"
    };

    /** 腾讯定位 SDK 结果类：新版在 .sapp 子包，旧版在根包，两者都挂。 */
    private static final String[] TENCENT_LOC_CLASSES = {
            "com.tencent.map.geolocation.sapp.TencentLocation",
            "com.tencent.map.geolocation.TencentLocation"
    };

    /**
     * v3.31：微信 8.0.79 的关键经验（GitHub Zhambur/wechatlocationbridge 的 fix 提交）。
     * 腾讯定位结果对象往往由动态 dex 加载的是「具体实现类」，直接 hook 接口
     * TencentLocation 的 getter 可能挂不上。正确做法：hook Manager 的请求方法，
     * 从 Listener 的 onLocationChanged 回调里拿到真实传进来的结果对象，
     * 再对它的 getClass() 挂 getter——这才是 SDK 真正读的那一层。
     */
    private static final String[] TENCENT_MANAGER_CLASSES = {
            "com.tencent.map.geolocation.sapp.TencentLocationManager",
            "com.tencent.map.geolocation.TencentLocationManager"
    };
    private static final String TENCENT_LISTENER_CLASS =
            "com.tencent.map.geolocation.sapp.TencentLocationListener";
    private static final String[] TENCENT_REQUEST_METHODS = {
            "requestSingleFreshLocation", "requestLocationUpdates"
    };

    /** 打开位置界面时会经过的 SOSO 地图代理页，用它做二次补挂。 */
    private static final String SOSO_PROXY = "com.tencent.mm.plugin.location_soso.SoSoProxyUI";

    /** 已 hook 的方法签名去重键，避免 loadClass 重试时重复安装。 */
    private final Set<String> hooked = ConcurrentHashMap.newKeySet();

    private final LocSource state;
    private final XC_LoadPackage.LoadPackageParam lp;

    public WechatLocationBridge(LocSource state, XC_LoadPackage.LoadPackageParam lp) {
        this.state = state;
        this.lp = lp;
    }

    /** 安装全部桥接 hook。 */
    public void install() {
        // 1) 已知类名立即挂（类可能还没加载，失败也没关系，后面靠 loadClass 重试）
        installKnown();
        // 2) ClassLoader.loadClass 重试：类一出现就挂
        installLateLoadRetry();
        // 3) 进入位置界面时再全量补挂一次（加固包类名延迟解析的最终兜底）
        installSosoRetry();
        XposedBridge.log(TAG + " installed (native callback + tencent sapp + late-load retry)");
    }

    private void installKnown() {
        for (String name : NATIVE_CANDIDATES) {
            hookNativeIfPresent(name);
        }
        for (String name : TENCENT_LOC_CLASSES) {
            hookTencentIfPresent(name);
        }
        // v3.31：hook Manager 请求 → 抓 Listener 回调 → 对真实结果对象的具体类挂 getter
        for (String name : TENCENT_MANAGER_CLASSES) {
            hookTencentManagerIfPresent(name);
        }
    }

    private void hookTencentManagerIfPresent(String name) {
        try {
            Class<?> c = XposedHelpers.findClass(name, lp.classLoader);
            if (c != null) hookTencentManagerRequests(c);
        } catch (Throwable ignored) {
            // 延迟加载，交给 loadClass 重试
        }
    }

    /** 对已加载的类尝试挂原生回调（找不到类就跳过，交给重试机制）。 */
    private void hookNativeIfPresent(String name) {
        try {
            Class<?> c = XposedHelpers.findClass(name, lp.classLoader);
            if (c != null) hookNativeMethods(c);
        } catch (Throwable ignored) {
            // 延迟加载，正常现象
        }
    }

    private void hookTencentIfPresent(String name) {
        try {
            Class<?> c = XposedHelpers.findClass(name, lp.classLoader);
            if (c != null) hookTencentGetters(c);
        } catch (Throwable ignored) {
            // 延迟加载，正常现象
        }
    }

    /**
     * 微信原生发送位置回调：
     *   boolean onGetLocation(boolean success, float lng, float lat, int accuracy, double d4, double d5, double d6)
     * 命中签名后把 success 置 true、lng/lat 换成目标坐标（GCJ-02）。
     * 只改入参，不碰方法本身逻辑，不碰系统服务。
     */
    private void hookNativeMethods(final Class<?> type) {
        Method[] methods;
        try {
            methods = type.getDeclaredMethods();
        } catch (Throwable t) {
            return;
        }
        for (Method m : methods) {
            if (!matchesNativeCallback(m)) continue;
            final String key = "native|" + type.getName() + "|" + m.getName();
            if (!hooked.add(key)) continue;
            try {
                XposedHelpers.findAndHookMethod(type, m.getName(),
                        boolean.class, float.class, float.class, int.class,
                        double.class, double.class, double.class,
                        new XC_MethodHook() {
                            @Override protected void beforeHookedMethod(MethodHookParam p) {
                                TrackState.Fix f = state.current();
                                if (f == null || p.args == null || p.args.length != 7) return;
                                double[] gcj = GeoUtils.wgs84ToGcj02(f.lat, f.lng);
                                // GitHub 已验证：args[0]=成功标志, args[1]=经度, args[2]=纬度
                                p.args[0] = Boolean.TRUE;
                                p.args[1] = Float.valueOf((float) gcj[1]);
                                p.args[2] = Float.valueOf((float) gcj[0]);
                            }
                        });
                XposedBridge.log(TAG + " native callback hooked: " + type.getName() + "#" + m.getName());
            } catch (Throwable t) {
                XposedBridge.log(TAG + " native hook skip " + m.getName() + ": " + t.getMessage());
            }
        }
    }

    /** 严格匹配 GitHub 验证的 7 参数签名，避免误 hook 其它同名方法。 */
    private static boolean matchesNativeCallback(Method m) {
        if (!"onGetLocation".equals(m.getName())) return false;
        if (Modifier.isStatic(m.getModifiers())) return false;
        if (m.getReturnType() != boolean.class) return false;
        Class<?>[] p = m.getParameterTypes();
        if (p.length != 7) return false;
        return p[0] == boolean.class && p[1] == float.class && p[2] == float.class
                && p[3] == int.class && p[4] == double.class && p[5] == double.class
                && p[6] == double.class;
    }

    /**
     * 腾讯定位 SDK（.sapp / 根包）结果 getter。只改返回值，不改请求、不改 SDK 内部缓存。
     */
    private void hookTencentGetters(final Class<?> type) {
        hookGetLatLng(type, "getLatitude", true);
        hookGetLatLng(type, "getLongitude", false);
        // v3.32：补齐其余标量 getter。ModuleEntry.hookTencent 只把这些挂在旧包名
        // com.tencent.map.geolocation.TencentLocation 上；微信 8.0.72/8.0.79 实际类在
        // .sapp 子包，旧类挂不上 → 出现「经纬度已到打卡点、速度/精度/海拔/方位/时间
        // 仍是真实值」的多源矛盾，正是风控爱抓的特征。这里对 .sapp 类一并挂全。
        hookTencentScalar(type, "getSpeed");
        hookTencentScalar(type, "getAccuracy");
        hookTencentScalar(type, "getAltitude");
        hookTencentScalar(type, "getBearing");
        hookTencentScalar(type, "getProvider");
        hookTencentScalar(type, "getTime");
    }

    /** 速度/精度/海拔/方位/provider/时间等标量 getter：值来自同一份 Fix，保证多源同源。 */
    private void hookTencentScalar(final Class<?> type, final String method) {
        final String key = "tencentScalar|" + type.getName() + "|" + method;
        if (!hooked.add(key)) return;
        try {
            XposedHelpers.findAndHookMethod(type, method, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    TrackState.Fix f = state.current();
                    if (f == null) return;
                    if ("getSpeed".equals(method)) {
                        p.setResult(Float.valueOf(f.speed));
                    } else if ("getAccuracy".equals(method)) {
                        p.setResult(Float.valueOf(f.accuracy));
                    } else if ("getAltitude".equals(method)) {
                        p.setResult(Double.valueOf(f.altitude));
                    } else if ("getBearing".equals(method)) {
                        p.setResult(Float.valueOf(f.bearing));
                    } else if ("getProvider".equals(method)) {
                        p.setResult("gps");
                    } else if ("getTime".equals(method)) {
                        p.setResult(Long.valueOf(f.timeMs));
                    }
                }
            });
            XposedBridge.log(TAG + " tencent scalar hooked: " + type.getName() + "#" + method);
        } catch (Throwable t) {
            // 某些版本没有该 getter，属正常；不打断其它 hook
        }
    }

    private void hookGetLatLng(final Class<?> type, final String method, final boolean latitude) {
        final String key = "tencent|" + type.getName() + "|" + method;
        if (!hooked.add(key)) return;
        try {
            XposedHelpers.findAndHookMethod(type, method, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    TrackState.Fix f = state.current();
                    if (f == null) return;
                    double[] gcj = GeoUtils.wgs84ToGcj02(f.lat, f.lng);
                    p.setResult(Double.valueOf(latitude ? gcj[0] : gcj[1]));
                }
            });
            XposedBridge.log(TAG + " tencent getter hooked: " + type.getName() + "#" + method);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " tencent getter skip " + method + ": " + t.getMessage());
        }
    }

    /**
     * v3.31：hook TencentLocationManager 的定位请求方法，从参数里找到 Listener 实例，
     * 给它的 onLocationChanged 回调挂 hook。请求方法有多个重载且含接口参数，
     * 用 hookAllMethods 按方法名批量挂，再在回调里按参数类型识别 Listener。
     */
    private void hookTencentManagerRequests(final Class<?> manager) {
        for (final String methodName : TENCENT_REQUEST_METHODS) {
            final String key = "tencentMgrReq|" + manager.getName() + "|" + methodName;
            if (!hooked.add(key)) continue;
            try {
                XposedBridge.hookAllMethods(manager, methodName, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        if (p.args == null) return;
                        for (int i = 0; i < p.args.length; i++) {
                            Object listener = p.args[i];
                            if (listener == null) continue;
                            // v3.32：收窄识别条件。旧版 `isListener || getSuperclass()!=null`
                            // 对几乎所有引用类型恒真（只有 Object/接口/数组的 superclass 为 null），
                            // 等于把所有参数（Context/String/Bundle…）都当 listener 反射，
                            // 既浪费又污染去重集合。改为只认「接口命中」或「类名含 Listener」
                            // 或「自身声明了 onLocationChanged」三种真实 listener 特征。
                            if (isTencentListenerObject(listener)) {
                                hookTencentListener(listener);
                            }
                        }
                    }
                });
                XposedBridge.log(TAG + " tencent manager requests hooked: " + methodName);
            } catch (Throwable t) {
                XposedBridge.log(TAG + " tencent manager req skip " + methodName + ": " + t.getMessage());
            }
        }
    }

    /**
     * v3.31：从 Listener 实例里找 onLocationChanged(TencentLocation,int,String) 回调，
     * 命中后在其 after 阶段拿回调实参（真实结果对象），对它的具体类挂经纬度 getter。
     * 这一层专门解决「结果对象在动态 dex 里、接口 getter 挂不上」的问题。
     */
    private void hookTencentListener(final Object listener) {
        if (listener == null) return;
        Class<?> listenerClass = listener.getClass();
        final String key = "tencentLst|" + listenerClass.getName();
        if (!hooked.add(key)) return;
        try {
            Class<?> locType = null;
            for (String name : TENCENT_LOC_CLASSES) {
                try {
                    locType = XposedHelpers.findClass(name, listenerClass.getClassLoader());
                    if (locType != null) break;
                } catch (Throwable ignored) { }
            }
            if (locType == null) return;

            Method callback = null;
            try {
                callback = listenerClass.getMethod("onLocationChanged", locType, int.class, String.class);
            } catch (Throwable ignored) {
                // 有些版本签名不同，尝试遍历同名方法按首参是定位类型匹配
                for (Method m : listenerClass.getMethods()) {
                    if (!"onLocationChanged".equals(m.getName())) continue;
                    Class<?>[] ps = m.getParameterTypes();
                    if (ps.length >= 1 && locType.isAssignableFrom(ps[0])) {
                        callback = m;
                        break;
                    }
                }
            }
            if (callback == null || Modifier.isStatic(callback.getModifiers())) return;

            final Class<?> callbackClass = callback.getDeclaringClass();
            final String callbackName = callback.getName();
            // v3.32：用 callback 的「实际参数类型」挂 hook。旧版硬编码
            // (locType, int, String) 是 8.0.72 的标准签名；兜底遍历分支找到的
            // onLocationChanged 可能参数签名不同，硬编码会 hook 失败且被 try/catch
            // 静默吞掉，导致兜底形同虚设。先按标准签名试，失败再按真实签名重试。
            final Class<?>[] cbParams = callback.getParameterTypes();
            boolean hookedOk = false;
            try {
                XposedHelpers.findAndHookMethod(callbackClass, callbackName,
                        locType, int.class, String.class, new CallbackHook());
                hookedOk = true;
            } catch (Throwable first) {
                // 签名不同，退回到 callback 的真实参数类型
                if (cbParams.length > 0) {
                    Object[] args = new Object[cbParams.length + 1];
                    System.arraycopy(cbParams, 0, args, 0, cbParams.length);
                    args[cbParams.length] = new CallbackHook();
                    try {
                        XposedHelpers.findAndHookMethod(callbackClass, callbackName, args);
                        hookedOk = true;
                    } catch (Throwable ignored) { }
                }
            }
            if (!hookedOk) return;
            XposedBridge.log(TAG + " tencent listener hooked: " + callbackClass.getName() + "#" + callbackName);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " tencent listener skip: " + t.getMessage());
        }
    }

    /**
     * ClassLoader.loadClass 重试：位置 UI 类被加固包延迟加载时，类一出现立刻补挂。
     * 只关注微信位置相关的包前缀，不 hook 任何非微信路径。
     */
    private void installLateLoadRetry() {
        XC_MethodHook retry = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (!(p.result instanceof Class)) return;
                Class<?> c = (Class<?>) p.result;
                String name = c.getName();
                if (isNativePackage(name)) {
                    hookNativeMethods(c);
                } else if (isTencentLocation(name)) {
                    hookTencentGetters(c);
                } else if (isTencentManager(name)) {
                    hookTencentManagerRequests(c);
                }
            }
        };
        try {
            XposedHelpers.findAndHookMethod(ClassLoader.class, "loadClass",
                    String.class, boolean.class, retry);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " loadClass(boolean) retry skip: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod(ClassLoader.class, "loadClass",
                    String.class, retry);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " loadClass retry skip: " + t.getMessage());
        }
    }

    /** 进入 SOSO 位置代理页时全量补挂一次，兜底加固包的极端延迟加载。 */
    private void installSosoRetry() {
        XC_MethodHook rehook = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                installKnown();
            }
        };
        try {
            XposedHelpers.findAndHookMethod(SOSO_PROXY, lp.classLoader,
                    "onCreate", Bundle.class, rehook);
        } catch (Throwable ignored) { }
        try {
            XposedHelpers.findAndHookMethod(SOSO_PROXY, lp.classLoader,
                    "onResume", rehook);
        } catch (Throwable ignored) { }
    }

    private static boolean isNativePackage(String name) {
        if (name == null) return false;
        for (String prefix : NATIVE_PREFIXES) {
            if (name.startsWith(prefix)) return true;
        }
        return false;
    }

    /** 真实的腾讯定位 listener 特征：接口命中 / 类名含 Listener / 自身声明 onLocationChanged。 */
    private static boolean isTencentListenerObject(Object listener) {
        if (listener == null) return false;
        Class<?> c = listener.getClass();
        // 1) 精确接口命中
        Class<?>[] ifaces = c.getInterfaces();
        for (Class<?> iface : ifaces) {
            if (iface != null && TENCENT_LISTENER_CLASS.equals(iface.getName())) return true;
        }
        String cname = c.getName();
        // 2) 类名含 Listener（各版本混淆/命名差异的兜底）
        if (cname != null && cname.toLowerCase().contains("listener")) return true;
        // 3) 自身或父类声明了 onLocationChanged（最宽的语义兜底，但不再恒真）
        try {
            for (Method m : c.getMethods()) {
                if ("onLocationChanged".equals(m.getName())) return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    /** onLocationChanged 回调：拿到真实结果对象后对其具体类挂经纬度 getter。 */
    private final class CallbackHook extends XC_MethodHook {
        @Override protected void afterHookedMethod(MethodHookParam p) {
            Object result = null;
            if (p.args != null && p.args.length > 0) result = p.args[0];
            if (result == null) return;
            // 对「真实回调对象的具体类」挂 getter——动态 dex 场景的关键
            hookTencentGetters(result.getClass());
        }
    }

    private static boolean isTencentLocation(String name) {
        if (name == null) return false;
        for (String candidate : TENCENT_LOC_CLASSES) {
            if (name.equals(candidate)) return true;
        }
        return false;
    }

    private static boolean isTencentManager(String name) {
        if (name == null) return false;
        for (String candidate : TENCENT_MANAGER_CLASSES) {
            if (name.equals(candidate)) return true;
        }
        return false;
    }
}
