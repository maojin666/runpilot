package com.runpilot.app;

import android.provider.Settings;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.security.MessageDigest;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 设备指纹伪装（仅微信进程，配置驱动，默认关闭）。
 *
 * 为什么要默认关闭：
 *   如果这个微信账号本来就在这台真机上使用，改 IMEI/Android ID 会被服务端判成
 *   「换设备登录」——那不是降风险，而是直接制造风控事件。设备指纹伪装只在
 *   「新号 / 多号 / 容器克隆」场景才有意义，所以必须由用户显式开启。
 *
 * 能覆盖的部分：
 *   客户端通过标准 Android API 上报的 IMEI / MEID / IMSI / Android ID / MAC / Serial。
 *   这些值由 seed 稳定派生（同一 seed 每次读到的值完全一致，不会每次变），
 *   避免「一会一个值」这种比不改还像假的特征。
 *
 * 覆盖不到的部分（仍是硬边界）：
 *   - so 层自己读 /dev/ 或通过 syscall 拿硬件标识；
 *   - IP 属地、基站、Wi-Fi 扫描结果等网络侧指纹；
 *   - 服务端对账号历史行为的长期画像。
 *
 * 配置：/sdcard/Download/runpilot_device.json
 *   {"enabled":true,"seed":"你的固定种子","imei":"可选指定","androidId":"可选指定"}
 *   seed 相同 → 派生值相同；不填 seed 时用固定派生（仍稳定，但不同安装间可能相同）。
 */
public final class DeviceFingerprint {

    public static final String[] CONFIG_PATHS = new String[]{
            "/sdcard/Download/runpilot_device.json",
            "/sdcard/runpilot_device.json"
    };

    private static final Object LOCK = new Object();

    private static volatile boolean enabled = false;
    private static volatile long configMtime = -1L;
    private static volatile long lastCheckMs = 0L;

    private static volatile String imei = null;
    private static volatile String imei2 = null;
    private static volatile String meid = null;
    private static volatile String imsi = null;
    private static volatile String androidId = null;
    private static volatile String mac = null;
    private static volatile String serial = null;

    private DeviceFingerprint() { }

