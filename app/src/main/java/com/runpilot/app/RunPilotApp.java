package com.runpilot.app;

import android.app.Application;

/**
 * 全局崩溃捕获：闪退时把堆栈落盘，用户可在引导页导出诊断日志。
 *
 * v3.10：除了落盘，还要在崩溃后自动打开「安全模式」——
 * 下一启动时跳过无障碍自动点击链、跳过自动拉起乐跑，先进到一个能用的主界面，
 * 让用户有机会导出日志。否则「一开就闪退」会形成死循环，永远拿不到日志。
 */
public class RunPilotApp extends Application {
    public static final String PREF_SAFE = "runpilot_safe";
    public static final String KEY_SAFE_MODE = "safe_mode";

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            final Thread.UncaughtExceptionHandler def = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override
                public void uncaughtException(Thread t, Throwable e) {
                    try {
                        getSharedPreferences(PREF_SAFE, MODE_PRIVATE)
                                .edit().putBoolean(KEY_SAFE_MODE, true).commit();
                        CrashLog.saveCrash(getApplicationContext(), e);
                    } catch (Throwable ignored) { }
                    if (def != null) {
                        def.uncaughtException(t, e);
                    } else {
                        android.os.Process.killProcess(android.os.Process.myPid());
                        System.exit(2);
                    }
                }
            });
        } catch (Throwable ignored) { }
    }

    public static boolean safeMode(android.content.Context ctx) {
        try {
            return ctx.getSharedPreferences(PREF_SAFE, MODE_PRIVATE)
                    .getBoolean(KEY_SAFE_MODE, false);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void clearSafeMode(android.content.Context ctx) {
        try {
            ctx.getSharedPreferences(PREF_SAFE, MODE_PRIVATE)
                    .edit().putBoolean(KEY_SAFE_MODE, false).apply();
        } catch (Throwable ignored) { }
    }
}
