package com.runpilot.app;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

/**
 * 微信静态定位源（秒应小程序定位签到用）—— 防风控版。
 *
 * 老版本的问题（会被微信风控识别）：
 *   1) 从真实位置「瞬移」到打卡点，经纬度突变；
 *   2) 到达后坐标恒定、speed=0、精度恒定 5m、海拔恒定 28m，是典型的假数据特征。
 *
 * 本版的对策：
 *   A) 渐进移动：从 App 写入的真实起点，按「步行/骑行/驾车」的合理速度平滑过渡到
 *      打卡点（smoothstep 缓动，起步与到达都有加减速），消除瞬移。
 *   B) 平滑微抖动：到达后坐标在几米范围内做低频随机漂移（多正弦叠加，不是逐帧独立随机），
 *      速度/精度/海拔/方位角都随之自然起伏，避免恒定值。
 *   C) 时间戳单调连续，误差范围合理。
 *
 * 配置由 App 配置端写出，路径与 TrackState 分开，避免和乐跑轨迹互相覆盖。
 */
public final class WechatState implements LocSource {

    public static final String[] CONFIG_PATHS = new String[]{
            "/sdcard/Download/runpilot_wechat.json",
            "/sdcard/runpilot_wechat.json",
            "/storage/emulated/0/Download/runpilot_wechat.json"
    };

    // 到达方式对应的合理速度（m/s）
    public static final double SPEED_WALK = 1.4;
    public static final double SPEED_RIDE = 4.2;
    public static final double SPEED_DRIVE = 9.0;

    private static WechatState instance;

    public static synchronized WechatState get() {
        if (instance == null) instance = new WechatState();
        return instance;
    }

    private boolean running = false;

    // 目标点（WGS84）
    private double targetLat = Double.NaN;
    private double targetLng = Double.NaN;
    // 起点（WGS84）；无起点时退化为静态到位
    private double startLat = Double.NaN;
    private double startLng = Double.NaN;
    private boolean hasStart = false;

    private double approachSpeed = SPEED_RIDE; // 渐进移动速度 m/s
    private double jitterM = 3.0;              // 微抖动幅度（米），0 关闭
    private float baseAccuracy = 5f;           // 基础精度
    private double baseAltitude = 32.0;        // 基础海拔（旗山校区约 30m）
    private boolean cellSim = true;            // v3.24：基站模拟开关，默认开启

    private long startMs = 0L;      // 开始移动时刻
    /**
     * 【v3.5 风控修正】配置写入时刻。
     * 旧版微信定位一旦写入就永久生效：打卡完忘了关，下次打开微信上报的还是上一次的
     * 教学楼坐标 —— 这是最容易被秒应/微信风控抓到的模式（「人在宿舍，位置却在教室」）。
     * 现在配置超过 {@link #EXPIRE_MS} 自动失效，必须重新写一次配置才生效。
     */
    private long configWrittenMs = 0L;
    private static final long EXPIRE_MS = 30L * 60L * 1000L;   // 30 分钟
    private long moveDurationMs = 0L;
    private double legDistanceM = 0.0; // 起点到终点直线距离
    private double legBearing = 0f;    // 起点到终点方位角

    private long configMtime = -1L;
    private long lastCheckMs = 0L;
    private long lastTimeMs = 0L;    // 保证时间戳单调

    // 抖动相位与随机种子（由配置序号派生，避免每次 reload 都相同）
    private double jitterPhase = 0.0;
    private double seedA = 0.0;
    private double seedB = 1.7;

    private TrackState.Fix cached;

    private WechatState() { }

