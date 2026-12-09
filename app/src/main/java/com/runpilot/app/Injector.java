package com.runpilot.app;

import android.content.Context;
import android.location.Location;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

/**
 * 唯一的定位写入通道。
 *
 * 以前 RunService 和自检各写一份，参数不一致（一处 1 秒一处 5 秒、一处给 extras
 * 一处不给），结果「自检通过但乐跑不出点」。现在统一到这里：
 *
 *  - GPS / NETWORK 两个 provider 都注册成 test provider（高德 fused 会同时读这两个）；
 *  - 每帧补齐 accuracy / speed / bearing / verticalAccuracy / speedAccuracy；
 *  - extras 里塞 satellites / maxCn0 / meanCn0 —— 高德用它们判断「信号强弱」，
 *    不塞就会被判成弱信号（界面上就是那句「GPS信号弱」）；
 *  - elapsedRealtimeNanos 严格单调递增，系统会丢弃乱序帧。
 */
public final class Injector {

    private static final String TAG = "RunPilotInject";

    /** 帧间隔：真实 GPS 通常 1Hz，这里 500ms 给高德更快的收敛机会。 */
    public static final long INTERVAL_MS = 500L;

    private static final String[] TARGETS = {
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
    };

    private static long lastNanos;

    private Injector() { }

    /** 注册 test provider。返回 false 表示没有 mock 授权。 */
    public static boolean prepare(LocationManager lm) {
        if (lm == null) return false;
        boolean ok = true;
        for (String name : TARGETS) {
            boolean sat = LocationManager.GPS_PROVIDER.equals(name);
            try { lm.removeTestProvider(name); } catch (Throwable ignored) { }
            try {
                lm.addTestProvider(name,
                        !sat,            // requiresNetwork
                        sat,             // requiresSatellite
                        !sat,            // requiresCell
                        false,           // hasMonetaryCost
                        true,            // supportsAltitude
                        true,            // supportsSpeed
                        true,            // supportsBearing
                        sat ? android.location.Criteria.POWER_HIGH : android.location.Criteria.POWER_LOW,
                        sat ? android.location.Criteria.ACCURACY_FINE : android.location.Criteria.ACCURACY_COARSE);
            } catch (SecurityException e) {
                ok = false;
            } catch (Throwable t) {
                // Android 12+ 对已存在的 provider 不抛异常；老系统会抛 "already exists"，
                // 这时直接 setTestProviderEnabled 也能接管。
                Log.w(TAG, "addTestProvider " + name + " : " + t);
            }
            try {
                lm.setTestProviderEnabled(name, true);
            } catch (SecurityException e) {
                ok = false;
            } catch (Throwable ignored) { }
        }
        return ok;
    }

    /** 写入一帧。 */
    public static boolean push(LocationManager lm, double lat, double lng,
                               double bearing, double speed, float accuracy) {
        if (lm == null) return false;
        long nowNanos = SystemClock.elapsedRealtimeNanos();
        if (nowNanos <= lastNanos) nowNanos = lastNanos + 1_000_000L;
        lastNanos = nowNanos;

        boolean ok = true;
        for (String name : TARGETS) {
            boolean sat = LocationManager.GPS_PROVIDER.equals(name);
            try {
                Location loc = new Location(name);
                loc.setLatitude(lat);
                loc.setLongitude(lng);
                // 网络 provider 精度别给太大：hAcc=40 那种会被高德判「信号弱」不计里程。
                loc.setAccuracy(sat ? accuracy : Math.max(accuracy, 8f));
                loc.setAltitude(28.0 + (sat ? 0 : 1));
                loc.setBearing((float) bearing);
                loc.setSpeed((float) Math.max(0, speed));
                loc.setTime(System.currentTimeMillis());
                loc.setElapsedRealtimeNanos(nowNanos);
                if (Build.VERSION.SDK_INT >= 26) {
                    loc.setVerticalAccuracyMeters(Math.max(1f, accuracy));
                    loc.setSpeedAccuracyMetersPerSecond(0.4f);
                    loc.setBearingAccuracyDegrees(3.0f);
                }
                loc.setExtras(gpsExtras(sat));
                lm.setTestProviderLocation(name, loc);
            } catch (SecurityException e) {
                ok = false;
            } catch (Throwable t) {
                Log.w(TAG, "setTestProviderLocation " + name + " : " + t);
                ok = false;
            }
        }
        return ok;
    }

