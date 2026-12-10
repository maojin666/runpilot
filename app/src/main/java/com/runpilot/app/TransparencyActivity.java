package com.runpilot.app;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 透明度中心 —— 把本应用的「全部权限、全部运行行为、开发来历」摊开给用户看。
 *
 * 这个页面本身也是「不做黑箱」的一部分：用户可以在这里
 *   ① 逐条看到申请了哪些权限、每一条到底用来做什么、哪些是可选的；
 *   ② 看到这些权限当前的授权状态（和系统设置一致）；
 *   ③ 实时看到运行日志（权限使用 + 运行事件），并能一键导出/清空；
 *   ④ 读到开发声明（含「基于大语言模型辅助开发」的说明与免责）。
 *
 * 这里没有任何隐藏项：Manifest 里声明的每一条权限，都会在本页出现并解释用途。
 */
public class TransparencyActivity extends Activity {

    private TextView traceText;
    private final Handler ticker = new Handler(Looper.getMainLooper());
    private final Runnable refreshTask = new Runnable() {
        @Override public void run() {
            if (traceText != null) traceText.setText(TraceLog.dump(TransparencyActivity.this, 120));
            ticker.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TraceLog.sys(this, "打开透明度中心", "查看权限清单与运行日志");
        buildUi();
    }

    @Override protected void onStart() { super.onStart(); ticker.post(refreshTask); }
    @Override protected void onStop() { super.onStop(); ticker.removeCallbacks(refreshTask); }

    // ---------------- UI ----------------

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#F5F7FA"));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#F5F7FA"));
        root.setPadding(dp(18), dp(18), dp(18), dp(30));

        // 顶部标题卡
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable hb = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{Color.parseColor("#12B76A"), Color.parseColor("#0E9F5E")});
        hb.setCornerRadius(dp(20));
        hero.setBackground(hb);
        hero.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hero.setLayoutParams(hlp);
        TextView t1 = new TextView(this);
        t1.setText("透明度中心 · 全公开");
        t1.setTextColor(Color.WHITE);
        t1.setTextSize(22);
        t1.setTypeface(null, Typeface.BOLD);
        hero.addView(t1);
        TextView t2 = new TextView(this);
        t2.setText("这个应用不藏东西：申请了哪些权限、什么时候用、用来干什么，\n全部写在这里，也全部落在本地日志里，随你看、随你导出。");
        t2.setTextColor(Color.parseColor("#D8F5E6"));
        t2.setTextSize(12);
        t2.setLineSpacing(dp(2), 1f);
        t2.setPadding(0, dp(6), 0, 0);
        hero.addView(t2);
        root.addView(hero);

        // 一、这个应用做什么 / 不做什么
        LinearLayout what = card();
        what.addView(sectionTitle("一、这个应用做什么、不做什么"));
        what.addView(body("做：在 Android 官方「模拟位置」接口上注入一条自选路线，配合配速控制，\n"
                + "用于步道乐跑等运动打卡场景的轨迹演示；另提供配套的微信定位演示（需 Xposed 框架）。\n\n"
                + "不做：不采集通讯录、短信、照片、剪贴板、账号密码；\n"
                + "不上传你的真实位置或任何个人数据；没有广告 SDK、没有第三方统计埋点；\n"
                + "不偷偷后台联网——联网只发生在你主动「检查更新 / 拉取在线教程」时。" ));
        root.addView(what);

