package com.jnav.core.nmea;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * NMEA 0183 sentence building and checksums, plus the message records the parser produces.
 * A sentence looks like: $GNGGA,field,field,...*HH  where HH is the XOR of every character
 * between '$' and '*', written as two hex digits.
 */
public final class Nmea {

    private Nmea() {}

    // ---------- message records ----------

    /** GGA: time, position, fix quality, satellites used, HDOP, altitude, correction age. */
    public record Gga(LocalTime utc, double lat, double lon, int quality, int satsUsed, double hdop,
                      double altMsl, double geoidSep, Double correctionAgeSec, String stationId) {
        public double ellipsoidHeight() { return altMsl + geoidSep; }
    }

    /** RMC: recommended minimum data incl. speed over ground, course and date. */
    public record Rmc(LocalTime utc, boolean valid, double lat, double lon, double speedKnots,
                      double courseDeg, LocalDate date, char mode) {}

    /** GSA: satellites used in the solution and DOP values. */
    public record Gsa(List<Integer> prnsUsed, double pdop, double hdop, double vdop) {}

    /** One satellite in a GSV sentence. */
    public record SatInfo(int prn, int elevation, int azimuth, int snr) {}

    /** GSV: satellites in view, split over several sentences of up to 4 satellites. */
    public record Gsv(String talker, int totalMessages, int messageNumber, int satsInView, List<SatInfo> sats) {}

    /** Fix quality names as they appear in GGA field 6. */
    public static String qualityName(int q) {
        return switch (q) {
            case 0 -> "NO FIX";
            case 1 -> "STANDALONE";
            case 2 -> "DGPS";
            case 4 -> "RTK FIXED";
            case 5 -> "RTK FLOAT";
            default -> "Q" + q;
        };
    }

    // ---------- checksum ----------

    public static int checksumOf(String body) {
        int cs = 0;
        for (int i = 0; i < body.length(); i++) cs ^= body.charAt(i);
        return cs;
    }

    /** Wrap a sentence body (without '$' and '*HH') into a full sentence with CRLF. */
    public static String sentence(String body) {
        return "$" + body + "*" + String.format("%02X", checksumOf(body)) + "\r\n";
    }

    /** True when the sentence has the form $...*HH and the checksum matches. */
    public static boolean checksumOk(String s) {
        s = s.strip();
        int star = s.lastIndexOf('*');
        if (!s.startsWith("$") || star < 1 || star + 3 > s.length()) return false;
        try {
            return Integer.parseInt(s.substring(star + 1, star + 3), 16) == checksumOf(s.substring(1, star));
        } catch (NumberFormatException e) {
            return false;
        }
    }

    // ---------- writers ----------

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HHmmss.SS");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("ddMMyy");

    public static String gga(Gga g) {
        String age = g.correctionAgeSec() == null ? "" : fmt("%.1f", g.correctionAgeSec());
        String station = g.correctionAgeSec() == null || g.stationId() == null ? "" : g.stationId();
        return sentence(String.join(",", "GNGGA", g.utc().format(TIME),
                lat(g.lat()), g.lat() >= 0 ? "N" : "S", lon(g.lon()), g.lon() >= 0 ? "E" : "W",
                Integer.toString(g.quality()), String.format("%02d", g.satsUsed()), fmt("%.1f", g.hdop()),
                fmt("%.3f", g.altMsl()), "M", fmt("%.3f", g.geoidSep()), "M", age, station));
    }

    public static String rmc(Rmc r) {
        return sentence(String.join(",", "GNRMC", r.utc().format(TIME), r.valid() ? "A" : "V",
                lat(r.lat()), r.lat() >= 0 ? "N" : "S", lon(r.lon()), r.lon() >= 0 ? "E" : "W",
                fmt("%.2f", r.speedKnots()), fmt("%.1f", r.courseDeg()), r.date().format(DATE), "", "",
                String.valueOf(r.mode())));
    }

    public static String gsa(Gsa g) {
        List<String> f = new ArrayList<>(List.of("GNGSA", "A", g.prnsUsed().size() >= 4 ? "3" : "1"));
        for (int i = 0; i < 12; i++) f.add(i < g.prnsUsed().size() ? String.format("%02d", g.prnsUsed().get(i)) : "");
        f.add(fmt("%.1f", g.pdop()));
        f.add(fmt("%.1f", g.hdop()));
        f.add(fmt("%.1f", g.vdop()));
        return sentence(String.join(",", f));
    }

    /** Builds the full GSV group (several sentences) for the satellites in view. */
    public static String gsvGroup(String talker, List<SatInfo> sats) {
        int total = Math.max(1, (sats.size() + 3) / 4);
        StringBuilder sb = new StringBuilder();
        for (int m = 0; m < total; m++) {
            List<String> f = new ArrayList<>(List.of(talker + "GSV", Integer.toString(total),
                    Integer.toString(m + 1), String.format("%02d", sats.size())));
            for (int i = m * 4; i < Math.min(sats.size(), m * 4 + 4); i++) {
                SatInfo s = sats.get(i);
                f.add(String.format("%02d", s.prn()));
                f.add(String.format("%02d", s.elevation()));
                f.add(String.format("%03d", s.azimuth()));
                f.add(s.snr() > 0 ? String.format("%02d", s.snr()) : "");
            }
            sb.append(sentence(String.join(",", f)));
        }
        return sb.toString();
    }

    /** Degrees -> ddmm.mmmmmmm (7 decimals of a minute, about 0.2 mm). */
    static String lat(double deg) {
        double a = Math.abs(deg);
        int d = (int) a;
        return String.format(Locale.ROOT, "%02d%010.7f", d, (a - d) * 60);
    }

    static String lon(double deg) {
        double a = Math.abs(deg);
        int d = (int) a;
        return String.format(Locale.ROOT, "%03d%010.7f", d, (a - d) * 60);
    }

    static String fmt(String pattern, double v) {
        return String.format(Locale.ROOT, pattern, v);
    }
}
