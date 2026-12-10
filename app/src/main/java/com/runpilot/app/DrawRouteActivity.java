package com.runpilot.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 全屏地图手绘路线页：内置 Leaflet + 高德瓦片。
 * 实时 GPS 定位 + 精度圈，手指画曲线 / 精准加点两种模式，
 * 保存时把 GCJ-02 转成 WGS84 写回 SharedPreferences。
 */
public class DrawRouteActivity extends Activity implements LocationListener {
    private static final String PREFS = "runpilot";
    private static final int REQ_LOC = 1201;

    private WebView web;
    private SharedPreferences prefs;
    private LocationManager locationManager;
    private boolean listening = false;

    // 地图页初始中心（WGS84），拿到实时定位后会被覆盖
    private double realLat = 26.05080;
    private double realLng = 119.20010;
    private float lastAccuracy = -1f;
    private boolean lastMock = false;
    private long lastFixTime = 0L;

    // 实地采集：沿跑道走一圈，自动记录真实 GPS 轨迹
    private boolean capturing = false;
    private final List<GeoPoint> capturePoints = new ArrayList<GeoPoint>();
    private double captureDistance = 0.0;
    private GeoPoint lastCapturePoint = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);

        web = new WebView(this);
        // VMOS 窗口合成不吃主题背景，显式设不透明底色避免穿透
        web.setBackgroundColor(android.graphics.Color.parseColor("#F5F7FA"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "RunPilot");
        setContentView(web);
        web.loadUrl(HotAssets.webUrl(this, "map.html"));
        HotAssets.refreshAsync(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        startLocationUpdates();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopLocationUpdates();
    }

    private boolean hasFineLocation() {
        return Build.VERSION.SDK_INT < 23 ||
                checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void startLocationUpdates() {
        if (listening || locationManager == null || !hasFineLocation()) {
            if (!hasFineLocation()) {
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOC);
            }
            return;
        }
        try {
            // minTime=0, minDistance=0：尽可能高频，配合地图页的亚米级绘制
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0, 0, this);
            locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 0, 0, this);
            listening = true;
        } catch (SecurityException ignored) {
        } catch (Exception ignored) {
        }
        refreshRealLocation();
    }

    private void stopLocationUpdates() {
        if (!listening || locationManager == null) return;
        try {
            locationManager.removeUpdates(this);
        } catch (Exception ignored) {
        }
        listening = false;
    }

    /** 先用最后一次定位作为地图中心，再等实时更新覆盖。 */
    private void refreshRealLocation() {
        if (!hasFineLocation()) return;
        try {
            Location best = null;
            for (String provider : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                try {
                    Location loc = locationManager.getLastKnownLocation(provider);
                    if (loc != null && (best == null || loc.getTime() > best.getTime())) best = loc;
                } catch (Exception ignored) { }
            }
            if (best != null) applyLocation(best);
        } catch (Exception ignored) { }
    }

    private void applyLocation(Location loc) {
        realLat = loc.getLatitude();
        realLng = loc.getLongitude();
        lastAccuracy = loc.getAccuracy();
        lastFixTime = loc.getTime();
        lastMock = Build.VERSION.SDK_INT >= 18 && loc.isFromMockProvider();
        pushGpsToWeb();
    }

    private void pushGpsToWeb() {
        if (web == null || lastAccuracy < 0) return;
        final String js = String.format(Locale.US,
                "javascript:if(window.__updateGps){window.__updateGps(%.7f,%.7f,%.1f,%d,%s)}",
                realLat, realLng, Math.max(1f, lastAccuracy), 0, lastMock ? "true" : "false");
        runOnUiThread(new Runnable() {
            @Override public void run() { web.loadUrl(js); }
        });
    }

    @Override
    public void onLocationChanged(Location location) {
        if (location == null) return;
        applyLocation(location);
        if (!capturing) return;
        // 采集真实轨迹：跳过模拟定位与低精度点，按 0.6m 间距抽稀
        if (lastMock && Build.VERSION.SDK_INT >= 18 && location.isFromMockProvider()) return;
        if (location.getAccuracy() > 30f) return;
        GeoPoint p = new GeoPoint(location.getLatitude(), location.getLongitude());
        if (lastCapturePoint == null || lastCapturePoint.distanceTo(p) >= 0.6) {
            if (lastCapturePoint != null) captureDistance += lastCapturePoint.distanceTo(p);
            capturePoints.add(p);
            lastCapturePoint = p;
            pushCaptureToWeb();
        }
    }

    /** 把已采集的点实时画到地图上（GCJ-02）。 */
    private void pushCaptureToWeb() {
        if (web == null || capturePoints.isEmpty()) return;
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < capturePoints.size(); i++) {
            GeoPoint p = capturePoints.get(i);
            double[] g = GeoUtils.wgs84ToGcj02(p.lat, p.lng);
            if (i > 0) sb.append(',');
            sb.append(String.format(Locale.US, "[%.7f,%.7f]", g[0], g[1]));
        }
        sb.append(']');
        final String js = "javascript:if(window.__showCapture){window.__showCapture(" + sb + ")}";
        runOnUiThread(new Runnable() {
            @Override public void run() { web.loadUrl(js); }
        });
    }

    @Override
    public void onStatusChanged(String provider, int status, android.os.Bundle extras) { }

    @Override
    public void onProviderEnabled(String provider) { }

    @Override
    public void onProviderDisabled(String provider) { }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == REQ_LOC && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            startLocationUpdates();
        }
    }

    private class Bridge {
        /** 内置跑道路线 JSON（GCJ-02 点列 + 名称/圈数/周长），供地图预览加载。 */
        @JavascriptInterface
        public String getBuiltinRoutes() {
            String json = null;
            // v3.21：优先读在线热更缓存，回落内置 assets
            try {
                json = HotAssets.readText(DrawRouteActivity.this, "builtin_routes.json");
            } catch (Throwable ignored) { }
            if (json == null || json.trim().isEmpty()) {
                try {
                    java.io.InputStream in = getAssets().open("builtin_routes.json");
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                    in.close();
                    json = bos.toString("UTF-8");
                } catch (Exception ignored) { }
            }
            return json == null ? "{}" : json;
        }

        @JavascriptInterface
        public String getCenter() {
            double[] g = GeoUtils.wgs84ToGcj02(realLat, realLng);
            return String.format(Locale.US, "{\"lat\":%.7f,\"lng\":%.7f}", g[0], g[1]);
        }

        @JavascriptInterface
        public String getExistingRoute() {
            StringBuilder sb = new StringBuilder("[");
            try {
                List<GeoPoint> route = RouteUtils.parse(prefs.getString("route", RouteUtils.DEFAULT_ROUTE));
                int n = Math.min(route.size(), 4000);
                for (int i = 0; i < n; i++) {
                    GeoPoint p = route.get(i);
                    double[] g = GeoUtils.wgs84ToGcj02(p.lat, p.lng);
                    if (i > 0) sb.append(',');
                    sb.append(String.format(Locale.US, "{\"lat\":%.7f,\"lng\":%.7f}", g[0], g[1]));
                }
            } catch (Exception ignored) { }
            return sb.append(']').toString();
        }

        /** 开始实地采集：用户拿着手机沿内道走一圈。 */
        @JavascriptInterface
        public void startCapture() {
            capturePoints.clear();
            captureDistance = 0.0;
            lastCapturePoint = null;
            capturing = true;
        }

        /** 停止采集并返回统计信息（JSON）。 */
        @JavascriptInterface
        public String stopCapture() {
            capturing = false;
            return String.format(Locale.US, "{\"points\":%d,\"meters\":%.1f}",
                    capturePoints.size(), captureDistance);
        }

        /** 把采集到的轨迹抽稀后保存为路线（WGS84）。 */
        @JavascriptInterface
        public String saveCapture() {
            if (capturePoints.size() < 8) return "{\"ok\":false,\"msg\":\"采集点太少，请沿跑道走完整一圈\"}";
            // 二次抽稀：1.0 米，保留弯道细节
            List<GeoPoint> out = new ArrayList<GeoPoint>();
            GeoPoint last = null;
            for (GeoPoint p : capturePoints) {
                if (last == null || last.distanceTo(p) >= 1.0) {
                    out.add(p);
                    last = p;
                }
            }
            // 若首尾接近则闭合，形成一圈闭环
            if (out.size() > 4 && out.get(0).distanceTo(out.get(out.size() - 1)) < 6.0) {
                out.add(out.get(0));
            }
            StringBuilder text = new StringBuilder();
            for (GeoPoint p : out) {
                if (text.length() > 0) text.append('\n');
                text.append(String.format(Locale.US, "%.7f,%.7f", p.lat, p.lng));
            }
            final int count = out.size();
            final double dist = captureDistance;
            prefs.edit().putString("route", text.toString()).apply();
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    Toast.makeText(DrawRouteActivity.this,
                            "实地轨迹已保存：" + count + " 点 / " + (int) dist + " 米",
                            Toast.LENGTH_LONG).show();
                    finish();
                }
            });
            return String.format(Locale.US, "{\"ok\":true,\"points\":%d,\"meters\":%.1f}", count, dist);
        }

        /** 网页加载完后主动拉取一次定位，补上 onCreate 阶段还没到位的回调。 */
        @JavascriptInterface
        public void getGpsNow() {
            refreshRealLocation();
            if (lastAccuracy >= 0) pushGpsToWeb();
        }

        @JavascriptInterface
        public void refreshLocation() {
            refreshRealLocation();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    web.loadUrl(String.format(Locale.US,
                            "javascript:if(window.__flyTo){window.__flyTo(%.7f,%.7f)}", realLat, realLng));
                }
            });
        }

        @JavascriptInterface
        public void onRouteDrawn(String json) {
            final int count;
            try {
                JSONArray arr = new JSONArray(json);
                StringBuilder text = new StringBuilder();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    // 跳过 null / 非有限坐标，避免 getDouble 抛异常导致保存失败
                    if (o.isNull("lat") || o.isNull("lng")) continue;
                    double lat = o.optDouble("lat", Double.NaN);
                    double lng = o.optDouble("lng", Double.NaN);
                    if (!Double.isFinite(lat) || !Double.isFinite(lng)) continue;
                    if (Math.abs(lat) > 90 || Math.abs(lng) > 180) continue;
                    if (text.length() > 0) text.append('\n');
                    text.append(String.format(Locale.US, "%.7f,%.7f", lat, lng));
                }
                if (text.length() == 0) throw new IllegalArgumentException("有效点不足");
                prefs.edit().putString("route", text.toString()).apply();
                count = text.toString().split("\n").length;
            } catch (Exception ex) {
                final String err = ex.getMessage();
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        Toast.makeText(DrawRouteActivity.this, "路线保存失败：" + err, Toast.LENGTH_LONG).show();
                    }
                });
                return;
            }
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    Toast.makeText(DrawRouteActivity.this, "已保存 " + count + " 个路线点", Toast.LENGTH_SHORT).show();
                    finish();
                }
            });
        }
    }
}
