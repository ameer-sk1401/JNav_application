package com.jnav;

import com.jnav.core.Json;
import com.jnav.core.geo.Dop;
import com.jnav.core.geo.Geo;
import com.jnav.core.geo.Geo.Lla;
import com.jnav.core.nmea.Nmea;
import com.jnav.core.nmea.NmeaParser;
import com.jnav.core.orbit.Constellation;
import com.jnav.core.orbit.KeplerPropagator;
import com.jnav.core.orbit.SkyView;
import com.jnav.core.orbit.Tle;
import com.jnav.core.rtcm.Rtcm;
import com.jnav.monitor.Epoch;
import com.jnav.monitor.IntegrityMonitor;
import com.jnav.monitor.MonitorApp;
import com.jnav.sim.FieldSimulator;
import com.jnav.sim.FixEngine;
import com.jnav.sim.Scenario;
import com.jnav.sim.SurveyPath;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Dependency-free test suite (the build has no JUnit, so this is a tiny runner).
 * Run: java -cp out/classes:out/test-classes com.jnav.AllTests [--integration]
 */
public final class AllTests {

    private static int passed, failed;

    public static void main(String[] args) throws Exception {
        test("NMEA checksum of a well-known GGA example", AllTests::nmeaKnownChecksum);
        test("NMEA GGA write -> parse round trip keeps centimetres", AllTests::ggaRoundTrip);
        test("NMEA RMC, GSA, GSV round trip", AllTests::otherSentences);
        test("NMEA parser rejects corrupted sentences", AllTests::rejectsGarbage);
        test("CRC-24Q check value for '123456789' is 0xCDE703", AllTests::crcCheckValue);
        test("RTCM 1005 encode -> frame -> deframe -> decode at 0.1 mm", AllTests::rtcmRoundTrip);
        test("RTCM framer resynchronises after noise and drops bad CRC", AllTests::framerNoise);
        test("Geodesy: LLA -> ECEF -> LLA round trip", AllTests::geoRoundTrip);
        test("Geodesy: ENU offset and look angle", AllTests::enuAndLookAngle);
        test("DOP: good geometry vs poor geometry", AllTests::dop);
        test("TLE: checksum and field parsing", AllTests::tleParse);
        test("Orbit: GPS radius ~26,560 km and plausible sky", AllTests::orbit);
        test("Survey path: occupies points and walks between them", AllTests::path);
        test("Fix engine: RTK needs fresh corrections and init time", AllTests::fixEngine);
        test("Integrity: jump, uniform SNR, base moved, recovery", AllTests::integrity);
        test("JSON writer escapes and formats numbers", AllTests::json);
        if (args.length > 0 && args[0].equals("--integration"))
            test("End to end: simulator + monitor reach RTK fixed, alerts on radio loss", AllTests::endToEnd);
        System.out.printf("%n%d passed, %d failed%n", passed, failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    // ------------------------------------------------------------------ tests

    static void nmeaKnownChecksum() {
        check(Nmea.checksumOk("$GPGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,*47"), "valid");
        check(!Nmea.checksumOk("$GPGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,*48"), "wrong cs");
        var g = NmeaParser.gga("$GPGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,*47").orElseThrow();
        near(g.lat(), 48 + 7.038 / 60, 1e-9, "lat");
        near(g.lon(), 11 + 31.0 / 60, 1e-9, "lon");
        check(g.quality() == 1 && g.satsUsed() == 8 && g.correctionAgeSec() == null, "fields");
    }

    static void ggaRoundTrip() {
        var in = new Nmea.Gga(LocalTime.of(14, 3, 7, 0), 39.04651234, -84.53941234, 4, 14, 0.7, 252.123, -33.4, 1.0, "0101");
        String s = Nmea.gga(in);
        check(s.startsWith("$GNGGA,140307.00,3902.7907404,N,08432.3647404,W,4,14,0.7,252.123,M,-33.400,M,1.0,0101*"), s);
        var out = NmeaParser.gga(s).orElseThrow();
        near(Geo.horizontalDistance(new Lla(in.lat(), in.lon(), 0), new Lla(out.lat(), out.lon(), 0)), 0, 0.001, "1 mm");
        check(out.quality() == 4 && out.correctionAgeSec() == 1.0 && "0101".equals(out.stationId()), "fields");
    }

    static void otherSentences() {
        var r = NmeaParser.rmc(Nmea.rmc(new Nmea.Rmc(LocalTime.NOON, true, -33.5, 151.2, 2.5, 90.0, LocalDate.of(2026, 12, 10), 'R'))).orElseThrow();
        near(r.lat(), -33.5, 1e-9, "south");
        check(r.valid() && r.mode() == 'R' && r.date().equals(LocalDate.of(2026, 12, 10)), "rmc fields");
        var a = NmeaParser.gsa(Nmea.gsa(new Nmea.Gsa(List.of(2, 5, 12, 25, 29), 1.8, 0.9, 1.5))).orElseThrow();
        check(a.prnsUsed().equals(List.of(2, 5, 12, 25, 29)) && a.pdop() == 1.8, "gsa");
        List<Nmea.SatInfo> sats = new ArrayList<>();
        for (int i = 1; i <= 9; i++) sats.add(new Nmea.SatInfo(i, 10 * i, 40 * i, 30 + i));
        String group = Nmea.gsvGroup("GP", sats);
        String[] lines = group.split("\r\n");
        check(lines.length == 3, "9 sats -> 3 sentences");
        int count = 0;
        for (String l : lines) count += NmeaParser.gsv(l).orElseThrow().sats().size();
        check(count == 9, "all satellites back");
    }

    static void rejectsGarbage() {
        check(NmeaParser.gga("$GNGGA,garbage*00").isEmpty(), "bad checksum");
        check(NmeaParser.gga("no dollar").isEmpty(), "no $");
        check(NmeaParser.gga(Nmea.sentence("GNGGA,120000.00,,,,,0,00,99.9,,M,,M,,").trim()).isEmpty(), "empty position");
    }

    static void crcCheckValue() {
        byte[] b = "123456789".getBytes(StandardCharsets.US_ASCII);
        check(Rtcm.crc24q(b, 0, b.length) == 0xCDE703, "got " + Integer.toHexString(Rtcm.crc24q(b, 0, b.length)));
    }

    static void rtcmRoundTrip() {
        var arp = Geo.toEcef(new Lla(39.0465, -84.5394, 220.0));
        byte[] payload = Rtcm.encode1005(new Rtcm.Msg1005(101, arp, true, false, true));
        check(payload.length == 19, "152 bits = 19 bytes, got " + payload.length);
        byte[] frame = Rtcm.frame(payload);
        check((frame[0] & 0xFF) == 0xD3 && frame.length == 25, "frame size");
        List<byte[]> got = new Rtcm.Framer().feed(frame, frame.length);
        check(got.size() == 1 && Rtcm.messageNumber(got.get(0)) == 1005, "deframed");
        var m = Rtcm.decode1005(got.get(0)).orElseThrow();
        check(m.stationId() == 101 && m.gps() && !m.glonass() && m.galileo(), "flags");
        near(m.arp().minus(arp).norm(), 0, 0.0002, "0.1 mm resolution");
    }

    static void framerNoise() {
        byte[] f = Rtcm.frame(Rtcm.encode1005(new Rtcm.Msg1005(7, Geo.toEcef(new Lla(10, 20, 30)), true, true, false)));
        byte[] bad = f.clone();
        bad[10] ^= 0x55;                                     // corrupt payload -> CRC fails
        byte[] noise = {0x01, (byte) 0xD3, 0x7F, 0x33};
        byte[] stream = concat(noise, bad, f);
        Rtcm.Framer fr = new Rtcm.Framer();
        List<byte[]> got = new ArrayList<>();
        for (int i = 0; i < stream.length; i += 5) got.addAll(fr.feed(slice(stream, i, Math.min(5, stream.length - i)), Math.min(5, stream.length - i)));
        check(got.size() == 1, "exactly the good frame, got " + got.size());
        check(fr.crcErrors() >= 1, "crc error counted");
    }

    static void geoRoundTrip() {
        for (Lla p : List.of(new Lla(39.0465, -84.5394, 220), new Lla(-33.86, 151.21, 5), new Lla(78.2, 15.6, 1200))) {
            Lla q = Geo.toLla(Geo.toEcef(p));
            near(q.lat(), p.lat(), 1e-9, "lat");
            near(q.lon(), p.lon(), 1e-9, "lon");
            near(q.h(), p.h(), 1e-4, "h");
        }
    }

    static void enuAndLookAngle() {
        Lla ref = new Lla(39.0465, -84.5394, 220);
        Lla p = Geo.offset(ref, new Geo.Enu(30, 40, 2));
        Geo.Enu back = Geo.enuOf(p, ref);
        near(back.e(), 30, 1e-4, "e"); near(back.n(), 40, 1e-4, "n"); near(back.u(), 2, 1e-4, "u");
        near(Geo.horizontalDistance(ref, p), 50, 1e-3, "3-4-5");
        var overhead = Geo.toEcef(new Lla(ref.lat(), ref.lon(), 20_200_000));
        near(Geo.lookAngle(ref, overhead).elevation(), 90, 1e-6, "zenith");
        var east = Geo.toEcef(Geo.offset(ref, new Geo.Enu(1000, 0, 0)));
        near(Geo.lookAngle(ref, east).azimuth(), 90, 0.01, "east azimuth");
    }

    static void dop() {
        List<double[]> good = List.of(new double[]{0, 85}, new double[]{0, 20}, new double[]{90, 25},
                new double[]{180, 30}, new double[]{270, 20}, new double[]{45, 50});
        List<double[]> poor = List.of(new double[]{10, 60}, new double[]{20, 62}, new double[]{30, 58}, new double[]{15, 65});
        Dop.Values g = Dop.compute(good), p = Dop.compute(poor);
        check(g.pdop() < 3, "good geometry pdop " + g.pdop());
        check(p.pdop() > 10, "clustered satellites pdop " + p.pdop());
        check(Dop.compute(List.of(new double[]{0, 45})).pdop() == 99.9, "under 4 sats");
    }

    static void tleParse() {
        String l1 = withChecksum("1 24876U 97035A   26340.50000000  .00000010  00000+0  00000+0 0  999");
        String l2 = withChecksum("2 24876  55.5000 120.2500 0050000  45.0000 315.0000  2.00560000123456");
        Tle t = Tle.parse("GPS BIIR-2  (PRN 13)", l1, l2);
        check(t.prn() == 13 && t.noradId() == 24876, "ids");
        near(t.inclinationDeg(), 55.5, 1e-9, "inc");
        near(t.eccentricity(), 0.005, 1e-12, "ecc");
        near(t.meanMotionRevPerDay(), 2.0056, 1e-9, "mm");
        check(t.epoch().toString().startsWith("2026-12-06T12:00"), "epoch " + t.epoch());
        check(Tle.parseAll("GPS BIIR-2  (PRN 13)\n" + l1 + "\n" + l2 + "\n").size() == 1, "parseAll");
        boolean threw = false;
        String badL1 = l1.substring(0, 68) + ((Character.getNumericValue(l1.charAt(68)) + 1) % 10);
        try { Tle.parse("X", badL1, l2); } catch (IllegalArgumentException e) { threw = true; }
        check(threw, "bad checksum rejected");
    }

    static void orbit() {
        Constellation c = Constellation.nominal(Instant.now());
        check(c.satellites().size() == 24, "24 sats");
        double r = KeplerPropagator.positionEcef(c.satellites().get(0), Instant.now().plusSeconds(3600)).norm();
        near(r, 26_560_000, 200_000, "orbit radius");
        int[] counts = new int[6];
        for (int h = 0; h < 6; h++) counts[h] = SkyView.visible(c, new Lla(39.0465, -84.5394, 220), Instant.now().plusSeconds(h * 4 * 3600L), 10).size();
        for (int n : counts) check(n >= 4 && n <= 14, "visible sats per epoch " + java.util.Arrays.toString(counts));
    }

    static void path() {
        SurveyPath p = SurveyPath.defaultPath();
        var s0 = p.at(5);
        check(s0.activity().equals("OCCUPYING") && s0.target().startsWith("CP-1"), "occupying first point");
        near(s0.position().e(), 35, 1e-9, "at CP-1");
        var s1 = p.at(20);
        check(s1.activity().equals("WALKING"), "walking after dwell");
        double v = Math.hypot(p.at(21).position().e() - s1.position().e(), p.at(21).position().n() - s1.position().n());
        near(v, 1.3, 1e-6, "walking speed");
    }

    static void fixEngine() {
        FixEngine f = new FixEngine(8, new Random(1));
        Instant t0 = Instant.parse("2026-12-10T15:00:00Z");
        check(f.decide(t0, 3, 2, 1.0, Scenario.NORMAL).quality() == 0, "no fix under 4 sats");
        check(f.decide(t0, 10, 1.6, null, Scenario.NORMAL).quality() == 1, "standalone without corrections");
        check(f.decide(t0, 10, 1.6, 1.0, Scenario.NORMAL).quality() == 5, "float while initialising");
        check(f.decide(t0.plusSeconds(9), 10, 1.6, 1.0, Scenario.NORMAL).quality() == 4, "fixed after init");
        check(f.decide(t0.plusSeconds(10), 10, 1.6, 12.0, Scenario.NORMAL).quality() == 5, "old corrections -> float");
        check(f.decide(t0.plusSeconds(11), 10, 1.6, 40.0, Scenario.NORMAL).quality() == 2, "very old -> DGPS");
        check(f.decide(t0.plusSeconds(12), 10, 1.6, 1.0, Scenario.SPOOFING).quality() == 1, "spoofing kills RTK");
    }

    static void integrity() {
        IntegrityMonitor m = new IntegrityMonitor();
        Instant t = Instant.parse("2026-12-10T15:00:00Z");
        Lla base = new Lla(39.0465, -84.5394, 220);
        m.onBase(base, t);
        List<Nmea.SatInfo> varied = List.of(sat(1, 35), sat(2, 42), sat(3, 47), sat(4, 38), sat(5, 49), sat(6, 33), sat(7, 44));
        Lla p = Geo.offset(base, new Geo.Enu(40, 20, 0));
        m.onEpoch(epoch(p, 4, 12, varied), t);
        check(m.activeAlerts().isEmpty(), "clean epoch -> no alerts: " + m.activeAlerts());
        m.onEpoch(epoch(Geo.offset(p, new Geo.Enu(0, 300, 0)), 1, 12, varied), t.plusSeconds(1));
        check(has(m, "POSITION_JUMP") && has(m, "SOLUTION"), "300 m in 1 s");
        List<Nmea.SatInfo> uniform = List.of(sat(1, 51), sat(2, 51), sat(3, 51), sat(4, 51), sat(5, 51), sat(6, 51));
        m.onEpoch(epoch(Geo.offset(p, new Geo.Enu(0, 302, 0)), 1, 6, uniform), t.plusSeconds(2));
        check(has(m, "UNIFORM_SNR"), "uniform snr");
        m.onBase(Geo.offset(base, new Geo.Enu(1.3, 1.25, 0)), t.plusSeconds(3));
        check(has(m, "BASE_MOVED"), "base moved 1.8 m");
        m.onBase(base, t.plusSeconds(4));
        check(!has(m, "BASE_MOVED"), "base back");
        m.onEpoch(epoch(Geo.offset(p, new Geo.Enu(0, 303, 0)), 4, 12, varied), t.plusSeconds(40));
        check(!has(m, "POSITION_JUMP") && !has(m, "UNIFORM_SNR") && !has(m, "SOLUTION"), "recovered: " + m.activeAlerts());
        check(m.drainEvents().size() >= 8, "raise + clear events recorded");
    }

    static void json() {
        String s = Json.write(java.util.Map.of("a", "x\"y", "b", 39.04651234567, "c", List.of(1, 2)));
        check(s.contains("\"x\\\"y\"") && s.contains("39.0465123457") && s.contains("[1,2]"), s);
    }

    /** Starts the whole system on spare ports and checks it the way a user would, over HTTP. */
    static void endToEnd() throws Exception {
        System.setProperty("ONLINE", "false");
        System.setProperty("ROVER_PORT", "15017");
        System.setProperty("CASTER_PORT", "12101");
        System.setProperty("SIM_API_PORT", "18081");
        System.setProperty("MONITOR_PORT", "18080");
        System.setProperty("RTK_INIT_SECONDS", "4");
        try (FieldSimulator sim = new FieldSimulator(); MonitorApp mon = new MonitorApp()) {
            sim.start();
            mon.start();
            HttpClient http = HttpClient.newHttpClient();
            String status = waitFor(http, "http://localhost:18080/api/status", "\"fix\":\"RTK FIXED\"", 25);
            check(status.contains("\"status\":\"STREAMING\""), "ntrip streaming");
            check(status.contains("\"stationId\":101"), "base decoded from 1005");
            String page = http.send(HttpRequest.newBuilder(URI.create("http://localhost:18080/")).build(), HttpResponse.BodyHandlers.ofString()).body();
            check(page.contains("JNav Monitor"), "dashboard served");
            http.send(HttpRequest.newBuilder(URI.create("http://localhost:18080/api/sim/scenario?name=RADIO_LOSS"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            String degraded = waitFor(http, "http://localhost:18080/api/status", "\"rule\":\"NTRIP\"", 15);
            check(degraded.contains("No corrections from the caster"), "radio loss alert");
            http.send(HttpRequest.newBuilder(URI.create("http://localhost:18080/api/sim/scenario?name=BASE_SETUP_ERROR"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            waitFor(http, "http://localhost:18080/api/status", "\"rule\":\"BASE_MOVED\"", 10);
            String csv = http.send(HttpRequest.newBuilder(URI.create("http://localhost:18080/api/export.csv")).build(), HttpResponse.BodyHandlers.ofString()).body();
            check(csv.startsWith("time_utc,latitude") && csv.lines().count() > 5, "csv export");
            System.out.println("    sample status: " + status.substring(0, Math.min(300, status.length())) + "...");
        }
    }

    // ------------------------------------------------------------------ helpers

    static String waitFor(HttpClient http, String url, String needle, int seconds) throws Exception {
        String last = "";
        for (int i = 0; i < seconds * 2; i++) {
            try {
                last = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString()).body();
                if (last.contains(needle)) return last;
            } catch (Exception ignored) { }
            Thread.sleep(500);
        }
        throw new AssertionError("timed out waiting for " + needle + " in " + last);
    }

    static Nmea.SatInfo sat(int prn, int snr) { return new Nmea.SatInfo(prn, 45, prn * 40, snr); }

    static Epoch epoch(Lla p, int q, int sats, List<Nmea.SatInfo> view) {
        var gga = new Nmea.Gga(LocalTime.NOON, p.lat(), p.lon(), q, sats, 0.8, p.h(), 0, q == 4 ? 1.0 : null, null);
        return new Epoch(gga, null, new Nmea.Gsa(List.of(1, 2, 3, 4, 5, 6), 1.6, 0.8, 1.3), view);
    }

    static boolean has(IntegrityMonitor m, String rule) {
        return m.activeAlerts().stream().anyMatch(a -> a.rule().equals(rule));
    }

    static String withChecksum(String first68) {
        String s = String.format("%-68s", first68).substring(0, 68);
        return s + Tle.checksum(s);
    }

    static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int i = 0;
        for (byte[] p : parts) { System.arraycopy(p, 0, out, i, p.length); i += p.length; }
        return out;
    }

    static byte[] slice(byte[] b, int from, int len) {
        byte[] out = new byte[len];
        System.arraycopy(b, from, out, 0, len);
        return out;
    }

    interface Body { void run() throws Exception; }

    static void test(String name, Body body) {
        try {
            body.run();
            passed++;
            System.out.println("  PASS  " + name);
        } catch (Throwable e) {
            failed++;
            System.out.println("  FAIL  " + name + "\n        " + e);
        }
    }

    static void check(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }

    static void near(double a, double b, double tol, String msg) {
        if (Math.abs(a - b) > tol) throw new AssertionError(msg + ": " + a + " vs " + b);
    }
}
