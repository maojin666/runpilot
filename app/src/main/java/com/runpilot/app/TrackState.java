package com.runpilot.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.List;

/**
 * 轨迹状态机（Xposed 模块在目标进程内运行）。
 *
 * 它读取由 App 配置端写出的共享 JSON（当前路线 WGS84 点列 + 配速 + 起始时间），
 * 按真实墙钟时间推进「已跑距离」，再用 PaceModel 计算瞬时速度，
 * 通过 RouteUtils.positionAt 求出此刻应报告的坐标/朝向/速度。
 *
 * hook 的 getter（Location / BDLocation）全部从 current() 取数，
 * 保证同一时刻所有定位来源看到的是同一条平滑轨迹。
 */
public final class TrackState implements LocSource {

    /** 配置端与 hook 端都按这个顺序写/读，取第一个存在的。 */
    public static final String[] CONFIG_PATHS = new String[]{
            "/sdcard/Download/runpilot_active.json",
            "/sdcard/runpilot_active.json",
            "/storage/emulated/0/Download/runpilot_active.json"
    };

    public static final class Fix {
        public final double lat;        // WGS84
        public final double lng;        // WGS84
        public final float speed;       // m/s
        public final float bearing;     // 0..360
        public final float accuracy;    // m
        public final long timeMs;
        public final double altitude;   // m（海拔，微信防风控用）

        public Fix(double lat, double lng, float speed, float bearing, float accuracy, long timeMs) {
            this(lat, lng, speed, bearing, accuracy, timeMs, 28.0);
        }

        public Fix(double lat, double lng, float speed, float bearing, float accuracy,
                   long timeMs, double altitude) {
            this.lat = lat;
            this.lng = lng;
            this.speed = speed;
            this.bearing = bearing;
            this.accuracy = accuracy;
            this.timeMs = timeMs;
            this.altitude = altitude;
        }
    }

    private static TrackState instance;

    public static synchronized TrackState get() {
        if (instance == null) instance = new TrackState();
        return instance;
    }

    private List<GeoPoint> route = new ArrayList<GeoPoint>();
    private double targetDistance = 800;
    private double baseSpeed = 3.6;
    private int paceMode = PaceModel.MODE_REAL;
    private boolean reverse = false;
    private double routeJitterM = 1.8;   // 路线抖动幅度（米），0 关闭
    private boolean stepSim = true;      // v3.27：步数/传感器仿真开关
    private boolean running = false;
    private long startMs = 0L;

    private PaceModel pace;
    private double traveled = 0.0;
    private long lastTickMs = 0L;
    private long configMtime = -1L;
    private long lastCheckMs = 0L;
    private Fix cached;

    private TrackState() { }

    /** 返回当前是否处于注入态。轻量检查：每 250ms 才 stat 一次配置文件。 */
    public synchronized boolean isActive() {
        long now = System.currentTimeMillis();
        if (now - lastCheckMs > 250) {
            lastCheckMs = now;
            reloadIfChanged();
        }
        return running && route.size() >= 2;
    }

