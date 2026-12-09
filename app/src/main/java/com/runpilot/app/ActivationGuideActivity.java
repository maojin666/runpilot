package com.runpilot.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;

/**
 * 微信秒应 · 一键激活自检页。
 *
 * 把用户要做的事压缩到最少：本页自动检测 root / LSPosed / 太极 / 应用转生 /
 * 微信安装状态，以及本模块是否真的被 Xposed 容器加载并挂到了微信进程
 * （读 ModuleEntry 写的 hook 回执文件），再给出对应的一键跳转按钮。
 *
 * 注：Android 沙箱决定了「hook 另一个 App 进程」必须借助 Xposed 框架，
 * 任何单个 APK 都无法绕开这一层。本页负责把所需步骤检测清楚并逐项引导，
 * 而不是假装不需要容器。
 */
public class ActivationGuideActivity extends Activity {

    private WebView web;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("微信秒应 · 一键激活");

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#F7F8FA"));
        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        web.setBackgroundColor(Color.parseColor("#F7F8FA"));
        web.addJavascriptInterface(new Bridge(), "Guide");
        root.addView(web, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        web.loadUrl("file:///android_asset/activation.html");
    }

    /** 供网页调用的桥：只暴露getter与跳转，不覆盖页面里的 JS 对象。 */
    private final class Bridge {
        @JavascriptInterface
        public String getStatus() {
            try {
                JSONObject o = new JSONObject();
                o.put("root", isRoot());
                o.put("lsposed", isInstalled("org.lsposed.manager"));
                o.put("taichi", isInstalled("com.taichiplus.taichi"));
                o.put("appspace", isInstalled("com.bbk.virtual")
                        || isInstalled("com.example.virtual"));
                // 经典 Xposed / VMOS 内置框架：VMOS 里装的是经典 Xposed Installer，
                // 旧版只认 LSPosed/太极，导致误报"未安装"并把用户往 GitHub 赶。
                o.put("xposedClassic", isInstalled("de.robv.android.xposed.installer")
                        || isInstalled("org.meowcat.edxposed.manager")
                        || isInstalled("io.va.exposed")
                        || isInstalled("com.vmos.xposed"));
                o.put("wechat", isInstalled("com.tencent.mm"));
                o.put("lepao", isInstalled("com.lptiyu.tanke"));
                o.put("shizuku", FrameworkInstaller.isInstalled(ActivationGuideActivity.this, FrameworkInstaller.SHIZUKU_PKG));
                o.put("a11y", checkA11y());
                o.put("hookOk", hookReceiptValid("runpilot_wechat_hook.ok"));
                o.put("lepaoHookOk", hookReceiptValid("runpilot_lepao_hook.ok"));
                o.put("checkinOn", WechatConfigState.isOn());
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void openLsposed() { launch("org.lsposed.manager"); }

        /**
         * 一键打开本机已安装的 hook 框架（自动识别）。
         * 经典 Xposed（VMOS 内置）/ LSPosed / 太极 / 应用转生，按优先级选第一个。
         * 不再把用户扔到 GitHub 自己找。
         */
        @JavascriptInterface
        public void openFramework() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    String[] candidates = {
                            "de.robv.android.xposed.installer",   // 经典 Xposed / VMOS 内置
                            "org.meowcat.edxposed.manager",       // EdXposed
                            "org.lsposed.manager",                // LSPosed
                            "com.taichiplus.taichi",              // 太极
                            "io.va.exposed"                       // VirtualXposed
                    };
                    String found = null;
                    for (String p : candidates) {
                        if (isInstalled(p)) { found = p; break; }
                    }
                    if (found == null) {
                        Toast.makeText(ActivationGuideActivity.this,
                                "本机没检测到 hook 框架。VMOS 请打开桌面上的「Xposed Installer」；" +
                                "真机需 root 后装 LSPosed 或太极。", Toast.LENGTH_LONG).show();
                        return;
                    }
                    launch(found);
                    Toast.makeText(ActivationGuideActivity.this,
                            "已打开框架，请到「模块」里勾选「步道智跑」→ 作用域勾微信 → 重启微信",
                            Toast.LENGTH_LONG).show();
                }
            });
        }

        /** 返回首页。 */
        @JavascriptInterface
        public void backHome() {
            runOnUiThread(new Runnable() {
                @Override public void run() { finish(); }
            });
        }

        /**
         * 把进程侧回执原样吐给页面。
         * 乐跑没效果时，这一坨文本能直接告出「模块有没有挂上、命中哪个 SDK、
         * 类加载器链长什么样」，比「还是不行」有用得多。
         */
        @JavascriptInterface
        public String getReceipts() {
            try {
                JSONObject o = new JSONObject();
                o.put("lepao", readText("/sdcard/Download/runpilot_lepao_hook.ok"));
                o.put("lepaoDiag", readText("/sdcard/Download/runpilot_lepao_diag.txt"));
                o.put("wechat", readText("/sdcard/Download/runpilot_wechat_hook.ok"));
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void openTaichi() { launch("com.taichiplus.taichi"); }

        @JavascriptInterface
        public void openWechat() { launch("com.tencent.mm"); }

        @JavascriptInterface
        public void openModuleSettings() {
            // LSPosed 模块管理页没有稳定公开的 deeplink，尽力打开管理器主页
            launch("org.lsposed.manager");
        }

        /** 无障碍助手是否已在系统设置里开启。 */
        @JavascriptInterface
        public boolean isA11yOn() { return checkA11y(); }

        /** 跳系统无障碍设置页，用户打开「步道智跑 · 全自动助手」。 */
        @JavascriptInterface
        public void openA11ySettings() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    // 优先直接跳到「本服务」详情页，省去在长列表里找；
                    // 部分 ROM 不支持带 extra 的跳转，失败再退回列表页。
                    boolean ok = AutoPilotHelper.openServiceDetail(ActivationGuideActivity.this);
                    if (!ok) {
                        try {
                            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(i);
                        } catch (Exception e) {
                            Toast.makeText(ActivationGuideActivity.this,
                                    "打不开无障碍设置，请到 设置 → 辅助功能 手动开启", Toast.LENGTH_LONG).show();
                        }
                    }
                }
            });
        }

        /** 启动自动点击并跳到目标容器。 */
        @JavascriptInterface
        public void startAuto(final String target) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    // 关键修复：框架没装时不要空启动助手、也不要跳一个不存在的包，
                    // 否则用户看到「助手已启动」却什么都不会发生（之前就是这样）。
                    boolean framework = isInstalled("org.lsposed.manager")
                            || isInstalled("com.taichiplus.taichi")
                            || isInstalled("org.meowcat.edxposed.manager")
                            || isInstalled("com.bbk.virtual")
                            || isInstalled("com.example.virtual");
                    if (!framework) {
                        Toast.makeText(ActivationGuideActivity.this,
                                "没检测到 LSPosed / 太极 框架。Shizuku 只是授权工具，不能 hook 微信。" +
                                "请先获取并装好框架，再回来点这个按钮。", Toast.LENGTH_LONG).show();
                        return;
                    }
                    if (!checkA11y()) {
                        Toast.makeText(ActivationGuideActivity.this,
                                "无障碍助手还没开启。请先点「开启无障碍服务」并打开开关。",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    AutoPilotHelper.start(ActivationGuideActivity.this,
                            AutoActivateService.MODE_FRAMEWORK);
                    getSharedPreferences(AutoActivateService.PREFS, MODE_PRIVATE)
                            .edit()
                            .putString(AutoActivateService.KEY_TARGET, target)
                            .putString(AutoActivateService.KEY_CUSTOM, "")
                            .apply();
                    String pkg = "taichi".equals(target)
                            ? "com.taichiplus.taichi" : "org.lsposed.manager";
                    launch(pkg);
                    Toast.makeText(ActivationGuideActivity.this,
                            "助手已启动，正在帮你点按钮…", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void stopAuto() {
            getSharedPreferences(AutoActivateService.PREFS, MODE_PRIVATE)
                    .edit().putBoolean(AutoActivateService.KEY_ACTIVE, false).apply();
            toast("已停止自动点击");
        }

        /** 把用户在页面输入的屏幕文字交给助手点击。 */
        @JavascriptInterface
        public void clickText(final String text) {
            if (text == null || text.trim().isEmpty()) {
                toast("请先输入屏幕上的文字");
                return;
            }
            getSharedPreferences(AutoActivateService.PREFS, MODE_PRIVATE)
                    .edit()
                    .putString(AutoActivateService.KEY_CUSTOM, text.trim())
                    .putBoolean(AutoActivateService.KEY_ACTIVE, true)
                    .apply();
            toast("助手将点击：「" + text.trim() + "」");
        }

        @JavascriptInterface
        public String getAutoLog() {
            return getSharedPreferences(AutoActivateService.PREFS, MODE_PRIVATE)
                    .getString(AutoActivateService.KEY_LOG, "");
        }

        /** 一键安装内置的 Shizuku（从 assets 提取，拉起系统安装界面）。 */
        @JavascriptInterface
        public void installShizuku() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (FrameworkInstaller.isInstalled(ActivationGuideActivity.this,
                            FrameworkInstaller.SHIZUKU_PKG)) {
                        toast("Shizuku 已安装，将打开发授权引导");
                        FrameworkInstaller.openShizuku(ActivationGuideActivity.this);
                        return;
                    }
                    try {
                        FrameworkInstaller.installShizuku(ActivationGuideActivity.this);
                        toast("已拉起安装界面，请在系统弹窗点「安装」");
                    } catch (Exception e) {
                        toast("安装失败：" + e.getMessage());
                    }
                }
            });
        }

        /** 打开 Shizuku 授权引导。 */
        @JavascriptInterface
        public void openShizuku() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (FrameworkInstaller.isInstalled(ActivationGuideActivity.this,
                            FrameworkInstaller.SHIZUKU_PKG)) {
                        FrameworkInstaller.openShizuku(ActivationGuideActivity.this);
                    } else {
                        Toast.makeText(ActivationGuideActivity.this,
                                "Shizuku 未安装，请先点「一键安装 Shizuku」", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }

        /** 一键打开免 root 框架官网 / 下载搜索页。 */
        @JavascriptInterface
        public void openUrl(final String key) {
            String url = null;
            if ("lsposed".equals(key)) url = "https://github.com/LSPosed/LSPosed";
            else if ("taichi".equals(key)) url = "https://github.com/liuzhengyang1996/taichi";
            else if ("appspace".equals(key)) url = "https://www.coolapk.com/search/%E5%BA%94%E7%94%A8%E8%BD%AC%E7%94%9F";
            else if ("shizuku".equals(key)) url = "https://github.com/RikkaApps/Shizuku";
            else if ("coolapk".equals(key)) url = "https://www.coolapk.com/search/%E5%A4%AA%E6%9E%81";
            if (url == null) return;
            final String targetUrl = url;
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl));
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                    } catch (Exception e) {
                        Toast.makeText(ActivationGuideActivity.this,
                                "打不开浏览器，请手动搜索：" + targetUrl, Toast.LENGTH_LONG).show();
                    }
                }
            });
        }

        @JavascriptInterface
        public void refresh() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    web.loadUrl("file:///android_asset/activation.html");
                }
            });
        }

        @JavascriptInterface
        public void toast(final String msg) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    Toast.makeText(ActivationGuideActivity.this, msg, Toast.LENGTH_SHORT).show();
                }
            });
        }
    }

    /** 检测本应用的无障碍服务是否已在系统设置里开启。 */
    private boolean checkA11y() {
        try {
            String list = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (list == null) return false;
            String flat = getPackageName() + "/" + AutoActivateService.class.getName();
            String shortFlat = getPackageName() + "/.AutoActivateService";
            return list.contains(flat) || list.contains(shortFlat);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isInstalled(String pkg) {
        try {
            return getPackageManager().getLaunchIntentForPackage(pkg) != null
                    || getPackageManager().getApplicationInfo(pkg, 0) != null;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private void launch(String pkg) {
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } else {
                Toast.makeText(this, "未检测到 " + pkg + "，请先安装", Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            Toast.makeText(this, "打开失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private boolean isRoot() {
        String[] paths = {"/system/bin/su", "/system/xbin/su", "/sbin/su",
                "/system/app/Superuser.apk", "/system/app/USAPPS.apk"};
        for (String p : paths) {
            if (new File(p).exists()) return true;
        }
        return false;
    }

    /** hook 回执：目标进程加载模块后写的文件，7 天内有效算已激活。 */
    private boolean hookReceiptValid(String name) {
        File f = new File("/sdcard/Download/" + name);
        if (!f.exists()) return false;
        long age = System.currentTimeMillis() - f.lastModified();
        return age >= 0 && age < 7L * 24 * 3600 * 1000;
    }

    /** 读回执文本（最多 4000 字，防止异常文件卡住页面）。 */
    private String readText(String path) {
        File f = new File(path);
        if (!f.exists()) return "";
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try {
                byte[] buf = new byte[4000];
                int n = in.read(buf);
                if (n <= 0) return "";
                return new String(buf, 0, n, "UTF-8");
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return "";
        }
    }
}
