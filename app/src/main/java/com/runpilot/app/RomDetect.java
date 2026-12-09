package com.runpilot.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONObject;

/**
 * 安卓机型/ROM 识别 + 分品牌设置路径 + 全机型通用搜索法。
 *
 * 设计原则（v3.10）：任何机型都必须能设置成功，所以每个品牌路径后面都跟一条
 * 「通用搜索法」——在设置顶栏直接搜关键词。识别不准不代表不能用，用户手动
 * 切品牌或直接用搜索法都能到同一个开关。这里不再把某一款机型当成特例。
 *
 * 注意：本方案只在真机上实测通过；VMOS / 云手机 / 模拟器属于未验证环境，
 * 界面与文档都会明确标注，不做任何保证。
 */
public final class RomDetect {

    private static final String PREFS = "runpilot_rom";
    private static final String KEY_OVERRIDE = "brand_override";

    public static final String XIAOMI_HYPER = "xiaomi_hyper";
    public static final String XIAOMI_MIUI = "xiaomi_miui";
    public static final String HUAWEI = "huawei";
    public static final String HONOR = "honor";
    public static final String OPPO = "oppo";
    public static final String VIVO = "vivo";
    public static final String SAMSUNG = "samsung";
    public static final String MEIZU = "meizu";
    public static final String ZTE = "zte";
    public static final String LENOVO = "lenovo";
    public static final String GOOGLE = "google";
    public static final String OTHER = "other";

    private RomDetect() { }

