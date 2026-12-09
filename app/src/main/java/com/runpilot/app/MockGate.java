package com.runpilot.app;

import android.app.Activity;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Criteria;
import android.location.LocationManager;
import android.os.Build;
import android.os.Process;
import android.provider.Settings;

/**
 * 「模拟位置信息应用」授权闸门。
 *
 * 这是整条注入链上唯一真正卡死用户的环节，也是最容易被忽略的一步：
 * 没有在「开发者选项 → 选择模拟位置信息应用」里选中本应用，
 * LocationManager.addTestProvider / setTestProviderLocation 会直接抛
 * SecurityException，注入从未发生，乐跑拿到的仍是真实 GPS。
 *
 * 所以这里做三件事：
 *   1. 用 AppOpsManager 读 OP_MOCK_LOCATION 的授权态（比 try-catch 探针更准）；
 *   2. 用一个临时 provider 做真实探针（兜底，能发现 OEM 改过 AppOps 的情况）；
 *   3. 给出一步跳转 —— 不同 ROM 的入口不一样，逐个兜底。
 */
public final class MockGate {

    private static final String OP_STR = AppOpsManager.OPSTR_MOCK_LOCATION;
    /** 探针 provider 名字，用完立刻移除，不会残留在系统里。 */
    private static final String PROBE = "runpilot_probe";

    private MockGate() { }

    /** AppOps 层面的授权结果。0=未授权 1=已授权 -1=查不到（老系统/被定制）。 */
    public static int appOpsState(Context ctx) {
        if (Build.VERSION.SDK_INT < 23) return 1;   // 6.0 以下走 Settings.Secure，不阻塞
        try {
            AppOpsManager aom = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
            if (aom == null) return -1;
            int mode;
            if (Build.VERSION.SDK_INT >= 29) {
                mode = aom.unsafeCheckOpNoThrow(OP_STR, Process.myUid(), ctx.getPackageName());
            } else {
                mode = aom.checkOpNoThrow(OP_STR, Process.myUid(), ctx.getPackageName());
            }
            if (mode == AppOpsManager.MODE_ALLOWED) return 1;
            if (mode == AppOpsManager.MODE_DEFAULT || mode == AppOpsManager.MODE_ERRORED
                    || mode == AppOpsManager.MODE_IGNORED) return 0;
            return -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * 真实探针：注册再移除一个临时 provider。
     * 未授权时这里必然抛 SecurityException —— 这是最硬的一条判据。
     */
    public static boolean probe(Context ctx) {
        try {
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return false;
            try { lm.removeTestProvider(PROBE); } catch (Throwable ignored) { }
            lm.addTestProvider(PROBE, false, false, false, false,
                    true, true, true, Criteria.POWER_LOW, Criteria.ACCURACY_FINE);
            try { lm.setTestProviderEnabled(PROBE, false); } catch (Throwable ignored) { }
            lm.removeTestProvider(PROBE);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 综合判断：AppOps 说允许 且 探针能过，才算真的能注入。
     *
     * 结果缓存 8 秒：这个判断会被首页 1.5 秒一次的刷新轮询到，
     * 而 probe() 每次都要走一遍 LocationManagerService 的 IPC 注册/移除，
     * 在 VMOS 里这种跨 binder 调用叠起来就是可感知的卡顿。
     */
    private static boolean allowedCache;
    private static long allowedAt;

    public static boolean allowed(Context ctx) {
        long now = System.currentTimeMillis();
        if (now - allowedAt < 8000) return allowedCache;
        boolean v = allowedNow(ctx);
        allowedCache = v;
        allowedAt = now;
        return v;
    }

    /** 强制重算（授权操作之后调用）。 */
    public static boolean allowedNow(Context ctx) {
        int ops = appOpsState(ctx);
        if (ops == 0) return false;
        return probe(ctx);
    }

    /** 授权状态变了要立刻作废缓存，否则界面会显示 8 秒前的旧结论。 */
    public static void invalidate() {
        allowedAt = 0;
    }

    /** 首页/自检卡片用的一句话结论。 */
    public static String describe(Context ctx) {
        int ops = appOpsState(ctx);
        boolean pr = probe(ctx);
        if (pr && ops != 0) return "✓ 已授权：本应用可以注入模拟位置";
        if (!pr && ops == 0) return "✗ 未授权：请到「开发者选项 → 选择模拟位置信息应用」勾选「步道智跑」";
        if (!pr) return "✗ 探针失败：系统拒绝了 test provider（部分 ROM 需要重启一次开发者选项）";
        return "! AppOps 未明确，但探针可用，可继续尝试";
    }

    /**
     * 跳「开发者选项」。优先直接跳「选择模拟位置信息应用」的 Activity，
     * 失败再跳开发者选项根页，再失败跳应用详情。
     */
    public static void openMockSettings(Activity a) {
        String[][] candidates = new String[][]{
                {"com.android.settings", "com.android.settings.development.DevelopmentSettingsDashboardActivity"},
                {"com.android.settings", "com.android.settings.development.DevelopmentSettingsActivity"},
                {"com.android.settings", "com.android.settings.Settings$DevelopmentSettingsDashboardActivity"},
        };
        for (String[] c : candidates) {
            try {
                Intent i = new Intent();
                i.setClassName(c[0], c[1]);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                a.startActivity(i);
                return;
            } catch (Throwable ignored) { }
        }
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            a.startActivity(i);
            return;
        } catch (Throwable ignored) { }
        openAppDetails(a, a.getPackageName());
    }

    public static void openAppDetails(Activity a, String pkg) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(android.net.Uri.parse("package:" + pkg));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            a.startActivity(i);
        } catch (Throwable ignored) { }
    }

    /** 有 root 时一条命令搞定，省得用户翻菜单。必须在子线程调用。 */
    public static boolean grantByRoot() {
        String[] cmds = new String[]{
                "su -c appops set com.runpilot.app android:mock_location allow",
                "su -c pm grant com.runpilot.app android.permission.ACCESS_MOCK_LOCATION",
        };
        boolean any = false;
        for (String c : cmds) {
            java.lang.Process p = null;
            try {
                p = Runtime.getRuntime().exec(new String[]{"su", "-c", c.substring(3)});
                p.waitFor();
                if (p.exitValue() == 0) any = true;
            } catch (Throwable ignored) {
            } finally {
                if (p != null) try { p.destroy(); } catch (Throwable ignored) { }
            }
        }
        return any;
    }

    /** 目标 App 是否装了。 */
    public static boolean installed(Context ctx, String pkg) {
        try {
            ctx.getPackageManager().getApplicationInfo(pkg, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 拉起目标 App 的主界面。 */
    public static boolean launch(Context ctx, String pkg) {
        try {
            Intent i = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (i == null) return false;
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            ctx.startActivity(i);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean hasFineLocation(Context ctx) {
        try {
            return ctx.checkPermission(android.Manifest.permission.ACCESS_FINE_LOCATION,
                    Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }
}
