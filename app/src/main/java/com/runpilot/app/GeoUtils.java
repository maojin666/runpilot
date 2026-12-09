package com.runpilot.app;

/**
 * WGS84 与 GCJ-02（高德/腾讯等国内底图使用的火星坐标）互转。
 * 设备 GPS 与 Android Location 是 WGS84；高德瓦片是 GCJ-02。
 * 地图上显示时转 GCJ-02，画完传回 WGS84 再注入系统。
 */
public final class GeoUtils {
    private static final double PI = Math.PI;
    private static final double A = 6378245.0;
    private static final double EE = 0.00669342162296594323;

    private GeoUtils() { }

    private static boolean outOfChina(double lng, double lat) {
        return lng < 73.66 || lng > 135.05 || lat < 3.86 || lat > 53.55;
    }

    private static double transformLat(double x, double y) {
        double ret = -100 + 2 * x + 3 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x));
        ret += (20 * Math.sin(6 * x * PI) + 20 * Math.sin(2 * x * PI)) * 2 / 3;
        ret += (20 * Math.sin(y * PI) + 40 * Math.sin(y / 3 * PI)) * 2 / 3;
        ret += (160 * Math.sin(y / 12 * PI) + 320 * Math.sin(y * PI / 30)) * 2 / 3;
        return ret;
    }

    private static double transformLng(double x, double y) {
        double ret = 300 + x + 2 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x));
        ret += (20 * Math.sin(6 * x * PI) + 20 * Math.sin(2 * x * PI)) * 2 / 3;
        ret += (20 * Math.sin(x * PI) + 40 * Math.sin(x / 3 * PI)) * 2 / 3;
        ret += (150 * Math.sin(x / 12 * PI) + 300 * Math.sin(x / 30 * PI)) * 2 / 3;
        return ret;
    }

    /** 返回 {lat, lng} */
    public static double[] wgs84ToGcj02(double lat, double lng) {
        if (outOfChina(lng, lat)) return new double[]{lat, lng};
        double dLat = transformLat(lng - 105, lat - 35);
        double dLng = transformLng(lng - 105, lat - 35);
        double radLat = lat / 180 * PI;
        double magic = Math.sin(radLat);
        magic = 1 - EE * magic * magic;
        double sqrtMagic = Math.sqrt(magic);
        dLat = dLat * 180 / ((A * (1 - EE)) / (magic * sqrtMagic) * PI);
        dLng = dLng * 180 / (A / sqrtMagic * Math.cos(radLat) * PI);
        return new double[]{lat + dLat, lng + dLng};
    }

    /** 返回 {lat, lng} */
    public static double[] gcj02ToWgs84(double lat, double lng) {
        if (outOfChina(lng, lat)) return new double[]{lat, lng};
        double wLat = lat, wLng = lng;
        for (int i = 0; i < 5; i++) {
            double[] g = wgs84ToGcj02(wLat, wLng);
            wLat += lat - g[0];
            wLng += lng - g[1];
        }
        return new double[]{wLat, wLng};
    }

    // ---- GCJ-02 <-> BD-09（百度地图 SDK 的 BDLocation 用 BD-09）----
    private static final double X_PI = PI * 3000.0 / 180.0;

    /** GCJ-02 转 BD-09，返回 {lat, lng}。 */
    public static double[] gcj02ToBd09(double lat, double lng) {
        double x = lng, y = lat;
        double z = Math.sqrt(x * x + y * y) + 0.00002 * Math.sin(y * X_PI);
        double theta = Math.atan2(y, x) + 0.000003 * Math.cos(x * X_PI);
        double bdLng = z * Math.cos(theta) + 0.0065;
        double bdLat = z * Math.sin(theta) + 0.006;
        return new double[]{bdLat, bdLng};
    }

    /** WGS84 直接转 BD-09，返回 {lat, lng}。 */
    public static double[] wgs84ToBd09(double lat, double lng) {
        double[] g = wgs84ToGcj02(lat, lng);
        return gcj02ToBd09(g[0], g[1]);
    }

    /** 两点球面距离（米），Haversine。 */
    public static double distanceMeters(double lat1, double lng1, double lat2, double lng2) {
        final double R = 6371000.0;
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1, dl = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2)
                + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * R * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }
}
