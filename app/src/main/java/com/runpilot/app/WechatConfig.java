package com.runpilot.app;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 微信静态定位配置写入器（App 配置端 → Xposed hook 端）。
 *
 * 两端进程 UID 不同、无法共享 SharedPreferences，故走公共 Download 目录。
 * 防风控需要额外写入「真实起点」「渐进方式」「抖动强度」，让 hook 端从起点
 * 平滑移动到打卡点，而不是瞬移。
 */
public final class WechatConfig {

    private WechatConfig() { }

    /** 渐进方式：智能（有起点才渐进）/ 步行 / 骑行 / 驾车 / 即时到位。 */
    public static final String APPROACH_RIDE = "ride";
    public static final String APPROACH_WALK = "walk";
    public static final String APPROACH_DRIVE = "drive";
    public static final String APPROACH_INSTANT = "instant";

    /**
     * 写入打卡点并激活（防风控版）。
     *
     * @param lat WGS84 目标纬度
     * @param lng WGS84 目标经度
     * @param accuracy 上报精度（米），建议 3~8
     * @param startLat 真实起点 WGS84 纬度（0 之前的合法值；NaN 表示无起点）
     * @param startLng 真实起点 WGS84 经度
     * @param approach 渐进方式，见 APPROACH_* 常量
     * @param jitter 到达后微抖动幅度（米），0 关闭，建议 2~4
     * @param cellSim v3.24：是否开启基站模拟（多源一致性），建议 true
     */
    public static boolean writeStatic(double lat, double lng, float accuracy,
                                      double startLat, double startLng,
                                      String approach, double jitter, boolean cellSim) {
        if (Double.isNaN(lat) || Double.isNaN(lng)) return false;
        if (Math.abs(lat) > 90 || Math.abs(lng) > 180) return false;
        try {
            JSONObject o = new JSONObject();
            o.put("running", true);
            o.put("mode", "static");
            o.put("lat", lat);
            o.put("lng", lng);
            o.put("accuracy", accuracy);
            o.put("target", "com.tencent.mm");
            o.put("cellSim", cellSim);
            // 防风控字段
            boolean hasStart = !Double.isNaN(startLat) && !Double.isNaN(startLng)
                    && Math.abs(startLat) <= 90 && Math.abs(startLng) <= 180;
            if (hasStart) {
                o.put("startLat", startLat);
                o.put("startLng", startLng);
            }
            o.put("approach", approach == null ? APPROACH_RIDE : approach);
            o.put("jitter", jitter);
            o.put("startMs", System.currentTimeMillis());
            // 递增序号：让两次打卡的抖动轨迹不同
            o.put("seq", Math.abs(System.currentTimeMillis() % 1000000L));
            return writeAll(o.toString());
        } catch (Exception e) {
            return false;
        }
    }

    /** 兼容旧调用：完整 7 参版本，基站模拟默认开启。 */
    public static boolean writeStatic(double lat, double lng, float accuracy,
                                      double startLat, double startLng,
                                      String approach, double jitter) {
        return writeStatic(lat, lng, accuracy, startLat, startLng, approach, jitter, true);
    }

    /** 兼容旧调用：无起点的静态写入。 */
    public static boolean writeStatic(double lat, double lng, float accuracy) {
        return writeStatic(lat, lng, accuracy, Double.NaN, Double.NaN, APPROACH_INSTANT, 3.0, true);
    }

    /** 停止接管微信定位。 */
    public static boolean stop() {
        try {
            JSONObject o = new JSONObject();
            o.put("running", false);
            return writeAll(o.toString());
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean writeAll(String text) {
        boolean any = false;
        for (String path : WechatState.CONFIG_PATHS) {
            try {
                File f = new File(path);
                File parent = f.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                FileOutputStream out = new FileOutputStream(f, false);
                try {
                    out.write(text.getBytes("UTF-8"));
                    out.flush();
                    any = true;
                } finally {
                    out.close();
                }
            } catch (Exception ignored) {
                // 某路径不可写就试下一个
            }
        }
        return any;
    }
}
