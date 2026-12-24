package com.runpilot.app;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * H5 / JSON 资源在线热更新（v3.21 新增）。
 *
 * 设计目标：原生壳（定位注入、无障碍、Xposed 模块）必须随 APK 走，
 * 但页面文案、引导步骤、内置路线、教学楼坐标这些「经常小改」的内容
 * 全部改为在线拉取，改完只更新仓库文件，用户不用重装 APK。
 *
 * 优先级：
 *   1) 本地热更缓存（getFilesDir/hot）—— 最新，命中就用；
 *   2) assets 内置 —— 断网/首次启动/热更失败时兜底，保证永不白屏。
 *
 * 在线源可切：默认 GitHub raw，可指向任意镜像（jsDelivr / Gitee / 自建）。
 * 资源清单 hot_manifest.json 记录每个文件的版本，只有版本变化才下载。
 */
public final class HotAssets {

    private static final String TAG = "RunPilotHot";

    /** 默认在线源：仓库 assets 目录，末尾带斜杠。 */
    public static final String DEFAULT_BASE =
            "https://raw.githubusercontent.com/maojin666/runpilot/main/app/src/main/assets/";
    /** 备用源：jsDelivr CDN，国内更稳。留空表示不启用。 */
    public static final String CDN_BASE =
            "https://cdn.jsdelivr.net/gh/maojin666/runpilot@main/app/src/main/assets/";

    private static final String PREFS = "runpilot_hot";
    private static final String KEY_BASE = "base_url";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_LAST_OK = "last_ok_ms";
    /** 清单里记录的资源版本，形如 {"activation.html":12,"builtin_routes.json":7} */
    private static final String KEY_VERSIONS = "versions";

    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();
    private static volatile boolean refreshing = false;

    private HotAssets() { }

    /** 热更文件落地目录。 */
    private static File hotDir(Context c) {
        File d = new File(c.getFilesDir(), "hot");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static boolean enabled(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true);
    }