    @Override
    public synchronized boolean isActive() {
        long now = System.currentTimeMillis();
        if (now - lastCheckMs > 200) {
            lastCheckMs = now;
            reloadIfChanged();
        }
        if (!running || Double.isNaN(targetLat) || Double.isNaN(targetLng)) return false;
        // 过期保护：超过 30 分钟自动放弃接管，避免陈旧打卡点长期挂在微信上
        if (configWrittenMs > 0 && now - configWrittenMs > EXPIRE_MS) {
            running = false;
            return false;
        }
        return true;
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

        String text = readFile(found);
        if (text == null || text.length() == 0) {
            running = false;
            return;
        }
        try {
            JSONObject o = new JSONObject(text);
            running = o.optBoolean("running", false);
            targetLat = o.optDouble("lat", Double.NaN);
            targetLng = o.optDouble("lng", Double.NaN);
            baseAccuracy = (float) o.optDouble("accuracy", 5.0);
            if (baseAccuracy < 2f || baseAccuracy > 40f) baseAccuracy = 5f;
            baseAltitude = o.optDouble("altitude", 32.0);

            // 起点与渐进参数
            double slat = o.optDouble("startLat", Double.NaN);
            double slng = o.optDouble("startLng", Double.NaN);
            hasStart = !Double.isNaN(slat) && !Double.isNaN(slng)
                    && Math.abs(slat) <= 90 && Math.abs(slng) <= 180
                    && !Double.isNaN(targetLat) && !Double.isNaN(targetLng);
            startLat = slat;
            startLng = slng;

            String profile = o.optString("approach", "ride");
            if ("walk".equals(profile)) approachSpeed = SPEED_WALK;
            else if ("drive".equals(profile)) approachSpeed = SPEED_DRIVE;
            else if ("instant".equals(profile)) approachSpeed = 0.0; // 即时到位
            else approachSpeed = SPEED_RIDE;

            jitterM = o.optDouble("jitter", 3.0);
            if (jitterM < 0 || jitterM > 12) jitterM = 3.0;
            // v3.24：基站模拟开关，缺省开启（老配置也自动受益）
            cellSim = o.optBoolean("cellSim", true);

            if (Math.abs(targetLat) > 90 || Math.abs(targetLng) > 180) {
                running = false;
                targetLat = Double.NaN;
                targetLng = Double.NaN;
                return;
            }

            // 计时起点：优先用配置里的墙钟（两端一致），异常时用当前时间
            long cfgStart = o.optLong("startMs", 0L);
            long now = System.currentTimeMillis();
            // 过期判断用配置里原始的写入时刻，不能被下面的「异常重置」覆盖，
            // 否则每次 reload 都把时间刷新成 now，就永远不会过期了。
            configWrittenMs = (cfgStart > 0 && cfgStart <= now + 60_000L) ? cfgStart : now;
            if (cfgStart <= 0 || cfgStart > now + 60_000L || now - cfgStart > 10 * 60_000L) {
                cfgStart = now;
            }
            startMs = cfgStart;

            if (hasStart && approachSpeed > 0) {
                legDistanceM = distanceMeters(startLat, startLng, targetLat, targetLng);
                legBearing = bearingDeg(startLat, startLng, targetLat, targetLng);
                moveDurationMs = (long) (legDistanceM / approachSpeed * 1000.0);
                if (moveDurationMs < 1500L) moveDurationMs = 1500L;
                if (moveDurationMs > 180_000L) moveDurationMs = 180_000L;
            } else {
                // 即时到位 / 无起点：直接落在目标点
                legDistanceM = 0.0;
                moveDurationMs = 0L;
                legBearing = (float) (Math.random() * 360.0);
            }

            // 用配置序号派生种子，让每次打卡的抖动轨迹不同但可复现
            long seq = o.optLong("seq", now);
            seedA = (seq % 997) * 0.017;
            seedB = (seq % 7919) * 0.0031 + 1.7;
            jitterPhase = seedA;

            cached = null;
            lastTimeMs = 0L;
        } catch (Exception e) {
            running = false;
        }
    }

