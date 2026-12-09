package com.runpilot.app;

import java.util.ArrayList;
import java.util.List;

public final class RouteUtils {
    public static final String DEFAULT_ROUTE =
            "26.05080,119.20010\n" +
            "26.05160,119.20120\n" +
            "26.05240,119.20230\n" +
            "26.05120,119.20310\n" +
            "26.04990,119.20200\n" +
            "26.04930,119.20080\n" +
            "26.05080,119.20010";

    private RouteUtils() { }

    public static List<GeoPoint> parse(String text) {
        if (text == null || text.trim().length() == 0) {
            throw new IllegalArgumentException("路线不能为空");
        }
        List<GeoPoint> result = new ArrayList<GeoPoint>();
        String[] lines = text.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.length() == 0 || line.startsWith("#")) continue;
            String[] parts = line.split("[,\\s]+");
            if (parts.length < 2) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 行不是有效的经纬度");
            }
            try {
                double lat = Double.parseDouble(parts[0]);
                double lng = Double.parseDouble(parts[1]);
                if (lat < -90 || lat > 90 || lng < -180 || lng > 180) {
                    throw new NumberFormatException();
                }
                result.add(new GeoPoint(lat, lng));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 行坐标格式错误");
            }
        }
        if (result.size() < 2) {
            throw new IllegalArgumentException("至少需要 2 个路线点");
        }
        return result;
    }

    public static double length(List<GeoPoint> points) {
        double total = 0;
        for (int i = 0; i < points.size() - 1; i++) {
            total += points.get(i).distanceTo(points.get(i + 1));
        }
        return total;
    }

    public static class Position {
        public final GeoPoint point;
        public final double bearing;

        public Position(GeoPoint point, double bearing) {
            this.point = point;
            this.bearing = bearing;
        }
    }

    public static Position positionAt(List<GeoPoint> points, double distance, boolean autoReverse) {
        double total = length(points);
        if (total <= 0) {
            GeoPoint first = points.get(0);
            return new Position(first, 0);
        }
        double cycle = autoReverse ? total * 2 : total;
        double d = distance % cycle;
        if (d < 0) d += cycle;
        if (autoReverse && d > total) d = cycle - d;

        double walked = 0;
        for (int i = 0; i < points.size() - 1; i++) {
            GeoPoint a = points.get(i);
            GeoPoint b = points.get(i + 1);
            double seg = a.distanceTo(b);
            if (seg <= 0) continue;
            if (walked + seg >= d) {
                double ratio = (d - walked) / seg;
                if (ratio < 0) ratio = 0;
                if (ratio > 1) ratio = 1;
                double bearing = a.bearingTo(b);
                if (autoReverse && distance % cycle > total) {
                    bearing = (bearing + 180) % 360;
                }
                return new Position(a.interpolate(b, ratio), bearing);
            }
            walked += seg;
        }
        GeoPoint last = points.get(points.size() - 1);
        GeoPoint prev = points.get(points.size() - 2);
        return new Position(last, prev.bearingTo(last));
    }
}