    private void reloadIfChanged() {
        File found = null;
        for (String p : CONFIG_PATHS) {
            File f = new File(p);
            if (f.exists()) { found = f; break; }
        }
        if (found == null) {
            running = false;
            configMtime = -1L;
            return;
        }
        long mt = found.lastModified();
        if (mt == configMtime) return;
        configMtime = mt;
        // v3.27：新配置落下=新一次跑步，重置步数引擎基准（真实计步器锚点
        // 与派生步数都从零重取），避免上一次的步数被累计进这一次的里程。
        StepEngine.reset();

        String text = readFile(found);
        if (text == null || text.length() == 0) {
            running = false;
            return;
        }
        try {
            JSONObject o = new JSONObject(text);
            running = o.optBoolean("running", false);
            // 【v3.5 风控】模块侧独立钳制，不信任写端。
            // 配置文件在公共 Download，任意 App 可写；若被塞进 speed=30、distance=200，
            // 乐跑会看到 1 公里/分钟的瞬移，直接判异常并可能连累账号。
            double d = o.optDouble("distance", 800);
            double s = o.optDouble("speed", 3.6);
            if (Double.isNaN(d) || d < 100 || d > 21000) d = 800;
            if (Double.isNaN(s) || s < 1.7 || s > 5.0) s = 3.6;
            targetDistance = d;
            baseSpeed = s;
            paceMode = o.optInt("paceMode", PaceModel.MODE_REAL);
            reverse = o.optBoolean("reverse", false);
            routeJitterM = o.optDouble("routeJitter", 1.8);
            if (routeJitterM < 0 || routeJitterM > 5) routeJitterM = 1.8;
            stepSim = o.optBoolean("stepSim", true);

            List<GeoPoint> pts = new ArrayList<GeoPoint>();
            JSONArray arr = o.optJSONArray("route");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONArray pair = arr.optJSONArray(i);
                    if (pair == null || pair.length() < 2) continue;
                    double lat = pair.optDouble(0, Double.NaN);
                    double lng = pair.optDouble(1, Double.NaN);
                    if (Double.isNaN(lat) || Double.isNaN(lng)) continue;
                    if (Math.abs(lat) > 90 || Math.abs(lng) > 180) continue;
                    pts.add(new GeoPoint(lat, lng));
                }
            }
            route = pts;
            pace = new PaceModel(baseSpeed, paceMode);
            traveled = Math.max(0, o.optDouble("progress", 0));
            startMs = System.currentTimeMillis();
            lastTickMs = startMs;
            cached = null;
        } catch (Exception e) {
            running = false;
        }
    }

    private static String readFile(File f) {
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader(f));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (r != null) try { r.close(); } catch (Exception ignored) { }
        }
    }

    /** 计算此刻应报告的定位。可被高频调用，内部按墙钟增量推进。 */
    public synchronized Fix current() {
        long now = System.currentTimeMillis();
        if (!isActive()) return null;

        long elapsedSec = Math.max(0, (now - startMs) / 1000L);
        double dt = (now - lastTickMs) / 1000.0;
        if (dt < 0) dt = 0;
        if (dt > 1.0) dt = 1.0;   // 防止后台冻结后出现跳变
        lastTickMs = now;

        double curve = 0.86;
        double v = pace.speedAt(elapsedSec, traveled, targetDistance, curve);
        traveled += v * dt;
        if (traveled > targetDistance) traveled = targetDistance;

        RouteUtils.Position pos = RouteUtils.positionAt(route, traveled, reverse);
        // 精度随配速起伏轻微波动，像真实 GPS，避免恒定值。
        // 范围 3~7m：真实开阔地 GPS 的典型精度；太大（>8m）乐跑会判「GPS信号弱」不计里程。
        float acc = 3f + (float) (Math.abs(Math.sin(elapsedSec / 7.0)) * 4.0);

        // 路线抖动：真实 GPS 轨迹不会完美贴合几何线，而是绕着路线左右小幅漂移。
        // 用 traveled（已跑距离）驱动低频正弦叠加，保证轨迹连续、可复现，不是逐帧乱跳。
        // 幅度克制：横向峰值约 2.2m、纵向约 1.2m，避免明显跑出内道。
        double jt = traveled / 11.0;
        double lateralM = routeJitterM * (0.62 * Math.sin(jt)
                + 0.30 * Math.sin(jt * 2.3 + 0.7));
        double forwardM = routeJitterM * (0.34 * Math.sin(jt * 1.3 + 1.2)
                + 0.16 * Math.cos(jt * 2.7));
        double br = Math.toRadians(pos.bearing);
        // 前进方向=(sin br, cos br)，右横向=(cos br, -sin br)
        double dEast = forwardM * Math.sin(br) + lateralM * Math.cos(br);
        double dNorth = forwardM * Math.cos(br) - lateralM * Math.sin(br);
        double dLat = dNorth / 111320.0;
        double dLng = dEast / (111320.0 * Math.max(0.05, Math.cos(Math.toRadians(pos.point.lat))));
        double jitLat = pos.point.lat + dLat;
        double jitLng = pos.point.lng + dLng;
        // 方位角也轻微抖动（真实 GPS 方向会小幅摆动）
        float jitBearing = (float) ((pos.bearing + 3.0 * Math.sin(jt * 1.7) + 360) % 360);

        cached = new Fix(jitLat, jitLng, (float) v, jitBearing, acc, now);
        return cached;
    }

    /** 供 hook 在停止时落盘当前进度（可选）。 */
    public synchronized double progress() { return traveled; }

    /** v3.27：步数/传感器仿真是否开启（默认开，由配置端控制）。 */
    public synchronized boolean stepSimEnabled() {
        reloadIfChanged();
        return stepSim;
    }
}
