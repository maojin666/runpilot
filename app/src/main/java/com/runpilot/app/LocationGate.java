package com.runpilot.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.location.LocationManager;
import android.os.Build;
import android.provider.Settings;

/**
 * 系统定位开关状态检查。
 *
 * 为什么需要这个类：步道乐跑底层是高德定位 SDK（地图右下角「数据来源：高德地图」）。
 * 高德在 startLocation() 前会检查系统定位开关，一旦判定「关闭」就直接弹
 * 「系统检测到您关闭了GPS，为了定位更加精确，请重新打开GPS」，并且不再出点、
 * 不计里程、不认打卡点。这个判定发生在 native 定位引擎里，Xposed 的 Java hook
 * 拦不住它——所以必须真的把系统定位打开，再叠加 hook 才有意义。
 */
public final class LocationGate {

    private LocationGate() { }

    /** 定位总开关是否打开。 */
    public static boolean isEnabled(Context ctx) {
        try {
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return false;
            if (Build.VERSION.SDK_INT >= 28) {
                return lm.isLocationEnabled();
            }
            return lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                    || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        } catch (Throwable t) {
            return false;
        }
    }

    /** GPS provider 是否可用——乐跑「GPS信号弱」的直接依据。 */
    public static boolean hasGps(Context ctx) {
        try {
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            return lm != null && lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 定位模式：0 关闭 / 1 仅设备 / 2 仅网络 / 3 高精度。 */
    public static int mode(Context ctx) {
        try {
            return Settings.Secure.getInt(ctx.getContentResolver(),
                    Settings.Secure.LOCATION_MODE, 0);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 人类可读的定位状态，用于首页卡片。 */
    public static String describe(Context ctx) {
        if (!isEnabled(ctx)) return "已关闭（乐跑会直接拒绝定位）";
        if (!hasGps(ctx)) return "已开，但 GPS 未就绪";
        switch (mode(ctx)) {
            case 3:  return "高精度（正常）";
            case 2:  return "仅网络（建议改高精度）";
            case 1:  return "仅设备 GPS（正常）";
            default: return "已开启";
        }
    }

    /** 目标 App 是否已安装（依赖 Manifest 里的 <queries>，否则 Android 11+ 恒为 false）。 */
    public static boolean isInstalled(Context ctx, String pkg) {
        try {
            ctx.getPackageManager().getApplicationInfo(pkg, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 目标 App 是否拿到「精确位置」权限。
     * Android 12+ 默认只给「大致位置」，这时乐跑拿到的是模糊坐标，
     * 高德会以 errorCode 12/13 收场，界面同样提示信号弱/未开 GPS。
     */
    public static boolean targetHasFineLocation(Context ctx, String pkg) {
        try {
            return ctx.getPackageManager().checkPermission(
                    android.Manifest.permission.ACCESS_FINE_LOCATION, pkg)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 首页卡片用的完整描述（含目标 App 的精确位置权限）。 */
    public static String describeTarget(Context ctx, String pkg, String appLabel) {
        StringBuilder sb = new StringBuilder(describe(ctx));
        if (!isInstalled(ctx, pkg)) {
            sb.append("\n未检测到").append(appLabel).append("（").append(pkg).append("）");
        } else if (!targetHasFineLocation(ctx, pkg)) {
            sb.append("\n").append(appLabel).append(" 只拿到「大致位置」，需改成「精确位置」");
        }
        return sb.toString();
    }

    /** 是否已经达到乐跑可用的最低条件。 */
    public static boolean ready(Context ctx) {
        return isEnabled(ctx) && hasGps(ctx);
    }

    /** 完整就绪判断：系统定位 + GPS + （已安装时）目标 App 的精确位置权限。 */
    public static boolean readyFor(Context ctx, String pkg) {
        if (!ready(ctx)) return false;
        if (!isInstalled(ctx, pkg)) return true;
        return targetHasFineLocation(ctx, pkg);
    }

    /**
     * 有 root 时直接用 shell 打开高精度定位。
     * 必须放到后台线程调用（会 waitFor）。
     *
     * @return 是否至少有一条命令成功执行
     */
    public static boolean tryEnableByShell() {
        if (!hasRoot()) return false;
        String[][] cmds = new String[][]{
                {"su", "-c", "settings put secure location_mode 3"},
                {"su", "-c", "settings put secure location_providers_allowed +gps,+network"},
                {"su", "-c", "cmd location set-location-enabled true"},
        };
        boolean any = false;
        for (String[] c : cmds) {
            Process p = null;
            try {
                p = Runtime.getRuntime().exec(c);
                p.waitFor();
                if (p.exitValue() == 0) any = true;
            } catch (Throwable ignored) {
            } finally {
                if (p != null) try { p.destroy(); } catch (Throwable ignored) { }
            }
        }
        return any;
    }

    private static boolean hasRoot() {
        String[] paths = new String[]{"/system/bin/su", "/system/xbin/su", "/sbin/su"};
        for (String path : paths) {
            try {
                if (new java.io.File(path).exists()) return true;
            } catch (Throwable ignored) { }
        }
        return false;
    }

    /** 跳到系统「位置信息」页面，让用户手动打开高精度定位。 */
    public static void openSettings(Activity a) {
        try {
            Intent i = new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            a.startActivity(i);
            return;
        } catch (Throwable ignored) { }
        try {
            a.startActivity(new Intent(Settings.ACTION_SETTINGS));
        } catch (Throwable ignored) { }
    }

    /** 跳到目标 App 的权限页（改「大致位置」为「精确位置」）。 */
    public static void openAppDetails(Activity a, String pkg) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(android.net.Uri.parse("package:" + pkg));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            a.startActivity(i);
        } catch (Throwable ignored) { }
    }
}
