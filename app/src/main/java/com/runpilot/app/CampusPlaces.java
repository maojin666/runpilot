package com.runpilot.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** 读取 assets/campus_places.json —— 福建师范大学旗山校区教学楼预设（GCJ-02）。 */
public final class CampusPlaces {

    public static final class Place {
        public final String id;
        public final String name;
        public final String group;
        public final double latGcj;
        public final double lngGcj;
        public final boolean anchor;   // 是否为腾讯地图实测 POI 锚点

        Place(String id, String name, String group, double latGcj, double lngGcj, boolean anchor) {
            this.id = id;
            this.name = name;
            this.group = group;
            this.latGcj = latGcj;
            this.lngGcj = lngGcj;
            this.anchor = anchor;
        }

        /** 返回 WGS84 坐标（WechatState 内部统一用 WGS84）。 */
        public double[] wgs84() {
            return GeoUtils.gcj02ToWgs84(latGcj, lngGcj);
        }
    }

    private CampusPlaces() { }

    public static List<Place> load(Context c) {
        List<Place> out = new ArrayList<Place>();
        try {
            // v3.21：优先读在线热更缓存，回落内置 assets
            String json = HotAssets.readText(c, "campus_places.json");
            if (json == null || json.trim().isEmpty())
                json = readAsset(c, "campus_places.json");
            JSONObject root = new JSONObject(json);
            JSONArray arr = root.getJSONArray("places");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String id = o.optString("id", "");
                String name = o.optString("name", "");
                String group = o.optString("group", "");
                double lat = o.optDouble("lat", Double.NaN);
                double lng = o.optDouble("lng", Double.NaN);
                boolean anchor = o.optBoolean("anchor", false);
                if (id.length() == 0 || name.length() == 0) continue;
                if (Double.isNaN(lat) || Double.isNaN(lng)) continue;
                out.add(new Place(id, name, group, lat, lng, anchor));
            }
        } catch (Exception ignored) { }
        return out;
    }

    private static String readAsset(Context c, String name) throws IOException {
        InputStream in = c.getAssets().open(name);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            in.close();
        }
    }
}
