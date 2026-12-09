package com.runpilot.app;

public class GeoPoint {
    public final double lat;
    public final double lng;

    public GeoPoint(double lat, double lng) {
        this.lat = lat;
        this.lng = lng;
    }

    public double distanceTo(GeoPoint other) {
        double rLat1 = Math.toRadians(this.lat);
        double rLat2 = Math.toRadians(other.lat);
        double dLat = Math.toRadians(other.lat - this.lat);
        double dLng = Math.toRadians(other.lng - this.lng);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(rLat1) * Math.cos(rLat2)
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return 6371000.0 * c;
    }

    public GeoPoint interpolate(GeoPoint to, double ratio) {
        double lat = this.lat + (to.lat - this.lat) * ratio;
        double lng = this.lng + (to.lng - this.lng) * ratio;
        return new GeoPoint(lat, lng);
    }

    public double bearingTo(GeoPoint other) {
        double rLat1 = Math.toRadians(this.lat);
        double rLat2 = Math.toRadians(other.lat);
        double dLng = Math.toRadians(other.lng - this.lng);
        double y = Math.sin(dLng) * Math.cos(rLat2);
        double x = Math.cos(rLat1) * Math.sin(rLat2)
                - Math.sin(rLat1) * Math.cos(rLat2) * Math.cos(dLng);
        double result = Math.toDegrees(Math.atan2(y, x));
        return (result + 360) % 360;
    }
}
