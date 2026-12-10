package com.jnav.core.geo;

/**
 * WGS84 geodesy helpers: geodetic (lat/lon/height) <-> ECEF, local East-North-Up frames,
 * look angles (azimuth/elevation) and distances. Angles in degrees unless the name says radians.
 */
public final class Geo {

    public static final double A = 6_378_137.0;                 // WGS84 semi-major axis (m)
    public static final double F = 1 / 298.257223563;           // flattening
    public static final double E2 = F * (2 - F);                // first eccentricity squared

    private Geo() {}

    /** Geodetic position: latitude, longitude in degrees, ellipsoidal height in metres. */
    public record Lla(double lat, double lon, double h) {}

    /** Earth-centred, Earth-fixed coordinates in metres. */
    public record Ecef(double x, double y, double z) {
        public Ecef minus(Ecef o) { return new Ecef(x - o.x, y - o.y, z - o.z); }
        public Ecef plus(Ecef o) { return new Ecef(x + o.x, y + o.y, z + o.z); }
        public double norm() { return Math.sqrt(x * x + y * y + z * z); }
    }

    /** Local tangent-plane offsets in metres. */
    public record Enu(double e, double n, double u) {
        public double horizontal() { return Math.hypot(e, n); }
    }

    /** Azimuth (0..360, clockwise from north) and elevation (-90..90) in degrees, range in metres. */
    public record LookAngle(double azimuth, double elevation, double range) {}

    public static Ecef toEcef(Lla p) {
        double lat = Math.toRadians(p.lat()), lon = Math.toRadians(p.lon());
        double sinLat = Math.sin(lat), cosLat = Math.cos(lat);
        double n = A / Math.sqrt(1 - E2 * sinLat * sinLat);
        return new Ecef((n + p.h()) * cosLat * Math.cos(lon),
                        (n + p.h()) * cosLat * Math.sin(lon),
                        (n * (1 - E2) + p.h()) * sinLat);
    }

    public static Lla toLla(Ecef p) {
        double lon = Math.atan2(p.y(), p.x());
        double r = Math.hypot(p.x(), p.y());
        double lat = Math.atan2(p.z(), r * (1 - E2));          // first guess
        double h = 0;
        for (int i = 0; i < 6; i++) {                           // converges to < 1 mm quickly
            double sinLat = Math.sin(lat);
            double n = A / Math.sqrt(1 - E2 * sinLat * sinLat);
            h = r / Math.cos(lat) - n;
            lat = Math.atan2(p.z(), r * (1 - E2 * n / (n + h)));
        }
        return new Lla(Math.toDegrees(lat), Math.toDegrees(lon), h);
    }

    /** Vector d (ECEF difference) expressed in the ENU frame at reference point ref. */
    public static Enu ecefDeltaToEnu(Ecef d, Lla ref) {
        double lat = Math.toRadians(ref.lat()), lon = Math.toRadians(ref.lon());
        double sl = Math.sin(lat), cl = Math.cos(lat), so = Math.sin(lon), co = Math.cos(lon);
        double e = -so * d.x() + co * d.y();
        double n = -sl * co * d.x() - sl * so * d.y() + cl * d.z();
        double u = cl * co * d.x() + cl * so * d.y() + sl * d.z();
        return new Enu(e, n, u);
    }

    /** ENU offsets at reference point ref converted to an ECEF difference vector. */
    public static Ecef enuToEcefDelta(Enu v, Lla ref) {
        double lat = Math.toRadians(ref.lat()), lon = Math.toRadians(ref.lon());
        double sl = Math.sin(lat), cl = Math.cos(lat), so = Math.sin(lon), co = Math.cos(lon);
        double x = -so * v.e() - sl * co * v.n() + cl * co * v.u();
        double y = co * v.e() - sl * so * v.n() + cl * so * v.u();
        double z = cl * v.n() + sl * v.u();
        return new Ecef(x, y, z);
    }

    /** Point at ENU offset from ref. */
    public static Lla offset(Lla ref, Enu v) {
        return toLla(toEcef(ref).plus(enuToEcefDelta(v, ref)));
    }

    /** ENU position of p relative to ref. */
    public static Enu enuOf(Lla p, Lla ref) {
        return ecefDeltaToEnu(toEcef(p).minus(toEcef(ref)), ref);
    }

    /** Azimuth/elevation/range from an observer to a target given in ECEF. */
    public static LookAngle lookAngle(Lla observer, Ecef target) {
        Enu v = ecefDeltaToEnu(target.minus(toEcef(observer)), observer);
        double range = Math.sqrt(v.e() * v.e() + v.n() * v.n() + v.u() * v.u());
        double az = Math.toDegrees(Math.atan2(v.e(), v.n()));
        if (az < 0) az += 360;
        double el = Math.toDegrees(Math.asin(v.u() / range));
        return new LookAngle(az, el, range);
    }

    /** Horizontal distance in metres between two geodetic points (local plane, fine below ~100 km). */
    public static double horizontalDistance(Lla a, Lla b) {
        return enuOf(b, a).horizontal();
    }

    /** 3D distance in metres. */
    public static double distance3d(Lla a, Lla b) {
        return toEcef(a).minus(toEcef(b)).norm();
    }
}
