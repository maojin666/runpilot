package com.runpilot.app;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileWriter;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.Locale;

/**
 * 透明日志（TraceLog）—— 本应用「不做黑箱」的核心实现。
 *
 * 设计目标（对用户承诺，可逐条在代码里验证）：
 *   1. 只追加、不改写：每条记录一旦写入，只在末尾追加，不做历史篡改；
 *   2. 全部本地：日志只落在应用私有目录，<b>不联网、不上传、不含账号</b>；
 *   3. 权限可见：每一次申请/读取/注入模拟位置，都留一条可读记录，
 *      用户能对着系统「权限使用记录」逐条核对；
 *   4. 有上限：内存环形缓冲 800 条、文件超过 512KB 自动截断旧内容，
 *      避免长期运行把存储撑爆；
 *   5. 可导出：用户可一键导出到「下载」，自己留存或贴到 Issues。
 *
 * 记录格式（人类可读，不加密，方便用户自查）：
 *   [时间] [类别] 动作 · 结果 —— 详情
 *   类别：权限 / 运行 / 注入 / 网络 / 升级 / 热更 / 系统
 *
 * 注意：这里刻意不使用任何三方统计/埋点 SDK，也不采集 IMEI、通讯录、
 * 短信、剪贴板等与本应用功能无关的数据。所有字段都来自本应用自身的运行状态。
 */
public final class TraceLog {

    /** 日志类别：决定 UI 里的分组与配色。 */
    public static final String KIND_PERM = "权限";
    public static final String KIND_RUN = "运行";
    public static final String KIND_INJECT = "注入";
    public static final String KIND_NET = "网络";
    public static final String KIND_UPDATE = "升级";
    public static final String KIND_HOT = "热更";
    public static final String KIND_SYS = "系统";

    /** 内存保留条数（UI 只展示最近的，足够用户判断近期行为）。 */
    private static final int MAX_MEMORY_LINES = 800;
    /** 落盘文件软上限，超过则只保留后半段，防止无限增长。 */
    private static final long MAX_FILE_BYTES = 512 * 1024L;
    private static final String TRACE_FILE = "runpilot_trace.log";
    private static final String EXPORT_NAME = "runpilot_trace.txt";

