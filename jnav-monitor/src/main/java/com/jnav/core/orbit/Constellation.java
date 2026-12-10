package com.jnav.core.orbit;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * The set of satellites the simulator can see. Loads real GPS orbits from CelesTrak's free
 * GP data service (no API key). If the network is unavailable it falls back to a nominal
 * 24-satellite GPS constellation (6 planes x 4 slots, 55 deg inclination, ~12 h orbits).
 */
public final class Constellation {

    private static final Logger LOG = Logger.getLogger(Constellation.class.getName());
    public static final String CELESTRAK_GPS =
            "https://celestrak.org/NORAD/elements/gp.php?GROUP=gps-ops&FORMAT=tle";

    private final List<Tle> satellites;
    private final String source;

    private Constellation(List<Tle> satellites, String source) {
        this.satellites = List.copyOf(satellites);
        this.source = source;
    }

    public List<Tle> satellites() { return satellites; }
    public String source() { return source; }

    /** Try CelesTrak first, fall back to the nominal constellation. */
    public static Constellation load(String url, boolean online) {
        if (online) {
            try {
                HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).build();
                HttpResponse<String> res = client.send(
                        HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                                .header("User-Agent", "JNavMonitor/1.0").GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() == 200) {
                    List<Tle> tles = Tle.parseAll(res.body()).stream().filter(t -> t.prn() > 0).toList();
                    if (tles.size() >= 8) {
                        LOG.info("Loaded " + tles.size() + " GPS satellites from CelesTrak");
                        return new Constellation(tles, "CelesTrak live GPS orbits (" + tles.size() + " satellites)");
                    }
                }
                LOG.warning("CelesTrak returned HTTP " + res.statusCode() + "; using nominal constellation");
            } catch (Exception e) {
                LOG.warning("CelesTrak unavailable (" + e.getClass().getSimpleName() + "); using nominal constellation");
            }
        }
        return nominal(Instant.now());
    }

    /** Nominal GPS-like constellation with epoch "now", so there is no element ageing. */
    public static Constellation nominal(Instant epoch) {
        List<Tle> list = new ArrayList<>();
        char[] planes = {'A', 'B', 'C', 'D', 'E', 'F'};
        int prn = 1;
        for (int p = 0; p < 6; p++) {
            for (int s = 0; s < 4; s++) {
                double raan = p * 60.0 + 17.0;
                double meanAnomaly = (s * 90.0 + p * 15.0 + 7.0) % 360;
                list.add(new Tle("NOMINAL GPS " + planes[p] + (s + 1) + " (PRN " + prn + ")", prn, 90000 + prn,
                        epoch, 55.0, raan, 0.005, 0.0, meanAnomaly, 2.00563));
                prn++;
            }
        }
        return new Constellation(list, "Nominal 24-satellite GPS constellation (offline fallback)");
    }
}
