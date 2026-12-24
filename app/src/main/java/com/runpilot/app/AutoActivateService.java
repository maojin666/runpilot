package com.runpilot.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 无障碍全自动助手（VMOS Pro 流程）。
 *
 * 它只做「点按钮」这一件事，不读聊天内容、不碰定位数据。
 *
 * 【v3.4 三个关键修正】
 *
 * 1) 卡顿根因：旧版每收到一个 event 就把整棵窗口树重新遍历一遍，
 *    而且 clickExact 每试一个候选文字都要重新 collect 一次
 *    （handleInstaller 最多 5 次 × 700 节点 ≈ 3500 次节点操作，全在服务线程上）。
 *    微信/乐跑这种开着动画的页面每秒会发十几次 TYPE_WINDOW_CONTENT_CHANGED，
 *    于是变成持续占满主线程 —— 表现就是整个 VMOS 都在卡。
 *    现在：一次事件只 collect 一次并把结果复用；节点上限 400；
 *    CONTENT_CHANGED 事件 400ms 内只处理一次；STATE_CHANGED 不受限。
 *
 * 2) 权限弹窗点不到：Android 7.1 的权限弹窗包名就是 packageinstaller，
 *    旧版先命中 isInstaller 就 return，导致「允许」永远点不到。
 *    现在同一个包名依次尝试安装器规则 → 权限规则。
 *
 * 3) 用户诉求「开了无障碍就自动帮我把必要权限都开掉」：
 *    新增 setup 模式（KEY_SETUP）。开启后，跳到系统设置页时按页面标题
 *    精确判断该点哪个开关，点完自动返回，回到 App 再进下一步。
 */
public class AutoActivateService extends AccessibilityService {

    public static final String PREFS = "runpilot_auto";
    public static final String KEY_ACTIVE = "active";
    public static final String KEY_MODE = "mode";
    public static final String KEY_LOG = "log";
    public static final String KEY_STAT = "stat";
    /** 手动指定一次要点的文字：VMOS 各版本界面差异大，规则表覆盖不到时用它兜底。 */
    public static final String KEY_CUSTOM = "custom";
    public static final String KEY_TARGET = "target";
    /** 授权链模式：自动把定位 / 未知来源 / 电池优化 / 无障碍辅助开关点掉。 */
    public static final String KEY_SETUP = "setup";

    /** 通用模式：安装 + 权限 + 乐跑开始。 */
    public static final int MODE_GENERAL = 1;
    /** 框架模式：在太极 / LSPosed 里挂模块。 */
    public static final int MODE_FRAMEWORK = 2;

    private static final long COOLDOWN_MS = 800;
    /** 同一个按钮文字在 2.2 秒内不重复点，防止「点了没反应→反复点」死循环。 */
    private static final long SAME_TEXT_MS = 2200;
    /** CONTENT_CHANGED 节流：内容变化事件太密，不节流就是卡顿主因。 */
    private static final long CONTENT_THROTTLE_MS = 400;
    /** 单次遍历的节点上限。整棵树全收下来在低端机/虚拟机上会明显掉帧。 */
    private static final int MAX_NODES = 400;

    private static AutoActivateService instance;

    private long lastAction = 0;
    private String lastText = "";
    private long lastTextAt = 0;
    private long lastContentAt = 0;
    private String lastLog = "";
    private long lastLogAt = 0;
    private final Handler main = new Handler(Looper.getMainLooper());

