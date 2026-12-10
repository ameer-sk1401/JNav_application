package com.jnav.core.orbit;

import com.jnav.core.geo.Geo;
import com.jnav.core.geo.Geo.Lla;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Which satellites are above the horizon for an observer, with azimuth and elevation. */
public final class SkyView {

    public record SatInView(int prn, double azimuth, double elevation) {}

    private SkyView() {}

    public static List<SatInView> visible(Constellation c, Lla observer, Instant t, double maskDeg) {
        List<SatInView> out = new ArrayList<>();
        for (Tle tle : c.satellites()) {
            Geo.LookAngle la = Geo.lookAngle(observer, KeplerPropagator.positionEcef(tle, t));
            if (la.elevation() >= maskDeg) out.add(new SatInView(tle.prn(), la.azimuth(), la.elevation()));
        }
        out.sort(Comparator.comparingInt(SatInView::prn));
        return out;
    }
}
