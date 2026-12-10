package com.runpilot.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.io.File;

/**
 * 运行环境判定。
 *
 * 【v3.6 修正 · 你截图里「环境：真机」的根因】
 *   旧版只认 qemu / goldfish / vbox 这些「PC 模拟器」特征，
 *   而 VMOS Pro 不是 PC 模拟器 —— 它是跑在真机内核上的**容器虚拟机**，
 *   CPU 是真实 ARM、Build 指纹被伪装成真机、没有 /dev/qemu_pipe。
 *   所以三路检测全部落空，显示成「真机」，看着像装错了，其实没装错。
 *
 *   v3.6 改成五路交叉判定：
 *     1) VMOS / 光速 / 51 虚拟机的专有系统属性（最硬，改不掉）
 *     2) 虚拟机在内部存储留下的目录
 *     3) /proc/mounts 里的容器挂载标记（vmas / vmos / overlay）
 *     4) 通用 Build 字段（弱证据，VMOS 会伪装）
 *     5) 传统 PC 模拟器的设备节点 / CPU 特征
 *   再加一个「手动指定」开关：万一某个 ROM 把上面都藏了，用户点一下即可修正，
 *   不再出现「明明在 VMOS 里却显示真机」这种误导。
 */
public final class EnvProbe {

    private static final String PREFS = "runpilot_env";
    /** -1 = 自动检测；0 = 用户指定真机；1 = 用户指定虚拟机。 */
    private static final String KEY_MANUAL = "manual_vm";

    private static Boolean virtCache;

    private EnvProbe() { }