    public static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply();
    }

    public static String baseUrl(Context c) {
        String v = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_BASE, null);
        return (v == null || v.trim().isEmpty()) ? DEFAULT_BASE : v;
    }

    public static void setBaseUrl(Context c, String url) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_BASE, url == null ? "" : url.trim()).apply();
    }

    /** 上一次成功同步的时间戳（毫秒），0 表示从未成功。 */
    public static long lastOk(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_LAST_OK, 0L);
    }

    /** 供界面显示的一句话状态。 */
    public static String describe(Context c) {
        if (!enabled(c)) return "· 热更新：已关闭（使用内置资源）";
        long t = lastOk(c);
        if (t == 0) return "· 热更新：开启，尚未成功同步（当前用内置资源）";
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat(
                "MM-dd HH:mm", java.util.Locale.getDefault());
        return "✓ 热更新：已开启，上次同步 " + f.format(new java.util.Date(t));
    }

    /**
     * 取资源的本地路径。优先热更缓存，其次 assets。
     * 返回值可直接给 WebView.loadUrl("file://" + path) 或 FileInputStream。
     */
    public static String path(Context c, String name) {
        if (enabled(c)) {
            File f = new File(hotDir(c), name);
            if (f.isFile() && f.length() > 0) return f.getAbsolutePath();
        }
        return "asset:" + name;
    }

    /** 判断某资源当前是否来自热更缓存。 */
    public static boolean isHot(Context c, String name) {
        return enabled(c) && new File(hotDir(c), name).isFile();
    }

    /**
     * 读取资源为字符串。先热更缓存，失败回落 assets。
     * 所有需要读 HTML / JSON 的地方都走这里，一处改造全局生效。
     */
    public static String readText(Context c, String name) {
        if (enabled(c)) {
            File f = new File(hotDir(c), name);
            if (f.isFile()) {
                try {
                    return readAll(new FileInputStream(f));
                } catch (Throwable ignored) { }
            }
        }
        try {
            InputStream in = c.getAssets().open(name);
            return readAll(in);
        } catch (Throwable e) {
            Log.w(TAG, "readText " + name + " failed: " + e);
            return null;
        }
    }

    /** WebView 用的 URL：热更文件用 file://，内置用 file:///android_asset/。 */
    public static String webUrl(Context c, String name) {
        if (enabled(c)) {
            File f = new File(hotDir(c), name);
            if (f.isFile() && f.length() > 0) {
                return "file://" + f.getAbsolutePath();
            }
        }
        return "file:///android_asset/" + name;
    }

    /** 后台异步同步，不阻塞界面。 */
    public static void refreshAsync(final Context c) {
        if (!enabled(c) || refreshing) return;
        refreshing = true;
        POOL.execute(new Runnable() {
            @Override public void run() {
                try {
                    refreshNow(c);
                } finally {
                    refreshing = false;
                }
            }
        });
    }

    /** 同步结果文本，供「手动检查更新」按钮回显。 */
    public static String refreshNow(Context c) {
        if (!enabled(c)) return "热更新已关闭";
        String base = baseUrl(c);
        StringBuilder report = new StringBuilder();

        // 1) 拉清单
        String manifest = null;
        String[] bases = { base, CDN_BASE };
        for (String b : bases) {
            if (b == null || b.trim().isEmpty()) continue;
            try {
                manifest = httpGet(b + "hot_manifest.json", 8000);
                if (manifest != null && manifest.trim().startsWith("{")) break;
            } catch (Throwable ignored) { }
            manifest = null;
        }
        if (manifest == null) {
            return "✗ 无法连接在线源，继续使用内置资源\n  源：" + base;
        }

        try {
            JSONObject m = new JSONObject(manifest);
            JSONObject versions = m.optJSONObject("versions");
            if (versions == null) return "✗ 在线清单格式错误，使用内置资源";

            String usedBase = base;
            // 判断实际是哪个源返回的：两个源都试过，记录成功的那个
            for (String b : bases) {
                if (b == null || b.trim().isEmpty()) continue;
                try {
                    String probe = httpGet(b + "hot_manifest.json", 6000);
                    if (probe != null && probe.trim().startsWith("{")) { usedBase = b; break; }
                } catch (Throwable ignored) { }
            }

            android.content.SharedPreferences sp =
                    c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            JSONObject localVer = new JSONObject(
                    sp.getString(KEY_VERSIONS, "{}"));

            int updated = 0, kept = 0, failed = 0;
            java.util.Iterator<String> it = versions.keys();
            while (it.hasNext()) {
                String name = it.next();
                // 安全：只允许下载白名单内的相对文件名，拒绝路径穿越
                if (!safeName(name)) { failed++; continue; }
                int remoteVer = versions.optInt(name, 0);
                int localV = localVer.optInt(name, -1);
                File dst = new File(hotDir(c), name);
                if (localV == remoteVer && dst.isFile()) { kept++; continue; }
                String body = null;
                try {
                    body = httpGet(usedBase + name, 12000);
                } catch (Throwable ignored) { }
                if (body == null || body.length() < 20) { failed++; continue; }
                writeFile(dst, body);
                localVer.put(name, remoteVer);
                updated++;
            }

            sp.edit()
              .putString(KEY_VERSIONS, localVer.toString())
              .putLong(KEY_LAST_OK, System.currentTimeMillis())
              .apply();

            // v3.37：参数类热更（step_profile.json）同步落地后立即生效到正在运行的步数引擎
            StepProfile.reload(c);

            report.append("✓ 热更新完成：更新 ").append(updated)
                  .append(" 个，未变 ").append(kept)
                  .append(" 个，失败 ").append(failed).append(" 个\n")
                  .append("源：").append(usedBase);
            Log.i(TAG, report.toString());
            TraceLog.hot(c, "在线资源同步", "更新 " + updated + " · 未变 " + kept + " · 失败 " + failed
                    + "（仅拉取公开教程/路线，不含用户数据）");
            return report.toString();

        } catch (Throwable e) {
            Log.w(TAG, "refreshNow: " + e);
            TraceLog.hot(c, "在线资源同步失败", String.valueOf(e.getMessage()));
            return "✗ 同步异常：" + e.getMessage();
        }
    }

    /** 清空热更缓存，回到内置资源。 */
    public static String clear(Context c) {
        File dir = hotDir(c);
        File[] fs = dir.listFiles();
        int n = 0;
        if (fs != null) {
            for (File f : fs) {
                if (f.isFile() && f.delete()) n++;
            }
        }
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_VERSIONS).putLong(KEY_LAST_OK, 0L).apply();
        StepProfile.reload(c);
        return "已清除 " + n + " 个热更文件，回到内置资源";
    }

    // ---------------- helpers ----------------

    private static boolean safeName(String name) {
        if (name == null || name.trim().isEmpty()) return false;
        if (name.contains("/") || name.contains("\\") || name.contains("..")) return false;
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".html") || lower.endsWith(".json") || lower.endsWith(".js")
                || lower.endsWith(".css");
    }

    private static String httpGet(String urlStr, int timeoutMs) throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "RunPilot-Hot/3.21");
            int code = conn.getResponseCode();
            if (code != 200) return null;
            InputStream in = conn.getInputStream();
            return readAll(in);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        BufferedReader r = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) sb.append(line).append('\n');
        r.close();
        return sb.toString();
    }

    private static void writeFile(File dst, String text) throws IOException {
        FileOutputStream out = new FileOutputStream(dst, false);
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
        out.close();
    }
}
