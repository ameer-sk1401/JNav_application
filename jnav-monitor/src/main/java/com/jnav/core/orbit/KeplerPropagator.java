package com.jnav.core.orbit;

import com.jnav.core.geo.Geo.Ecef;

import java.time.Duration;
import java.time.Instant;

/**
 * Two-body (Keplerian) orbit propagation from TLE mean elements, then rotation from the
 * inertial frame to Earth-fixed coordinates using Greenwich Mean Sidereal Time.
 *
 * This is deliberately simpler than SGP4: it ignores drag and Earth-oblateness perturbations.
 * For GPS orbits and a few days around the element epoch the satellite direction is good to
 * roughly a degree, which is plenty for a sky plot, visibility and DOP in a field simulation.
 */
public final class KeplerPropagator {

    public static final double MU = 3.986004418e14;          // Earth's gravitational parameter (m^3/s^2)

    private KeplerPropagator() {}

    public static Ecef positionEcef(Tle tle, Instant t) {
        double n = tle.meanMotionRevPerDay() * 2 * Math.PI / 86_400.0;     // rad/s
        double a = Math.cbrt(MU / (n * n));                                 // semi-major axis (m)
        double e = tle.eccentricity();
        double dt = Duration.between(tle.epoch(), t).toMillis() / 1000.0;

        double meanAnomaly = Math.toRadians(tle.meanAnomalyDeg()) + n * dt;
        double ecc = solveKepler(meanAnomaly, e);
        double trueAnomaly = 2 * Math.atan2(Math.sqrt(1 + e) * Math.sin(ecc / 2),
                                            Math.sqrt(1 - e) * Math.cos(ecc / 2));
        double r = a * (1 - e * Math.cos(ecc));

        // position in the orbital plane (perifocal frame)
        double xp = r * Math.cos(trueAnomaly);
        double yp = r * Math.sin(trueAnomaly);

        double raan = Math.toRadians(tle.raanDeg());
        double inc = Math.toRadians(tle.inclinationDeg());
        double argp = Math.toRadians(tle.argPerigeeDeg());
        double cO = Math.cos(raan), sO = Math.sin(raan), ci = Math.cos(inc), si = Math.sin(inc);
        double cw = Math.cos(argp), sw = Math.sin(argp);

        // perifocal -> inertial (rotate by argument of perigee, inclination, RAAN)
        double x = (cO * cw - sO * sw * ci) * xp + (-cO * sw - sO * cw * ci) * yp;
        double y = (sO * cw + cO * sw * ci) * xp + (-sO * sw + cO * cw * ci) * yp;
        double z = (sw * si) * xp + (cw * si) * yp;

        // inertial -> Earth-fixed: rotate about Z by -GMST
        double g = gmstRadians(t);
        double cg = Math.cos(g), sg = Math.sin(g);
        return new Ecef(cg * x + sg * y, -sg * x + cg * y, z);
    }

    /** Newton iteration for E - e sin E = M. */
    static double solveKepler(double m, double e) {
        double ecc = m;
        for (int i = 0; i < 12; i++) {
            double f = ecc - e * Math.sin(ecc) - m;
            ecc -= f / (1 - e * Math.cos(ecc));
        }
        return ecc;
    }

    /** Greenwich Mean Sidereal Time (IAU 1982 approximation), radians. */
    public static double gmstRadians(Instant t) {
        double jd = t.toEpochMilli() / 86_400_000.0 + 2_440_587.5;
        double deg = 280.46061837 + 360.98564736629 * (jd - 2_451_545.0);
        deg = ((deg % 360) + 360) % 360;
        return Math.toRadians(deg);
    }
}