    /** 高德读这几个 key 判断卫星数与信号质量；缺了就是「GPS信号弱」。 */
    private static Bundle gpsExtras(boolean sat) {
        Bundle b = new Bundle();
        // 卫星数给足：高德用 satellites + Cn0 判断信号强弱。
        // 12 颗 / 均值 34dB-Hz 是开阔地良好信号，不会再显示「GPS信号弱」。
        b.putInt("satellites", sat ? 16 : 8);
        b.putInt("maxCn0", sat ? 48 : 38);
        b.putInt("meanCn0", sat ? 38 : 30);
        b.putString("source", "gps");
        if (Build.VERSION.SDK_INT >= 26) {
            b.putInt("gnssStatus", 1);
        }
        return b;
    }

    /** 清掉 test provider，把系统还给真实 GPS。 */
    public static void clear(LocationManager lm) {
        if (lm == null) return;
        for (String name : TARGETS) {
            try { lm.clearTestProviderLocation(name); } catch (Throwable ignored) { }
            try { lm.setTestProviderEnabled(name, false); } catch (Throwable ignored) { }
            try { lm.removeTestProvider(name); } catch (Throwable ignored) { }
        }
        lastNanos = 0;
    }

    /**
     * 注入一帧后立刻回读，验证「系统确实在往外发这个坐标」。
     * 返回一行人类可读结论，直接贴到自检卡片上。
     */
    public static String probeReport(Context ctx, double lat, double lng) {
        StringBuilder sb = new StringBuilder();
        LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return "✗ 系统定位服务不可用";

        if (!MockGate.allowed(ctx)) {
            sb.append("✗ 模拟位置授权：未通过\n")
              .append("   → 开发者选项 → 选择模拟位置信息应用 → 勾选「步道智跑」\n");
            return sb.toString();
        }
        sb.append("✓ 模拟位置授权：已通过\n");

        if (!prepare(lm)) {
            sb.append("✗ provider 注册：被系统拒绝\n");
            return sb.toString();
        }
        if (!push(lm, lat, lng, 0, 0, 4f)) {
            sb.append("✗ 写入坐标：被系统拒绝（SecurityException）\n");
            return sb.toString();
        }
        sb.append(String.format(java.util.Locale.getDefault(),
                "· 写入坐标：%.6f, %.6f\n", lat, lng));

        Location read = null;
        try {
            read = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
        } catch (Throwable t) {
            sb.append("! 回读失败：").append(t.getMessage()).append("\n");
        }
        if (read == null) {
            sb.append("! 回读：系统还没有缓存帧，等 1~2 秒再点一次\n");
        } else {
            double d = distanceMeters(read.getLatitude(), read.getLongitude(), lat, lng);
            boolean mock = Build.VERSION.SDK_INT >= 18 && read.isFromMockProvider();
            sb.append(String.format(java.util.Locale.getDefault(),
                    "· 系统回读：%.6f, %.6f · 偏差 %.1f 米 · 模拟标记=%s\n",
                    read.getLatitude(), read.getLongitude(), d, mock ? "是" : "否"));
            if (d < 60) {
                sb.append("✓ 链路通：系统已经在向外广播模拟坐标\n");
                sb.append(mock
                        ? "   注：这里的「模拟标记=是」是正常的 —— 本应用进程里没有 Xposed，"
                          + "看不到模块的洗白效果。乐跑进程内的模块会把这个标记改成 false。"
                        : "   且未带模拟标记，乐跑应当直接接受");
            } else {
                sb.append("✗ 链路断：系统仍在发真实坐标，检查是否被别的虚拟定位软件占用\n");
            }
        }
        return sb.toString();
    }

    /** 球面距离，米。 */
    public static double distanceMeters(double lat1, double lng1, double lat2, double lng2) {
        double r = 6371000.0;
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1, dl = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2)
                + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * r * Math.asin(Math.min(1, Math.sqrt(a)));
    }
}