    /** 用户手动指定环境；调用后清缓存，界面立即刷新。 */
    public static void setManual(Context ctx, int value) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putInt(KEY_MANUAL, value).apply();
        } catch (Throwable ignored) { }
        virtCache = null;
    }

    /** 读取用户手动指定：-1 自动 / 0 真机 / 1 虚拟机。 */
    public static int manual(Context ctx) {
        try {
            return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_MANUAL, -1);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 带手动覆盖的判定（界面用它）。 */
    public static boolean inVirtualMachine(Context ctx) {
        int m = manual(ctx);
        if (m == 1) return true;
        if (m == 0) return false;
        return inVirtualMachine();
    }

    /** 纯自动判定。 */
    public static boolean inVirtualMachine() {
        if (virtCache != null) return virtCache.booleanValue();
        boolean v = byVmosProps() || byVmosPaths() || byMounts()
                || byBuild() || byDeviceNodes() || byProc();
        virtCache = Boolean.valueOf(v);
        return v;
    }

    /** 环境描述，直接上首页。Context 版本会尊重用户手动指定。 */
    public static String describe(Context ctx) {
        if (inVirtualMachine(ctx)) {
            return "✓ 环境：虚拟机内（正常 —— 助手就该装在这里面）\n";
        }
        return "· 环境：真机\n";
    }

    /** 兼容旧调用。 */
    public static String describe() {
        return inVirtualMachine()
                ? "✓ 环境：虚拟机内（正常 —— 助手就该装在这里面）\n"
                : "· 环境：真机\n";
    }

    /**
     * 真机直跑兼容性预判（v3.21 新增）。
     *
     * 依据实测：乐跑 4.3.3 内置高德定位 SDK v10.1.200，对系统模拟位置的接受度
     * 随 Android 版本而变：
     *   - Android 13 / API 33 及以上（如 Redmi K40、vivo S60）：系统层 mock 坐标
     *     能被高德直接采信，真机免框架可跑通；
     *   - Android 11 / API 30（如 vivo Y76s）：即使 test provider 注册成功、坐标
     *     持续注入、乐跑也在监听，高德仍会丢弃 mock 坐标并回落真实 GPS ——
     *     界面表现为「GPS信号弱 + 距打卡点真实距离」，真机无解，必须靠
     *     VMOS / 太极 等 Xposed 容器加载模块洗白 mock 标记。
     *
     * 这一句只做「预判 + 提示」，不改变任何注入行为，避免误导用户反复空转。
     */
    public static String realMachineAdvice() {
        int sdk = Build.VERSION.SDK_INT;
        String ver = Build.VERSION.RELEASE;
        if (sdk >= 33) {
            return "✓ 系统 Android " + ver + "（API " + sdk + "）：高德可直接采信真机模拟位置，"
                    + "真机直跑成功率高；若仍显示真实位置，再检查授权与预热。\n";
        }
        if (sdk >= 31) {
            return "! 系统 Android " + ver + "（API " + sdk + "）：处于高德判定边界，"
                    + "真机直跑可能不稳定；若乐跑显示「GPS信号弱」+ 真实距离，请改用 VMOS。\n";
        }
        return "✗ 系统 Android " + ver + "（API " + sdk + "）：实测高德 10.1 会拒收真机模拟位置"
                + "（坐标能注入但乐跑不采信，显示 GPS信号弱 + 真实距离）。\n"
                + "   → 真机直跑在此版本不可行，请改用「VMOS / 太极」承载模块，或换 Android 13+ 设备。\n";
    }

    // ---------------- 1) VMOS 专有系统属性（最可靠） ----------------

    private static boolean byVmosProps() {
        String[] keys = {
                "ro.vmos.version", "vmos.version", "ro.vmos.build", "vmos.build.version",
                "ro.build.display.id", "ro.build.description", "ro.product.name",
                "persist.vmos.enable", "ro.vmos.device", "ro.vmos.model",
                "ro.lcd.density", "ro.boot.vmos"
        };
        for (String k : keys) {
            String v = sysProp(k);
            if (v == null) continue;
            String s = v.toLowerCase(java.util.Locale.ROOT);
            if (s.contains("vmos") || s.contains("vmas") || s.contains("v-phones")
                    || s.contains("virtualphone") || s.contains("parallel")
                    || s.contains("gsl") || s.contains("f1")) {
                return true;
            }
        }
        // 光速虚拟机 / 51 虚拟机
        String[] more = {"ro.gsl.version", "ro.51.vm.version", "persist.gsl.enable"};
        for (String k : more) {
            String v = sysProp(k);
            if (v != null && !v.trim().isEmpty() && !"null".equals(v)) return true;
        }
        return false;
    }

    private static String sysProp(String key) {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method m = c.getMethod("get", String.class);
            Object r = m.invoke(null, key);
            return r instanceof String ? (String) r : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------- 2) 虚拟机留下的目录 ----------------

    private static boolean byVmosPaths() {
        String[] paths = {
                "/sdcard/vmos", "/sdcard/VMOS", "/sdcard/vm", "/sdcard/VirtualMachine",
                "/storage/emulated/0/vmos", "/storage/emulated/0/VMOS",
                "/storage/emulated/0/Android/data/com.vmos.pro",
                "/storage/emulated/0/Android/data/com.vmos.app",
                "/data/vmos", "/data/local/tmp/vmos", "/system/bin/vmos",
                "/dev/vmas", "/dev/vmos"
        };
        for (String p : paths) {
            try {
                if (new File(p).exists()) return true;
            } catch (Throwable ignored) { }
        }
        return false;
    }

    // ---------------- 3) 容器挂载标记 ----------------

    private static boolean byMounts() {
        try {
            String m = readSmall("/proc/self/mountinfo", 16384).toLowerCase(java.util.Locale.ROOT);
            if (m.contains("vmos") || m.contains("vmas") || m.contains("/vm") ) return true;
            String s = readSmall("/proc/mounts", 16384).toLowerCase(java.util.Locale.ROOT);
            if (s.contains("vmos") || s.contains("vmas")) return true;
            String c = readSmall("/proc/self/cgroup", 4096).toLowerCase(java.util.Locale.ROOT);
            if (c.contains("vmos") || c.contains("vmas")) return true;
        } catch (Throwable ignored) { }
        return false;
    }

    // ---------------- 4) 弱证据：Build 字段 ----------------

    private static boolean byBuild() {
        String s = (Build.HARDWARE + "|" + Build.MODEL + "|" + Build.FINGERPRINT + "|"
                + Build.PRODUCT + "|" + Build.DEVICE + "|" + Build.BRAND
                + "|" + Build.BOARD + "|" + Build.DISPLAY).toLowerCase(java.util.Locale.ROOT);
        String[] keys = {"vbox", "goldfish", "ranchu", "qemu", "vmos", "ttvm",
                "redroid", "cuttlefish", "generic_x86", "android_x86", "nox", "bluestacks",
                "virtual", "emulator"};
        for (String k : keys) {
            if (s.contains(k)) return true;
        }
        return false;
    }

    // ---------------- 5) PC 模拟器设备节点 / CPU ----------------

    private static boolean byDeviceNodes() {
        String[] paths = {
                "/dev/qemu_pipe", "/dev/goldfish_pipe", "/dev/socket/qemud",
                "/system/lib/libc_malloc_debug_qemu.so",
                "/system/lib64/libc_malloc_debug_qemu.so",
                "/sys/qemu_trace", "/system/bin/qemud",
        };
        for (String p : paths) {
            try {
                if (new File(p).exists()) return true;
            } catch (Throwable ignored) { }
        }
        return false;
    }

    private static boolean byProc() {
        try {
            String cpu = readSmall("/proc/cpuinfo", 4096).toLowerCase(java.util.Locale.ROOT);
            if (cpu.contains("goldfish") || cpu.contains("ranchu")) return true;
        } catch (Throwable ignored) { }
        try {
            String ver = readSmall("/proc/version", 512).toLowerCase(java.util.Locale.ROOT);
            if (ver.contains("qemu") || ver.contains("vbox")) return true;
        } catch (Throwable ignored) { }
        return false;
    }

    private static String readSmall(String path, int max) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(path);
            byte[] b = new byte[max];
            int n = in.read(b);
            if (n <= 0) return "";
            return new String(b, 0, n, "UTF-8");
        } catch (Throwable t) {
            return "";
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
        }
    }
}
