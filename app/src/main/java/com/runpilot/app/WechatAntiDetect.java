package com.runpilot.app;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 微信反外挂/反框架检测（仅 com.tencent.mm 进程内生效）。
 *
 * 用户上次被微信「外挂插件」警告，根因通常是微信安全组件扫描到运行环境里的
 * Xposed / 虚拟容器 / root / 框架 App 痕迹。本类在微信进程内把常见探测点
 * 伪装成「干净环境」：
 *
 *   1) Class.forName / loadClass 找 XposedBridge、Xposed 类 → 抛 ClassNotFoundException；
 *   2) PackageManager 枚举已安装包 → 过滤掉框架/容器/本模块/虚拟定位类 App；
 *   3) File.exists 探测 su / xposed / magisk / 容器路径 → 返回 false；
 *   4) System.getProperty / getenv 里的容器特征 → 伪装；
 *   5) 堆栈里的 Xposed 帧 → 过滤掉；
 *   6) Debug.isDebuggerConnected / 调试标志 → 伪装为未调试。
 *
 * 说明：这些 hook 只影响微信进程内它「看到的」环境，不修改系统、不修改其它 App。
 * 反检测是猫鼠博弈，微信升级探测手段后可能需要跟进新版本；这里覆盖的是通用手段。
 */
public final class WechatAntiDetect {

    // 需要隐藏的包名前缀（框架、容器、虚拟定位、本模块）
    private static final String[] HIDDEN_PACKAGES = new String[]{
            "de.robv.android.xposed",
            "org.lsposed",
            "com.taichiplus",
            "com.taichi",
            "com.virginal",          // 应用转生
            "io.virtualapp",
            "com.lody.virtual",
            "moe.shizuku",
            "com.runpilot.app",      // 本模块自身
            "com.topjohnwu.magisk",
            "eu.chainfire.supersu",
            "com.noshufou.android.su",
            "com.fakegps",           // 常见虚拟定位 App
            "com.gray",
            "com.location",
    };

    // 需要隐藏的文件路径关键字（root / xposed / 容器）
    private static final String[] HIDDEN_PATHS = new String[]{
            "/su", "xposed", "magisk", "taichi", "virtualapp", "virtual",
            "/XposedBridge", "lsposed", "/data/local/tmp/", "frida",
            "/system/bin/su", "/system/xbin/su", "/sbin/su",
    };

    private WechatAntiDetect() { }

    /**
     * v3.26：拆成标准档 + 激进档。标准档只保留「返回静态信息」的低频 hook
     * （包枚举、环境变量、Build 指纹、进程列表）——这些不改变高频基础方法入口，
     * native 反外挂扫 ArtMethod 时看不到异常。
     *
     * 激进档（Class.forName/loadClass/getStackTrace/Method.isNative/
     * FileInputStream.read/BufferedReader.readLine/getDeclaredMethods 等全局 hook）
     * 单独放在 {@link #installAggressive}，默认不装。
     * 原因：这些方法被全 App 高频调用，hook 后入口变 native，本身就是最明显的
     * 「被注入」特征；且微信 native 层直接 syscall 读 maps/status，这些 Java hook
     * 根本挡不住。实测 v3.25 全装仍被判外挂，说明收益为负——故默认收敛。
     */
    public static void install(XC_LoadPackage.LoadPackageParam lp) {
        installPackageScan(lp);
        installFileScan(lp);
        installEnvAndProps(lp);
        installProcessScan(lp);
        installShellExec(lp);
        installPackageExtra(lp);
        installBuildFingerprint(lp);
        installEnvAndPropsAll(lp);
        XposedBridge.log("[RunPilot] anti-detect installed (standard)");
    }

    /** 激进档：用户显式开启时才安装，功能保留但默认收敛。 */
    public static void installAggressive(XC_LoadPackage.LoadPackageParam lp) {
        installClassLookup(lp);
        installStackAndDebug(lp);
        installMethodNative(lp);
        installProcMaps(lp);
        installProcStatus(lp);
        installReflectionScan(lp);
        XposedBridge.log("[RunPilot] anti-detect installed (aggressive, opt-in)");
    }