    /** 用户手动纠正品牌（自动识别错了时用）。 */
    public static void setOverride(Context ctx, String brand) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_OVERRIDE, brand).apply();
        } catch (Throwable ignored) { }
    }

    public static String override(Context ctx) {
        try {
            return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_OVERRIDE, "");
        } catch (Throwable t) {
            return "";
        }
    }

    /** 自动识别 + 手动覆盖。 */
    public static String brand(Context ctx) {
        String o = override(ctx);
        if (o != null && !o.trim().isEmpty()) return o;
        return auto();
    }

    private static String auto() {
        String maker = lower(Build.MANUFACTURER + " " + Build.BRAND + " " + Build.MODEL);
        String display = lower(Build.DISPLAY + " " + Build.FINGERPRINT + " " + Build.PRODUCT);
        String miuiVer = sysProp("ro.miui.ui.version.name");

        if (maker.contains("xiaomi") || maker.contains("redmi") || maker.contains("miui")) {
            if (display.contains("os1.") || display.contains("os2.") || display.contains("os3.")
                    || display.contains("hyperos")
                    || (miuiVer != null && miuiVer.toLowerCase().contains("os"))) {
                return XIAOMI_HYPER;
            }
            return XIAOMI_MIUI;
        }
        if (maker.contains("huawei") || display.contains("emui") || display.contains("harmony")) return HUAWEI;
        if (maker.contains("honor")) return HONOR;
        if (maker.contains("oppo") || maker.contains("oneplus") || maker.contains("realme")
                || display.contains("coloros") || display.contains("oxygenos")) return OPPO;
        if (maker.contains("vivo") || maker.contains("iqoo") || display.contains("originos")
                || display.contains("funtouch")) return VIVO;
        if (maker.contains("samsung")) return SAMSUNG;
        if (maker.contains("meizu") || display.contains("flyme")) return MEIZU;
        if (maker.contains("zte") || maker.contains("nubia") || display.contains("myos")) return ZTE;
        if (maker.contains("lenovo") || maker.contains("motorola") || maker.contains("moto")
                || display.contains("zui")) return LENOVO;
        if (maker.contains("google") || maker.contains("pixel") || display.contains("aosp")) return GOOGLE;
        return OTHER;
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(java.util.Locale.ROOT);
    }

    private static String sysProp(String key) {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            Object r = c.getMethod("get", String.class).invoke(null, key);
            return r instanceof String ? (String) r : "";
        } catch (Throwable t) {
            return "";
        }
    }

    /** 引导页顶部显示的机型/系统名。 */
    public static String label(Context ctx) {
        String b = brand(ctx);
        if (XIAOMI_HYPER.equals(b)) return "小米 / 红米 · 澎湃OS HyperOS";
        if (XIAOMI_MIUI.equals(b)) return "小米 / 红米 · MIUI";
        if (HUAWEI.equals(b)) return "华为 · EMUI / HarmonyOS";
        if (HONOR.equals(b)) return "荣耀 · MagicOS";
        if (OPPO.equals(b)) return "OPPO / 一加 / realme · ColorOS";
        if (VIVO.equals(b)) return "vivo / iQOO · OriginOS";
        if (SAMSUNG.equals(b)) return "三星 · One UI";
        if (MEIZU.equals(b)) return "魅族 · Flyme";
        if (ZTE.equals(b)) return "中兴 / 努比亚 · MyOS";
        if (LENOVO.equals(b)) return "联想 / 摩托罗拉 · ZUI";
        if (GOOGLE.equals(b)) return "谷歌 / Pixel · 原生 Android";
        return "其他安卓系统（用通用搜索法）";
    }

    /** 全机型通用搜索法：不管什么 ROM，设置顶栏搜关键词都能到同一个开关。 */
    private static String universal() {
        return "【通用搜索法·任何机型都能用】打开「设置」→ 顶部搜索框依次搜："
                + "①「无障碍」→ 找到「已下载的服务 / 已安装的服务」→ 步道智跑 → 开；"
                + "②「开发者选项」→ 若没搜到，先去「关于手机」连点「版本号」7 次；"
                + "③「模拟位置」或「选择模拟位置信息应用」→ 选步道智跑；"
                + "④「定位」→ 开高精度；⑤「电池」→ 找步道智跑选不限制 / 允许后台。";
    }

    /**
     * 返回给 WebView 的完整路径数据，字段：
     * device / rom / a11y / dev / mock / battery / location / crash / universal / vm
     */
    public static String pathsJson(Context ctx) {
        String b = brand(ctx);
        String a11y, dev, mock, battery, location;

        if (XIAOMI_HYPER.equals(b)) {
            a11y = "设置 → 更多设置 → 无障碍 → 已下载的服务 → 「步道智跑 · 全自动助手」 → 打开开关 → 弹窗点「确定/允许」。";
            dev = "设置 → 我的设备 → 全部参数 → 连点「OS版本 / 版本号」7 次 → 返回设置 → 更多设置 → 开发者选项。";
            mock = "开发者选项 → 向下滑到「选择模拟位置信息应用」→ 选「步道智跑」。列表为空就先确认已安装，再退出重进开发者选项。";
            battery = "设置 → 应用设置 → 应用管理 → 步道智跑 → 省电策略 → 无限制；再在「自启动」里允许。";
            location = "设置 → 隐私与安全 → 位置信息 → 开启并选「高精度」；应用权限里定位改成「精确位置」。";
        } else if (XIAOMI_MIUI.equals(b)) {
            a11y = "设置 → 辅助功能 → 无障碍 → 已下载的应用 → 「步道智跑 · 全自动助手」 → 打开开关 → 确定。";
            dev = "设置 → 我的设备 → 全部参数 → 连点「MIUI版本」7 次 → 设置 → 更多设置 → 开发者选项。";
            mock = "开发者选项 → 「选择模拟位置信息应用」→ 选「步道智跑」。";
            battery = "设置 → 应用设置 → 应用管理 → 步道智跑 → 省电策略 → 无限制。";
            location = "设置 → 应用设置 → 应用管理 → 步道智跑 → 权限 → 定位 → 仅使用期间允许 / 精确位置。";
        } else if (HUAWEI.equals(b)) {
            a11y = "设置 → 搜「无障碍」→ 无障碍 → 已下载的服务 → 「步道智跑 · 全自动助手」 → 开启。";
            dev = "设置 → 关于手机 → 连点「版本号」7 次（输入锁屏密码）→ 设置 → 系统和更新 → 开发人员选项。";
            mock = "开发人员选项 → 「选择模拟位置信息应用」→ 步道智跑。鸿蒙 4.2+ 列表为空时，先到 设置 → 隐私 → 权限管理 → 位置服务 → 打开「模拟定位」。";
            battery = "设置 → 电池 → 更多电池设置 → 应用启动管理 → 步道智跑 → 手动管理，允许自启动 + 后台活动。";
            location = "设置 → 安全 → 定位服务 → 开启并选高精度；应用权限给「精确位置」。";
        } else if (HONOR.equals(b)) {
            a11y = "设置 → 辅助功能 → 无障碍 → 已下载的服务 → 「步道智跑 · 全自动助手」 → 开启。";
            dev = "设置 → 关于手机 → 连点版本号 7 次 → 设置 → 系统和更新 → 开发人员选项。";
            mock = "开发人员选项 → 「选择模拟位置信息应用」→ 步道智跑。";
            battery = "设置 → 电池 → 更多电池设置 → 应用启动管理 → 步道智跑 → 允许后台活动。";
            location = "设置 → 应用 → 应用管理 → 步道智跑 → 权限 → 位置 → 精确位置。";
        } else if (OPPO.equals(b)) {
            a11y = "设置 → 其他设置 → 无障碍 → 已下载的服务 → 「步道智跑 · 全自动助手」 → 开启。";
            dev = "设置 → 关于本机 → 版本信息 → 连点「版本号」7 次 → 设置 → 其他设置 → 开发者选项。";
            mock = "开发者选项 → 打开顶部总开关 → 打开「允许模拟位置」→ 下方出现「选择模拟位置信息应用」→ 选步道智跑。";
            battery = "设置 → 电池 → 更多电池设置 → 后台高耗电 → 允许步道智跑；应用管理里关掉省电限制。";
            location = "设置 → 其他设置 → 设备与隐私 → 位置信息 → 高精度；应用权限给精确位置。";
        } else if (VIVO.equals(b)) {
            a11y = "设置 → 系统管理 → 无障碍 → 已下载的服务 → 「步道智跑 · 全自动助手」 → 开启。";
            dev = "设置 → 系统管理 → 关于手机 → 版本信息 → 连点版本号 7 次 → 设置 → 系统管理 → 开发者选项。";
            mock = "开发者选项 → 「选择模拟位置信息应用」→ 步道智跑。";
            battery = "i管家 → 软件管理 → 自启动 → 允许步道智跑；设置 → 电池 → 后台高耗电 → 允许。";
            location = "设置 → 其他网络与连接 → 定位 → 高精度；应用权限给精确位置。";
        } else if (SAMSUNG.equals(b)) {
            a11y = "设置 → 辅助功能 → 已安装的服务 → 「步道智跑 · 全自动助手」 → 打开开关 → 允许。";
            dev = "设置 → 关于手机 → 软件信息 → 连点「版本号」7 次 → 返回设置 → 开发者选项。";
            mock = "开发者选项 → 「选择模拟位置应用」→ 步道智跑。";
            battery = "设置 → 电池和设备维护 → 电池 → 后台使用限制 → 步道智跑加入「未受限制应用」。";
            location = "设置 → 位置信息 → 定位方法 → 高精度；应用权限给「精确位置」。";
        } else if (MEIZU.equals(b)) {
            a11y = "设置 → 辅助功能 → 无障碍 → 已下载的服务 → 步道智跑 → 开启。";
            dev = "设置 → 关于手机 → 连点版本号 7 次 → 设置 → 辅助功能 → 开发者选项。";
            mock = "开发者选项 → 「选择模拟位置信息应用」→ 步道智跑。";
            battery = "设置 → 电池 → 后台管理 → 步道智跑 → 允许后台运行。";
            location = "设置 → 定位服务 → 高精度；应用权限给精确位置。";
        } else if (ZTE.equals(b)) {
            a11y = "设置 → 系统 → 无障碍 → 已下载的服务 → 步道智跑 → 开启。";
            dev = "设置 → 关于手机 → 连点版本号 7 次 → 设置 → 系统 → 开发者选项。";
            mock = "开发者选项 → 「选择模拟位置信息应用」→ 步道智跑。";
            battery = "设置 → 电池 → 后台高耗电 → 允许步道智跑。";
            location = "设置 → 位置 → 高精度；应用权限给精确位置。";
        } else if (LENOVO.equals(b)) {
            a11y = "设置 → 辅助功能 → 无障碍 → 已安装的服务 → 步道智跑 → 开启。";
            dev = "设置 → 关于手机 → 连点「版本号 / Build Number」7 次 → 设置 → 系统 → 开发者选项。";
            mock = "开发者选项 → 「选择模拟位置信息应用」→ 步道智跑。";
            battery = "设置 → 电池 → 后台运行管理 → 步道智跑 → 允许。";
            location = "设置 → 位置信息 → 高精度；应用权限给精确位置。";
        } else if (GOOGLE.equals(b)) {
            a11y = "设置 → 辅助功能 → 已安装的应用 → 步道智跑 · 全自动助手 → 开启。";
            dev = "设置 → 关于手机 → 连点「版本号」7 次 → 设置 → 系统 → 开发者选项。";
            mock = "开发者选项 → 「选择模拟位置信息应用」→ 步道智跑。";
            battery = "设置 → 应用 → 步道智跑 → 电池 → 不受限制。";
            location = "设置 → 位置信息 → 精确度 → 高精度；权限给精确位置。";
        } else {
            a11y = "设置 → 搜「无障碍」→ 已下载的服务 / 已安装的应用 → 步道智跑 → 开启。";
            dev = "设置 → 关于手机 → 连点「版本号」7 次 → 设置 → 系统 → 开发者选项。";
            mock = "开发者选项 → 下滑找「选择模拟位置信息应用 / 模拟位置应用」→ 选步道智跑。";
            battery = "设置 → 应用管理 → 步道智跑 → 电池 → 不受限制 / 允许后台。";
            location = "设置 → 位置信息 → 高精度；应用权限给精确位置。";
        }

        String crash = "权限给完仍闪退：先别急着重装。打开本页底部「导出诊断日志」，"
                + "把生成的 txt 发我 QQ ***REDACTED***，里面写清机型、Android 版本、崩溃堆栈和当时权限状态。";
        String vm = "环境说明：真机已实测可跑通步道乐跑；VMOS / 云手机 / 虚拟机未实测，"
                + "不保证可用。优先用真机。";

        try {
            JSONObject o = new JSONObject();
            o.put("device", Build.MODEL);
            o.put("rom", label(ctx));
            o.put("a11y", a11y);
            o.put("dev", dev);
            o.put("mock", mock);
            o.put("battery", battery);
            o.put("location", location);
            o.put("crash", crash);
            o.put("universal", universal());
            o.put("vm", vm);
            return o.toString();
        } catch (Throwable t) {
            return "{}";
        }
    }
}
