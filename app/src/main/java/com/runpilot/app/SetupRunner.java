package com.runpilot.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

/**
 * 「必要权限一键准备」状态机。
 *
 * 用户诉求原话：开了无障碍之后，剩下的权限不要再自己一个个手动点。
 *
 * 做法：把 6 项必要权限拆成按顺序检查的步骤。
 * 每次回到本页面（onResume）就检查当前这一步满不满足：
 *   满足 → 自动推进到下一步并立刻跳转
 *   不满足 → 跳该步对应的系统页面，无障碍服务在那一页自动把开关点掉并返回
 *
 * 为什么不用「一次性跳完」：Android 不允许后台连续起多个设置页，
 * 而且跳转会被系统覆盖，必须等用户返回再进下一步。
 * 这个循环看起来慢，但每一步都可验证，不会出现「跳了但没生效」。
 *
 * 防死循环：同一步最多尝试 3 次跳转，超过就标记 skip，不再纠缠。
 */
public final class SetupRunner {

    private static final String PREFS = "runpilot_setup";
    public static final int STEPS = 6;

    private SetupRunner() { }

    /** 第 0 步：精确定位权限。 */
    public static boolean stepLocationPerm(Context ctx) {
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 第 1 步：后台定位（Android 10+ 才有这个独立权限）。 */
    public static boolean stepBackground(Context ctx) {
        if (Build.VERSION.SDK_INT < 29) return true;
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 第 2 步：系统定位总开关打开。 */
    public static boolean stepLocationOn(Context ctx) {
        return LocationGate.ready(ctx);
    }

    /** 第 3 步：允许安装未知来源（Android 8+）。 */
    public static boolean stepUnknownSource(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return true;
        try {
            return ctx.getPackageManager().canRequestPackageInstalls();
        } catch (Throwable t) {
            return true;
        }
    }

    /** 第 4 步：加入电池优化白名单（否则后台注入会被冻结）。 */
    public static boolean stepBattery(Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
        } catch (Throwable t) {
            return true;
        }
    }

    /** 第 5 步：模拟位置授权（root 下已经自动开掉了，无 root 要靠开发者选项）。 */
    public static boolean stepMockLocation(Context ctx) {
        return MockGate.allowed(ctx);
    }

    public static boolean satisfied(Context ctx, int step) {
        try {
            switch (step) {
                case 0: return stepLocationPerm(ctx);
                case 1: return stepBackground(ctx);
                case 2: return stepLocationOn(ctx);
                case 3: return stepUnknownSource(ctx);
                case 4: return stepBattery(ctx);
                case 5: return stepMockLocation(ctx);
                default: return true;
            }
        } catch (Throwable t) {
            return true;
        }
    }

    /** 当前第一个未满足的步骤；全部满足返回 -1。 */
    public static int pending(Context ctx) {
        for (int i = 0; i < STEPS; i++) {
            if (!satisfied(ctx, i) && !isSkipped(ctx, i)) return i;
        }
        return -1;
    }

    /** 已完成数量，用于首页进度显示。 */
    public static int doneCount(Context ctx) {
        int n = 0;
        for (int i = 0; i < STEPS; i++) {
            if (satisfied(ctx, i) || isSkipped(ctx, i)) n++;
        }
        return n;
    }

    public static String label(int step) {
        switch (step) {
            case 0: return "定位权限（精确位置）";
            case 1: return "后台定位权限";
            case 2: return "系统定位开关";
            case 3: return "允许安装应用";
            case 4: return "后台不被冻结";
            case 5: return "模拟位置授权";
            default: return "完成";
        }
    }

    /**
     * 跳到该步对应的系统页面。
     * 第 0/1 步走的是运行时权限弹窗，必须由 Activity 发起，所以这里返回 false 交给调用方。
     */
    public static boolean open(Activity act, int step) {
        try {
            switch (step) {
                case 0:
                case 1:
                    return false;   // 由 MainActivity.requestPermissions 处理
                case 2:
                    toSettings(act, Settings.ACTION_LOCATION_SOURCE_SETTINGS);
                    return true;
                case 3: {
                    Intent i = new Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + act.getPackageName()));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    act.startActivity(i);
                    return true;
                }
                case 4: {
                    Intent i = new Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + act.getPackageName()));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    act.startActivity(i);
                    return true;
                }
                case 5: {
                    // 【v3.5 修正】这一步原来在主线程连跑 6 条 su，VMOS 下每条 1.2 秒
                    // 超时上限 → 最坏卡 7 秒。改为后台线程执行完再回主线程刷新界面。
                    // hasRoot() 有缓存，这里只判断一次，真正慢的是 grantAll 的 6 条命令。
                    if (RootHelper.hasRoot()) {
                        final String self = act.getPackageName();
                        new Thread(new Runnable() {
                            @Override public void run() {
                                RootHelper.grantAll(self);
                                // 授权结果变了，立刻作废 MockGate 的 8 秒缓存，
                                // 否则界面要等 8 秒才反映「已授权」，看着像没生效。
                                MockGate.invalidate();
                                act.runOnUiThread(new Runnable() {
                                    @Override public void run() {
                                        try {
                                            android.widget.Toast.makeText(act,
                                                    "已通过 root 打开模拟位置授权",
                                                    android.widget.Toast.LENGTH_SHORT).show();
                                        } catch (Throwable ignored) { }
                                    }
                                });
                            }
                        }, "runpilot-setup-root").start();
                        return true;
                    }
                    toSettings(act, Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
                    return true;
                }
                default:
                    return false;
            }
        } catch (Throwable t) {
            return false;
        }
    }

    private static void toSettings(Activity act, String action) {
        Intent i = new Intent(action);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        act.startActivity(i);
    }

    // ---------------- 防死循环 ----------------

    /** 记录一次跳转尝试；超过 3 次就 skip 掉这一步。 */
    public static void noteAttempt(Context ctx, int step) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String key = "try_" + step;
            int n = sp.getInt(key, 0) + 1;
            sp.edit().putInt(key, n)
                    .putBoolean("skip_" + step, n >= 3)
                    .apply();
        } catch (Throwable ignored) { }
    }

    public static boolean isSkipped(Context ctx, int step) {
        try {
            return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getBoolean("skip_" + step, false);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 「重新走一遍」时清空所有尝试记录。 */
    public static void reset(Context ctx) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply();
        } catch (Throwable ignored) { }
    }
}
