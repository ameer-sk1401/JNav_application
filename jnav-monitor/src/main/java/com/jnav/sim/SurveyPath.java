package com.jnav.sim;

import com.jnav.core.geo.Geo.Enu;

import java.util.List;

/**
 * The rover's walk around the job site, relative to the base station (ENU metres).
 * The surveyor walks between points at walking pace, then holds the pole still on each
 * point for an occupation, the way a stake-out or topo shot is collected in the field.
 */
public final class SurveyPath {

    public record Point(String name, double e, double n) {}

    public record State(Enu position, String activity, String target) {}

    public static final List<Point> DEFAULT = List.of(
            new Point("CP-1 control point", 35, 20),
            new Point("LOT-NW corner", 40, 60),
            new Point("LOT-NE corner", 95, 60),
            new Point("LOT-SE corner", 95, -10),
            new Point("LOT-SW corner", 40, -10));

    private final List<Point> points;
    private final double walkSpeed;      // m/s
    private final double dwellSeconds;   // time on each point
    private final double[] legStart;     // cumulative start time of each leg
    private final double cycle;

    public SurveyPath(List<Point> points, double walkSpeed, double dwellSeconds) {
        this.points = points;
        this.walkSpeed = walkSpeed;
        this.dwellSeconds = dwellSeconds;
        legStart = new double[points.size()];
        double t = 0;
        for (int i = 0; i < points.size(); i++) {
            legStart[i] = t;
            t += dwellSeconds + legLength(i) / walkSpeed;
        }
        cycle = t;
    }

    public static SurveyPath defaultPath() { return new SurveyPath(DEFAULT, 1.3, 12); }

    private double legLength(int i) {
        Point a = points.get(i), b = points.get((i + 1) % points.size());
        return Math.hypot(b.e() - a.e(), b.n() - a.n());
    }

    /** Rover position after the given number of seconds on site. Height follows a gentle 2% slope. */
    public State at(double seconds) {
        double t = ((seconds % cycle) + cycle) % cycle;
        int i = points.size() - 1;
        for (int k = 0; k < points.size(); k++) if (t >= legStart[k]) i = k;
        Point a = points.get(i), b = points.get((i + 1) % points.size());
        double inLeg = t - legStart[i];
        double e, n;
        String activity, target;
        if (inLeg < dwellSeconds) {
            e = a.e(); n = a.n();
            activity = "OCCUPYING";
            target = a.name();
        } else {
            double f = Math.min(1, (inLeg - dwellSeconds) * walkSpeed / legLength(i));
            e = a.e() + f * (b.e() - a.e());
            n = a.n() + f * (b.n() - a.n());
            activity = "WALKING";
            target = b.name();
        }
        return new State(new Enu(e, n, 1.8 + 0.02 * n), activity, target);   // 1.8 m pole on sloped ground
    }
}
