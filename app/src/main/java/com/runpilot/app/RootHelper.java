package com.runpilot.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;

/**
 * root 侧的一键授权通道（App 进程内执行，不依赖 Xposed）。
 *
 * 为什么需要它：
 *   即使有了 hook 框架，系统仍然会拦一层 ——「模拟位置信息应用」这个 appops 没开，
 *   addTestProvider() 直接抛 SecurityException，注入一帧都发不出去。
 *   而在 root 下这件事可以纯命令行完成，不需要用户去开发者选项里点来点去。
 *
 * 【v3.4 重要修正 · 卡顿根因】
 *   旧版 hasRoot() / lsposedState() 每次 onResume 都会重新 fork 一遍 su，
 *   单次探测最坏要跑 5 条 su × 6 秒超时 ≈ 20 秒以上。
 *   在 VMOS 里 su 还要经过 VMOS 自己的 root 守护进程，返回更慢，
 *   于是「点开 App 就卡住十几秒」——这正是用户反馈的卡顿。
 *
 *   现在改为：
 *     1) 超时 1200ms（su 正常都是毫秒级返回，等 6 秒毫无意义）；
 *     2) 结果内存缓存 + SharedPreferences 持久缓存，10 分钟内不再 fork；
 *     3) 用户手动点「重新检测」时用 invalidate() 强制刷新。
 */
public final class RootHelper {

    private static final String PREFS = "runpilot_root_cache";
    private static final long CACHE_TTL = 10 * 60 * 1000L;
    private static final long SU_TIMEOUT = 1200;

    private static Context appCtx;
    private static Boolean rootCache;
    private static String lspdCache;

    private RootHelper() { }

    /** 必须在启动时调一次，用于持久化缓存（避免每次冷启动都弹 su 授权框）。 */
    public static void init(Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
    }

    /** 清掉缓存，下次重新探测（用户点「重新检测」时调用）。 */
    public static void invalidate() {
        rootCache = null;
        lspdCache = null;
        try {
            if (appCtx != null) {
                appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply();
            }
        } catch (Throwable ignored) { }
    }

    /** 是否有可用的 root（su 能拿到 uid=0）。带缓存，不会反复弹授权框。 */
    public static boolean hasRoot() {
        if (rootCache != null) return rootCache.booleanValue();

        // 1) 持久缓存
        try {
            if (appCtx != null) {
                SharedPreferences sp = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                long at = sp.getLong("root_at", 0);
                if (at > 0 && System.currentTimeMillis() - at < CACHE_TTL) {
                    boolean v = sp.getBoolean("root_ok", false);
                    rootCache = Boolean.valueOf(v);
                    return v;
                }
            }
        } catch (Throwable ignored) { }

        // 2) 真实探测：id 一条就够，失败再试 echo（部分 su 只认 sh -c）
        boolean ok = false;
        try {
            String out = su("id");
            ok = out != null && out.contains("uid=0");
            if (!ok) {
                String out2 = su("echo ok");
                ok = out2 != null && out2.contains("ok");
            }
        } catch (Throwable ignored) { }

        rootCache = Boolean.valueOf(ok);
        try {
            if (appCtx != null) {
                appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putLong("root_at", System.currentTimeMillis())
                        .putBoolean("root_ok", ok)
                        .apply();
            }
        } catch (Throwable ignored) { }
        return ok;
    }

    /** 执行一条 root 命令并返回合并输出（失败返回空串，不抛异常）。 */
    public static String su(String cmd) {
        try {
            Process p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
            String out = readAll(p, SU_TIMEOUT);
            try { p.destroy(); } catch (Throwable ignored) { }
            return out == null ? "" : out;
        } catch (Throwable t) {
            return "";
        }
    }

    /** 给指定包开「模拟位置」权限。三种写法都试，覆盖各个 Android 版本。 */
    public static String grantMockLocation(String pkg) {
        StringBuilder sb = new StringBuilder();
        sb.append(exec("appops set " + pkg + " android:mock_location allow"));
        sb.append(exec("settings put secure mock_location 1"));
        return sb.toString().trim();
    }

    /** 强制打开系统定位 + 高精度模式。 */
    public static String forceLocationOn() {
        StringBuilder sb = new StringBuilder();
        sb.append(exec("settings put secure location_mode 3"));
        sb.append(exec("settings put secure location_providers_allowed +gps,+network"));
        sb.append(exec("cmd location set-location-enabled true"));
        sb.append(exec("settings put global location_mode 3"));
        return sb.toString().trim();
    }