    /** 1) 反射找 Xposed 类时伪装成「类不存在」。 */
    private static void installClassLookup(XC_LoadPackage.LoadPackageParam lp) {
        // Class.forName(String)
        try {
            XposedHelpers.findAndHookMethod(Class.class, "forName", String.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                            String name = (String) p.args[0];
                            if (isFrameworkClass(name)) {
                                p.setThrowable(new ClassNotFoundException(name));
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] Class.forName hook skipped: " + t.getMessage());
        }

        // ClassLoader.loadClass(String)
        try {
            XposedHelpers.findAndHookMethod(ClassLoader.class, "loadClass", String.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                            String name = (String) p.args[0];
                            if (isFrameworkClass(name)) {
                                p.setThrowable(new ClassNotFoundException(name));
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] loadClass hook skipped: " + t.getMessage());
        }
    }

    /** 2) 枚举已安装包时过滤框架 / 容器 / 本模块 App。 */
    private static void installPackageScan(XC_LoadPackage.LoadPackageParam lp) {
        // PackageManager.getInstalledPackages(int)
        try {
            XposedHelpers.findAndHookMethod(PackageManager.class, "getInstalledPackages", int.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            Object res = p.getResult();
                            if (res instanceof List) {
                                List<?> src = (List<?>) res;
                                List<Object> out = new ArrayList<Object>();
                                for (Object item : src) {
                                    if (item instanceof PackageInfo) {
                                        String pkg = ((PackageInfo) item).packageName;
                                        if (pkg != null && isHiddenPackage(pkg)) continue;
                                    }
                                    out.add(item);
                                }
                                p.setResult(out);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getInstalledPackages hook skipped: " + t.getMessage());
        }

        // PackageManager.getInstalledApplications(int)
        try {
            XposedHelpers.findAndHookMethod(PackageManager.class, "getInstalledApplications", int.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            Object res = p.getResult();
                            if (res instanceof List) {
                                List<?> src = (List<?>) res;
                                List<Object> out = new ArrayList<Object>();
                                for (Object item : src) {
                                    if (item instanceof ApplicationInfo) {
                                        String pkg = ((ApplicationInfo) item).packageName;
                                        if (pkg != null && isHiddenPackage(pkg)) continue;
                                    }
                                    out.add(item);
                                }
                                p.setResult(out);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getInstalledApplications hook skipped: " + t.getMessage());
        }

        // getPackageInfo / getApplicationInfo：查询到隐藏包时返回 NameNotFoundException
        try {
            XposedHelpers.findAndHookMethod(PackageManager.class, "getPackageInfo",
                    String.class, int.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                            String pkg = (String) p.args[0];
                            if (pkg != null && isHiddenPackage(pkg)) {
                                p.setThrowable(new PackageManager.NameNotFoundException(pkg));
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getPackageInfo hook skipped: " + t.getMessage());
        }
    }

    /** 3) 文件探测：su / xposed / magisk / 容器路径伪装成不存在。 */
    private static void installFileScan(XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedHelpers.findAndHookMethod(File.class, "exists", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object self = p.thisObject;
                    if (!(self instanceof File)) return;
                    String path = ((File) self).getAbsolutePath();
                    if (isHiddenPath(path)) p.setResult(Boolean.FALSE);
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] File.exists hook skipped: " + t.getMessage());
        }
    }

    /** 4) 堆栈帧过滤 + 调试标志伪装。 */
    private static void installStackAndDebug(XC_LoadPackage.LoadPackageParam lp) {
        // Throwable.getStackTrace()：过滤掉含 xposed / runpilot 的帧
        try {
            XposedHelpers.findAndHookMethod(Throwable.class, "getStackTrace", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object res = p.getResult();
                    if (!(res instanceof StackTraceElement[])) return;
                    StackTraceElement[] src = (StackTraceElement[]) res;
                    List<StackTraceElement> out = new ArrayList<StackTraceElement>();
                    for (StackTraceElement e : src) {
                        String cn = e.getClassName();
                        if (cn != null && (cn.contains("xposed") || cn.contains("runpilot")
                                || cn.contains("XposedBridge"))) continue;
                        out.add(e);
                    }
                    p.setResult(out.toArray(new StackTraceElement[0]));
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getStackTrace hook skipped: " + t.getMessage());
        }

        // Debug.isDebuggerConnected() → false
        try {
            XposedHelpers.findAndHookMethod(android.os.Debug.class, "isDebuggerConnected",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            p.setResult(Boolean.FALSE);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] Debug hook skipped: " + t.getMessage());
        }
    }

    private static boolean isFrameworkClass(String name) {
        if (name == null) return false;
        String n = name.toLowerCase();
        return n.contains("xposed")
                || n.contains("de.robv")
                || n.contains("lsposed")
                || n.contains("runpilot")
                || n.startsWith("com.tencent.mm.hook");
    }

    private static boolean isHiddenPackage(String pkg) {
        String p = pkg.toLowerCase();
        for (String prefix : HIDDEN_PACKAGES) {
            if (p.startsWith(prefix) || p.contains(prefix)) return true;
        }
        return false;
    }

    private static boolean isHiddenPath(String path) {
        if (path == null) return false;
        String p = path.toLowerCase();
        for (String key : HIDDEN_PATHS) {
            if (p.contains(key)) return true;
        }
        return false;
    }

    /**
     * 微信实测检测点：hook 后 java 方法会被改写成 native，
     * 常见于 Throwable.class.getDeclaredMethod("getStackTrace").isNative()。
     * 这里把「被我们 hook 过的方法」的 isNative 伪装成 false。
     */
    private static void installMethodNative(XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedHelpers.findAndHookMethod(java.lang.reflect.Method.class, "isNative",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            Object self = p.thisObject;
                            if (!(self instanceof java.lang.reflect.Method)) return;
                            java.lang.reflect.Method m = (java.lang.reflect.Method) self;
                            String cls = m.getDeclaringClass().getName();
                            String name = m.getName();
                            // 这些是被 Xposed hook 过的高频探针方法，伪装为非 native
                            if ("java.lang.Throwable".equals(cls) && "getStackTrace".equals(name)) {
                                p.setResult(Boolean.FALSE);
                            } else if (cls.startsWith("android.location.Location")) {
                                p.setResult(Boolean.FALSE);
                            } else if (cls.startsWith("de.robv") || cls.contains("xposed")) {
                                p.setResult(Boolean.FALSE);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] Method.isNative hook skipped: " + t.getMessage());
        }
    }

    /**
     * 环境变量与系统属性伪装：
     *  - CLASSPATH 含 XposedBridge.jar 是经典特征；
     *  - 容器会在系统属性里留下 virtual / taichi / lsposed 痕迹。
     */
    private static void installEnvAndProps(XC_LoadPackage.LoadPackageParam lp) {
        // System.getenv(String)
        try {
            XposedHelpers.findAndHookMethod(System.class, "getenv", String.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            String key = (String) p.args[0];
                            if ("CLASSPATH".equalsIgnoreCase(key)) {
                                p.setResult(""); // 清空含 XposedBridge.jar 的 classpath
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getenv hook skipped: " + t.getMessage());
        }

        // System.getProperty(String)
        try {
            XposedHelpers.findAndHookMethod(System.class, "getProperty", String.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            String key = (String) p.args[0];
                            if (key == null) return;
                            String k = key.toLowerCase();
                            if (k.contains("xposed") || k.contains("lsposed")
                                    || k.contains("virtual") || "java.class.path".equals(k)) {
                                p.setResult("");
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getProperty hook skipped: " + t.getMessage());
        }
    }

    /**
     * /proc/self/maps 内容过滤：微信 so 层直接 fopen 读 maps 扫 XposedBridge.jar / libxposed。
     * File.exists 挡不住「读内容」，这里 hook FileInputStream 的字节读取，
     * 把含框架特征的整行替换成空格（保持长度，避免偏移异常）。
     */
    private static void installProcMaps(XC_LoadPackage.LoadPackageParam lp) {
        // FileInputStream.read(byte[]) —— 最常见读取方式
        try {
            XposedHelpers.findAndHookMethod(java.io.FileInputStream.class, "read", byte[].class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            sanitizeBytes((byte[]) p.args[0]);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] FIS.read hook skipped: " + t.getMessage());
        }
        // FileInputStream.read(byte[], int, int)
        try {
            XposedHelpers.findAndHookMethod(java.io.FileInputStream.class, "read",
                    byte[].class, int.class, int.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            byte[] buf = (byte[]) p.args[0];
                            int off = (Integer) p.args[1];
                            sanitizeBytes(buf, off, p.getResult() instanceof Integer ? (Integer) p.getResult() : buf.length);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] FIS.read3 hook skipped: " + t.getMessage());
        }
        // RandomAccessFile.read(byte[],int,int) —— 部分 so 通过 JNI 回调 Java 的 RAF 读 maps
        try {
            XposedHelpers.findAndHookMethod(java.io.RandomAccessFile.class, "read",
                    byte[].class, int.class, int.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            byte[] buf = (byte[]) p.args[0];
                            int off = (Integer) p.args[1];
                            sanitizeBytes(buf, off, p.getResult() instanceof Integer ? (Integer) p.getResult() : buf.length);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] RAF.read hook skipped: " + t.getMessage());
        }
        // Files.readAllBytes(Path) —— API 26+ 一行读全文件，某些风控用它读 maps
        try {
            Class<?> files = XposedHelpers.findClass("java.nio.file.Files", lp.classLoader);
            Class<?> path = XposedHelpers.findClass("java.nio.file.Path", lp.classLoader);
            XposedHelpers.findAndHookMethod(files, "readAllBytes", path, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object res = p.getResult();
                    if (res instanceof byte[]) sanitizeBytes((byte[]) res);
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] Files.readAllBytes hook skipped: " + t.getMessage());
        }
    }

    /**
     * System.getenv() 无参 / System.getProperties() 无参：
     * 有些风控不按 key 取，而是枚举整个 Map，找 XposedBridge.jar / CLASSPATH 痕迹。
     */
    private static void installEnvAndPropsAll(XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedHelpers.findAndHookMethod(System.class, "getenv", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object res = p.getResult();
                    if (!(res instanceof java.util.Map)) return;
                    java.util.Map<?, ?> src = (java.util.Map<?, ?>) res;
                    java.util.Map<Object, Object> out = new java.util.LinkedHashMap<Object, Object>();
                    for (java.util.Map.Entry<?, ?> e : src.entrySet()) {
                        String k = e.getKey() == null ? "" : String.valueOf(e.getKey());
                        String v = e.getValue() == null ? "" : String.valueOf(e.getValue());
                        if (k.equalsIgnoreCase("CLASSPATH") || isFrameworkText(v)) {
                            if (k.equalsIgnoreCase("CLASSPATH")) out.put(e.getKey(), "");
                            continue;
                        }
                        out.put(e.getKey(), e.getValue());
                    }
                    p.setResult(out);
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getenv() hook skipped: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod(System.class, "getProperties", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object res = p.getResult();
                    if (!(res instanceof java.util.Properties)) return;
                    java.util.Properties src = (java.util.Properties) res;
                    java.util.Properties out = new java.util.Properties();
                    for (String k : src.stringPropertyNames()) {
                        String v = src.getProperty(k);
                        if (k.toLowerCase().contains("xposed") || k.toLowerCase().contains("lsposed")
                                || isFrameworkText(v)) continue;
                        out.setProperty(k, v);
                    }
                    p.setResult(out);
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getProperties() hook skipped: " + t.getMessage());
        }
    }

    private static boolean isFrameworkText(String s) {
        if (s == null) return false;
        String v = s.toLowerCase();
        return v.contains("xposed") || v.contains("lsposed") || v.contains("frida")
                || v.contains("virtualapp") || v.contains("taichi") || v.contains("substrate");
    }

    /**
     * 反射探测：getDeclaredMethods / getDeclaredFields / getDeclaredMethod / getDeclaredField
     * 用来找 XposedBridge 的回调方法。过滤掉框架成员，避免「类找不到但方法在」的矛盾。
     */
    private static void installReflectionScan(XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedHelpers.findAndHookMethod(Class.class, "getDeclaredMethods", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object res = p.getResult();
                    if (!(res instanceof java.lang.reflect.Method[])) return;
                    java.lang.reflect.Method[] src = (java.lang.reflect.Method[]) res;
                    List<java.lang.reflect.Method> out = new ArrayList<java.lang.reflect.Method>();
                    for (java.lang.reflect.Method m : src) {
                        if (isFrameworkClass(m.getDeclaringClass().getName())) continue;
                        out.add(m);
                    }
                    p.setResult(out.toArray(new java.lang.reflect.Method[0]));
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getDeclaredMethods hook skipped: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod(Class.class, "getDeclaredFields", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object res = p.getResult();
                    if (!(res instanceof java.lang.reflect.Field[])) return;
                    java.lang.reflect.Field[] src = (java.lang.reflect.Field[]) res;
                    List<java.lang.reflect.Field> out = new ArrayList<java.lang.reflect.Field>();
                    for (java.lang.reflect.Field f : src) {
                        if (isFrameworkClass(f.getDeclaringClass().getName())) continue;
                        out.add(f);
                    }
                    p.setResult(out.toArray(new java.lang.reflect.Field[0]));
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getDeclaredFields hook skipped: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod(Class.class, "getDeclaredMethod",
                    String.class, Class[].class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                            String n = (String) p.args[0];
                            if (n != null && isFrameworkClass(n)) {
                                p.setThrowable(new NoSuchMethodException(n));
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getDeclaredMethod hook skipped: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod(Class.class, "getDeclaredField",
                    String.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                            String n = (String) p.args[0];
                            if (n != null && isFrameworkClass(n)) {
                                p.setThrowable(new NoSuchFieldException(n));
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getDeclaredField hook skipped: " + t.getMessage());
        }
    }

    /**
     * /proc/self/status 的 TracerPid：frida / gdb 附着后会显示非 0。
     * 这类文件多数用 BufferedReader.readLine 逐行读，这里把 TracerPid 行伪造成 0。
     */
    private static void installProcStatus(XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedHelpers.findAndHookMethod(java.io.BufferedReader.class, "readLine",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            Object res = p.getResult();
                            if (!(res instanceof String)) return;
                            String line = (String) res;
                            if (line.regionMatches(true, 0, "TracerPid:", 0, 10)) {
                                p.setResult("TracerPid:\t0");
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] BufferedReader.readLine hook skipped: " + t.getMessage());
        }
    }

    /** 运行中进程 / 任务枚举：过滤掉容器、框架、本模块进程名。 */
    private static void installProcessScan(XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedHelpers.findAndHookMethod(android.app.ActivityManager.class,
                    "getRunningAppProcesses", new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            Object res = p.getResult();
                            if (!(res instanceof List)) return;
                            List<?> src = (List<?>) res;
                            List<Object> out = new ArrayList<Object>();
                            for (Object item : src) {
                                String name = null;
                                try {
                                    name = (String) XposedHelpers.getObjectField(item, "processName");
                                } catch (Throwable ignored) { }
                                if (name != null && isHiddenPackage(name)) continue;
                                out.add(item);
                            }
                            p.setResult(out);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getRunningAppProcesses hook skipped: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod(android.app.ActivityManager.class,
                    "getRunningTasks", int.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            Object res = p.getResult();
                            if (!(res instanceof List)) return;
                            List<?> src = (List<?>) res;
                            List<Object> out = new ArrayList<Object>();
                            for (Object item : src) {
                                String name = null;
                                try {
                                    android.content.ComponentName cn =
                                            (android.content.ComponentName) XposedHelpers.getObjectField(item, "topActivity");
                                    if (cn != null) name = cn.getPackageName();
                                } catch (Throwable ignored) { }
                                if (name != null && isHiddenPackage(name)) continue;
                                out.add(item);
                            }
                            p.setResult(out);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getRunningTasks hook skipped: " + t.getMessage());
        }
    }

    /** Runtime.exec / ProcessBuilder：拦截 su / getprop 类探测命令，返回空结果。 */
    private static void installShellExec(XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedHelpers.findAndHookMethod(Runtime.class, "exec", String.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            String cmd = (String) p.args[0];
                            if (isShellProbe(cmd)) p.args[0] = "/system/bin/false";
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] Runtime.exec(String) hook skipped: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod(Runtime.class, "exec", String[].class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            String[] cmd = (String[]) p.args[0];
                            if (cmd != null && cmd.length > 0 && isShellProbe(join(cmd))) {
                                p.args[0] = new String[]{"/system/bin/false"};
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] Runtime.exec(String[]) hook skipped: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod(ProcessBuilder.class, "start",
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            ProcessBuilder pb = (ProcessBuilder) p.thisObject;
                            List<String> cmd = pb.command();
                            if (cmd != null && isShellProbe(join(cmd.toArray(new String[0])))) {
                                pb.command("/system/bin/false");
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] ProcessBuilder.start hook skipped: " + t.getMessage());
        }
    }

    private static boolean isShellProbe(String cmd) {
        if (cmd == null) return false;
        String c = cmd.toLowerCase();
        // 注意：不拦 getprop / pm list packages 这类微信正常功能也可能用的命令，
        // SystemProperties 层已做属性过滤，这里只拦明确的 root/框架探测。
        return c.contains(" /su") || c.contains("su -") || c.endsWith("su")
                || c.contains("magisk") || c.contains("xposed") || c.contains("frida")
                || c.contains("which su") || c.contains("substrate");
    }

    private static String join(String[] a) {
        if (a == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String s : a) { sb.append(s).append(' '); }
        return sb.toString();
    }

    /** getPackagesForUid / getApplicationInfo / getPackagesHoldingPermissions 补漏。 */
    private static void installPackageExtra(XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedHelpers.findAndHookMethod(PackageManager.class, "getPackagesForUid", int.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            Object res = p.getResult();
                            if (!(res instanceof String[])) return;
                            String[] src = (String[]) res;
                            List<String> out = new ArrayList<String>();
                            for (String pkg : src) {
                                if (pkg != null && isHiddenPackage(pkg)) continue;
                                out.add(pkg);
                            }
                            p.setResult(out.toArray(new String[0]));
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getPackagesForUid hook skipped: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod(PackageManager.class, "getApplicationInfo",
                    String.class, int.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                            String pkg = (String) p.args[0];
                            if (pkg != null && isHiddenPackage(pkg)) {
                                p.setThrowable(new PackageManager.NameNotFoundException(pkg));
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] getApplicationInfo hook skipped: " + t.getMessage());
        }
    }

    /** Build / SystemProperties：模拟器指纹与常见探针属性。
     *  注意：getSerial 由 DeviceFingerprint 统一 hook（未启用返回 unknown、启用返回稳定伪值），
     *  此处不再重复 hook，否则两个 after 回调会互相覆盖。 */
    private static void installBuildFingerprint(XC_LoadPackage.LoadPackageParam lp) {
        // SystemProperties.get 是隐藏 API，用 classLoader 找；很多风控读它判断模拟器/框架
        Class<?> sp = null;
        try {
            sp = XposedHelpers.findClass("android.os.SystemProperties", lp.classLoader);
        } catch (Throwable ignored) { }
        if (sp == null) return;
        XC_MethodHook cb = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                Object res = p.getResult();
                if (!(res instanceof String)) return;
                String v = (String) res;
                String low = v.toLowerCase();
                if (low.contains("xposed") || low.contains("lsposed") || low.contains("frida")
                        || low.contains("generic") || low.contains("emulator") || low.contains("test-keys")) {
                    p.setResult("");
                }
            }
        };
        try {
            XposedHelpers.findAndHookMethod(sp, "get", String.class, cb);
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] SystemProperties.get hook skipped: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod(sp, "get", String.class, String.class, cb);
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] SystemProperties.get(def) hook skipped: " + t.getMessage());
        }
    }

    /** 把字节缓冲中含框架特征的行用空格覆盖（仅当内容疑似 maps）。 */
    private static void sanitizeBytes(byte[] buf) {
        if (buf == null) return;
        sanitizeBytes(buf, 0, buf.length);
    }

    private static void sanitizeBytes(byte[] buf, int off, int len) {
        if (buf == null || len <= 0) return;
        String s = new String(buf, off, Math.min(len, buf.length - off));
        String low = s.toLowerCase();
        // 前置条件：内容得像 /proc/self/maps（含内存映射权限标记），避免对图片/DB 分块读取做无谓开销
        boolean mapsLike = low.contains(" r-xp ") || low.contains(" rw-p ")
                || low.contains(" ---p ") || low.contains(" r--p ");
        if (!mapsLike) return;
        // 二次条件：确实含框架特征才动手
        boolean suspicious = low.contains("xposed") || low.contains("lsposed")
                || low.contains("frida") || low.contains("substrate")
                || low.contains("libbreakpad") || low.contains("taichi")
                || low.contains("virtualapp") || low.contains("runpilot");
        if (!suspicious) return;
        // 逐行替换：命中特征的行整行置空格
        String[] lines = s.split("\n", -1);
        StringBuilder sb = new StringBuilder(s.length());
        for (String line : lines) {
            String ll = line.toLowerCase();
            if (ll.contains("xposed") || ll.contains("lsposed") || ll.contains("frida")
                    || ll.contains("substrate") || ll.contains("libbreakpad")
                    || ll.contains("taichi") || ll.contains("virtualapp")
                    || ll.contains("runpilot")) {
                char[] spaces = new char[line.length()];
                for (int i = 0; i < spaces.length; i++) spaces[i] = ' ';
                sb.append(spaces);
            } else {
                sb.append(line);
            }
            // split(-1) 会保留尾空串，这里补回换行
            sb.append('\n');
        }
        String out = sb.toString();
        int n = Math.min(out.length(), buf.length - off);
        for (int i = 0; i < n; i++) {
            buf[off + i] = (byte) out.charAt(i);
        }
    }
}