    public static boolean connected() {
        return instance != null;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        // 关键：基于系统已经按 xml 解析好的 info 去改，不要 new 一个空的，
        // 否则会把 xml 里的 accessibilityFlags / notificationTimeout 全部覆盖掉。
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) info = new AccessibilityServiceInfo();
            info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED;
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
            info.flags = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                    | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                    | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            info.notificationTimeout = 150;
            setServiceInfo(info);
        } catch (Throwable t) {
            // v3.10：部分 ROM 不接受 FLAG_RETRIEVE_INTERACTIVE_WINDOWS 等组合，
            // 会在这里抛 IllegalArgumentException 直接干掉进程。降级为 XML 默认配置。
            CrashLog.saveCrash(this, t);
            try {
                AccessibilityServiceInfo basic = new AccessibilityServiceInfo();
                basic.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
                basic.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
                basic.notificationTimeout = 200;
                setServiceInfo(basic);
            } catch (Throwable ignored) { }
        }
        appendLog("无障碍已连接");
    }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onInterrupt() {
        appendLog("无障碍被系统中断");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        // v3.37：独立观测乐跑步数，不依赖自动点击开关，形成无 root 闭环诊断
        LepaoStepObserver.observe(event, this);
        long now = SystemClock.elapsedRealtime();

        // 内容变化事件节流：这是卡顿的主要来源
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (now - lastContentAt < CONTENT_THROTTLE_MS) return;
            lastContentAt = now;
        }

        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean setup = sp.getBoolean(KEY_SETUP, false);
        if (!sp.getBoolean(KEY_ACTIVE, false) && !setup) return;

        if (now - lastAction < COOLDOWN_MS) return;

        CharSequence cs = event.getPackageName();
        String pkg = cs == null ? "" : cs.toString().toLowerCase(Locale.ROOT);
        if (pkg.isEmpty()) return;
        // 自己不要点自己，否则首页按钮会被反复触发
        if (pkg.equals(getPackageName())) return;

        int mode = sp.getInt(KEY_MODE, MODE_GENERAL);

        // 取一次窗口快照，后面所有规则共用，不再重复遍历（这是旧版卡顿的根因）
        List<AccessibilityNodeInfo> nodes = snapshot();
        if (nodes.isEmpty()) return;

        // 手动指定的文字优先级最高：点一次就清空
        String custom = sp.getString(KEY_CUSTOM, "");
        if (custom != null && !custom.trim().isEmpty()) {
            if (clickContains(nodes, custom.trim())) {
                sp.edit().putString(KEY_CUSTOM, "").apply();
                lastAction = now;
            }
            return;
        }

        boolean did = false;

        // 授权链优先：这是「开一次无障碍就把必要权限全开掉」的核心
        // 只处理系统设置页，绝不在 systemui（下拉通知栏）上动手，避免误点
        if (setup && isSettingsLike(pkg)) {
            did = handleSetup(nodes, pkg);
        }

        if (!did && (isInstaller(pkg) || isPermission(pkg))) {
            did = handleInstaller(nodes);
            // 7.1 的权限弹窗也叫 packageinstaller，安装规则没命中就再试权限规则
            if (!did) did = handlePermission(nodes);
        }

        if (!did && pkg.contains("settings")) {
            did = handleUnknownSource(nodes);
        }

        if (!did && mode == MODE_FRAMEWORK && isFramework(pkg)) {
            did = handleFramework(nodes);
        }
        if (!did && mode == MODE_GENERAL && pkg.contains("com.lptiyu.tanke")) {
            did = handleLepao(nodes);
        }

        if (did) lastAction = now;
    }

    // ---------------- 授权链（自动开必要权限） ----------------

    /**
     * 系统设置类界面。按「页面标题」判断当前在哪一页，
     * 只点该页面对应的那一个开关，点完立刻返回，绝不跨页乱点。
     */
    /**
     * 【v3.5 修正】授权链判定。
     *
     * 旧版只用 pageTitle 判定页面，而 pageTitle 取的是前 12 个节点里第一个文字，
     * 在 VMOS 的 7.1 设置页里这个位置经常是状态栏或返回键描述 —— 一旦误判，
     * toggleFirstSwitch 就会把当前页面的第一个开关打开，可能关掉别人的定位/蓝牙。
     *
     * 现在要求「页面标题命中」AND「该页面特有的控件文字出现」双条件，
     * 并且彻底移除无差别 toggleFirstSwitch，改为只在确认的应用详情页里点具名开关。
     */
    private boolean handleSetup(List<AccessibilityNodeInfo> nodes, String pkg) {
        String page = pageTitle(nodes);

        // 0) v3.9：无障碍页（各 ROM 文案不同）
        //    K40/MIUI：辅助功能 → 无障碍 → 已下载的应用
        //    K90/HyperOS：更多设置 → 无障碍 → 已下载的服务
        //    三星：辅助功能 → 已安装的服务；华为/荣耀：无障碍 → 已下载的服务
        if (page.contains("无障碍") || containsText(nodes, "已下载的服务")
                || containsText(nodes, "已下载的应用") || containsText(nodes, "已安装的服务")) {
            if (clickExact(nodes, "已下载的服务")) return true;
            if (clickExact(nodes, "已下载的应用")) return true;
            if (clickExact(nodes, "已安装的服务")) return true;
            if (clickContains(nodes, "步道智跑")) return back();
            if (clickExact(nodes, "确定") || clickExact(nodes, "允许")) return back();
            return false;   // 找到了页面但没找到安全目标，交回用户，不乱点
        }

        // 1) 位置信息总开关页
        //    判定依据：页面含「位置信息/Location」，且同时存在「使用位置信息/GPS」等特有文字
        if (page.contains("位置信息") || page.contains("Location") || page.contains("位置服务")) {
            if (containsText(nodes, "使用位置信息") || containsText(nodes, "位置信息")
                    || containsText(nodes, "GPS") || containsText(nodes, "高精度")) {
                if (clickExact(nodes, "使用位置信息")) return back();
                if (clickExact(nodes, "高精度")) return back();
                if (clickExact(nodes, "开启")) return back();
                return false;   // 已在这个页面但找不到安全目标，交给用户，绝不乱点 switch
            }
        }

        // 2) 安装未知应用页：必须同时出现本应用名 + 允许，避免点到别的 app 的开关
        if (page.contains("安装未知应用") || page.contains("未知来源")
                || containsText(nodes, "安装未知应用")) {
            if (containsText(nodes, "允许") && clickNamedAppSwitch(nodes, "步道智跑")) return back();
            return false;
        }

        // 3) 电池优化页
        if (page.contains("电池优化") || page.contains("耗电管理")
                || containsText(nodes, "电池优化")) {
            if (containsText(nodes, "步道智跑")) {
                if (clickExact(nodes, "不允许")) return back();
                if (clickExact(nodes, "不限制")) return back();
                if (clickExact(nodes, "允许后台活动")) return back();
            }
            return false;
        }

        // 4) 应用权限页：只点「位置信息」这一项，别的一概不碰
        if (page.contains("应用权限") || page.contains("权限管理")) {
            if (clickExact(nodes, "位置信息")) return true;
            return false;
        }

        return false;
    }

    /**
     * 在「安装未知应用」列表里找到本应用那一行，点它所在行的开关。
     * 绝不用 toggleFirstSwitch 点列表里的第一个开关 —— 那可能是系统应用。
     */
    private boolean clickNamedAppSwitch(List<AccessibilityNodeInfo> nodes, String appName) {
        for (AccessibilityNodeInfo n : nodes) {
            CharSequence t;
            try { t = n.getText(); } catch (Throwable e) { continue; }
            if (t == null || !t.toString().contains(appName)) continue;
            // 从命中节点向上找可点击父节点（整行），再在整行里找开关
            AccessibilityNodeInfo row = n;
            for (int i = 0; i < 4 && row != null; i++) {
                if (row.isClickable() && row.getChildCount() > 0) break;
                try { row = row.getParent(); } catch (Throwable e) { break; }
            }
            if (row == null) continue;
            if (row.isCheckable() && row.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                appendLog("已打开「" + appName + "」的开关");
                return true;
            }
            int c = row.getChildCount();
            for (int i = 0; i < c; i++) {
                AccessibilityNodeInfo child = row.getChild(i);
                if (child != null && child.isCheckable() && !child.isChecked()
                        && child.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    appendLog("已打开「" + appName + "」的开关");
                    return true;
                }
            }
            if (row.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                appendLog("已打开「" + appName + "」的开关");
                return true;
            }
        }
        return false;
    }

    /**
     * 取页面标题：只看前 6 个节点里的「长文本」，并把状态栏常见的
     * 纯数字/时间/运营商串排除掉，降低误判概率。
     */
    private String pageTitle(List<AccessibilityNodeInfo> nodes) {
        for (int i = 0; i < Math.min(nodes.size(), 6); i++) {
            CharSequence t;
            try { t = nodes.get(i).getText(); } catch (Throwable e) { continue; }
            if (t == null) continue;
            String s = t.toString().trim();
            if (s.length() < 2 || s.length() > 12) continue;
            if (s.matches("[0-9:]+") || s.contains(":")) continue;
            return s;
        }
        return "";
    }

    /** 点完自动返回，让 App 的 onResume 接着推进下一步。 */
    private boolean back() {
        try {
            performGlobalAction(GLOBAL_ACTION_BACK);
        } catch (Throwable t) {
            CrashLog.saveCrash(this, t);
            // 某些 ROM 在设置页切换瞬间会拒绝 GLOBAL_ACTION_BACK，不能让它变成闪退
            return false;
        }
        appendLog("已开启并返回");
        return true;
    }

    // ---------------- 各界面处理 ----------------

    /** v3.9：国产 ROM 的设置页不一定叫 settings，安全中心/手机管家也要能识别。 */
    private boolean isSettingsLike(String pkg) {
        return pkg.contains("settings") || pkg.contains("securitycenter")
                || pkg.contains("com.miui.protect") || pkg.contains("com.android.settings");
    }

    private boolean isInstaller(String pkg) {
        return pkg.contains("packageinstaller") || pkg.contains("installer");
    }

    private boolean isPermission(String pkg) {
        return pkg.contains("permissioncontroller")
                || pkg.contains("packageinstaller")
                || pkg.contains("securitycenter");
    }

    private boolean isFramework(String pkg) {
        return pkg.contains("weishu.exp")          // 太极
                || pkg.contains("taichi")
                || pkg.contains("lsposed")
                || pkg.contains("edxposed")
                || pkg.contains("exposed")         // VirtualXposed
                || pkg.contains("dreamland");
    }

    /** 安装器：按「最不可能误触」到「最可能误触」的顺序试。 */
    private boolean handleInstaller(List<AccessibilityNodeInfo> nodes) {
        if (clickExact(nodes, "继续安装")) return true;
        if (clickExact(nodes, "安装")) return true;
        if (clickExact(nodes, "下一步")) return true;
        if (clickExact(nodes, "完成")) return true;
        if (clickExact(nodes, "打开")) return true;
        return false;
    }

    private boolean handlePermission(List<AccessibilityNodeInfo> nodes) {
        if (clickExact(nodes, "始终允许")) return true;
        if (clickExact(nodes, "仅在使用中允许")) return true;
        if (clickContains(nodes, "使用时允许")) return true;
        if (clickExact(nodes, "允许")) return true;
        if (clickExact(nodes, "确定")) return true;
        return false;
    }

    /**
     * 「安装未知应用」页。
     * 只有页面里确实出现「安装未知应用 / 未知来源」字样才点允许，
     * 否则在设置里乱点「允许」会把别的权限打开 —— 无障碍自动化最容易出的事故。
     */
    private boolean handleUnknownSource(List<AccessibilityNodeInfo> nodes) {
        if (!containsText(nodes, "安装未知应用") && !containsText(nodes, "未知来源")) return false;
        if (clickExact(nodes, "允许")) return true;
        if (clickExact(nodes, "继续")) return true;
        return false;
    }

    /** 太极 / LSPosed：模块管理 → 步道智跑 → 步道乐跑 → 启用。 */
    private boolean handleFramework(List<AccessibilityNodeInfo> nodes) {
        if (clickExact(nodes, "模块管理") || clickExact(nodes, "模块")) return true;
        if (clickExact(nodes, "步道智跑") || clickExact(nodes, "RunPilot")) return true;
        if (clickExact(nodes, "步道乐跑")) return true;
        if (clickExact(nodes, "启用模块") || clickExact(nodes, "启用")) return true;
        return false;
    }

    /** 乐跑：只点「开始跑步」，精确匹配，绝不用「开始」这种模糊词。 */
    private boolean handleLepao(List<AccessibilityNodeInfo> nodes) {
        if (clickExact(nodes, "开始跑步")) return true;
        if (clickExact(nodes, "开始乐跑")) return true;
        if (clickExact(nodes, "继续跑步")) return true;
        return false;
    }

    // ---------------- 点击实现（全部复用同一份快照） ----------------

    /** 取一次窗口快照。递归深度限制在 30 层，避免畸形树导致栈溢出。 */
    private List<AccessibilityNodeInfo> snapshot() {
        List<AccessibilityNodeInfo> out = new ArrayList<AccessibilityNodeInfo>();
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
        } catch (Throwable ignored) { }
        if (root == null) return out;
        collect(root, out, 0);
        return out;
    }

    private void collect(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out, int depth) {
        if (n == null || out.size() >= MAX_NODES || depth > 30) return;
        out.add(n);
        int c;
        try {
            c = n.getChildCount();
        } catch (Throwable t) {
            return;
        }
        for (int i = 0; i < c; i++) {
            if (out.size() >= MAX_NODES) return;
            try {
                collect(n.getChild(i), out, depth + 1);
            } catch (Throwable ignored) {
                return;
            }
        }
    }

    private boolean clickExact(List<AccessibilityNodeInfo> nodes, String text) {
        return clickBy(nodes, text, true);
    }

    private boolean clickContains(List<AccessibilityNodeInfo> nodes, String text) {
        return clickBy(nodes, text, false);
    }

    private boolean clickBy(List<AccessibilityNodeInfo> nodes, String kw, boolean exact) {
        long now = SystemClock.elapsedRealtime();
        if (kw.equals(lastText) && now - lastTextAt < SAME_TEXT_MS) return false;

        for (AccessibilityNodeInfo n : nodes) {
            CharSequence t;
            CharSequence d;
            try {
                t = n.getText();
                d = n.getContentDescription();
            } catch (Throwable e) {
                continue;
            }
            String s1 = t == null ? "" : t.toString().trim();
            String s2 = d == null ? "" : d.toString().trim();
            boolean hit;
            if (exact) {
                hit = s1.equals(kw) || s2.equals(kw) || s1.replace(" ", "").equals(kw);
            } else {
                hit = s1.contains(kw) || s2.contains(kw);
            }
            if (hit && clickUp(n)) {
                lastText = kw;
                lastTextAt = now;
                appendLog("已点击「" + kw + "」");
                return true;
            }
        }
        return false;
    }

    private boolean containsText(List<AccessibilityNodeInfo> nodes, String kw) {
        for (AccessibilityNodeInfo n : nodes) {
            CharSequence t;
            try {
                t = n.getText();
            } catch (Throwable e) {
                continue;
            }
            if (t != null && t.toString().contains(kw)) return true;
        }
        return false;
    }

    /** 文字节点本身往往不可点击，要向上找可点击/可勾选的祖先。 */
    private boolean clickUp(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo cur = n;
        int depth = 0;
        while (cur != null && depth < 8) {
            try {
                if (cur.isEnabled() && cur.isClickable()
                        && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true;
                }
                if (cur.isEnabled() && cur.isCheckable() && !cur.isChecked()
                        && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true;
                }
            } catch (Throwable ignored) { }
            try {
                cur = cur.getParent();
            } catch (Throwable t) {
                return false;
            }
            depth++;
        }
        return false;
    }

    // ---------------- 日志 ----------------

    /** 写日志带节流：SharedPreferences 高频写入本身就是卡顿源。 */
    private void appendLog(String line) {
        long now = SystemClock.elapsedRealtime();
        if (line.equals(lastLog) && now - lastLogAt < 2000) return;
        lastLog = line;
        lastLogAt = now;
        try {
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            String old = sp.getString(KEY_LOG, "");
            String ts = new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date());
            String next = (old.length() > 1200 ? "" : old) + "[" + ts + "] " + line + "\n";
            sp.edit().putString(KEY_LOG, next).putString(KEY_STAT, line).apply();
        } catch (Exception ignore) {
        }
    }

    private void toast(final String msg) {
        main.post(new Runnable() {
            @Override public void run() {
                Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show();
            }
        });
    }
}
