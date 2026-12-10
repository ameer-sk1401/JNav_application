package com.jnav.core.orbit;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Two-Line Element set (the format CelesTrak publishes). Only the fields needed for
 * Keplerian propagation are kept. Column positions follow the NORAD TLE format.
 */
public record Tle(String name, int prn, int noradId, Instant epoch,
                  double inclinationDeg, double raanDeg, double eccentricity,
                  double argPerigeeDeg, double meanAnomalyDeg, double meanMotionRevPerDay) {

    private static final Pattern PRN = Pattern.compile("PRN\\s*(\\d+)");

    /** Parse one satellite from its name line and the two element lines. */
    public static Tle parse(String nameLine, String line1, String line2) {
        if (!line1.startsWith("1 ") || !line2.startsWith("2 "))
            throw new IllegalArgumentException("Not a TLE pair");
        if (!checksumOk(line1) || !checksumOk(line2))
            throw new IllegalArgumentException("TLE checksum mismatch for " + nameLine.trim());

        String name = nameLine.trim();
        Matcher m = PRN.matcher(name);
        int prn = m.find() ? Integer.parseInt(m.group(1)) : 0;
        int norad = Integer.parseInt(line1.substring(2, 7).trim());

        int yy = Integer.parseInt(line1.substring(18, 20).trim());
        double dayOfYear = Double.parseDouble(line1.substring(20, 32).trim());
        int year = yy < 57 ? 2000 + yy : 1900 + yy;
        long millis = Math.round((dayOfYear - 1) * 86_400_000L);
        Instant epoch = LocalDate.of(year, 1, 1).atStartOfDay().toInstant(ZoneOffset.UTC).plusMillis(millis);

        double inc = Double.parseDouble(line2.substring(8, 16).trim());
        double raan = Double.parseDouble(line2.substring(17, 25).trim());
        double ecc = Double.parseDouble("0." + line2.substring(26, 33).trim());
        double argp = Double.parseDouble(line2.substring(34, 42).trim());
        double ma = Double.parseDouble(line2.substring(43, 51).trim());
        double mm = Double.parseDouble(line2.substring(52, 63).trim());
        return new Tle(name, prn, norad, epoch, inc, raan, ecc, argp, ma, mm);
    }

    /** Parse a whole CelesTrak "FORMAT=tle" response (3 lines per satellite). */
    public static List<Tle> parseAll(String text) {
        List<Tle> out = new ArrayList<>();
        String[] lines = text.replace("\r", "").split("\n");
        for (int i = 0; i + 2 < lines.length; ) {
            if (lines[i + 1].startsWith("1 ") && lines[i + 2].startsWith("2 ")) {
                out.add(parse(lines[i], lines[i + 1], lines[i + 2]));
                i += 3;
            } else {
                i++;
            }
        }
        return out;
    }

    /** Column 69 holds a mod-10 checksum: sum of digits, '-' counts as 1. */
    public static boolean checksumOk(String line) {
        if (line.length() < 69) return false;
        return Character.getNumericValue(line.charAt(68)) == checksum(line.substring(0, 68));
    }

    public static int checksum(String first68) {
        int sum = 0;
        for (char c : first68.toCharArray()) {
            if (Character.isDigit(c)) sum += c - '0';
            else if (c == '-') sum += 1;
        }
        return sum % 10;
    }
}
