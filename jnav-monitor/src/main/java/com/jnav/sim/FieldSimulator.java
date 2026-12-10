package com.jnav.sim;

import com.jnav.Config;
import com.jnav.core.Http;
import com.jnav.core.geo.Dop;
import com.jnav.core.geo.Geo;
import com.jnav.core.geo.Geo.Ecef;
import com.jnav.core.geo.Geo.Enu;
import com.jnav.core.geo.Geo.Lla;
import com.jnav.core.nmea.Nmea;
import com.jnav.core.orbit.Constellation;
import com.jnav.core.orbit.SkyView;
import com.jnav.core.orbit.SkyView.SatInView;
import com.jnav.core.rtcm.Rtcm;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Simulates a surveyor's RTK setup on a job site:
 *  - a BASE receiver on a known point that broadcasts RTCM 1005 through an NTRIP caster,
 *  - a ROVER receiver on a pole that walks the site, sees the real GPS sky for that place and
 *    time, and streams NMEA on a TCP port while accepting RTCM corrections on the same port.
 * Field problems (canopy, radio loss, multipath, base set-up error, spoofing) can be switched
 * on live through a small REST API.
 */
public final class FieldSimulator implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(FieldSimulator.class.getName());
    private static final int STATION_ID = 101;

    private final Lla baseTruth;
    private final Ecef baseTruthEcef;
    private final double geoidSep;
    private final double mask;
    private final Constellation constellation;
    private final SurveyPath path = SurveyPath.defaultPath();
    private final Random random = new Random(42);
    private final FixEngine fixEngine;
    private final NtripCaster caster;
    private final RoverReceiverPort roverPort;
    private final int apiPort;
    private final Instant startedAt = Instant.now();
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor();
    private HttpServer api;

    private volatile Scenario scenario = Scenario.NORMAL;
    private volatile Instant scenarioSince = Instant.now();
    private volatile Instant lastCorrectionAt;
    private volatile Ecef lastAnnouncedBase;
    private volatile Map<String, Object> lastEpoch = Map.of();

    public FieldSimulator() {
        baseTruth = new Lla(Config.siteLat(), Config.siteLon(), Config.siteHeight());
        baseTruthEcef = Geo.toEcef(baseTruth);
        geoidSep = Config.geoidSeparation();
        mask = Config.elevationMask();
        constellation = Constellation.load(Config.celestrakUrl(), Config.online());
        fixEngine = new FixEngine(Config.rtkInitSeconds(), random);
        caster = new NtripCaster(Config.casterPort(), Config.mountpoint(), Config.ntripUser(), Config.ntripPassword(),
                baseTruth.lat(), baseTruth.lon());
        roverPort = new RoverReceiverPort(Config.roverPort(), this::onCorrection);
        apiPort = Config.simApiPort();
    }

    public void start() throws IOException {
        caster.start();
        roverPort.start();
        startApi();
        long delay = 1000 - (System.currentTimeMillis() % 1000);   // align epochs to whole seconds
        ticker.scheduleAtFixedRate(this::safeTick, delay, 1000, TimeUnit.MILLISECONDS);
        LOG.info("Field simulator running. Satellites: " + constellation.source());
    }

    // ---------------------------------------------------------------- base station

    /** Coordinates the base broadcasts. Wrong when the crew set it up over the wrong point. */
    Ecef announcedBase() {
        if (scenario == Scenario.BASE_SETUP_ERROR)
            return baseTruthEcef.plus(Geo.enuToEcefDelta(new Enu(1.30, 1.25, 0.0), baseTruth));   // ~1.80 m
        return baseTruthEcef;
    }

    private void baseEpoch() {
        if (scenario == Scenario.RADIO_LOSS) return;                                // link down: nothing sent
        byte[] payload = Rtcm.encode1005(new Rtcm.Msg1005(STATION_ID, announcedBase(), true, false, false));
        caster.broadcast(Rtcm.frame(payload));
    }

    /** Called when the rover receives a valid RTCM 1005 on its data port. */
    private void onCorrection(Rtcm.Msg1005 m) {
        lastCorrectionAt = Instant.now();
        lastAnnouncedBase = m.arp();
    }

    // ---------------------------------------------------------------- rover epoch

    private void safeTick() {
        try {
            baseEpoch();
            roverEpoch(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        } catch (RuntimeException e) {
            LOG.warning("epoch failed: " + e);
        }
    }

    void roverEpoch(Instant t) {
        double elapsed = Duration.between(startedAt, t).toMillis() / 1000.0;
        SurveyPath.State state = path.at(elapsed);
        Lla roverTruth = Geo.offset(baseTruth, state.position());
        Enu prev = path.at(elapsed - 1).position();
        double speed = Math.hypot(state.position().e() - prev.e(), state.position().n() - prev.n());
        double course = (Math.toDegrees(Math.atan2(state.position().e() - prev.e(), state.position().n() - prev.n())) + 360) % 360;

        // ---- satellites the rover can track
        List<SatInView> sky = SkyView.visible(constellation, roverTruth, t, mask);
        List<Nmea.SatInfo> inView = new ArrayList<>();
        List<SatInView> used = new ArrayList<>();
        for (SatInView s : sky) {
            boolean blocked = scenario == Scenario.CANOPY && s.azimuth() >= 180 && s.azimuth() <= 300 && s.elevation() < 55;
            int snr = (int) Math.round(32 + 18 * Math.sin(Math.toRadians(s.elevation())) + random.nextGaussian() * 1.5);
            if (scenario == Scenario.CANOPY && s.elevation() < 35) snr -= 7;               // foliage attenuation
            if (scenario == Scenario.MULTIPATH) snr += (int) Math.round(random.nextGaussian() * 5);
            if (scenario == Scenario.SPOOFING) snr = 51;                                   // spoofer: all equally strong
            if (blocked) snr = 0;
            inView.add(new Nmea.SatInfo(s.prn(), (int) Math.round(s.elevation()), (int) Math.round(s.azimuth()), Math.max(0, snr)));
            if (!blocked && snr >= 30) used.add(s);
        }
        used.sort(Comparator.comparingDouble(SatInView::elevation).reversed());
        if (used.size() > 12) used = used.subList(0, 12);
        Dop.Values dop = Dop.compute(used.stream().map(s -> new double[]{s.azimuth(), s.elevation()}).toList());

        // ---- solution type
        Double age = lastCorrectionAt == null ? null : Duration.between(lastCorrectionAt, t).toMillis() / 1000.0;
        if (age != null && age < 0) age = 0.0;
        FixEngine.Fix fix = fixEngine.decide(t, used.size(), dop.pdop(), age, scenario);

        // ---- reported position = truth + base-coordinate error (if using corrections) + noise (+ spoofing)
        Ecef pos = Geo.toEcef(roverTruth);
        if ((fix.quality() == 4 || fix.quality() == 5 || fix.quality() == 2) && lastAnnouncedBase != null)
            pos = pos.plus(lastAnnouncedBase.minus(baseTruthEcef));       // RTK is relative to the base coordinates it was given
        if (fix.quality() > 0) {
            Enu noise = new Enu(random.nextGaussian() * fix.sigmaHorizontal() / Math.sqrt(2),
                                random.nextGaussian() * fix.sigmaHorizontal() / Math.sqrt(2),
                                random.nextGaussian() * fix.sigmaVertical());
            pos = pos.plus(Geo.enuToEcefDelta(noise, roverTruth));
        }
        if (scenario == Scenario.SPOOFING) {
            double dt = Duration.between(scenarioSince, t).toMillis() / 1000.0;
            Enu drag = new Enu(dt > 20 ? 250 : 0, 3.0 * dt, 0);            // slow pull north, then a hard jump
            pos = pos.plus(Geo.enuToEcefDelta(drag, roverTruth));
        }
        Lla reported = Geo.toLla(pos);

        // ---- NMEA output
        LocalTime utc = LocalTime.ofInstant(t, ZoneOffset.UTC);
        boolean diff = fix.quality() >= 2 && age != null;
        StringBuilder out = new StringBuilder();
        out.append(Nmea.gga(new Nmea.Gga(utc, reported.lat(), reported.lon(), fix.quality(),
                fix.quality() == 0 ? 0 : used.size(), fix.quality() == 0 ? 99.9 : dop.hdop(),
                reported.h() - geoidSep, geoidSep, diff ? age : null, diff ? String.format("%04d", STATION_ID) : null)));
        out.append(Nmea.rmc(new Nmea.Rmc(utc, fix.quality() > 0, reported.lat(), reported.lon(), speed * 1.943844,
                course, t.atZone(ZoneOffset.UTC).toLocalDate(), modeChar(fix.quality()))));
        out.append(Nmea.gsa(new Nmea.Gsa(used.stream().map(SatInView::prn).toList(), dop.pdop(), dop.hdop(), dop.vdop())));
        out.append(Nmea.gsvGroup("GP", inView));
        roverPort.broadcast(out.toString());

        Map<String, Object> e = new LinkedHashMap<>();
        e.put("time", t.toString());
        e.put("fix", Nmea.qualityName(fix.quality()));
        e.put("satsUsed", used.size());
        e.put("satsInView", inView.size());
        e.put("pdop", dop.pdop());
        e.put("correctionAge", age);
        e.put("roverTruth", Map.of("lat", roverTruth.lat(), "lon", roverTruth.lon(), "h", roverTruth.h()));
        e.put("activity", state.activity());
        e.put("target", state.target());
        e.put("positionErrorM", Geo.distance3d(roverTruth, reported));
        lastEpoch = e;
    }

    private static char modeChar(int q) {
        return switch (q) { case 4 -> 'R'; case 5 -> 'F'; case 2 -> 'D'; case 1 -> 'A'; default -> 'N'; };
    }

    // ---------------------------------------------------------------- control API

    public void setScenario(Scenario s) {
        scenario = s;
        scenarioSince = Instant.now();
        LOG.info("Scenario -> " + s + ": " + s.description());
    }

    public Scenario scenario() { return scenario; }

    public Map<String, Object> state() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("scenario", scenario.name());
        m.put("description", scenario.description());
        m.put("scenarioSince", scenarioSince.toString());
        List<Map<String, String>> all = new ArrayList<>();
        for (Scenario s : Scenario.values()) all.add(Map.of("name", s.name(), "description", s.description()));
        m.put("scenarios", all);
        m.put("constellation", constellation.source());
        m.put("baseTruth", Map.of("lat", baseTruth.lat(), "lon", baseTruth.lon(), "h", baseTruth.h()));
        Lla announced = Geo.toLla(announcedBase());
        m.put("baseAnnounced", Map.of("lat", announced.lat(), "lon", announced.lon(), "h", announced.h()));
        m.put("dataCollectorsConnected", roverPort.clientCount());
        m.put("ntripSubscribers", caster.subscriberCount());
        m.put("rtcmBytesIntoRover", roverPort.rtcmBytesIn());
        m.put("lastEpoch", lastEpoch);
        return m;
    }

    private void startApi() throws IOException {
        api = HttpServer.create(new InetSocketAddress(apiPort), 0);
        api.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        api.createContext("/api/state", ex -> {
            if (!Http.preflight(ex)) Http.json(ex, 200, state());
        });
        api.createContext("/api/scenario", ex -> {
            if (Http.preflight(ex)) return;
            if (!"POST".equals(ex.getRequestMethod())) { Http.json(ex, 405, Map.of("error", "use POST")); return; }
            String name = Http.query(ex).getOrDefault("name", "");
            try {
                setScenario(Scenario.valueOf(name.toUpperCase()));
                Http.json(ex, 200, Map.of("scenario", scenario.name(), "description", scenario.description()));
            } catch (IllegalArgumentException e) {
                Http.json(ex, 400, Map.of("error", "unknown scenario '" + name + "'"));
            }
        });
        api.createContext("/", ex -> Http.text(ex, 200, "text/plain; charset=utf-8",
                "JNav field simulator\nGET /api/state\nPOST /api/scenario?name=NORMAL|CANOPY|RADIO_LOSS|MULTIPATH|BASE_SETUP_ERROR|SPOOFING\n"));
        api.start();
        LOG.info("Simulator control API on http://localhost:" + apiPort + "/api/state");
    }

    @Override
    public void close() throws IOException {
        ticker.shutdownNow();
        if (api != null) api.stop(0);
        caster.close();
        roverPort.close();
    }
}
