package com.runpilot.app;

import android.os.Build;

import java.io.File;
import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 虚拟机 / 模拟器环境伪装。
 *
 * 为什么必须有这一层：
 *   走 root + LSPosed 路线时，乐跑大多装进虚拟机（光速虚拟机 / VMOS / 51 虚拟机）。
 *   虚拟机有三个和真机完全不同的特征，任何一个命中都会让乐跑把这次跑步判成异常：
 *     1) Build.FINGERPRINT / MODEL / HARDWARE 是 generic、vbox、ttvm、goldfish、sdk_gphone 之类；
 *     2) 存在 qemu / vbox / ttvm 的驱动文件与系统属性；
 *     3) IMEI、IMSI、手机号全为空字符串（真机不可能全空）。
 *   这些判定都在 Java 层，root 环境下可以整层改掉，改完乐跑看到的就是一台普通红米。
 *
 * 设计原则：只在「确实检测到虚拟机特征」时才改，真机上运行不做任何改动，
 * 避免把真机的真实指纹改坏反而制造新的异常特征。
 */
public final class EnvSpoof {

    /** 虚拟机的典型特征串，命中任意一个就认为当前是虚拟机。 */
    private static final String[] VM_MARKERS = {
            "generic", "vbox", "ttvm", "qemu", "goldfish", "ranchu",
            "vmos", "genymotion", "androVM", "droid4x", "nox", "bluestacks",
            "sdk_gphone", "emulator", "virtualbox", "microvirt", "mumu"
    };

    /** 虚拟机专属文件；真机上这些路径一律不存在。 */
    private static final Set<String> VM_FILES = new HashSet<String>();

    /** 需要屏蔽成空串的系统属性（只列明确属于模拟器的键，不动 ro.hardware 这类真机也有的）。 */
    private static final Set<String> VM_PROPS = new HashSet<String>();

    static {
        String[] files = {
                "/dev/qemu_pipe",
                "/dev/socket/qemud",
                "/dev/socket/baseband_genyd",
                "/dev/vboxguest",
                "/dev/vboxuser",
                "/sys/qemu_trace",
                "/system/bin/qemu-props",
                "/system/lib/libc_malloc_debug_qemu.so",
                "/system/lib64/libc_malloc_debug_qemu.so",
                "/system/bin/androVM-prop",
                "/system/bin/ttVM-prop",
                "/system/bin/vbox-prop",
                "/system/lib/libdroid4x.so",
                "/system/lib/libTTVM.so",
                "/system/lib/libnoxspeedup.so",
                "/system/lib64/libnoxspeedup.so",
                "/system/lib/libmumu.so",
                "/system/bin/microvirtd",
        };
        for (String f : files) VM_FILES.add(f);

        String[] props = {
                "ro.kernel.qemu",
                "ro.kernel.qemu.gles",
                "ro.boot.qemu",
                "ro.boot.qemu.avd_name",
                "ro.product.model.qemu",
                "init.svc.qemud",
                "init.svc.qemu-props",
                "qemu.hw.mainkeys",
                "qemu.sf.lcd_density",
                "ro.vbox.version",
                "ro.build.version.vbox",
                "ro.microvirt.launcher",
                "ro.microvirt.market",
        };
        for (String p : props) VM_PROPS.add(p);
    }

    private EnvSpoof() { }