        // 二、权限清单（逐条解释）
        LinearLayout perms = card();
        perms.addView(sectionTitle("二、申请的权限，逐条说明"));
        perms.addView(body("下面每一条，都是 AndroidManifest 里真实声明的权限。\n"
                + "标「可选」的，拒绝也不影响轨迹主功能；标「必需」的是注入链路需要。"));
        perms.addView(permRow("位置 · 精确/粗略",
                "读取你当前真实位置，用于地图定位到所在操场、以及校准起点。", "必需", statusRuntime(
                        new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION})));
        perms.addView(permRow("位置 · 后台",
                "锁屏或切到别的应用时仍持续注入路线。不申请也能用，只是切后台可能停。", "可选", statusRuntime(
                        new String[]{android.Manifest.permission.ACCESS_BACKGROUND_LOCATION})));
        perms.addView(permRow("模拟位置",
                "系统「开发者选项 → 选择模拟位置信息应用」授权。这是注入能否生效的开关。", "必需",
                MockGate.appOpsState(this) == 1 ? "✓ 已授权" : (MockGate.appOpsState(this) == 0 ? "✗ 未授权" : "? 未知")));
        perms.addView(permRow("前台服务 · 位置",
                "把轨迹运行放在前台服务，避免被系统回收；状态栏会有常驻通知，可随时停。", "必需", "✓ 由系统按需启用"));
        perms.addView(permRow("通知",
                "显示「正在模拟」的常驻通知与运行状态。拒绝则只能在前台看状态。", "可选", statusNotification()));
        perms.addView(permRow("保持唤醒 (WAKE_LOCK)",
                "长距离运行时防止息屏导致注入中断。", "必需", "✓ 仅在运行时持有"));
        perms.addView(permRow("忽略电池优化",
                "让系统不在后台冻结本应用。属可选项，跳转由你手动确认。", "可选", statusBattery()));
        perms.addView(permRow("网络 (INTERNET)",
                "仅用于：检查新版本、拉取在线教程/路线数据（下载的是公开仓库文件）。", "可选", "✓ 不传输你的数据"));
        perms.addView(permRow("安装未知应用",
                "应用内升级时，把下载好的新版 APK 交给系统安装器；不装新版本则用不到。", "可选", statusInstall()));
        perms.addView(permRow("无障碍服务",
                "可选。开启后帮你自动点「允许/安装/开始跑步」等按钮，\n只识别界面按钮文字，不读取聊天内容、不读取输入框内容。",
                "可选", AutoPilotHelper.accessibilityOn(this) ? "✓ 已开启" : "○ 未开启（不影响手动使用）"));
        root.addView(perms);

        // 三、数据流向
        LinearLayout flow = card();
        flow.addView(sectionTitle("三、数据去哪了"));
        flow.addView(body("· 真实位置：只在设备本地用于地图定位与起点校准，不写入日志、不上传。\n"
                + "· 运行日志（本页下方）：只含权限使用与运行事件，存应用私有目录，可一键清空。\n"
                + "· 网络请求：仅访问项目公开仓库（github.com/maojin666/runpilot）拉取版本号与教程，\n"
                + "  请求里不带你的位置、设备标识或账号。\n"
                + "· 没有任何服务器会收到你的数据——本项目是本地工具，没有自建后端。" ));
        Button exportBtn = button("导出透明日志到「下载」", Color.parseColor("#EFF8F3"), Color.parseColor("#0E9F5E"));
        exportBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String p = TraceLog.export(TransparencyActivity.this);
                TraceLog.sys(TransparencyActivity.this, "导出透明日志", p);
                Toast.makeText(TransparencyActivity.this, "已导出：" + p, Toast.LENGTH_LONG).show();
            }
        });
        flow.addView(exportBtn);
        Button clearBtn = button("清空本地日志", Color.parseColor("#F2F4F7"), Color.parseColor("#344054"));
        clearBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                TraceLog.clear(TransparencyActivity.this);
                if (traceText != null) traceText.setText(TraceLog.dump(TransparencyActivity.this, 120));
                Toast.makeText(TransparencyActivity.this, "本地日志已清空", Toast.LENGTH_SHORT).show();
            }
        });
        flow.addView(clearBtn);
        root.addView(flow);

        // 四、实时运行日志
        LinearLayout logCard = card();
        logCard.addView(sectionTitle("四、实时运行日志（可核对）"));
        logCard.addView(body("下面是应用刚刚做的事，和系统「权限使用记录」可逐条对照。"));
        traceText = new TextView(this);
        traceText.setTextColor(Color.parseColor("#475467"));
        traceText.setTextSize(11);
        traceText.setTypeface(Typeface.MONOSPACE);
        traceText.setLineSpacing(dp(2), 1f);
        traceText.setPadding(0, dp(8), 0, 0);
        traceText.setText(TraceLog.dump(this, 120));
        logCard.addView(traceText);
        root.addView(logCard);

        // 五、开发声明 + 叠甲
        LinearLayout about = card();
        about.addView(sectionTitle("五、开发声明与免责"));
        about.addView(body("【关于开发方式】\n"
                + "本应用的代码、文档与界面，在开发过程中大量使用了**大语言模型（LLM）辅助生成**，\n"
                + "并由开发者逐条审阅、编译、真机调试后发布。换言之：它是一次「AI 辅助 + 人工把关」\n"
                + "的工程实践，不是商业团队的产品，功能与稳定性以作者实测机型为准。\n\n"
                + "【开源与可审计】\n"
                + "源码完全公开在 github.com/maojin666/runpilot，任何人都可以审查上面写的每一句权限用途，\n"
                + "这也是本页敢把日志摊开的原因——说的和做的必须一致，否则对不上源码。\n\n"
                + "【免责声明（叠甲）】\n"
                + "1. 本项目仅供 Android 定位机制的学习、研究与本地调试，**不鼓励也不建议**用于任何\n"
                + "   违反学校规定、平台规则或法律法规的用途；是否使用、如何使用，由使用者自行判断并承担后果。\n"
                + "2. 作者不对因使用本软件导致的账号异常、数据丢失、设备问题或其它直接/间接损失负责。\n"
                + "3. 模拟位置可能被目标应用的风控识别，成功率取决于机型、系统版本与目标应用策略，作者不作保证。\n"
                + "4. 请仅在你有权测试的设备与环境中使用；涉及他人设备或账号时，务必先取得明确授权。\n"
                + "5. 本项目与步道乐跑、微信及其运营方无任何隶属或合作关系，相关商标归各自所有者。\n\n"
                + "继续使用即表示你已阅读并理解以上说明。" ));
        Button repoBtn = button("查看开源仓库（源码可审计）", Color.parseColor("#101828"), Color.WHITE);
        repoBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://github.com/maojin666/runpilot")));
                } catch (Throwable t) {
                    Toast.makeText(TransparencyActivity.this, "未安装浏览器，请手动访问 github.com/maojin666/runpilot", Toast.LENGTH_LONG).show();
                }
            }
        });
        about.addView(repoBtn);
        root.addView(about);

        TextView version = new TextView(this);
        version.setText("步道智跑 RunPilot · 透明日志与权限说明\n本页内容与 AndroidManifest 一一对应");
        version.setTextColor(Color.parseColor("#98A2B3"));
        version.setTextSize(10);
        version.setGravity(Gravity.CENTER);
        version.setPadding(0, dp(14), 0, 0);
        root.addView(version);

        scroll.addView(root);
        setContentView(scroll);
    }

    // ---------------- 权限状态探测 ----------------

    private String statusRuntime(String[] perms) {
        if (Build.VERSION.SDK_INT < 23) return "✓ 系统默认授予";
        try {
            for (String p : perms) {
                if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return "○ 未授予";
            }
            return "✓ 已授予";
        } catch (Throwable t) {
            return "? 查询失败";
        }
    }

    private String statusNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            return (nm != null && nm.areNotificationsEnabled()) ? "✓ 已允许" : "○ 未允许（可选）";
        } catch (Throwable t) {
            return "? 未知";
        }
    }

    private String statusBattery() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName()))
                    ? "✓ 已忽略优化" : "○ 未设置（可选）";
        } catch (Throwable t) {
            return "? 未知";
        }
    }

    private String statusInstall() {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                return getPackageManager().canRequestPackageInstalls() ? "✓ 已允许" : "○ 未允许（可选）";
            }
            return "✓ 系统支持";
        } catch (Throwable t) {
            return "? 未知";
        }
    }

    // ---------------- UI 辅助 ----------------

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(16));
        bg.setStroke(1, Color.parseColor("#EAECF0"));
        c.setBackground(bg);
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        c.setLayoutParams(lp);
        return c;
    }

    private TextView sectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#101828"));
        tv.setTextSize(16);
        tv.setTypeface(null, Typeface.BOLD);
        return tv;
    }

    private TextView body(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#475467"));
        tv.setTextSize(12);
        tv.setLineSpacing(dp(3), 1f);
        tv.setPadding(0, dp(8), 0, dp(2));
        return tv;
    }

    /** 一行权限说明：标题 + 状态徽标 + 用途。 */
    private LinearLayout permRow(String name, String purpose, String level, String status) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        box.setLayoutParams(lp);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView n = new TextView(this);
        n.setText(name);
        n.setTextColor(Color.parseColor("#344054"));
        n.setTextSize(13);
        n.setTypeface(null, Typeface.BOLD);
        n.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(n);
        TextView lv = new TextView(this);
        lv.setText(level);
        lv.setTextSize(10);
        lv.setTextColor(Color.parseColor("可选".equals(level) ? "#B54708" : "#0E9F5E"));
        lv.setPadding(dp(6), dp(2), dp(6), dp(2));
        head.addView(lv);
        box.addView(head);

        TextView st = new TextView(this);
        boolean ok = status.startsWith("✓");
        st.setText(status);
        st.setTextSize(11);
        st.setTextColor(Color.parseColor(ok ? "#067647" : "#98A2B3"));
        st.setPadding(0, dp(2), 0, 0);
        box.addView(st);

        TextView p = new TextView(this);
        p.setText(purpose);
        p.setTextColor(Color.parseColor("#667085"));
        p.setTextSize(11);
        p.setLineSpacing(dp(2), 1f);
        p.setPadding(0, dp(3), 0, 0);
        box.addView(p);
        return box;
    }

    private Button button(String text, int bg, int fg) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(fg);
        b.setTextSize(13);
        b.setAllCaps(false);
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(dp(12));
        d.setStroke(1, bg);
        b.setBackground(d);
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        b.setLayoutParams(lp);
        return b;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