    /**
     * 计算此刻应报告的定位。可被高频调用，内部按墙钟推进渐进与抖动。
     */
    @Override
    public synchronized TrackState.Fix current() {
        if (!isActive()) return null;
        long now = System.currentTimeMillis();
        if (lastTimeMs > now) now = lastTimeMs; // 单调
        lastTimeMs = now;

        double baseLat = targetLat;
        double baseLng = targetLng;
        float moveSpeed = 0f;
        float baseBearing = (float) legBearing;
        boolean moving = false;

        if (hasStart && moveDurationMs > 0) {
            double p = (now - startMs) / (double) moveDurationMs;
            if (p < 0) p = 0;
            if (p > 1) p = 1;
            // smoothstep 缓动：起步、到达都平滑，中段接近设定速度
            double ease = p * p * (3.0 - 2.0 * p);
            baseLat = startLat + (targetLat - startLat) * ease;
            baseLng = startLng + (targetLng - startLng) * ease;
            moving = p < 1.0;

            if (moving) {
                // smoothstep 的导数：6p(1-p)，峰值 1.5，故峰值速度约 1.5×设定速度
                double deriv = 6.0 * p * (1.0 - p);
                double v = approachSpeed * (0.35 + 1.1 * deriv);
                // 轻微速度起伏，避免匀速
                v *= 1.0 + 0.12 * Math.sin(jitterPhase * 2.3 + seedA);
                moveSpeed = (float) Math.max(0.2, Math.min(v, 22.0));
            }
        }

        // ---- 平滑微抖动（多正弦叠加，非逐帧独立随机）----
        // 关键：相位必须由墙钟驱动，不能按「调用次数」递增。微信可能一秒内高频读取
        // 几十次，若按次数递增会导致坐标漂移速度暴增；按墙钟则恒定约 0.7 弧度/秒。
        double elapsedS = (now - startMs) / 1000.0;
        jitterPhase = seedA + elapsedS * 0.7;
        double dLatM = 0.0, dLngM = 0.0;
        if (jitterM > 0) {
            dLatM = jitterM * (0.45 * Math.sin(jitterPhase * 1.1 + seedA)
                    + 0.30 * Math.sin(jitterPhase * 0.41 + seedB));
            dLngM = jitterM * (0.45 * Math.cos(jitterPhase * 0.93 + seedB)
                    + 0.30 * Math.cos(jitterPhase * 0.37 + seedA));
        }
        double[] offset = metersToDegrees(dLatM, dLngM, baseLat);
        double lat = baseLat + offset[0];
        double lng = baseLng + offset[1];

        // ---- 速度、精度、海拔、方位角真实化 ----
        float speed;
        if (moving) {
            speed = moveSpeed;
        } else {
            // 到达后：偶尔有极小位移，大部分时间静止
            speed = (float) Math.max(0.0, Math.abs(Math.sin(jitterPhase * 0.6 + seedA)) * 0.22 - 0.03);
        }
        float accuracy = baseAccuracy + (float) (2.2 * Math.sin(jitterPhase * 0.31 + seedB)
                + 1.4 * Math.cos(jitterPhase * 0.77 + seedA));
        if (accuracy < 3f) accuracy = 3f;
        if (accuracy > 20f) accuracy = 20f;

        float bearing = baseBearing;
        if (!moving) {
            bearing = (float) ((baseBearing + 12.0 * Math.sin(jitterPhase * 0.23 + seedA) + 360) % 360);
        } else {
            bearing = (float) ((baseBearing + 4.0 * Math.sin(jitterPhase * 0.9) + 360) % 360);
        }
        double altitude = baseAltitude + 0.9 * Math.sin(jitterPhase * 0.19 + seedB)
                + 0.5 * Math.cos(jitterPhase * 0.51 + seedA);

        cached = new TrackState.Fix(lat, lng, speed, bearing, accuracy, now, altitude);
        return cached;
    }

    /** v3.24：基站模拟是否开启（默认 true，由配置端写入）。 */
    public synchronized boolean cellSimEnabled() {
        reloadIfChanged();
        return cellSim;
    }

    /** 是否有真实起点（供 UI 判断是否可渐进）。 */
    public synchronized boolean hasStartPoint() {
        reloadIfChanged();
        return hasStart;
    }

    /** 当前渐进进度 0..1（供日志/调试；跨进程的 App 用配置 startMs 自行计算）。 */
    public synchronized double progress() {
        if (!isActive() || moveDurationMs <= 0) return 1.0;
        double p = (System.currentTimeMillis() - startMs) / (double) moveDurationMs;
        return Math.max(0.0, Math.min(1.0, p));
    }

    // ---------------- 几何工具 ----------------
    private static final double EARTH_R = 6371000.0;

    private static double distanceMeters(double lat1, double lng1, double lat2, double lng2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1;
        double dl = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2)
                + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * EARTH_R * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    private static double bearingDeg(double lat1, double lng1, double lat2, double lng2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dl = Math.toRadians(lng2 - lng1);
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        return (Math.toDegrees(Math.atan2(y, x)) + 360) % 360;
    }

    private static double[] metersToDegrees(double northM, double eastM, double atLat) {
        double dLat = northM / 111320.0;
        double dLng = eastM / (111320.0 * Math.max(0.05, Math.cos(Math.toRadians(atLat))));
        return new double[]{dLat, dLng};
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
}