    /** 一次搞定：模拟位置 + 定位开关（授权链里调用）。 */
    public static String grantAll(String pkg) {
        StringBuilder sb = new StringBuilder();
        sb.append(grantMockLocation(pkg));
        sb.append(forceLocationOn());
        return sb.toString().trim();
    }

    /** 查当前 appops 状态，用于界面显示「到底有没有授权成功」。 */
    public static String mockAppopsState(String pkg) {
        String out = su("appops get " + pkg + " android:mock_location");
        if (out == null) return "unknown";
        out = out.trim();
        if (out.contains("allow")) return "allow";
        if (out.contains("deny")) return "deny";
        if (out.contains("ignore")) return "ignore";
        return out.isEmpty() ? "unset" : "unknown";
    }

    /** 杀掉目标 App，让框架下次启动时重新注入。 */
    public static void forceStop(String pkg) {
        su("am force-stop " + pkg);
    }

    /** 拉起目标 App。 */
    public static void launch(String pkg) {
        su("monkey -p " + pkg + " -c android.intent.category.LAUNCHER 1");
    }

    /**
     * 探测框架状态。必须走 su —— /data/adb 对普通应用不可读。
     * 结果进程内缓存，避免每次刷新界面都跑三条 ls。
     */
    public static String lsposedState() {
        if (lspdCache != null) return lspdCache;
        if (!hasRoot()) {
            lspdCache = "none";
            return lspdCache;
        }
        String lspd = su("ls -d /data/adb/lspd 2>/dev/null");
        if (lspd != null && lspd.contains("/data/adb/lspd")) {
            lspdCache = "installed:/data/adb/lspd";
            return lspdCache;
        }
        String zy = su("ls -d /data/adb/modules/zygisk_lsposed /data/adb/modules/riru_lsposed "
                + "/data/adb/modules/edxposed 2>/dev/null");
        if (zy != null && !zy.trim().isEmpty()) {
            lspdCache = "installed:" + zy.trim().split("\n")[0];
            return lspdCache;
        }
        // 太极·阳：只要 root，数据目录在 /data/data 下
        String tc = su("ls -d /data/data/me.weishu.exp /data/data/me.weishu.exposed 2>/dev/null");
        if (tc != null && !tc.trim().isEmpty()) {
            lspdCache = "taichi:" + tc.trim().split("\n")[0];
            return lspdCache;
        }
        String magisk = su("ls -d /data/adb/magisk 2>/dev/null");
        if (magisk != null && magisk.contains("magisk")) {
            lspdCache = "magisk-only";
            return lspdCache;
        }
        lspdCache = "root-only";
        return lspdCache;
    }

    /** 框架配置目录是否已经生成（只判断框架跑起来过，不假装能读出作用域）。 */
    public static boolean moduleScopedTo(String pkg) {
        String out = su("ls /data/adb/lspd/config 2>/dev/null");
        return out != null && !out.trim().isEmpty();
    }

    /** 框架守护进程是否在跑（太极/EdXposed/Zygisk 进程名不同，一并查）。 */
    public static boolean frameworkAlive() {
        String out = su("ps -A 2>/dev/null | grep -E 'weishu|lspd|edxposed|zygisk' | grep -v grep");
        return out != null && !out.trim().isEmpty();
    }

    private static String exec(String cmd) {
        String r = su(cmd);
        return r.isEmpty() ? "" : (cmd + " -> " + r + "\n");
    }

    private static String readAll(Process p, long timeoutMs) {
        StringBuilder sb = new StringBuilder();
        BufferedReader r = null;
        try {
            // 部分 su 实现需要先写一行才会执行
            try {
                OutputStream os = p.getOutputStream();
                os.write("\n".getBytes("UTF-8"));
                os.flush();
            } catch (Throwable ignored) { }
            r = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
            long deadline = System.currentTimeMillis() + timeoutMs;
            String line;
            while (System.currentTimeMillis() < deadline) {
                if (r.ready()) {
                    line = r.readLine();
                    if (line == null) break;
                    sb.append(line).append('\n');
                } else {
                    try {
                        Thread.sleep(30);
                    } catch (InterruptedException e) {
                        break;
                    }
                    if (!isAlive(p) && !r.ready()) break;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { if (r != null) r.close(); } catch (Throwable ignored) { }
        }
        return sb.toString();
    }

    private static boolean isAlive(Process p) {
        try {
            p.exitValue();
            return false;
        } catch (Throwable t) {
            return true;
        }
    }
}
