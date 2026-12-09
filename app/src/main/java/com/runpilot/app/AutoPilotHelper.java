package com.runpilot.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.Settings;
import android.text.TextUtils;

/**
 * 全自动流程的 App 侧控制器。
 *
 * 无障碍服务本身不能自己启动，也不能自己打开 —— Android 的安全模型要求用户
 * 在系统设置里手动勾选一次。所以这里把「用户要做的手动动作」压到唯一一步：
 * 跳到无障碍设置页，勾上「步道智跑」；勾完回来，剩下的都由 AutoActivateService 接管。
 */
public final class AutoPilotHelper {

    /** 用户给的 VMOS Pro 获取入口（免费云游戏页里有网盘）。 */
    public static final String VMOS_URL = "https://pan.huang1111.cn/s/Nka19s1";
    public static final String VMOS_URL_ALT = "https://pan.huang1111.cn/s/P6yQySm";

    private AutoPilotHelper() { }

    /** 无障碍服务是否已经在系统里被勾选。 */
    public static boolean accessibilityOn(Context ctx) {
        try {
            String enabled = Settings.Secure.getString(
                    ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(enabled)) return false;
            String self = ctx.getPackageName() + "/" + AutoActivateService.class.getName();
            String selfShort = ctx.getPackageName() + "/.AutoActivateService";
            return enabled.contains(self) || enabled.contains(selfShort)
                    || enabled.contains(ctx.getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    /** 服务进程是否真的连上了（比上面的设置检查更准）。 */
    public static boolean connected() {
        return AutoActivateService.connected();
    }

    /** 跳系统无障碍设置页。 */
    public static void openAccessibilitySettings(Context ctx) {
        try {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            try {
                Intent i = new Intent(Settings.ACTION_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
            } catch (Throwable ignored) { }
        }
    }

    /** 启动全自动（mode = MODE_GENERAL / MODE_FRAMEWORK）。 */
    public static void start(Context ctx, int mode) {
        SharedPreferences sp = ctx.getSharedPreferences(AutoActivateService.PREFS, Context.MODE_PRIVATE);
        sp.edit()
                .putBoolean(AutoActivateService.KEY_ACTIVE, true)
                .putInt(AutoActivateService.KEY_MODE, mode)
                .putString(AutoActivateService.KEY_LOG, "")
                .apply();
    }

    public static void stop(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(AutoActivateService.PREFS, Context.MODE_PRIVATE);
        sp.edit().putBoolean(AutoActivateService.KEY_ACTIVE, false).apply();
    }

    public static boolean running(Context ctx) {
        return ctx.getSharedPreferences(AutoActivateService.PREFS, Context.MODE_PRIVATE)
                .getBoolean(AutoActivateService.KEY_ACTIVE, false);
    }

    public static String log(Context ctx) {
        return ctx.getSharedPreferences(AutoActivateService.PREFS, Context.MODE_PRIVATE)
                .getString(AutoActivateService.KEY_LOG, "");
    }

    public static String status(Context ctx) {
        return ctx.getSharedPreferences(AutoActivateService.PREFS, Context.MODE_PRIVATE)
                .getString(AutoActivateService.KEY_STAT, "");
    }

    /** 是否已经打开「授权链」（自动把必要权限全点掉）。 */
    public static boolean setupOn(Context ctx) {
        return ctx.getSharedPreferences(AutoActivateService.PREFS, Context.MODE_PRIVATE)
                .getBoolean(AutoActivateService.KEY_SETUP, false);
    }

    public static void setSetup(Context ctx, boolean on) {
        ctx.getSharedPreferences(AutoActivateService.PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(AutoActivateService.KEY_SETUP, on).apply();
    }

    /**
     * 宿主 VMOS 包名。
     *
     * 注意：助手装在虚拟机内部时，这个检测**必然返回 null** ——
     * 虚拟机是独立系统，看不到宿主的包。旧版拿它当「装错了」的判据，是误报。
     * 现在只用于真机场景（真机上也装了 VMOS，想从这里拉起它），
     * 界面文案改由 EnvProbe.describe() 表达「在不在虚拟机里」。结果缓存，
     * 避免 autoTick 每 1.5 秒查三次 PackageManager。
     */
    private static String vmosCache;
    private static boolean vmosCached;

    public static String vmosPackage(Context ctx) {
        if (vmosCached) return vmosCache;
        String[] pkgs = {"com.vmos.pro", "com.vmos.app", "com.vmos.glb"};
        for (String p : pkgs) {
            try {
                ctx.getPackageManager().getPackageInfo(p, 0);
                vmosCache = p;
                vmosCached = true;
                return p;
            } catch (Throwable ignored) { }
        }
        vmosCache = null;
        vmosCached = true;
        return null;
    }

    public static void openVmosUrl(Context ctx) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(VMOS_URL));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable ignored) { }
    }

    /** 直接拉起已安装的 VMOS Pro。 */
    public static boolean launchVmos(Context ctx) {
        String pkg = vmosPackage(ctx);
        if (pkg == null) return false;
        Intent i = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) return false;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            ctx.startActivity(i);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 直接跳到无障碍设置里「本服务」的详情页。
     * 部分 ROM（含 VMOS 的 7.1 镜像）没有这个 action，失败要让调用方兜底跳列表页。
     */
    public static boolean openServiceDetail(Context ctx) {
        try {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            ComponentName cn = new ComponentName(ctx.getPackageName(),
                    AutoActivateService.class.getName());
            i.putExtra(":settings:fragment_args_key", cn.flattenToString());
            i.putExtra(":settings:show_fragment_args", cn.flattenToString());
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
