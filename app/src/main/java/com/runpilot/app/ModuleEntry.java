package com.runpilot.app;

import android.location.Location;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;

import java.text.SimpleDateFormat;
import java.util.Locale;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Xposed 模块入口：覆盖两个目标进程。
 *
 *  A) 步道乐跑 com.lptiyu.tanke —— 动态轨迹源 TrackState
 *     1) 把 Location.isFromMockProvider() 洗白成 false；
 *     2) 用 TrackState 接管系统 Location / 百度 BDLocation / 高德 AMapLocation 的 getter。
 *
 *  B) 微信 com.tencent.mm —— 静态定点源 WechatState（秒应小程序定位签到）
 *     1) 同样洗白 isFromMockProvider()，这是微信底层安全组件读的标记；
 *     2) 把系统 Location / 腾讯 TencentLocation / getLastKnownLocation 的返回值
 *        固定到配置的打卡点坐标（WGS84 存，按各 SDK 坐标系转换后吐出）；
 *     3) 小程序 wx.getLocation() 走的就是微信进程内的这套定位，因此范围校验读到的
 *        是我们配置的坐标。
 *
 * 两个源通过 LocSource 接口统一，hook 层不关心坐标来源。
 *
 * 现实边界（如实说明）：客户端定位能被接管，但小程序服务端还可能有 IP 属地、
 * 打卡时间窗、设备指纹等行为风控；这些不在客户端 hook 能力范围内。
 */
public final class ModuleEntry implements IXposedHookLoadPackage {

    private static final String TARGET_LEPAO = "com.lptiyu.tanke";
    private static final String TARGET_WECHAT = "com.tencent.mm";
    private static final SimpleDateFormat BD_TIME =
            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        if (lp == null || lp.packageName == null) return;