    private static final Deque<String> BUFFER = new ArrayDeque<>();
    private static final Object LOCK = new Object();
    private static final SimpleDateFormat TS =
            new SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault());

    /** 单线程顺序落盘：既避免每条日志新建线程的开销，也保证写入顺序不乱。 */
    private static final java.util.concurrent.ExecutorService WRITER =
            java.util.concurrent.Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
                @Override public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "TraceLog-writer");
                    t.setDaemon(true);
                    return t;
                }
            });

    private TraceLog() { }

    // ---------- 对外 API：按类别写入 ----------

    /** 权限使用记录。ok=true 表示“已获得/执行成功”，false 表示“被拒绝/执行失败”。 */
    public static void perm(Context ctx, String action, boolean ok, String detail) {
        add(ctx, KIND_PERM, action, ok ? "✓ 允许" : "✗ 拒绝/失败", detail);
    }

    /** 普通运行事件。 */
    public static void run(Context ctx, String action, String detail) {
        add(ctx, KIND_RUN, action, "•", detail);
    }

    /** 模拟位置注入链路上的事件（注册 provider、写入一帧、回读）。 */
    public static void inject(Context ctx, String action, boolean ok, String detail) {
        add(ctx, KIND_INJECT, action, ok ? "✓ 成功" : "✗ 失败", detail);
    }

    /** 网络相关（仅在确有必要时记录，例如检查更新/热更拉取，均不含任何用户数据）。 */
    public static void net(Context ctx, String action, String detail) {
        add(ctx, KIND_NET, action, "→", detail);
    }

    public static void update(Context ctx, String action, String detail) {
        add(ctx, KIND_UPDATE, action, "•", detail);
    }

    public static void hot(Context ctx, String action, String detail) {
        add(ctx, KIND_HOT, action, "•", detail);
    }

    /** 系统/环境类（ROM、Android 版本、安全模式等），便于用户了解运行环境。 */
    public static void sys(Context ctx, String action, String detail) {
        add(ctx, KIND_SYS, action, "•", detail);
    }

    // ---------- 核心写入 ----------

    private static void add(Context ctx, String kind, String action, String mark, String detail) {
        String line = "[" + TS.format(new Date()) + "] [" + kind + "] "
                + action + " · " + mark
                + (detail == null || detail.isEmpty() ? "" : " —— " + detail);
        synchronized (LOCK) {
            BUFFER.addLast(line);
            while (BUFFER.size() > MAX_MEMORY_LINES) BUFFER.removeFirst();
        }
        // 落盘交给单线程队列，绝不阻塞 UI / 注入循环
        final Context app = ctx != null ? ctx.getApplicationContext() : null;
        if (app == null) return;
        WRITER.execute(new Runnable() {
            @Override public void run() {
                try { appendToFile(app, line); } catch (Throwable ignored) { }
            }
        });
    }

    private static File dir(Context ctx) {
        File d = ctx.getExternalFilesDir(null);
        if (d == null) d = ctx.getFilesDir();
        if (d != null && !d.exists()) d.mkdirs();
        return d;
    }

    private static void appendToFile(Context ctx, String line) throws Exception {
        File f = new File(dir(ctx), TRACE_FILE);
        // 超过软上限：只保留后半段，续写，避免无限膨胀
        if (f.exists() && f.length() > MAX_FILE_BYTES) {
            String old = readAll(f);
            int cut = old.length() - (int) (MAX_FILE_BYTES / 2);
            if (cut > 0) {
                int nl = old.indexOf('\n', cut);
                old = nl >= 0 ? old.substring(nl + 1) : "";
            }
            FileWriter fw = new FileWriter(f, false);
            fw.write(old);
            fw.close();
        }
        FileWriter w = new FileWriter(f, true);
        w.write(line);
        w.write('\n');
        w.close();
    }

    // ---------- 读取 / 导出 ----------

    /** 供 UI 读取：优先内存缓冲，冷启动时回落到文件尾部。 */
    public static String dump(Context ctx, int maxLines) {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        synchronized (LOCK) {
            // 从尾部取 maxLines 条
            int skip = Math.max(0, BUFFER.size() - maxLines);
            int i = 0;
            for (String s : BUFFER) {
                if (i++ < skip) continue;
                sb.append(s).append('\n');
                n++;
            }
        }
        if (n == 0 && ctx != null) {
            try {
                File f = new File(dir(ctx), TRACE_FILE);
                if (f.exists()) {
                    String all = readAll(f);
                    String[] lines = all.split("\n");
                    int from = Math.max(0, lines.length - maxLines);
                    for (int i = from; i < lines.length; i++) sb.append(lines[i]).append('\n');
                }
            } catch (Throwable ignored) { }
        }
        return sb.length() == 0 ? "(暂无记录。开始一次轨迹或授权后，这里会实时出现可读日志)" : sb.toString();
    }

    /** 导出给用户：返回人类可读的保存位置；失败返回错误说明。 */
    public static String export(Context ctx) {
        String text = "===== RunPilot 透明日志 =====\n"
                + "生成时间：" + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date()) + "\n"
                + "说明：本文件由应用本地生成，仅记录权限使用与运行事件，不含账号/位置上传。\n\n"
                + dump(ctx, MAX_MEMORY_LINES);
        String saved = writeToDownloads(ctx, text);
        if (saved != null) return saved;
        try {
            File f = new File(dir(ctx), EXPORT_NAME);
            FileWriter w = new FileWriter(f, false);
            w.write(text);
            w.close();
            return f.getAbsolutePath();
        } catch (Throwable t) {
            return "导出失败：" + t.getMessage();
        }
    }

    private static String writeToDownloads(Context ctx, String text) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, EXPORT_NAME);
                cv.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    OutputStream os = ctx.getContentResolver().openOutputStream(uri);
                    if (os != null) {
                        os.write(text.getBytes("UTF-8"));
                        os.close();
                        return "下载/" + EXPORT_NAME;
                    }
                }
                return null;
            }
            File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (dl != null) {
                if (!dl.exists()) dl.mkdirs();
                File f = new File(dl, EXPORT_NAME);
                FileWriter w = new FileWriter(f, false);
                w.write(text);
                w.close();
                return f.getAbsolutePath();
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /** 清空（用户主动操作，用于保护隐私）。 */
    public static void clear(Context ctx) {
        synchronized (LOCK) { BUFFER.clear(); }
        if (ctx == null) return;
        try {
            File f = new File(dir(ctx), TRACE_FILE);
            if (f.exists()) {
                FileWriter w = new FileWriter(f, false);
                w.write("");
                w.close();
            }
        } catch (Throwable ignored) { }
    }

    private static String readAll(File f) {
        StringBuilder sb = new StringBuilder();
        java.io.BufferedReader r = null;
        try {
            r = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.io.FileInputStream(f), "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
        } catch (Throwable ignored) {
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignored) { }
        }
        return sb.toString();
    }
}