    /** 在乐跑进程里装好全部伪装。幂等，重复调用安全。 */
    public static void install(XC_LoadPackage.LoadPackageParam lp) {
        try {
            if (!isVirtualEnv()) {
                XposedBridge.log("[RunPilot] env looks real, spoof skipped");
                return;
            }
            spoofBuild();
            spoofProps();
            spoofFiles();
            spoofTelephony(lp);
            XposedBridge.log("[RunPilot] vm spoof installed: " +
                    Build.BRAND + " " + Build.MODEL + " / " + Build.FINGERPRINT);
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] env spoof failed: " + t.getMessage());
        }
    }

    /** 当前进程是否跑在虚拟机里。 */
    public static boolean isVirtualEnv() {
        try {
            String probe = (Build.FINGERPRINT + "|" + Build.MODEL + "|" + Build.HARDWARE
                    + "|" + Build.PRODUCT + "|" + Build.DEVICE + "|" + Build.BOARD
                    + "|" + Build.MANUFACTURER + "|" + Build.BRAND).toLowerCase();
            for (String m : VM_MARKERS) {
                if (probe.contains(m.toLowerCase())) return true;
            }
            for (String f : VM_FILES) {
                try {
                    if (new File(f).exists()) return true;
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
        return false;
    }

    /**
     * 把 Build 的静态字段改成一台普通在售国产机。
     *
     * 这些字段都是运行时由 SystemProperties 赋值，不是编译期常量，所以不会被
     * Kotlin/Java 内联；Xposed 改完之后乐跑任何一次读取都拿到新值。
     */
    private static void spoofBuild() {
        // 选一台 2023 年的主流机型：指纹真实存在、传感器齐全、装机量大，
        // 比随机伪造一串更容易通过「机型-系统版本-ABI」一致性交叉校验。
        set("MANUFACTURER", "Xiaomi");
        set("BRAND", "Redmi");
        set("MODEL", "Redmi K60");
        set("DEVICE", "mondrian");
        set("PRODUCT", "mondrian");
        set("BOARD", "kalama");
        set("HARDWARE", "qcom");
        set("BOOTLOADER", "unknown");
        set("DISPLAY", "TKQ1.221114.001");
        set("FINGERPRINT", "Redmi/mondrian/mondrian:13/TKQ1.221114.001/V14.0.6.0.TMNCNXM:user/release-keys");
        set("TAGS", "release-keys");
        set("TYPE", "user");
        set("HOST", "abfarm-release-build-01");
        set("USER", "builder");
        set("ID", "TKQ1.221114.001");
        set("SOC_MANUFACTURER", "Qualcomm");
        set("SOC_MODEL", "SM8475");
    }

    private static void set(String field, String value) {
        // Build 的字段是 public static final String。ART 下它不是编译期常量，
        // 所以既不会被内联、也能被反射改；但 Field.set 必须先 setAccessible，
        // 直接走 XposedHelpers.setStaticField 在部分 ROM 上会静默失败，
        // 所以这里先试反射这一条更可靠的路。
        try {
            java.lang.reflect.Field f = Build.class.getDeclaredField(field);
            f.setAccessible(true);
            f.set(null, value);
            return;
        } catch (Throwable ignored) { }
        try {
            XposedHelpers.setStaticField(Build.class, field, value);
        } catch (Throwable t) {
            // 部分字段在不同 API 上不存在（SOC_* 是 31+），忽略即可
        }
    }

    /** 屏蔽 qemu / vbox / microvirt 的系统属性。 */
    private static void spoofProps() {
        Class<?> sp;
        try {
            sp = XposedHelpers.findClass("android.os.SystemProperties", null);
        } catch (Throwable t) {
            return;
        }
        XC_MethodHook clear = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (p.args == null || p.args.length < 1) return;
                Object k = p.args[0];
                if (!(k instanceof String)) return;
                if (VM_PROPS.contains(k)) p.setResult("");
            }
        };
        try {
            XposedHelpers.findAndHookMethod(sp, "get", String.class, clear);
        } catch (Throwable ignored) { }
        try {
            XposedHelpers.findAndHookMethod(sp, "get", String.class, String.class, clear);
        } catch (Throwable ignored) { }
        try {
            XposedHelpers.findAndHookMethod(sp, "getInt", String.class, int.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            if (p.args == null || p.args.length < 1) return;
                            Object k = p.args[0];
                            if (k instanceof String && VM_PROPS.contains(k)) p.setResult(Integer.valueOf(0));
                        }
                    });
        } catch (Throwable ignored) { }
    }

    /** 让虚拟机专属文件「不存在」。 */
    private static void spoofFiles() {
        try {
            XposedHelpers.findAndHookMethod(File.class, "exists", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object r = p.result;
                    if (!(r instanceof Boolean) || !((Boolean) r).booleanValue()) return;
                    try {
                        File f = (File) p.thisObject;
                        if (f == null) return;
                        if (VM_FILES.contains(f.getPath())) p.setResult(Boolean.FALSE);
                    } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] File.exists hook skipped: " + t.getMessage());
        }
    }

    /**
     * 伪造运营商与设备标识。
     *
     * 真机上 IMEI 一定非空；虚拟机里通常返回 null 或 ""，这是最硬的模拟器特征之一。
     * 用 Android ID 派生稳定值，保证同一个虚拟机每次启动看到的是同一台「手机」
     * （每次变反倒更像作弊工具）。
     */
    private static void spoofTelephony(final XC_LoadPackage.LoadPackageParam lp) {
        String seed = "runpilot-vm";
        try {
            Object v = XposedHelpers.callStaticMethod(
                    XposedHelpers.findClass("android.provider.Settings$Secure", null),
                    "getString",
                    XposedHelpers.callStaticMethod(
                            XposedHelpers.findClass("android.app.ActivityThread", null),
                            "currentApplication"),
                    "android_id");
            if (v instanceof String) seed = (String) v;
        } catch (Throwable ignored) { }

        final String imei = luhnImei(seed);
        final String imsi = "46000" + digits(seed, 10);

        XC_MethodHook idHook = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                Object r = p.result;
                if (r == null || "".equals(r) || "unknown".equals(r)) p.setResult(imei);
            }
        };
        Class<?> tm;
        try {
            tm = XposedHelpers.findClass("android.telephony.TelephonyManager", null);
        } catch (Throwable t) {
            return;
        }
        String[] idMethods = {"getDeviceId", "getImei", "getMeid"};
        for (String m : idMethods) {
            try {
                XposedHelpers.findAndHookMethod(tm, m, idHook);
            } catch (Throwable ignored) { }
        }
        try {
            XposedHelpers.findAndHookMethod(tm, "getSubscriberId", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object r = p.result;
                    if (r == null || "".equals(r)) p.setResult(imsi);
                }
            });
        } catch (Throwable ignored) { }
        try {
            XposedHelpers.findAndHookMethod(tm, "getLine1Number", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object r = p.result;
                    if (r == null || "".equals(r)) p.setResult("+8613800138000");
                }
            });
        } catch (Throwable ignored) { }
        try {
            XposedHelpers.findAndHookMethod(tm, "getSimOperatorName", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object r = p.result;
                    if (r == null || "".equals(r)) p.setResult("CMCC");
                }
            });
        } catch (Throwable ignored) { }
        try {
            XposedHelpers.findAndHookMethod(tm, "getNetworkOperatorName", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object r = p.result;
                    if (r == null || "".equals(r)) p.setResult("CHINA MOBILE");
                }
            });
        } catch (Throwable ignored) { }
        try {
            XposedHelpers.findAndHookMethod(tm, "getSimState", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object r = p.result;
                    if (r instanceof Integer && ((Integer) r).intValue() == 1) {
                        p.setResult(Integer.valueOf(5)); // READY
                    }
                }
            });
        } catch (Throwable ignored) { }
    }

    /** 由种子派生 15 位合法 IMEI（带 Luhn 校验位）。 */
    private static String luhnImei(String seed) {
        String body = "86" + digits(seed, 12); // 14 位（TAC 部分用 86 开头）
        int sum = 0;
        for (int i = 0; i < body.length(); i++) {
            int d = body.charAt(i) - '0';
            if (i % 2 == 0) {
                d *= 2;
                if (d > 9) d -= 9;
            }
            sum += d;
        }
        int check = (10 - (sum % 10)) % 10;
        return body + check;
    }

    /** 从字符串稳定抽出 n 位数字。 */
    private static String digits(String seed, int n) {
        StringBuilder sb = new StringBuilder();
        long h = 0x811c9dc5L;
        for (int i = 0; sb.length() < n; i++) {
            char c = i < seed.length() ? seed.charAt(i) : (char) ('a' + (i % 26));
            h = (h ^ c) * 0x01000193L;
            int d = (int) (Math.abs(h) % 10);
            sb.append((char) ('0' + d));
        }
        return sb.toString();
    }
}
