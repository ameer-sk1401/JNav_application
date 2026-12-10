package com.jnav.core.nmea;

import com.jnav.core.nmea.Nmea.Gga;
import com.jnav.core.nmea.Nmea.Gsa;
import com.jnav.core.nmea.Nmea.Gsv;
import com.jnav.core.nmea.Nmea.Rmc;
import com.jnav.core.nmea.Nmea.SatInfo;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Parses GGA, RMC, GSA and GSV sentences from any talker (GP, GL, GA, GN...).
 * Every sentence is checksum-validated first; malformed input returns Optional.empty()
 * instead of throwing, because field data streams always contain some garbage.
 */
public final class NmeaParser {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("ddMMyy");

    private NmeaParser() {}

    /** Sentence type without talker, e.g. "GGA" for "$GNGGA,...". */
    public static String typeOf(String s) {
        return s.length() >= 6 && s.charAt(0) == '$' ? s.substring(3, 6) : "";
    }

    private static String[] fields(String s) {
        s = s.strip();
        return s.substring(1, s.lastIndexOf('*')).split(",", -1);
    }

    public static Optional<Gga> gga(String s) {
        if (!Nmea.checksumOk(s) || !typeOf(s).equals("GGA")) return Optional.empty();
        try {
            String[] f = fields(s);
            if (f[1].isEmpty() || f[2].isEmpty() || f[4].isEmpty()) return Optional.empty();
            Double age = f.length > 13 && !f[13].isEmpty() ? Double.parseDouble(f[13]) : null;
            String station = f.length > 14 && !f[14].isEmpty() ? f[14] : null;
            return Optional.of(new Gga(time(f[1]), degrees(f[2], f[3]), degrees(f[4], f[5]),
                    Integer.parseInt(f[6]), parseInt(f[7]), parseDouble(f[8]), parseDouble(f[9]),
                    parseDouble(f[11]), age, station));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    public static Optional<Rmc> rmc(String s) {
        if (!Nmea.checksumOk(s) || !typeOf(s).equals("RMC")) return Optional.empty();
        try {
            String[] f = fields(s);
            if (f[3].isEmpty() || f[5].isEmpty()) return Optional.empty();
            char mode = f.length > 12 && !f[12].isEmpty() ? f[12].charAt(0) : 'A';
            return Optional.of(new Rmc(time(f[1]), "A".equals(f[2]), degrees(f[3], f[4]), degrees(f[5], f[6]),
                    parseDouble(f[7]), parseDouble(f[8]), LocalDate.parse(f[9], DATE), mode));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    public static Optional<Gsa> gsa(String s) {
        if (!Nmea.checksumOk(s) || !typeOf(s).equals("GSA")) return Optional.empty();
        try {
            String[] f = fields(s);
            List<Integer> prns = new ArrayList<>();
            for (int i = 3; i <= 14; i++) if (!f[i].isEmpty()) prns.add(Integer.parseInt(f[i]));
            return Optional.of(new Gsa(prns, parseDouble(f[15]), parseDouble(f[16]), parseDouble(f[17])));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    public static Optional<Gsv> gsv(String s) {
        if (!Nmea.checksumOk(s) || !typeOf(s).equals("GSV")) return Optional.empty();
        try {
            String[] f = fields(s);
            List<SatInfo> sats = new ArrayList<>();
            for (int i = 4; i + 3 < f.length; i += 4) {
                if (f[i].isEmpty()) continue;
                sats.add(new SatInfo(Integer.parseInt(f[i]), parseInt(f[i + 1]), parseInt(f[i + 2]), parseInt(f[i + 3])));
            }
            return Optional.of(new Gsv(f[0].substring(0, 2), Integer.parseInt(f[1]), Integer.parseInt(f[2]),
                    Integer.parseInt(f[3]), sats));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** hhmmss or hhmmss.ss -> LocalTime */
    static LocalTime time(String v) {
        int h = Integer.parseInt(v.substring(0, 2)), m = Integer.parseInt(v.substring(2, 4));
        double sec = Double.parseDouble(v.substring(4));
        return LocalTime.of(h, m, (int) sec, (int) Math.round((sec - (int) sec) * 1e9) % 1_000_000_000);
    }

    /** ddmm.mmmm / dddmm.mmmm + hemisphere -> signed decimal degrees */
    static double degrees(String v, String hemisphere) {
        int dot = v.indexOf('.');
        if (dot < 0) dot = v.length();
        double deg = Double.parseDouble(v.substring(0, dot - 2));
        double min = Double.parseDouble(v.substring(dot - 2));
        double d = deg + min / 60.0;
        return "S".equals(hemisphere) || "W".equals(hemisphere) ? -d : d;
    }

    private static int parseInt(String v) { return v.isEmpty() ? 0 : Integer.parseInt(v); }

    private static double parseDouble(String v) { return v.isEmpty() ? 0 : Double.parseDouble(v); }
}
