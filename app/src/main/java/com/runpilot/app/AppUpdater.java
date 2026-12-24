package com.runpilot.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * v3.22 应用内升级（像正常软件一样：发现新版 → 弹窗问是否安装 → 下载 → 拉起系统安装）。
 *
 * 设计要点：
 *  - 全部走 HTTPS，online 清单放在 GitHub raw，失败静默（绝不影响 App 正常使用）；
 *  - 只比对 versionCode，本地 >= 线上就不提示；用户点「本次忽略」记住版本，不再打扰；
 *  - 下载到应用私有 cache，不需要任何存储权限；Android 7+ 通过 UpdateProvider 的
 *    content:// URI 拉起系统安装器；Android 8+ 未授权「安装未知应用」时先跳设置页；
 *  - 主线程只做 UI，网络与文件 IO 全部在后台线程。
 */
public final class AppUpdater {

    private static final String TAG = "RunPilotUpdater";
    /** 线上版本清单。同步脚本会把 update/version.json 推到仓库，raw 即时可达。 */
    private static final String VERSION_URL =
            "https://raw.githubusercontent.com/maojin666/runpilot/main/update/version.json";
    private static final String PREFS = "runpilot_update";
    private static final String KEY_SKIP = "skip_code";

    private AppUpdater() { }

