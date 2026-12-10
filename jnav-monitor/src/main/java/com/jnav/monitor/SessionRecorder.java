package com.jnav.monitor;

import com.jnav.core.nmea.Nmea;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/** Keeps the session's epochs (bounded) and exports them as CSV or KML (opens in Google Earth). */
public final class SessionRecorder {

    public record Row(Instant time, double lat, double lon, double h, int quality, int sats,
                      double hdop, double pdop, Double correctionAge) {}

    private static final int MAX_ROWS = 20_000;
    private final Deque<Row> rows = new ArrayDeque<>();
    private long fixedEpochs, totalEpochs;

    public synchronized void add(Epoch e, Instant now) {
        Nmea.Gga g = e.gga();
        if (g.quality() == 0) return;
        totalEpochs++;
        if (g.quality() == 4) fixedEpochs++;
        rows.addLast(new Row(now, g.lat(), g.lon(), g.ellipsoidHeight(), g.quality(), g.satsUsed(),
                g.hdop(), e.gsa() == null ? 0 : e.gsa().pdop(), g.correctionAgeSec()));
        if (rows.size() > MAX_ROWS) rows.removeFirst();
    }

    public synchronized long epochs() { return totalEpochs; }

    public synchronized double fixedPercent() { return totalEpochs == 0 ? 0 : 100.0 * fixedEpochs / totalEpochs; }

    public synchronized List<Row> rows() { return List.copyOf(rows); }

    public String csv() {
        StringBuilder sb = new StringBuilder("time_utc,latitude,longitude,ellipsoid_height_m,fix,sats_used,hdop,pdop,correction_age_s\n");
        for (Row r : rows())
            sb.append(String.format(Locale.ROOT, "%s,%.9f,%.9f,%.3f,%s,%d,%.1f,%.1f,%s%n", r.time(), r.lat(), r.lon(), r.h(),
                    Nmea.qualityName(r.quality()), r.sats(), r.hdop(), r.pdop(),
                    r.correctionAge() == null ? "" : String.format(Locale.ROOT, "%.1f", r.correctionAge())));
        return sb.toString();
    }

    public String kml() {
        StringBuilder coords = new StringBuilder();
        for (Row r : rows()) coords.append(String.format(Locale.ROOT, "%.9f,%.9f,%.3f ", r.lon(), r.lat(), r.h()));
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <kml xmlns="http://www.opengis.net/kml/2.2">
                  <Document>
                    <name>JNav Monitor session</name>
                    <Style id="track"><LineStyle><color>ff0000ff</color><width>3</width></LineStyle></Style>
                    <Placemark>
                      <name>Rover track</name>
                      <styleUrl>#track</styleUrl>
                      <LineString><tessellate>1</tessellate><altitudeMode>clampToGround</altitudeMode>
                        <coordinates>%s</coordinates>
                      </LineString>
                    </Placemark>
                  </Document>
                </kml>
                """.formatted(coords.toString().trim());
    }
}
