package com.runpilot.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

public class RouteMapView extends View {
    private List<GeoPoint> points = new ArrayList<GeoPoint>();
    private GeoPoint current;

    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint routePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint startPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint endPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pointPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint currentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public RouteMapView(Context context) {
        super(context);
        init();
    }

    public RouteMapView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        gridPaint.setColor(Color.parseColor("#D5E3DA"));
        gridPaint.setStrokeWidth(2f);

        routePaint.setColor(Color.parseColor("#12B76A"));
        routePaint.setStyle(Paint.Style.STROKE);
        routePaint.setStrokeWidth(7f);
        routePaint.setStrokeCap(Paint.Cap.ROUND);
        routePaint.setStrokeJoin(Paint.Join.ROUND);

        startPaint.setColor(Color.parseColor("#2E90FA"));
        endPaint.setColor(Color.parseColor("#F04438"));
        pointPaint.setColor(Color.parseColor("#FFFFFF"));

        haloPaint.setColor(Color.argb(70, 18, 183, 106));
        currentPaint.setColor(Color.parseColor("#0E9F5E"));
    }

    public void setRoute(List<GeoPoint> route) {
        this.points = route == null ? new ArrayList<GeoPoint>() : route;
        invalidate();
    }

    public void setCurrent(GeoPoint point) {
        this.current = point;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        canvas.drawColor(Color.parseColor("#E9F2EC"));
        for (int x = 0; x < w; x += 48) {
            canvas.drawLine(x, 0, x, h, gridPaint);
        }
        for (int y = 0; y < h; y += 48) {
            canvas.drawLine(0, y, w, y, gridPaint);
        }

        if (points.size() < 2) return;

        double minLat = points.get(0).lat, maxLat = points.get(0).lat;
        double minLng = points.get(0).lng, maxLng = points.get(0).lng;
        for (GeoPoint p : points) {
            minLat = Math.min(minLat, p.lat);
            maxLat = Math.max(maxLat, p.lat);
            minLng = Math.min(minLng, p.lng);
            maxLng = Math.max(maxLng, p.lng);
        }
        if (current != null) {
            minLat = Math.min(minLat, current.lat);
            maxLat = Math.max(maxLat, current.lat);
            minLng = Math.min(minLng, current.lng);
            maxLng = Math.max(maxLng, current.lng);
        }
        double latSpan = Math.max(maxLat - minLat, 0.00001);
        double lngSpan = Math.max(maxLng - minLng, 0.00001);
        float pad = 28f;
        float usableW = w - pad * 2;
        float usableH = h - pad * 2;

        Path path = new Path();
        for (int i = 0; i < points.size(); i++) {
            GeoPoint p = points.get(i);
            float x = pad + (float) ((p.lng - minLng) / lngSpan * usableW);
            float y = pad + (float) ((maxLat - p.lat) / latSpan * usableH);
            if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
        }
        canvas.drawPath(path, routePaint);

        for (int i = 0; i < points.size(); i++) {
            GeoPoint p = points.get(i);
            float x = pad + (float) ((p.lng - minLng) / lngSpan * usableW);
            float y = pad + (float) ((maxLat - p.lat) / latSpan * usableH);
            Paint color = i == 0 ? startPaint : (i == points.size() - 1 ? endPaint : pointPaint);
            float radius = i == 0 || i == points.size() - 1 ? 12f : 7f;
            canvas.drawCircle(x, y, radius, color);
            if (i != 0 && i != points.size() - 1) {
                Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
                border.setColor(Color.parseColor("#12B76A"));
                border.setStyle(Paint.Style.STROKE);
                border.setStrokeWidth(3f);
                canvas.drawCircle(x, y, radius, border);
            }
        }

        if (current != null) {
            float x = pad + (float) ((current.lng - minLng) / lngSpan * usableW);
            float y = pad + (float) ((maxLat - current.lat) / latSpan * usableH);
            canvas.drawCircle(x, y, 28f, haloPaint);
            canvas.drawCircle(x, y, 13f, currentPaint);
            Paint white = new Paint(Paint.ANTI_ALIAS_FLAG);
            white.setColor(Color.WHITE);
            white.setStyle(Paint.Style.STROKE);
            white.setStrokeWidth(4f);
            canvas.drawCircle(x, y, 13f, white);
        }
    }
}
