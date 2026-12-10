package com.runpilot.app;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

/**
 * v3.26 微信风控收敛配置。
 *
 * 背景：v3.25 之前把 30+ 条 Java hook 无条件装进微信进程，其中一批 hook 的是
 * Class.forName / loadClass / getStackTrace / Method.isNative / FileInputStream.read
 * 这类超高频基础方法。微信 native 反外挂只要检查这些方法入口是否被改成就暴露了，
 * 「反检测代码本身变成被检测的证据」。账号级风控（暂停社交功能）就是这么来的。
 *
 * 本类提供两个开关，功能是收敛而非删减：
 *   1) 冷静模式 cleanMode：开启后微信进程不安装任何本模块 hook，环境完全干净，
 *      供账号解锁 / 日常聊天时使用。关掉即恢复全部打卡功能。
 *   2) 激进反检测 aggressive：Class.forName 等高频 hook 单独成档，默认关闭；
 *      需要时可在「微信定位打卡」面板打开，功能完整保留。
 *
 * 配置文件走公共 Download（App 进程与微信 hook 进程 UID 不同），用隐藏名，
 * 内容不含任何框架 / 模块字样，降低被目录扫描命中的概率。
 */
public final class WechatRisk {

    public static final String[] PATHS = new String[]{
            "/sdcard/Download/.rp_risk",
            "/sdcard/.rp_risk"
    };

    private WechatRisk() { }

    /** 冷静模式：true = 微信进程零 hook（解锁 / 日常使用）。默认 false。 */
    public static synchronized boolean cleanMode() {
        return read().optBoolean("clean", false);
    }

    /** 激进反检测档：true = 额外装 Class.forName 等高频 hook。默认 false。 */
    public static synchronized boolean aggressive() {
        return read().optBoolean("aggressive", false);
    }

    public static synchronized boolean write(boolean clean, boolean aggressive) {
        try {
            JSONObject o = new JSONObject();
            o.put("clean", clean);
            o.put("aggressive", aggressive);
            String text = o.toString();
            boolean any = false;
            for (String p : PATHS) {
                try {
                    File f = new File(p);
                    File parent = f.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    java.io.FileOutputStream out = new java.io.FileOutputStream(f, false);
                    try {
                        out.write(text.getBytes("UTF-8"));
                        out.flush();
                        any = true;
                    } finally {
                        out.close();
                    }
                } catch (Throwable ignored) { }
            }
            return any;
        } catch (Throwable t) {
            return false;
        }
    }

    private static JSONObject read() {
        for (String p : PATHS) {
            File f = new File(p);
            if (!f.exists()) continue;
            BufferedReader r = null;
            try {
                r = new BufferedReader(new FileReader(f));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
                if (sb.length() > 0) return new JSONObject(sb.toString());
            } catch (Throwable ignored) {
            } finally {
                if (r != null) try { r.close(); } catch (Throwable ignored) { }
            }
        }
        return new JSONObject();
    }
}
