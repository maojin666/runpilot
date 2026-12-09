package com.runpilot.app;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 崩溃与诊断日志：写到应用私有目录，能导出到「下载」给开发者看。 */
public final class CrashLog {

    private static final String CRASH_FILE = "runpilot_crash.txt";
    private static final String DIAG_FILE = "runpilot_diag.txt";

    private CrashLog() { }

    private static File dir(Context ctx) {
        File d = ctx.getExternalFilesDir(null);
        if (d == null) d = ctx.getFilesDir();
        if (d != null && !d.exists()) d.mkdirs();
        return d;
    }

    private static String now() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date());
    }

    /** v3.10：最近 10 分钟内是否写过崩溃日志（用于自动进入安全模式，打断闪退循环）。 */
    public static boolean hasRecentCrash(Context ctx) {
        try {
            File f = new File(dir(ctx), CRASH_FILE);
            return f.exists() && System.currentTimeMillis() - f.lastModified() < 10 * 60 * 1000L;
        } catch (Throwable t) {
            return false;
        }
    }

    public static void saveCrash(Context ctx, Throwable t) {
        try {
            File f = new File(dir(ctx), CRASH_FILE);
            FileWriter w = new FileWriter(f, true);
            w.write("\n===== CRASH " + now() + " =====\n");
            w.write("model=" + Build.MODEL + " brand=" + Build.BRAND + " android=" + Build.VERSION.RELEASE + "\n");
            w.write("rom=" + RomDetect.label(ctx) + "\n");
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            w.write(sw.toString());
            w.close();
        } catch (Throwable ignored) { }
    }

    /** 导出完整诊断，返回人类可读的保存位置。 */
    public static String export(Context ctx) {
        StringBuilder sb = new StringBuilder();
        sb.append("RunPilot diagnostic ").append(now()).append("\n");
        sb.append("model=").append(Build.MODEL).append("\n")
          .append("brand=").append(Build.BRAND).append("\n")
          .append("manufacturer=").append(Build.MANUFACTURER).append("\n")
          .append("android=").append(Build.VERSION.RELEASE)
          .append(" sdk=").append(Build.VERSION.SDK_INT).append("\n")
          .append("display=").append(Build.DISPLAY).append("\n")
          .append("rom=").append(RomDetect.label(ctx)).append("\n");
        sb.append("\n--- rom paths ---\n").append(RomDetect.pathsJson(ctx)).append("\n");

        sb.append("\n--- permission state ---\n");
        try {
            sb.append("mockGate=").append(MockGate.describe(ctx)).append("\n");
            sb.append("a11ySetting=").append(AutoPilotHelper.accessibilityOn(ctx)).append("\n");
            sb.append("a11yConnected=").append(AutoPilotHelper.connected()).append("\n");
            sb.append("locationGate=").append(LocationGate.describe(ctx)).append("\n");
        } catch (Throwable t) {
            sb.append("permission state failed: ").append(t).append("\n");
        }

        File crash = new File(dir(ctx), CRASH_FILE);
        if (crash.exists()) {
            sb.append("\n--- last crash ---\n").append(readSmall(crash)).append("\n");
        }

        sb.append("\n--- logcat (own process, best effort) ---\n");
        sb.append(logcat());

        String text = sb.toString();
        String saved = writeToDownloads(ctx, text);
        if (saved != null) return saved;

        try {
            File f = new File(dir(ctx), DIAG_FILE);
            FileWriter w = new FileWriter(f, false);
            w.write(text);
            w.close();
            return f.getAbsolutePath();
        } catch (Throwable t) {
            return "日志写入失败：" + t.getMessage();
        }
    }

    private static String writeToDownloads(Context ctx, String text) {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, DIAG_FILE);
                cv.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    java.io.OutputStream os = ctx.getContentResolver().openOutputStream(uri);
                    if (os != null) {
                        os.write(text.getBytes("UTF-8"));
                        os.close();
                        return "下载/" + DIAG_FILE + "（MediaStore）";
                    }
                }
            } catch (Throwable ignored) { }
            return null;
        }
        try {
            File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (dl != null) {
                if (!dl.exists()) dl.mkdirs();
                File f = new File(dl, DIAG_FILE);
                FileWriter w = new FileWriter(f, false);
                w.write(text);
                w.close();
                return f.getAbsolutePath();
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static String logcat() {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"logcat", "-d", "-t", "600"});
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            int n = 0;
            while ((line = r.readLine()) != null && n++ < 600) {
                if (line.toLowerCase(java.util.Locale.ROOT).contains("runpilot")
                        || line.contains("com.lptiyu.tanke")
                        || line.toLowerCase(java.util.Locale.ROOT).contains("crash")) {
                    sb.append(line).append("\n");
                }
            }
            r.close();
            return sb.length() == 0 ? "(没有抓到本应用日志；普通应用只能读自己的 logcat)\n" : sb.toString();
        } catch (Throwable t) {
            return "(logcat 不可用：" + t.getMessage() + ")\n";
        } finally {
            if (p != null) try { p.destroy(); } catch (Throwable ignored) { }
        }
    }

    private static String readSmall(File f) {
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            int n = 0;
            while ((line = r.readLine()) != null && n++ < 200) sb.append(line).append("\n");
            return sb.toString();
        } catch (Throwable t) {
            return "(读取失败：" + t.getMessage() + ")";
        } finally {
            if (r != null) try { r.close(); } catch (IOException ignored) { }
        }
    }
}