    /** App 启动时调用；静默检查，任何失败都不打扰用户。 */
    public static void checkAsync(final Activity activity) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final Info info = fetch();
                    if (info == null) return;
                    final int local = localCode(activity);
                    if (info.code <= local) return;
                    TraceLog.update(activity, "发现新版本", "线上 v" + info.name + "（code " + info.code + "），当前 code " + local);
                    SharedPreferences sp = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                    if (sp.getInt(KEY_SKIP, -1) == info.code) return;
                    new Handler(Looper.getMainLooper()).post(new Runnable() {
                        @Override public void run() {
                            if (activity.isFinishing()) return;
                            showUpdateDialog(activity, info);
                        }
                    });
                } catch (Throwable ignored) {
                    // 升级是锦上添花，失败绝不能影响主流程
                }
            }
        }, "update-check").start();
    }

    /** 用户手动点「检查更新」时调用：无论有无更新都给结果反馈。 */
    public static void checkAsyncManual(final Activity activity) {
        new Thread(new Runnable() {
            @Override public void run() {
                final Info info;
                try {
                    info = fetch();
                } catch (Throwable t) {
                    toast(activity, "检查失败：无法连接更新服务器，请稍后重试");
                    return;
                }
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override public void run() {
                        if (activity.isFinishing()) return;
                        if (info == null) {
                            toast(activity, "无法读取版本信息，请稍后重试");
                            return;
                        }
                        int local = localCode(activity);
                        if (info.code <= local) {
                            toast(activity, "已是最新版本 v" + localName(activity));
                        } else {
                            showUpdateDialog(activity, info);
                        }
                    }
                });
            }
        }, "update-check-manual").start();
    }

    private static int localCode(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionCode;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String localName(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    /** 备用源：jsDelivr CDN，GitHub raw 有 300 秒边缘缓存时用它兜底。 */
    private static final String VERSION_CDN =
            "https://cdn.jsdelivr.net/gh/maojin666/runpilot@main/update/version.json";

    private static Info fetch() throws Exception {
        // 加 cache-bust 参数，避免 raw.githubusercontent.com 的 300s 边缘缓存挡住新版提示
        String bust = "?t=" + System.currentTimeMillis();
        String json = httpGet(VERSION_URL + bust);
        if (json == null || json.trim().isEmpty()) json = httpGet(VERSION_CDN + bust);
        if (json == null || json.trim().isEmpty()) return null;
        JSONObject o = new JSONObject(json);
        Info info = new Info();
        info.code = o.optInt("versionCode", 0);
        info.name = o.optString("versionName", "");
        info.url = o.optString("url", "");
        info.changelog = o.optString("changelog", "修复已知问题，优化稳定性");
        info.force = o.optBoolean("force", false);
        return info.code > 0 && !info.url.isEmpty() ? info : null;
    }

    private static void showUpdateDialog(final Activity activity, final Info info) {
        StringBuilder msg = new StringBuilder();
        msg.append("发现新版本 v").append(info.name).append("\n\n");
        msg.append(info.changelog);
        msg.append("\n\n当前版本 v").append(localName(activity));

        AlertDialog.Builder b = new AlertDialog.Builder(activity);
        b.setTitle("发现新版本");
        b.setMessage(msg.toString());
        b.setCancelable(!info.force);
        b.setPositiveButton("立即更新", new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface d, int w) {
                if (Build.VERSION.SDK_INT >= 26
                        && !activity.getPackageManager().canRequestPackageInstalls()) {
                    toast(activity, "请先允许「安装未知应用」，然后回来点立即更新");
                    try {
                        Intent s = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                        s.setData(Uri.parse("package:" + activity.getPackageName()));
                        activity.startActivity(s);
                    } catch (Throwable t) {
                        toast(activity, "无法打开设置，请到系统设置里手动允许安装");
                    }
                    return;
                }
                downloadAndInstall(activity, info);
            }
        });
        b.setNegativeButton("本次忽略", new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface d, int w) {
                activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putInt(KEY_SKIP, info.code).apply();
            }
        });
        if (!info.force) {
            b.setNeutralButton("稍后", null);
        }
        try {
            b.show();
        } catch (Throwable ignored) { }
    }

    private static void downloadAndInstall(final Activity activity, final Info info) {
        final ProgressDialog pd = new ProgressDialog(activity);
        pd.setCancelable(false);
        pd.setTitle("正在下载");
        pd.setMessage("新版本 v" + info.name + "，请稍候…");
        pd.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        pd.setMax(100);
        try { pd.show(); } catch (Throwable ignored) { }

        new Thread(new Runnable() {
            @Override public void run() {
                boolean ok = false;
                try {
                    ok = download(info.url, UpdateProvider.downloadFile(activity), pd);
                } catch (Throwable ignored) { }

                try { pd.dismiss(); } catch (Throwable ignored) { }

                if (!ok) {
                    toast(activity, "下载失败，请检查网络后重试");
                    TraceLog.update(activity, "下载新版失败", "网络异常，未写入安装包");
                    return;
                }
                TraceLog.update(activity, "下载新版完成", "v" + info.name + " 已存至应用私有目录");
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override public void run() {
                        install(activity);
                    }
                });
            }
        }, "update-download").start();
    }

    private static void install(Activity activity) {
        try {
            File apk = UpdateProvider.downloadFile(activity);
            if (!apk.exists() || apk.length() < 10240) {
                toast(activity, "安装包不完整，请重试");
                return;
            }
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Uri uri;
            if (Build.VERSION.SDK_INT >= 24) {
                uri = UpdateProvider.apkUri();
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                uri = Uri.fromFile(apk);
            }
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            activity.startActivity(intent);
        } catch (Throwable t) {
            toast(activity, "无法打开安装界面：" + t.getMessage());
        }
    }

    private static boolean download(String urlStr, File dest, ProgressDialog pd) throws Exception {
        HttpURLConnection conn = null;
        InputStream in = null;
        FileOutputStream out = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestMethod("GET");
            conn.connect();
            int code = conn.getResponseCode();
            if (code != 200) return false;
            int total = conn.getContentLength();
            in = conn.getInputStream();
            out = new FileOutputStream(dest);
            byte[] buf = new byte[8192];
            int n, read = 0;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                read += n;
                if (total > 0) {
                    final int p = (int) (read * 100L / total);
                    new Handler(Looper.getMainLooper()).post(new Runnable() {
                        @Override public void run() {
                            try { pd.setProgress(p); } catch (Throwable ignored) { }
                        }
                    });
                }
            }
            out.flush();
            return dest.length() > 10240;
        } finally {
            try { if (out != null) out.close(); } catch (Throwable ignored) { }
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
            try { if (conn != null) conn.disconnect(); } catch (Throwable ignored) { }
        }
    }

    private static String httpGet(String urlStr) throws Exception {
        HttpURLConnection conn = null;
        BufferedReader r = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(12000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestMethod("GET");
            conn.connect();
            if (conn.getResponseCode() != 200) return null;
            r = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        } finally {
            try { if (r != null) r.close(); } catch (Throwable ignored) { }
            try { if (conn != null) conn.disconnect(); } catch (Throwable ignored) { }
        }
    }

    private static void toast(final Activity activity, final String text) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try { Toast.makeText(activity, text, Toast.LENGTH_LONG).show(); }
                catch (Throwable ignored) { }
            }
        });
    }

    private static final class Info {
        int code;
        String name;
        String url;
        String changelog;
        boolean force;
    }
}
