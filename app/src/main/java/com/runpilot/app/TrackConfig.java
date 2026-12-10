package com.runpilot.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;

/**
 * 配置桥：App 配置端把「当前路线 / 配速 / 目标距离 / 运行状态」写到公共 Download 目录，
 * Xposed 模块在乐跑进程里读取同一文件作为唯一轨迹源。
 *
 * 用公共目录是因为两端运行在不同 UID 的进程里，无法共享私有 SharedPreferences。
 */
public final class TrackConfig {

    private TrackConfig() { }

    /**
     * 风控钳制（很重要，别删）：
     *   乐跑对单次跑步有两个硬边界 —— 配速落在 3'00"~10'00"/km 之外、
     *   单次里程超过 21km，都会被标成「异常跑步」直接不计入成绩，
     *   多次异常还会影响账号。这里在写配置时就钳死，UI 输入再离谱也进不来。
     *   1.7 m/s ≈ 9'48"/km，5.0 m/s ≈ 3'20"/km，两端都留了安全余量。
     */
    private static final double MIN_SPEED = 1.7;
    private static final double MAX_SPEED = 5.0;
    private static final double MAX_KM = 21.0;

    /** 旧签名兼容：步数仿真默认开。 */
    public static boolean write(boolean running, List<GeoPoint> route, float targetKm,
                                float speed, int paceMode, boolean reverse, double progress) {
        return write(running, route, targetKm, speed, paceMode, reverse, progress, true);
    }

    /** 写入激活配置；running=true 表示 hook 应接管定位。
     *  stepSim v3.27：是否让系统计步器/加速度/陀螺仪随里程同步。 */
    public static boolean write(boolean running, List<GeoPoint> route, float targetKm,
                                float speed, int paceMode, boolean reverse, double progress,
                                boolean stepSim) {
        if (route == null || route.size() < 2) return false;
        try {
            double km = Math.max(1.0, Math.min(MAX_KM, targetKm));
            double sp = Math.max(MIN_SPEED, Math.min(MAX_SPEED, speed));
            JSONObject o = new JSONObject();
            o.put("running", running);
            o.put("distance", km * 1000.0);
            o.put("speed", sp);
            o.put("paceMode", paceMode);
            o.put("reverse", reverse);
            o.put("progress", progress);
            o.put("stepSim", stepSim);
            o.put("target", "com.lptiyu.tanke");

            JSONArray arr = new JSONArray();
            for (GeoPoint p : route) {
                JSONArray pair = new JSONArray();
                pair.put(p.lat);
                pair.put(p.lng);
                arr.put(pair);
            }
            o.put("route", arr);

            String text = o.toString();
            boolean any = false;
            for (String path : TrackState.CONFIG_PATHS) {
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
                    // 某个路径不可写，继续尝试下一个
                }
            }
            return any;
        } catch (Exception e) {
            return false;
        }
    }

    /** 停止：写一个 running=false 的配置，让 hook 立即放弃接管。 */
    public static boolean stop() {
        try {
            JSONObject o = new JSONObject();
            o.put("running", false);
            String text = o.toString();
            boolean any = false;
            for (String path : TrackState.CONFIG_PATHS) {
                try {
                    File f = new File(path);
                    FileOutputStream out = new FileOutputStream(f, false);
                    try {
                        out.write(text.getBytes("UTF-8"));
                        any = true;
                    } finally {
                        out.close();
                    }
                } catch (Exception ignored) { }
            }
            return any;
        } catch (Exception e) {
            return false;
        }
    }
}