    /**
     * App 配置端写入设备指纹开关（与 hook 端同一文件，跨进程共享）。
     * seed 留空时用一个基于时间的默认值，保证每次「开启」有稳定种子。
     */
    public static boolean writeConfig(boolean enabled, String seed) {
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("enabled", enabled);
            o.put("seed", (seed == null || seed.trim().length() == 0)
                    ? "runpilot-" + System.currentTimeMillis() : seed.trim());
            String text = o.toString();
            boolean any = false;
            for (String p : CONFIG_PATHS) {
                try {
                    File f = new File(p);
                    File parent = f.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    java.io.FileOutputStream out = new java.io.FileOutputStream(f, false);
                    try {
                        out.write(text.getBytes("UTF-8"));
                        out.flush();
                        any = true;
                    } finally {
                        out.close();
                    }
                } catch (Throwable ignored) { }
            }
            synchronized (LOCK) { configMtime = -1L; } // 强制 hook 端下次重载
            return any;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 供 UI 显示当前是否已启用（读配置文件，不改状态）。 */
    public static boolean isEnabled() { reload(); return enabled; }

    /** hook 层每次读标识前调用，轻量检查配置（400ms 一次 stat）。 */
    private static boolean active() {
        long now = System.currentTimeMillis();
        if (now - lastCheckMs > 400L) {
            lastCheckMs = now;
            reload();
        }
        return enabled;
    }

    private static void reload() {
        File found = null;
        for (String p : CONFIG_PATHS) {
            File f = new File(p);
            try {
                if (f.exists()) { found = f; break; }
            } catch (Throwable ignored) { }
        }
        if (found == null) {
            synchronized (LOCK) { enabled = false; }
            return;
        }
        long mt = found.lastModified();
        if (mt == configMtime) return;
        configMtime = mt;

        String text = read(found);
        if (text == null || text.length() == 0) {
            synchronized (LOCK) { enabled = false; }
            return;
        }
        try {
            org.json.JSONObject o = new org.json.JSONObject(text);
            boolean on = o.optBoolean("enabled", false);
            if (!on) {
                synchronized (LOCK) { enabled = false; }
                return;
            }
            String seed = o.optString("seed", "runpilot-stable-device");
            if (seed == null || seed.length() == 0) seed = "runpilot-stable-device";

            String sImei = o.optString("imei", null);
            String sAndroidId = o.optString("androidId", null);
            String sMac = o.optString("mac", null);

            synchronized (LOCK) {
                imei = valid(sImei) ? sImei : luhnImei(digits(seed + "|imei", 14));
                imei2 = luhnImei(digits(seed + "|imei2", 14));
                meid = digits(seed + "|meid", 14);
                imsi = digits(seed + "|imsi", 15);
                androidId = valid(sAndroidId) ? sAndroidId : hex(seed + "|aid", 16);
                mac = valid(sMac) ? normalizeMac(sMac) : fakeMac(seed);
                serial = hex(seed + "|serial", 8).toUpperCase();
                enabled = true;
            }
        } catch (Throwable t) {
            synchronized (LOCK) { enabled = false; }
        }
    }

    public static void install(XC_LoadPackage.LoadPackageParam lp) {
        // TelephonyManager：IMEI / MEID / IMSI / 序列号
        Class<?> tm = null;
        try {
            tm = XposedHelpers.findClass("android.telephony.TelephonyManager", lp.classLoader);
        } catch (Throwable ignored) { }
        if (tm != null) {
            hookReturn(tm, "getDeviceId", new Val() { public String get() { return imei; } });
            hookReturn(tm, "getDeviceId", new Val() { public String get() { return imei; } }, int.class);
            hookReturn(tm, "getImei", new Val() { public String get() { return imei; } });
            hookReturn(tm, "getImei", new Val() { public String get() { return imei2; } }, int.class);
            hookReturn(tm, "getMeid", new Val() { public String get() { return meid; } });
            hookReturn(tm, "getMeid", new Val() { public String get() { return meid; } }, int.class);
            hookReturn(tm, "getSubscriberId", new Val() { public String get() { return imsi; } });
            hookReturn(tm, "getSimSerialNumber", new Val() { public String get() { return digits(imei, 19); } });
        }

        // Settings.Secure.getString(ANDROID_ID)
        try {
            XposedHelpers.findAndHookMethod(Settings.Secure.class, "getString",
                    android.content.ContentResolver.class, String.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            if (!active()) return;
                            String key = (String) p.args[1];
                            if (Settings.Secure.ANDROID_ID.equals(key)) {
                                p.setResult(androidId);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] androidId hook skipped: " + t.getMessage());
        }

        // Serial：本 hook 是唯一的 getSerial 处理点（WechatAntiDetect 已移除重复的）。
        // 未启用时返回 unknown 保持原有的序列号隐藏；启用时返回稳定伪值。
        try {
            XposedHelpers.findAndHookMethod(android.os.Build.class, "getSerial",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            if (active()) {
                                p.setResult(serial);
                            } else {
                                p.setResult("unknown");
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] serial hook skipped: " + t.getMessage());
        }

        // MAC：WifiInfo / BluetoothAdapter
        try {
            XposedHelpers.findAndHookMethod("android.net.wifi.WifiInfo", lp.classLoader,
                    "getMacAddress", new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            if (active()) p.setResult(mac);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] wifi mac hook skipped: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod("android.bluetooth.BluetoothAdapter", lp.classLoader,
                    "getAddress", new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            if (active()) p.setResult(mac);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] bt mac hook skipped: " + t.getMessage());
        }

        XposedBridge.log("[RunPilot] device fingerprint hooks installed (default off)");
    }

    private interface Val { String get(); }

    private static void hookReturn(Class<?> clazz, String method, final Val val, Object... extra) {
        final Object[] params = new Object[extra.length + 1];
        System.arraycopy(extra, 0, params, 0, extra.length);
        params[extra.length] = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (!active()) return;
                String v = val.get();
                if (v != null) p.setResult(v);
            }
        };
        try {
            XposedHelpers.findAndHookMethod(clazz, method, params);
        } catch (Throwable t) {
            XposedBridge.log("[RunPilot] fp " + method + " hook skipped: " + t.getMessage());
        }
    }

    // ---------------- 稳定派生工具 ----------------

    private static String sha256(String s) {
        try {
            byte[] b = MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(b.length * 2);
            for (byte x : b) sb.append(String.format("%02x", x & 0xff));
            return sb.toString();
        } catch (Throwable t) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /** 稳定派生纯数字串，首位保证 1~9。 */
    private static String digits(String seed, int len) {
        String h = sha256(seed);
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            int off = (i % 16) * 2;
            if (off + 1 >= h.length()) off = 0;
            int d = Character.digit(h.charAt(off), 16);
            if (d < 0) d = i % 10;
            if (i == 0) d = 1 + (d % 9);
            sb.append(d);
        }
        return sb.toString();
    }

    /** 稳定派生十六进制串。 */
    private static String hex(String seed, int len) {
        String h = sha256(seed) + sha256(seed + "#2");
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            int off = (i * 3) % h.length();
            char c = h.charAt(off);
            sb.append(Character.isLetterOrDigit(c) ? c : '0');
        }
        return sb.toString();
    }

    /** IMEI 最后一位是 Luhn 校验位，做成合规的 15 位串。 */
    private static String luhnImei(String first14) {
        String base = first14.length() >= 14 ? first14.substring(0, 14) : digits(first14, 14);
        int sum = 0;
        for (int i = 0; i < 14; i++) {
            int d = Character.digit(base.charAt(i), 10);
            if ((i % 2) == 1) { d *= 2; if (d > 9) d -= 9; }
            sum += d;
        }
        int check = (10 - (sum % 10)) % 10;
        return base + check;
    }

    /** MAC：避开组播位与私有位，取一个像厂商 OUI 的稳定前缀。 */
    private static String fakeMac(String seed) {
        String h = sha256(seed + "|mac");
        String[] parts = new String[6];
        int b0 = Integer.parseInt(h.substring(0, 2), 16) & 0xFE; // 单播
        int b1 = Integer.parseInt(h.substring(2, 4), 16) & 0xFE; // 非私有
        int b2 = Integer.parseInt(h.substring(4, 6), 16);
        parts[0] = String.format("%02x", b0);
        parts[1] = String.format("%02x", b1);
        parts[2] = String.format("%02x", b2);
        for (int i = 3; i < 6; i++) {
            parts[i] = h.substring(i * 2, i * 2 + 2);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            if (i > 0) sb.append(':');
            sb.append(parts[i]);
        }
        return sb.toString();
    }

    private static String normalizeMac(String s) {
        String m = s.trim().replace("-", ":");
        return m.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}") ? m.toLowerCase() : mac;
    }

    private static boolean valid(String s) {
        return s != null && s.trim().length() > 0;
    }

    private static String read(File f) {
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader(f));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            return sb.toString();
        } catch (Throwable t) {
            return null;
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignored) { }
        }
    }
}