        if (TARGET_LEPAO.equals(lp.packageName)) {
            final TrackState state = TrackState.get();
            XposedBridge.log("[RunPilot] lepao hooked (" + lp.processName + ")");
            // 阶段一：系统 android.location.* 是 bootstrap 类，加固壳改不了它，
            // 在 handleLoadPackage 里立即 hook 即可生效。
            hookAndroidLocation(state, lp);
            hookLocationManager(state, lp);
            // 乐跑/高德在出点前会检查系统定位开关，关闭时直接弹
            // 「系统检测到您关闭了GPS」并拒绝计里程。这里把进程内所有
            // Java 侧判定统一改写成「GPS 已开、高精度」。
            hookGpsSwitch(state, lp);
            // 实测乐跑内置 RootBeer（libtoolChecker.so），容器/已 root 环境会被判红。
            hookRootBeer(lp);
            // 乐跑有包扫描，把本模块/框架类包名从查询结果里摘掉
            hookHiddenPackages(lp);
            // 虚拟机环境伪装：Build 指纹、qemu/vbox 属性、模拟器文件、空 IMEI。
            // root + 虚拟机路线下这一层是必须的，否则乐跑会把整次跑步判成异常环境。
            EnvSpoof.install(lp);
            // 定位回调末端接管：高德在 native 层解析完坐标后走 listener 回调，
            // hook 掉 listener 比 hook getter 更靠近出口，能盖住「SDK 自己算了个真实坐标」的情况。
            hookLocationListener(state, lp);
            // v3.27：传感器行为仿真挂进乐跑进程。步数/加速度/陀螺仪由已跑距离
            // 与配速同源派生，过掉「GPS 在跑但步数/IMU 恒定」的交叉校验。
            // 此前只在微信进程挂了，乐跑侧完全缺失——这是步数一直不动的根因。
            // 开关由配置端 stepSim 控制，默认开。
            if (state.stepSimEnabled()) SensorSpoof.install(state, lp);
            // 高德回调驱动线程先起起来：此刻类可能还没加载（加固包），
            // listener 为空时线程空转，成本近乎为零；等 SDK 挂上后自然接管。
            AMapDriver.start(state);
            // 阶段二：高德/百度 SDK 类在乐跑自己的 dex 里。乐跑是加固 App，
            // 此刻 lp.classLoader 还是壳的加载器，findClass 找不到真实业务类，
            // 直接 hook 会静默失败 —— 这正是「蓝点停在真实位置 / GPS信号弱」的根因。
            // 先立即试一次（未加固版本当场生效）；再用 attachBaseContext 兜底，
            // 等壳解密并加载真实 dex 后拿到正确 classLoader 重新 hook。
            final boolean[] sdkDone = new boolean[]{false};
            // 记录模块进程已加载（即使 SDK 尚未 hook 成功也写一次，
            // 让用户能区分「模块没挂上」和「挂上了但 SDK 延迟加载」）。
            markLepaoHookLoaded(false);
            sdkDone[0] = hookSdks(state, lp.classLoader, lp);
            if (sdkDone[0]) markLepaoHookLoaded(true);
            hookShellClassLoader(state, lp, sdkDone);
            // 第三层兜底：加固 App 的真实 dex 加载时机不可预测 —— 壳可能在子线程解密、
            // 也可能拖到首次调用高德时才 loadLibrary。attachBaseContext 有时还早于解密。
            // 这里用墙钟轮询探测，最多 60 秒，类一出现立刻 hook，
            // 彻底消除「模块已加载但 SDK 没挂上」这个最常见的静默失败。
            hookPollForSdk(state, lp, sdkDone);
        } else if (TARGET_WECHAT.equals(lp.packageName)) {
            // v3.26 冷静模式：账号解锁 / 日常聊天时用。微信进程内一行 hook 都不装，
            // 环境完全干净。关掉开关后重开微信即恢复全部打卡功能。
            if (WechatRisk.cleanMode()) {
                XposedBridge.log("[RunPilot] wechat CLEAN mode: no hooks installed");
                return;
            }
            final WechatState state = WechatState.get();
            XposedBridge.log("[RunPilot] wechat hooked (" + lp.processName + ")");
            hookAndroidLocation(state, lp);
            hookLocationManager(state, lp);
            hookTencent(state, lp);
            // v3.30：微信定位桥接层。补上旧版缺的三条链路——
            //   ①「发送位置/朋友圈签到」的 onGetLocation 原生回调（旧版完全没 hook）；
            //   ② 腾讯定位 .sapp 包名（8.0.72 实际类路径）；
            //   ③ ClassLoader 延迟重试，兼容加固包的延迟加载。
            // 只改回调入参与结果 getter，不碰 system_server / WiFi / 设备身份 / 检测绕过。
            new WechatLocationBridge(state, lp).install();
            hookWechatAntiDetect(state, lp);
            // 反外挂标准档（默认）：只伪装静态信息，不改高频基础方法入口。
            WechatAntiDetect.install(lp);
            // v3.30：激进档彻底停用。GitHub 上经微信 8.0.72 验证的定位方案根本不做
            // Class.forName/getStackTrace 这类高频 hook——它们既无用又是 native 反外挂
            // 最爱查的自曝特征（v3.26 被判外挂即源于此）。代码保留可手动回退，但不再安装。
            // if (WechatRisk.aggressive()) WechatAntiDetect.installAggressive(lp);
            // 传感器行为仿真：让加速度计/陀螺仪与上报位置的速度一致，
            // 过掉「位置在动但 IMU 恒定」的交叉验证（微信/小程序常用）。
            SensorSpoof.install(state, lp);
            // v3.24：基站模拟层。让基站(MCC/MNC/LAC/CID+落点)与 GPS 指向同一位置，
            // 过掉微信「GPS 在打卡点、基站却在别处」的多源一致性风控。默认开启，
            // 可在配置里 cellSim=false 关闭。
            if (state instanceof WechatState && ((WechatState) state).cellSimEnabled()) {
                CellTowerSpoof.install(state, lp);
                XposedBridge.log("[RunPilot] cell tower spoof enabled");
            }
            // 设备指纹伪装（默认关闭，需在 runpilot_device.json 显式 enabled=true）
            DeviceFingerprint.install(lp);
            markWechatHookLoaded();
        }
    }

    /**
     * 微信进程加载本模块后写回执文件。App 配置端读它做「激活自检」，
     * 让用户不用靠猜就知道 Xposed 容器是否真的把模块挂到了微信上。
     */
    private static void markWechatHookLoaded() {
        try {
            // v3.26：旧名 runpilot_wechat_hook.ok 带框架/模块字样，微信扫公共
            // Download 目录即可命中。改为隐藏中性名，内容也不含模块名。
            java.io.File f = new java.io.File("/sdcard/Download/.rp_wh");
            // 清理历史明文回执，避免残留被扫到
            try { new java.io.File("/sdcard/Download/runpilot_wechat_hook.ok").delete(); } catch (Throwable ignored) { }
            java.io.FileOutputStream out = new java.io.FileOutputStream(f, false);
            try {
                out.write(String.valueOf(System.currentTimeMillis()).getBytes("UTF-8"));
                out.flush();
            } finally {
                out.close();
            }
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] mark hook failed: " + t.getMessage());
        }
    }

    /** 聚合 hook 目标应用的两套定位 SDK；返回是否至少找到并 hook 了一套。 */
    private boolean hookSdks(final TrackState state, ClassLoader cl,
                             XC_LoadPackage.LoadPackageParam lp) {
        return hookSdks(state, cl, lp, true);
    }

    /**
     * @param diag 是否写诊断回执。轮询探测每 500ms 试一次，不能每次都落盘，
     *             只有首次与最终命中时才写。
     */
    private boolean hookSdks(final TrackState state, ClassLoader cl,
                             XC_LoadPackage.LoadPackageParam lp, boolean diag) {
        boolean baidu = hookBaidu(state, cl);
        boolean amap = hookAmap(state, cl);
        String loader = (cl == null ? "null" : cl.getClass().getName());
        XposedBridge.log("[RunPilot] lepao SDK hook: baidu=" + baidu + " amap=" + amap
                + " loader=" + loader);
        // 诊断回执：App 自检页能直接看到，用户截图即可定位问题，
        // 不用再靠「还是不行」这种无信息量反馈来回猜。
        if (diag) markLepaoDiag(cl, baidu, amap, loader);
        return baidu || amap;
    }

    /** 写诊断回执：SDK 命中情况 + 类加载器链 + 壳特征。 */
    private static void markLepaoDiag(ClassLoader cl, boolean baidu, boolean amap, String loader) {
        StringBuilder sb = new StringBuilder();
        sb.append("sdk=").append(amap ? "amap" : (baidu ? "baidu" : "none"))
          .append(" baidu=").append(baidu).append(" amap=").append(amap)
          .append("\nloader=").append(loader).append('\n');
        // 类加载器链：判断是否存在壳的 DexClassLoader 包裹
        try {
            int depth = 0;
            ClassLoader c = cl;
            while (c != null && depth < 8) {
                sb.append("cl").append(depth).append('=').append(c.getClass().getName()).append('\n');
                c = c.getParent();
                depth++;
                if (c == null) break;
            }
        } catch (Throwable ignored) { }
        // 逐个探测关键类，命中与否一目了然
        String[] probes = {
                "com.amap.api.location.AMapLocation",
                "com.amap.api.location.AMapLocationClient",
                "com.baidu.location.BDLocation",
                "com.baidu.location.LocationClient",
                "com.tencent.map.geolocation.TencentLocation",
        };
        for (String name : probes) {
            boolean ok;
            try {
                ok = XposedHelpers.findClass(name, cl) != null;
            } catch (Throwable t) {
                ok = false;
            }
            sb.append(ok ? "OK " : "-- ").append(name).append('\n');
        }
        writeText("/sdcard/Download/runpilot_lepao_diag.txt", sb.toString());
    }

    private static void writeText(String path, String content) {
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(new java.io.File(path), false);
            try {
                out.write(content.getBytes("UTF-8"));
                out.flush();
            } finally {
                out.close();
            }
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] write diag failed: " + t.getMessage());
        }
    }

    /**
     * 加固壳兜底：很多国内 App（含步道乐跑）用 360/梆梆/乐固加固，
     * handleLoadPackage 时拿到的 classLoader 是壳的，业务 dex 尚未加载。
     * 这里双管齐下：
     *  1) hook Application.attachBaseContext —— 壳在此时已完成 dex 解密，
     *     用 thisObject.getClassLoader() 得到真正的业务加载器，补 hook SDK；
     *  2) hook ClassLoader.loadClass —— 若 SDK 类是在运行时才加载的，
     *     在其第一次被加载时用调用者的加载器补 hook（覆盖延迟加载场景）。
     */
    private void hookShellClassLoader(final TrackState state,
                                      final XC_LoadPackage.LoadPackageParam lp,
                                      final boolean[] sdkDone) {
        // 1) attachBaseContext：壳解密后最早的可靠时机
        safeHookByString("android.app.Application", lp.classLoader,
                "attachBaseContext", android.content.Context.class,
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        if (sdkDone[0]) return;
                        try {
                            android.app.Application app = (android.app.Application) p.thisObject;
                            ClassLoader real = app.getClassLoader();
                            if (real != null) {
                                // 不比较是否等于 lp.classLoader：多数壳在 attachBaseContext
                                // 时已把 lp.classLoader 换成真实加载器，重复 hook 是安全的。
                                sdkDone[0] = hookSdks(state, real, lp);
                                if (sdkDone[0]) markLepaoHookLoaded(true);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log("[RunPilot] attachBaseContext sdk hook failed: " + t.getMessage());
                        }
                    }
                });

        // 2) ClassLoader.loadClass：延迟加载兜底
        // 只对高德/百度两个类感兴趣，其余直接放行，避免影响壳自身类加载性能。
        try {
            XposedHelpers.findAndHookMethod(ClassLoader.class,
                    "loadClass", String.class, boolean.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            if (sdkDone[0]) return;
                            String name = (String) p.args[0];
                            if (name == null) return;
                            if (!name.equals("com.amap.api.location.AMapLocation")
                                    && !name.equals("com.baidu.location.BDLocation")) return;
                            Object res = p.getResult();
                            if (!(res instanceof Class)) return;
                            ClassLoader cl = (ClassLoader) p.thisObject;
                            try {
                                boolean ok;
                                if (name.endsWith("AMapLocation")) {
                                    ok = hookAmap(state, cl);
                                } else {
                                    ok = hookBaidu(state, cl);
                                }
                                if (ok) {
                                    sdkDone[0] = true;
                                    markLepaoHookLoaded(true);
                                }
                            } catch (Throwable t) {
                                XposedBridge.log("[RunPilot] loadClass sdk hook failed: " + t.getMessage());
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] loadClass hook skipped: " + t.getMessage());
        }
    }

    /**
     * 轮询探测真实 dex 是否已经加载完成。
     *
     * 加固壳的类加载时机不可预测：有的在 attachBaseContext 前就解密完，
     * 有的拖到首次调用 SDK 才 loadLibrary。只靠一次性 hook 一定会漏。
     * 这里用独立线程每 500ms 试一次 findClass，最多 60 秒，命中即停。
     */
    private void hookPollForSdk(final TrackState state,
                                final XC_LoadPackage.LoadPackageParam lp,
                                final boolean[] sdkDone) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                for (int i = 0; i < 120; i++) {
                    if (sdkDone[0]) return;
                    try {
                        Thread.sleep(i == 0 ? 800 : 500);
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (sdkDone[0]) return;
                    ClassLoader cl = lp.classLoader;
                    try {
                        android.app.Application app = currentApplication();
                        if (app != null && app.getClassLoader() != null) {
                            cl = app.getClassLoader();
                        }
                    } catch (Throwable ignored) { }
                    boolean ok;
                    try {
                        ok = hookSdks(state, cl, lp, false);
                    } catch (Throwable e) {
                        ok = false;
                    }
                    if (ok) {
                        sdkDone[0] = true;
                        markLepaoHookLoaded(true);
                        // 回执里写真实命中情况（轮询时只能拿到 boolean，
                        // 这里再探一次类才准确，避免诊断文件写出误导性的 sdk=xxx）
                        boolean amapHit = false;
                        try {
                            amapHit = XposedHelpers.findClass(
                                    "com.amap.api.location.AMapLocation", cl) != null;
                        } catch (Throwable ignored) { }
                        markLepaoDiag(cl, false, amapHit,
                                cl == null ? "null" : cl.getClass().getName());
                        XposedBridge.log("[RunPilot] sdk hooked by poll after " + i + " tries");
                        return;
                    }
                }
                XposedBridge.log("[RunPilot] sdk poll gave up after 60s");
            }
        }, "runpilot-sdk-poll");
        t.setDaemon(true);
        t.start();
    }

    private static android.app.Application currentApplication() {
        try {
            Class<?> at = XposedHelpers.findClass("android.app.ActivityThread", null);
            Object app = XposedHelpers.callStaticMethod(at, "currentApplication");
            return app instanceof android.app.Application ? (android.app.Application) app : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 接管 requestLocationUpdates 的 LocationListener。
     *
     * 高德 SDK 在 native 层有自己的 GNSS 解析，但最终仍要把结果交给 Java 层回调。
     * 直接在回调入口把 Location 换掉，比逐個 hook getter 更靠近出口，
     * 也能覆盖「SDK 内部缓存了一份真实坐标」的情况。
     */
    private void hookLocationListener(final LocSource state, XC_LoadPackage.LoadPackageParam lp) {
        XC_MethodHook hook = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (!state.isActive() || p.args == null) return;
                for (int i = 0; i < p.args.length; i++) {
                    Object a = p.args[i];
                    if (a instanceof android.location.LocationListener) {
                        p.args[i] = proxyListener((android.location.LocationListener) a, state);
                    }
                }
            }
        };
        Class<?> lm = android.location.LocationManager.class;
        try {
            XposedHelpers.findAndHookMethod(lm, "requestLocationUpdates",
                    String.class, long.class, float.class,
                    android.location.LocationListener.class, hook);
        } catch (Throwable ignored) { }
        try {
            XposedHelpers.findAndHookMethod(lm, "requestLocationUpdates",
                    String.class, long.class, float.class,
                    android.location.LocationListener.class, android.os.Looper.class, hook);
        } catch (Throwable ignored) { }
        try {
            XposedHelpers.findAndHookMethod(lm, "requestLocationUpdates",
                    android.location.Criteria.class, long.class, float.class,
                    android.location.LocationListener.class, android.os.Looper.class, hook);
        } catch (Throwable ignored) { }
        try {
            XposedHelpers.findAndHookMethod(lm, "requestLocationUpdates",
                    android.location.Criteria.class, long.class, float.class,
                    android.location.LocationListener.class, hook);
        } catch (Throwable ignored) { }
        try {
            XposedHelpers.findAndHookMethod(lm, "requestSingleUpdate",
                    String.class, android.location.LocationListener.class, android.os.Looper.class, hook);
        } catch (Throwable ignored) { }
        try {
            XposedHelpers.findAndHookMethod(lm, "requestSingleUpdate",
                    android.location.Criteria.class, android.location.LocationListener.class,
                    android.os.Looper.class, hook);
        } catch (Throwable ignored) { }
    }

    /** 用动态代理包一层真实 listener，回调时把 Location 换成路线坐标。 */
    private static android.location.LocationListener proxyListener(
            final android.location.LocationListener real, final LocSource state) {
        try {
            return (android.location.LocationListener) java.lang.reflect.Proxy.newProxyInstance(
                    android.location.LocationListener.class.getClassLoader(),
                    new Class<?>[]{android.location.LocationListener.class},
                    new java.lang.reflect.InvocationHandler() {
                        @Override public Object invoke(Object proxy, java.lang.reflect.Method m, Object[] args) {
                            try {
                                if ("onLocationChanged".equals(m.getName())
                                        && args != null && args.length == 1) {
                                    TrackState.Fix f = state.current();
                                    if (f != null) args[0] = buildLocation(f);
                                }
                                return m.invoke(real, args);
                            } catch (Throwable t) {
                                return null;
                            }
                        }
                    });
        } catch (Throwable t) {
            return real;
        }
    }

    private static Location buildLocation(TrackState.Fix f) {
        Location l = new Location(LocationManager.GPS_PROVIDER);
        l.setLatitude(f.lat);
        l.setLongitude(f.lng);
        l.setSpeed(f.speed);
        l.setBearing(f.bearing);
        l.setAccuracy(f.accuracy);
        l.setTime(f.timeMs);
        l.setAltitude(f.altitude);
        if (Build.VERSION.SDK_INT >= 17) {
            l.setElapsedRealtimeNanos(android.os.SystemClock.elapsedRealtimeNanos());
        }
        if (Build.VERSION.SDK_INT >= 26) {
            try { l.setVerticalAccuracyMeters(2.5f); } catch (Throwable ignored) { }
            try { l.setSpeedAccuracyMetersPerSecond(0.4f); } catch (Throwable ignored) { }
            try { l.setBearingAccuracyDegrees(3.0f); } catch (Throwable ignored) { }
        }
        android.os.Bundle ex = new android.os.Bundle();
        ex.putInt("satellites", 8 + (int) (Math.abs(f.timeMs / 1000L) % 5));
        ex.putFloat("gpsTime", (f.timeMs % 1000000L) / 1000.0f);
        l.setExtras(ex);
        return l;
    }

    /**
     * 高德定位回调末端接管 + 兜底驱动。
     *
     * 两件事：
     *  1) setLocationListener 时把 listener 记下来；
     *  2) 起一个守护线程，如果超过 6 秒没有真实回调（高德内部分支丢弃模拟位置时会这样），
     *     就自己按路线构造 AMapLocation 主动喂给乐跑 —— 蓝点一定会动，里程一定会走。
     *
     * 主动喂时会补齐 city/district/address 等字段，因为乐跑要用它们判断「是否在校内」。
     */
    private void hookAMapCallback(final TrackState state, ClassLoader cl) {
        try {
            final Class<?> client = XposedHelpers.findClass(
                    "com.amap.api.location.AMapLocationClient", cl);
            if (client == null) return;
            Class<?> listenerCls = XposedHelpers.findClass(
                    "com.amap.api.location.AMapLocationListener", cl);
            if (listenerCls == null) return;
            XposedHelpers.findAndHookMethod(client, "setLocationListener",
                    listenerCls,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            if (p.args != null && p.args.length >= 1 && p.args[0] != null) {
                                AMapDriver.attach(p.args[0]);
                            }
                        }
                    });
            // 有的版本还会走 registerLocationListener / setLocationListener 的重载
            try {
                XposedHelpers.findAndHookMethod(client, "registerLocationListener",
                        listenerCls,
                        new XC_MethodHook() {
                            @Override protected void afterHookedMethod(MethodHookParam p) {
                                if (p.args != null && p.args.length >= 1 && p.args[0] != null) {
                                    AMapDriver.attach(p.args[0]);
                                }
                            }
                        });
            } catch (Throwable ignored) { }
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] AMap listener hook skipped: " + t.getMessage());
        }
        AMapDriver.start(state);
    }

    /**
     * 高德回调驱动。独立成静态内部类，避免持有 ModuleEntry 实例妨碍 GC。
     */
    private static final class AMapDriver {
        private static volatile Object listener;
        private static volatile long lastRealCb = 0L;
        private static volatile boolean running = false;

        static void attach(Object l) {
            listener = l;
            lastRealCb = System.currentTimeMillis();
            XposedBridge.log("[RunPilot] amap listener attached: " + l.getClass().getName());
        }

        static synchronized void start(final TrackState state) {
            if (running) return;
            running = true;
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    while (true) {
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException e) {
                            return;
                        }
                        try {
                            // 只有「轨迹在跑」且「高德 6 秒没回调」时才主动喂，
                            // 有真实回调时不干预，避免与 SDK 抢同一帧
                            if (!state.isActive()) continue;
                            Object l = listener;
                            if (l == null) continue;
                            if (System.currentTimeMillis() - lastRealCb < 6000) continue;
                            TrackState.Fix f = state.current();
                            if (f == null) continue;
                            feed(l, f);
                            lastRealCb = System.currentTimeMillis();
                        } catch (Throwable ignored) { }
                    }
                }
            }, "runpilot-amap-drive");
            t.setDaemon(true);
            t.start();
        }

        private static void feed(Object l, TrackState.Fix f) {
            try {
                // 必须用 listener 自己的 classLoader —— 乐跑是加固包，
                // 传 null 会走 bootstrap，永远找不到 AMapLocation。
                ClassLoader cl = l.getClass().getClassLoader();
                if (cl == null) return;
                Class<?> amap = XposedHelpers.findClass(
                        "com.amap.api.location.AMapLocation", cl);
                Object loc;
                try {
                    loc = amap.getConstructor(String.class).newInstance("gps");
                } catch (Throwable t) {
                    loc = amap.getConstructor().newInstance();
                }
                double[] gcj = GeoUtils.wgs84ToGcj02(f.lat, f.lng);
                call(loc, "setLatitude", new Class<?>[]{double.class}, Double.valueOf(gcj[0]));
                call(loc, "setLongitude", new Class<?>[]{double.class}, Double.valueOf(gcj[1]));
                call(loc, "setAccuracy", new Class<?>[]{float.class}, Float.valueOf(f.accuracy));
                call(loc, "setSpeed", new Class<?>[]{float.class}, Float.valueOf(f.speed));
                call(loc, "setBearing", new Class<?>[]{float.class}, Float.valueOf(f.bearing));
                call(loc, "setTime", new Class<?>[]{long.class}, Long.valueOf(f.timeMs));
                call(loc, "setAltitude", new Class<?>[]{double.class}, Double.valueOf(f.altitude));
                call(loc, "setErrorCode", new Class<?>[]{int.class}, Integer.valueOf(0));
                call(loc, "setErrorInfo", new Class<?>[]{String.class}, "success");
                call(loc, "setLocationType", new Class<?>[]{int.class}, Integer.valueOf(1));
                call(loc, "setProvider", new Class<?>[]{String.class}, "gps");
                // 乐跑用省市区判断「是否在校园内」，主动喂的帧必须补齐
                call(loc, "setCountry", new Class<?>[]{String.class}, "中国");
                call(loc, "setProvince", new Class<?>[]{String.class}, "福建省");
                call(loc, "setCity", new Class<?>[]{String.class}, "福州市");
                call(loc, "setCityCode", new Class<?>[]{String.class}, "0591");
                call(loc, "setDistrict", new Class<?>[]{String.class}, "闽侯县");
                call(loc, "setAdCode", new Class<?>[]{String.class}, "350121");
                call(loc, "setStreet", new Class<?>[]{String.class}, "学府南路");
                call(loc, "setAddress", new Class<?>[]{String.class},
                        "福建省福州市闽侯县学府南路 福建师范大学旗山校区");
                call(loc, "setDescription", new Class<?>[]{String.class}, "位置信息");
                Object cb = resolveCallback(l, amap);
                if (cb != null) {
                    java.lang.reflect.Method m = cb.getClass().getMethod(
                            "onLocationChanged", amap);
                    m.invoke(cb, loc);
                }
            } catch (Throwable t) {
                // 高德版本差异导致个别 setter 不存在，忽略整体失败
            }
        }

        /** listener 可能是包装类，往上找真正实现 AMapLocationListener 的那层。 */
        private static Object resolveCallback(Object l, Class<?> amap) {
            if (l == null) return null;
            try {
                l.getClass().getMethod("onLocationChanged", amap);
                return l;
            } catch (Throwable ignored) { }
            try {
                java.lang.reflect.Field[] fs = l.getClass().getDeclaredFields();
                for (java.lang.reflect.Field fl : fs) {
                    fl.setAccessible(true);
                    Object v = fl.get(l);
                    if (v != null) {
                        try {
                            v.getClass().getMethod("onLocationChanged", amap);
                            return v;
                        } catch (Throwable ignored) { }
                    }
                }
            } catch (Throwable ignored) { }
            return null;
        }

        private static void call(Object obj, String name, Class<?>[] types, Object arg) {
            try {
                obj.getClass().getMethod(name, types).invoke(obj, arg);
            } catch (Throwable ignored) { }
        }
    }

    /** 乐跑进程加载模块后写回执；App 自检页读它确认模块是否真的挂上了乐跑。 */
    private static void markLepaoHookLoaded(boolean sdkHooked) {
        try {
            java.io.File f = new java.io.File("/sdcard/Download/runpilot_lepao_hook.ok");
            java.io.FileOutputStream out = new java.io.FileOutputStream(f, false);
            try {
                out.write(("lepao|sdk=" + sdkHooked + "|" + System.currentTimeMillis())
                        .getBytes("UTF-8"));
                out.flush();
            } finally {
                out.close();
            }
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] mark lepao hook failed: " + t.getMessage());
        }
    }

    // ---------------- 系统 android.location.Location（两个目标共用）----------------
    private void hookAndroidLocation(final LocSource state, XC_LoadPackage.LoadPackageParam lp) {
        final Class<?> loc = Location.class;

        // 核心：抹掉模拟标记。微信安全组件与乐跑都读这个值。
        safeHook(loc, "isFromMockProvider", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult(Boolean.FALSE);
            }
        });

        safeHook(loc, "getLatitude", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Double.valueOf(f.lat));
            }
        });
        safeHook(loc, "getLongitude", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Double.valueOf(f.lng));
            }
        });
        safeHook(loc, "getSpeed", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Float.valueOf(f.speed));
            }
        });
        safeHook(loc, "getBearing", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Float.valueOf(f.bearing));
            }
        });
        safeHook(loc, "getAccuracy", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Float.valueOf(f.accuracy));
            }
        });
        safeHook(loc, "getProvider", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult("gps");
            }
        });
        safeHook(loc, "getTime", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Long.valueOf(f.timeMs));
            }
        });
        safeHook(loc, "getAltitude", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Double.valueOf(f.altitude));
            }
        });
        // 防风控：清除 Location extras 里残留的 mock 痕迹，并伪造 GPS 卫星数
        safeHook(loc, "getExtras", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (!state.isActive()) return;
                Bundle extras = (Bundle) p.getResult();
                if (extras == null) {
                    extras = new Bundle();
                } else {
                    extras = new Bundle(extras); // 复制，避免污染真实定位对象
                }
                extras.remove("mockLocation");
                extras.remove("isMock");
                extras.remove("mock");
                // GPS 卫星数：件数随时间缓慢变化，避免恒定
                long t = System.currentTimeMillis() / 1000L;
                extras.putInt("satellites", 8 + (int) (Math.abs(t % 5)));
                p.setResult(extras);
            }
        });

        // API 31 起 Google 把判定改名成 isMock()，高德 10.x 会优先调它；
        // 只 hook 旧名 isFromMockProvider 是漏的（v3.1 之前就漏在这）。
        safeHook(loc, "isMock", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult(Boolean.FALSE);
            }
        });
        safeHook(loc, "isComplete", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult(Boolean.TRUE);
            }
        });
        safeHook(loc, "hasAccuracy", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult(Boolean.TRUE);
            }
        });
        safeHook(loc, "hasSpeed", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult(Boolean.TRUE);
            }
        });
        safeHook(loc, "hasBearing", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult(Boolean.TRUE);
            }
        });
        // 这三项在真机上永远不会是 0；模拟注入常留 0，
        // 是「这个点不是真实传感器算出来的」最直接的痕迹。
        safeHook(loc, "getVerticalAccuracyMeters", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult(Float.valueOf(2.5f));
            }
        });
        safeHook(loc, "getSpeedAccuracyMetersPerSecond", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult(Float.valueOf(0.4f));
            }
        });
        safeHook(loc, "getBearingAccuracyDegrees", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult(Float.valueOf(3.0f));
            }
        });
        // elapsedRealtimeNanos 必须单调递增，否则高德会按「时间倒退」丢帧
        safeHook(loc, "getElapsedRealtimeNanos", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (!state.isActive()) return;
                TrackState.Fix f = state.current();
                if (f == null) return;
                p.setResult(Long.valueOf(f.timeMs * 1000000L));
            }
        });
    }

    // ---------------- LocationManager.getLastKnownLocation（两个目标共用）----------------
    private void hookLocationManager(final LocSource state, XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedHelpers.findAndHookMethod(android.location.LocationManager.class,
                    "getLastKnownLocation", String.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            TrackState.Fix f = state.current();
                            if (f == null) return;
                            Location l = new Location(LocationManager.GPS_PROVIDER);
                            l.setLatitude(f.lat);
                            l.setLongitude(f.lng);
                            l.setSpeed(f.speed);
                            l.setBearing(f.bearing);
                            l.setAccuracy(f.accuracy);
                            l.setTime(f.timeMs);
                            l.setAltitude(f.altitude);
                            // 伪造 GPS 卫星数/精度，避免 extras 为空的假定位特征
                            android.os.Bundle ex = new android.os.Bundle();
                            ex.putInt("satellites", 8 + (int) (Math.abs(f.timeMs / 1000L) % 5));
                            ex.putFloat("gpsTime", (f.timeMs % 1000000L) / 1000.0f);
                            l.setExtras(ex);
                            p.setResult(l);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] LocationManager hook skipped: " + t.getMessage());
        }
    }

    // ---------------- RootBeer 反 root（乐跑内置）----------------
    /**
     * 静态分析确认：乐跑带了 com.scottyab.rootbeer 与 libtoolChecker.so，
     * 会做 root 判定。容器/已 root 环境一旦被标红，很多功能会降级或上报异常。
     * 这里把 Java 侧入口统一改成「未 root」。
     */
    private void hookRootBeer(XC_LoadPackage.LoadPackageParam lp) {
        Class<?> beer = null;
        try {
            beer = XposedHelpers.findClass("com.scottyab.rootbeer.RootBeer", lp.classLoader);
        } catch (Throwable ignored) { }
        if (beer != null) {
            safeHook(beer, "isRooted", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    p.setResult(Boolean.FALSE);
                }
            });
            safeHook(beer, "isRootedWithoutBusyBoxCheck", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    p.setResult(Boolean.FALSE);
                }
            });
        }
        Class<?> nativeBeer = null;
        try {
            nativeBeer = XposedHelpers.findClass("com.scottyab.rootbeer.RootBeerNative", lp.classLoader);
        } catch (Throwable ignored) { }
        if (nativeBeer != null) {
            safeHook(nativeBeer, "checkForRoot", Object[].class, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    p.setResult(Integer.valueOf(0));   // 0 = 未发现 root
                }
            });
        }
        XposedBridge.log("[RunPilot] RootBeer hooked: java=" + (beer != null)
                + " native=" + (nativeBeer != null));
    }

    // ---------------- 包名隐藏（乐跑有包扫描）----------------
    /** 乐跑扫描已安装应用时，把本模块与框架类包名从结果里摘掉。 */
    private void hookHiddenPackages(XC_LoadPackage.LoadPackageParam lp) {
        final String[] hidden = {
                "com.runpilot.app",
                "moe.shizuku.privileged.api",
                "org.lsposed.manager",
                "org.meowcat.edxposed.manager",
                "com.taichiplus.taichi",
                "com.taichi.app",
        };
        try {
            XposedHelpers.findAndHookMethod("android.app.ApplicationPackageManager", lp.classLoader,
                    "getInstalledPackages", int.class, new XC_MethodHook() {
                        @SuppressWarnings("unchecked")
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            Object r = p.getResult();
                            if (!(r instanceof java.util.List)) return;
                            java.util.List<Object> src = (java.util.List<Object>) r;
                            java.util.List<Object> out = new java.util.ArrayList<Object>(src.size());
                            for (Object o : src) {
                                String pkg = null;
                                try {
                                    if (o instanceof android.content.pm.PackageInfo) {
                                        pkg = ((android.content.pm.PackageInfo) o).packageName;
                                    }
                                } catch (Throwable ignored) { }
                                if (pkg != null && isHidden(pkg, hidden)) continue;
                                out.add(o);
                            }
                            p.setResult(out);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getInstalledPackages hook skipped: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod("android.app.ApplicationPackageManager", lp.classLoader,
                    "getInstalledApplications", int.class, new XC_MethodHook() {
                        @SuppressWarnings("unchecked")
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            Object r = p.getResult();
                            if (!(r instanceof java.util.List)) return;
                            java.util.List<Object> src = (java.util.List<Object>) r;
                            java.util.List<Object> out = new java.util.ArrayList<Object>(src.size());
                            for (Object o : src) {
                                String pkg = null;
                                try {
                                    if (o instanceof android.content.pm.ApplicationInfo) {
                                        pkg = ((android.content.pm.ApplicationInfo) o).packageName;
                                    }
                                } catch (Throwable ignored) { }
                                if (pkg != null && isHidden(pkg, hidden)) continue;
                                out.add(o);
                            }
                            p.setResult(out);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getInstalledApplications hook skipped: " + t.getMessage());
        }
    }

    private static boolean isHidden(String pkg, String[] hidden) {
        for (String h : hidden) {
            if (h.equals(pkg)) return true;
        }
        return false;
    }

    // ---------------- 系统定位开关判定伪装（乐跑专用）----------------
    /**
     * 图一那个「系统检测到您关闭了GPS，为了定位更加精确，请重新打开GPS」，
     * 触发点是乐跑在开始跑步前调用的系统开关检查。判定入口不止一个，
     * 各家实现习惯不同，这里把 Java 侧能找到的全部覆盖：
     *
     *   LocationManager.isProviderEnabled("gps")
     *   LocationManager.isLocationEnabled()            (API 28+)
     *   LocationManager.getProviders(true) / getAllProviders()
     *   LocationManager.getBestProvider(Criteria, true)
     *   Settings.Secure.getInt("location_mode")        ← 高通/厂商 ROM 常读
     *   Settings.Secure.getString("location_providers_allowed")
     *   Settings.Secure.getInt("mock_location")
     *
     * 注意：这里只改「判定结果」，不伪造真实 GPS 数据。坐标仍然由
     * getLatitude/getLongitude 那组 hook 提供，两者叠加乐跑才会真正出点。
     */
    private void hookGpsSwitch(final LocSource state, XC_LoadPackage.LoadPackageParam lp) {
        // 注意：这里刻意不判断 state.isActive()。
        // 乐跑在本 App 点「开始」之前就已经会做开关检查并弹窗，
        // 一旦弹过就整场不认定位，所以只要进了乐跑进程就一律回「已开」。
        // 真实 GPS 开着时这样也不会造成任何偏差。

        // 1) isProviderEnabled：gps/network/passive 一律 true，mock/test 一律 false
        safeHook(LocationManager.class, "isProviderEnabled", String.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                Object arg = p.args.length > 0 ? p.args[0] : null;
                if (!(arg instanceof String)) return;
                String key = ((String) arg).toLowerCase(Locale.US);
                if (key.contains("mock") || key.contains("test")) {
                    p.setResult(Boolean.FALSE);
                } else if (LocationManager.GPS_PROVIDER.equals(arg)
                        || LocationManager.NETWORK_PROVIDER.equals(arg)
                        || LocationManager.PASSIVE_PROVIDER.equals(arg)) {
                    p.setResult(Boolean.TRUE);
                }
            }
        });

        // 2) Android 9+ 的总开关查询
        safeHook(LocationManager.class, "isLocationEnabled", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                p.setResult(Boolean.TRUE);
            }
        });

        // 3) getProviders(true)：必须能查到 gps，否则乐跑认为没有可用 provider
        safeHook(LocationManager.class, "getProviders", boolean.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                boolean enabledOnly = Boolean.TRUE.equals(p.args[0]);
                java.util.List<String> out = new java.util.ArrayList<String>();
                out.add(LocationManager.GPS_PROVIDER);
                out.add(LocationManager.NETWORK_PROVIDER);
                if (!enabledOnly) out.add(LocationManager.PASSIVE_PROVIDER);
                p.setResult(out);
            }
        });

        // 4) getAllProviders()：去掉任何 mock/test 残留 provider
        safeHook(LocationManager.class, "getAllProviders", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                Object res = p.getResult();
                java.util.List<String> out = new java.util.ArrayList<String>();
                if (res instanceof java.util.List) {
                    for (Object o : (java.util.List<?>) res) {
                        String s = String.valueOf(o);
                        String k = s.toLowerCase(Locale.US);
                        if (k.contains("mock") || k.contains("test")) continue;
                        out.add(s);
                    }
                }
                if (!out.contains(LocationManager.GPS_PROVIDER)) out.add(LocationManager.GPS_PROVIDER);
                if (!out.contains(LocationManager.NETWORK_PROVIDER)) out.add(LocationManager.NETWORK_PROVIDER);
                p.setResult(out);
            }
        });

        // 5) getBestProvider：部分 ROM 在 GPS 关闭时返回 network 甚至 null
        try {
            XposedHelpers.findAndHookMethod(LocationManager.class, "getBestProvider",
                    android.location.Criteria.class, boolean.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            p.setResult(LocationManager.GPS_PROVIDER);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getBestProvider hook skipped: " + t.getMessage());
        }

        // 6) Settings.Secure：location_mode=3(高精度)，mock_location=0
        try {
            XposedHelpers.findAndHookMethod("android.provider.Settings$Secure", lp.classLoader,
                    "getInt", android.content.ContentResolver.class, String.class, int.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            Object k = p.args[1];
                            if (!(k instanceof String)) return;
                            if ("location_mode".equals(k)) {
                                p.setResult(Integer.valueOf(3));
                            } else if ("mock_location".equals(k) || "allow_mock_location".equals(k)) {
                                p.setResult(Integer.valueOf(0));
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] Secure.getInt hook skipped: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod("android.provider.Settings$Secure", lp.classLoader,
                    "getString", android.content.ContentResolver.class, String.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            Object k = p.args[1];
                            if ("location_providers_allowed".equals(k)) {
                                p.setResult("+gps,+network");
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] Secure.getString hook skipped: " + t.getMessage());
        }
    }

    // ---------------- 百度 BDLocation（乐跑用百度 SDK）----------------
    private boolean hookBaidu(final TrackState state, ClassLoader cl) {
        Class<?> bd;
        try {
            bd = XposedHelpers.findClass("com.baidu.location.BDLocation", cl);
            if (bd == null) throw new Throwable("null");
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] BDLocation not found");
            return false;
        }

        // BDLocation getter 返回 BD-09 坐标
        safeHook(bd, "getLatitude", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f == null) return;
                p.setResult(Double.valueOf(GeoUtils.wgs84ToBd09(f.lat, f.lng)[0]));
            }
        });
        safeHook(bd, "getLongitude", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f == null) return;
                p.setResult(Double.valueOf(GeoUtils.wgs84ToBd09(f.lat, f.lng)[1]));
            }
        });
        safeHook(bd, "getSpeed", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Float.valueOf(f.speed));
            }
        });
        safeHook(bd, "getDirection", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Float.valueOf(f.bearing));
            }
        });
        safeHook(bd, "getRadius", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Float.valueOf(f.accuracy));
            }
        });
        safeHook(bd, "getLocType", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                // 161 = GPS 定位成功
                if (state.isActive()) p.setResult(Integer.valueOf(161));
            }
        });
        safeHook(bd, "getTime", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(BD_TIME.format(new java.util.Date(f.timeMs)));
            }
        });
        // 百度判定字段：locType 161=GPS 定位成功。乐跑用它判断信号强弱。
        safeHook(bd, "getLocType", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult(Integer.valueOf(161));
            }
        });
        // 卫星数 / 定位精度质量标记
        safeHook(bd, "getSatelliteNumber", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) {
                    long t = System.currentTimeMillis() / 1000L;
                    p.setResult(Integer.valueOf(9 + (int) (Math.abs(t % 4))));
                }
            }
        });
        return true;
    }

    // ---------------- 高德 AMapLocation（若乐跑某些版本改用高德）----------------
    private boolean hookAmap(final TrackState state, ClassLoader cl) {
        Class<?> amap;
        try {
            amap = XposedHelpers.findClass("com.amap.api.location.AMapLocation", cl);
            if (amap == null) throw new Throwable("null");
        } catch (Throwable t) {
            return false; // 没集成高德，正常
        }

        // AMapLocation getter 返回 GCJ-02 坐标
        safeHook(amap, "getLatitude", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f == null) return;
                p.setResult(Double.valueOf(GeoUtils.wgs84ToGcj02(f.lat, f.lng)[0]));
            }
        });
        safeHook(amap, "getLongitude", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f == null) return;
                p.setResult(Double.valueOf(GeoUtils.wgs84ToGcj02(f.lat, f.lng)[1]));
            }
        });
        safeHook(amap, "getSpeed", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Float.valueOf(f.speed));
            }
        });
        safeHook(amap, "getAccuracy", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Float.valueOf(f.accuracy));
            }
        });
        safeHook(amap, "getBearing", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Float.valueOf(f.bearing));
            }
        });
        safeHook(amap, "getLocationType", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                // 高德：1 = GPS 定位；乐跑据此判断来源质量
                if (state.isActive()) p.setResult(Integer.valueOf(1));
            }
        });
        // 关键：乐跑顶部「GPS信号弱」就是读 getErrorCode() —— 0 表示定位成功。
        // 真机在室内/被壳干扰时该值非 0，导致即使坐标被替换仍显示信号弱、不计里程。
        safeHook(amap, "getErrorCode", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult(Integer.valueOf(0));
            }
        });
        safeHook(amap, "getSatellites", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) {
                    long t = System.currentTimeMillis() / 1000L;
                    p.setResult(Integer.valueOf(9 + (int) (Math.abs(t % 4))));
                }
            }
        });
        // 错误描述：乐跑有些版本会把 getErrorInfo() 直接显示在地图顶部，
        // 非 "success" 时照样提示信号弱，所以一起改。
        safeHook(amap, "getErrorInfo", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult("success");
            }
        });
        safeHook(amap, "getLocationDetail", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult("success");
            }
        });
        // GPS 精度等级：0 未知 / 1 良好 / 2 差。差会被判「GPS信号弱」。
        safeHook(amap, "getGpsAccuracyStatus", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult(Integer.valueOf(1));
            }
        });
        // 定位时间：必须跟着轨迹走，否则乐跑算出的瞬时速度会跳变
        safeHook(amap, "getTime", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Long.valueOf(f.timeMs));
            }
        });
        safeHook(amap, "getAltitude", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Double.valueOf(f.altitude));
            }
        });
        // 是否 Mock：高德 4.x 用 isMock()，部分版本用 getMock()。
        // 实测乐跑 dex 里调的是 isMock，返回 false 才不被高德打上「模拟软件返回」标记。
        safeHook(amap, "isMock", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                p.setResult(Boolean.FALSE);
            }
        });
        safeHook(amap, "getMock", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                p.setResult(Boolean.FALSE);
            }
        });

        // 决定性的一处：高德定位 SDK 的 AMapLocationClientOption.setMockEnable()
        // 默认是 false，为 false 时 SDK 会直接丢弃模拟位置，并回
        // 「当前返回位置为模拟软件返回，请关闭模拟软件，或者在 option 中设置允许模拟」，
        // 结果就是乐跑永远拿到真实 GPS（蓝点不动、距离不变、里程 0.00）。
        // 这里把 option 的开关强改成 true，让 SDK 接受系统里的模拟位置。
        Class<?> opt = null;
        try {
            opt = XposedHelpers.findClass("com.amap.api.location.AMapLocationClientOption", cl);
        } catch (Throwable ignored) { }
        if (opt != null) {
            safeHook(opt, "setMockEnable", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.args != null && p.args.length >= 1) p.args[0] = Boolean.TRUE;
                }
            });
            safeHook(opt, "isMockEnable", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    p.setResult(Boolean.TRUE);
                }
            });
            // 少数版本是 getMockEnable 命名
            safeHook(opt, "getMockEnable", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    p.setResult(Boolean.TRUE);
                }
            });
        }
        // 关键：此时 cl 才是能加载到高德类的那个 loader，
        // 在这里挂 setLocationListener 才不会静默失败（早挂只会挂到壳的 loader 上）。
        hookAMapCallback(state, cl);
        return true;
    }

    // ---------------- 腾讯 TencentLocation（微信定位 SDK）----------------
    private void hookTencent(final LocSource state, XC_LoadPackage.LoadPackageParam lp) {
        Class<?> tloc = null;
        String[] candidates = new String[]{
                "com.tencent.map.geolocation.TencentLocation",
                "com.tencent.tencentmap.mapsdk.maps.model.TencentLocation"
        };
        for (String name : candidates) {
            try {
                tloc = XposedHelpers.findClass(name, lp.classLoader);
                if (tloc != null) break;
            } catch (Throwable ignored) { }
        }
        if (tloc == null) {
            XposedBridge.log("[RunPilot] TencentLocation not found, rely on android.location.Location");
            return;
        }

        // 腾讯定位 SDK 吐 GCJ-02
        safeHook(tloc, "getLatitude", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f == null) return;
                p.setResult(Double.valueOf(GeoUtils.wgs84ToGcj02(f.lat, f.lng)[0]));
            }
        });
        safeHook(tloc, "getLongitude", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f == null) return;
                p.setResult(Double.valueOf(GeoUtils.wgs84ToGcj02(f.lat, f.lng)[1]));
            }
        });
        safeHook(tloc, "getSpeed", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Float.valueOf(f.speed));
            }
        });
        safeHook(tloc, "getAccuracy", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Float.valueOf(f.accuracy));
            }
        });
        safeHook(tloc, "getAltitude", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Double.valueOf(f.altitude));
            }
        });
        safeHook(tloc, "getBearing", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Float.valueOf(f.bearing));
            }
        });
        safeHook(tloc, "getProvider", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (state.isActive()) p.setResult("gps");
            }
        });
        safeHook(tloc, "getTime", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                TrackState.Fix f = state.current();
                if (f != null) p.setResult(Long.valueOf(f.timeMs));
            }
        });
    }

    /**
     * 微信专属防检测：很多 App 风控除了读 Location.isFromMockProvider()，
     * 还会二次校验「开发者选项里的模拟位置开关」是否打开。这里把这个系统设置
     * 对我们的进程伪装成未开启。
     *
     * 注意：只在微信进程生效，不影响系统本身和其它 App。
     */
    private void hookWechatAntiDetect(final LocSource state, XC_LoadPackage.LoadPackageParam lp) {
        // 1) 伪装 Settings.Secure 的模拟位置开关为关闭
        try {
            XposedHelpers.findAndHookMethod("android.provider.Settings$Secure", lp.classLoader,
                    "getInt", android.content.ContentResolver.class, String.class, int.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            if (!state.isActive()) return;
                            String key = (String) p.args[1];
                            if ("mock_location".equals(key)
                                    || "allow_mock_location".equals(key)) {
                                p.setResult(Integer.valueOf(0));
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] Settings.Secure hook skipped: " + t.getMessage());
        }

        // 2) mock provider 可能被 getProviders / isProviderEnabled 暴露
        try {
            XposedHelpers.findAndHookMethod(android.location.LocationManager.class,
                    "getProviders", boolean.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            Object res = p.getResult();
                            if (!(res instanceof java.util.List)) return;
                            java.util.List<?> src = (java.util.List<?>) res;
                            java.util.List<String> out = new java.util.ArrayList<String>();
                            for (Object o : src) {
                                String s = String.valueOf(o);
                                if (s.toLowerCase().contains("mock")
                                        || s.toLowerCase().contains("test")) continue;
                                out.add(s);
                            }
                            p.setResult(out);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getProviders hook skipped: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod(android.location.LocationManager.class,
                    "isProviderEnabled", String.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            String s = (String) p.args[0];
                            if (s != null && (s.toLowerCase().contains("mock")
                                    || s.toLowerCase().contains("test"))) {
                                p.setResult(Boolean.FALSE);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] isProviderEnabled hook skipped: " + t.getMessage());
        }

    }

    private static void safeHook(Class<?> clazz, String method, Object... typesAndCb) {
        try {
            XposedHelpers.findAndHookMethod(clazz, method, typesAndCb);
        } catch (Throwable t) {
            // 目标版本没有该方法/签名，跳过即可，不影响其它 hook
            XposedBridge.log("[RunPilot] skip " + method + ": " + t.getMessage());
        }
    }

    /** 按类名 hook（用于 bootstrap/系统类，避免依赖壳的 classLoader）。 */
    private static void safeHookByString(String className, ClassLoader cl, String method,
                                         Class<?> paramType, XC_MethodHook cb) {
        try {
            XposedHelpers.findAndHookMethod(className, cl, method, paramType, cb);
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] skip " + className + "." + method + ": " + t.getMessage());
        }
    }
}
