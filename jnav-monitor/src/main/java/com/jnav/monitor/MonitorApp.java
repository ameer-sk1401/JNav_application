package com.jnav.monitor;

import com.jnav.Config;
import com.jnav.core.Http;
import com.jnav.core.Json;
import com.jnav.core.geo.Geo;
import com.jnav.core.geo.Geo.Lla;
import com.jnav.core.nmea.Nmea;
import com.jnav.core.rtcm.Rtcm;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * JNav Monitor: the "data collector" side. Connects to the rover receiver and to an NTRIP
 * caster, forwards corrections to the receiver, checks every epoch for integrity problems,
 * records the session and serves a live dashboard (HTTP + Server-Sent Events).
 */
public final class MonitorApp implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(MonitorApp.class.getName());
    private static final int TRACK_POINTS = 600;

    private final IntegrityMonitor integrity = new IntegrityMonitor();
    private final SessionRecorder recorder = new SessionRecorder();
    private final ReceiverClient receiver;
    private final NtripClient ntrip;
    private final int port;
    private final String simApiUrl;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ScheduledExecutorService housekeeping = Executors.newSingleThreadScheduledExecutor();
    private final List<BlockingQueue<String>> sseClients = new CopyOnWriteArrayList<>();
    private final Deque<Map<String, Object>> track = new ArrayDeque<>();
    private HttpServer server;

    private volatile Epoch lastEpoch;
    private volatile Instant lastEpochAt;
    private volatile Rtcm.Msg1005 lastBase;

    public MonitorApp() {
        receiver = new ReceiverClient(Config.receiverHost(), Config.roverPort(), new Epoch.Assembler(this::onEpoch));
        ntrip = new NtripClient(Config.casterHost(), Config.casterPort(), Config.mountpoint(),
                Config.ntripUser(), Config.ntripPassword(), receiver::write, this::onBase);
        port = Config.monitorPort();
        simApiUrl = Config.simApiUrl();
    }

    public void start() throws IOException {
        receiver.start();
        ntrip.start();
        startHttp();
        housekeeping.scheduleAtFixedRate(this::housekeep, 1, 1, TimeUnit.SECONDS);
        LOG.info("JNav Monitor dashboard on http://localhost:" + port);
    }

    // ------------------------------------------------------------------ event handling

    private void onEpoch(Epoch e) {
        Instant now = Instant.now();
        lastEpoch = e;
        lastEpochAt = now;
        integrity.onEpoch(e, now);
        recorder.add(e, now);
        Lla ref = integrity.sessionBase();
        if (ref != null && e.gga().quality() > 0) {
            Geo.Enu enu = Geo.enuOf(new Lla(e.gga().lat(), e.gga().lon(), e.gga().ellipsoidHeight()), ref);
            synchronized (track) {
                track.addLast(Map.of("e", round(enu.e(), 3), "n", round(enu.n(), 3), "q", e.gga().quality()));
                if (track.size() > TRACK_POINTS) track.removeFirst();
            }
        }
        publish("status", status());
        publishAlertEvents();
    }

    private void onBase(Rtcm.Msg1005 m) {
        lastBase = m;
        integrity.onBase(Geo.toLla(m.arp()), Instant.now());
    }

    private void housekeep() {
        try {
            integrity.onHousekeeping(receiver.connected(), ntrip.status(), ntrip.lastDataAt(), receiver.checksumErrors(), Instant.now());
            if (lastEpochAt == null || Duration.between(lastEpochAt, Instant.now()).toSeconds() >= 2) publish("status", status());
            publishAlertEvents();
        } catch (RuntimeException ex) {
            LOG.warning("housekeeping: " + ex);
        }
    }

    private void publishAlertEvents() {
        for (IntegrityMonitor.Alert a : integrity.drainEvents()) publish("alert", a.toMap());
    }

    private void publish(String event, Object data) {
        String msg = "event: " + event + "\ndata: " + Json.write(data) + "\n\n";
        for (BlockingQueue<String> q : sseClients) if (!q.offer(msg)) sseClients.remove(q);
    }

    // ------------------------------------------------------------------ status document

    Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("serverTime", Instant.now().toString());
        m.put("receiver", Map.of("connected", receiver.connected(), "endpoint", receiver.endpoint(),
                "sentences", receiver.sentences(), "checksumErrors", receiver.checksumErrors(),
                "rtcmBytesForwarded", receiver.rtcmBytesForwarded()));

        Map<String, Object> nt = new LinkedHashMap<>();
        nt.put("status", ntrip.status());
        nt.put("endpoint", ntrip.endpoint());
        nt.put("bytes", ntrip.bytes());
        nt.put("messages", ntrip.messages());
        nt.put("crcErrors", ntrip.crcErrors());
        nt.put("secondsSinceData", ntrip.lastDataAt() == null ? null : Duration.between(ntrip.lastDataAt(), Instant.now()).toMillis() / 1000.0);
        Rtcm.Msg1005 b = lastBase;
        if (b != null) {
            Lla base = Geo.toLla(b.arp());
            nt.put("base", Map.of("stationId", b.stationId(), "lat", base.lat(), "lon", base.lon(), "h", round(base.h(), 3)));
        }
        m.put("ntrip", nt);

        Epoch e = lastEpoch;
        if (e != null) {
            Nmea.Gga g = e.gga();
            Map<String, Object> ep = new LinkedHashMap<>();
            ep.put("utc", g.utc().toString());
            ep.put("quality", g.quality());
            ep.put("fix", Nmea.qualityName(g.quality()));
            ep.put("lat", g.lat());
            ep.put("lon", g.lon());
            ep.put("h", round(g.ellipsoidHeight(), 3));
            ep.put("satsUsed", g.satsUsed());
            ep.put("hdop", g.hdop());
            ep.put("pdop", e.gsa() == null ? null : e.gsa().pdop());
            ep.put("vdop", e.gsa() == null ? null : e.gsa().vdop());
            ep.put("correctionAge", g.correctionAgeSec());
            ep.put("speedMps", e.rmc() == null ? null : round(e.rmc().speedKnots() / 1.943844, 2));
            ep.put("ageSeconds", Duration.between(lastEpochAt, Instant.now()).toMillis() / 1000.0);
            m.put("epoch", ep);
            Set<Integer> used = e.gsa() == null ? Set.of() : new HashSet<>(e.gsa().prnsUsed());
            List<Map<String, Object>> sats = new ArrayList<>();
            for (Nmea.SatInfo s : e.satsInView())
                sats.add(Map.of("prn", s.prn(), "el", s.elevation(), "az", s.azimuth(), "snr", s.snr(), "used", used.contains(s.prn())));
            m.put("satellites", sats);
        }
        synchronized (track) { m.put("track", new ArrayList<>(track)); }
        m.put("alerts", integrity.activeAlerts().stream().map(IntegrityMonitor.Alert::toMap).toList());
        m.put("session", Map.of("epochs", recorder.epochs(), "rtkFixedPercent", round(recorder.fixedPercent(), 1)));
        return m;
    }

    private static double round(double v, int digits) {
        double f = Math.pow(10, digits);
        return Math.round(v * f) / f;
    }

    // ------------------------------------------------------------------ HTTP

    private void startHttp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/api/status", ex -> Http.json(ex, 200, status()));
        server.createContext("/api/alerts", ex -> Http.json(ex, 200,
                integrity.history().stream().map(IntegrityMonitor.Alert::toMap).toList()));
        server.createContext("/api/export.csv", ex -> {
            ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=jnav-session.csv");
            Http.text(ex, 200, "text/csv; charset=utf-8", recorder.csv());
        });
        server.createContext("/api/export.kml", ex -> {
            ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=jnav-session.kml");
            Http.text(ex, 200, "application/vnd.google-earth.kml+xml", recorder.kml());
        });
        server.createContext("/api/stream", this::sse);
        server.createContext("/api/sim/", this::simProxy);
        server.createContext("/", this::staticFile);
        server.start();
    }

    /** Server-Sent Events: one long-lived response per browser tab. */
    private void sse(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(200, 0);
        BlockingQueue<String> q = new LinkedBlockingQueue<>(500);
        q.offer("event: status\ndata: " + Json.write(status()) + "\n\n");
        sseClients.add(q);
        try (OutputStream out = ex.getResponseBody()) {
            while (true) {
                String msg = q.poll(15, TimeUnit.SECONDS);
                out.write((msg == null ? ": keep-alive\n\n" : msg).getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (IOException | InterruptedException e) {
            // browser closed the tab
        } finally {
            sseClients.remove(q);
            ex.close();
        }
    }

    /** Lets the dashboard switch simulator scenarios without cross-origin calls. */
    private void simProxy(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath().substring("/api/sim".length());
        String query = ex.getRequestURI().getRawQuery();
        URI target = URI.create(simApiUrl + "/api" + path + (query == null ? "" : "?" + query));
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(5));
            rb = "POST".equals(ex.getRequestMethod()) ? rb.POST(HttpRequest.BodyPublishers.noBody()) : rb.GET();
            HttpResponse<byte[]> res = http.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
            Http.send(ex, res.statusCode(), "application/json; charset=utf-8", res.body());
        } catch (Exception e) {
            Http.json(ex, 502, Map.of("error", "simulator not reachable at " + simApiUrl));
        }
    }

    private void staticFile(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if (path.equals("/") || path.isEmpty()) path = "/index.html";
        if (path.contains("..")) { Http.text(ex, 400, "text/plain", "bad path"); return; }
        try (InputStream in = MonitorApp.class.getResourceAsStream("/web" + path)) {
            if (in == null) { Http.text(ex, 404, "text/plain", "not found"); return; }
            String type = path.endsWith(".html") ? "text/html; charset=utf-8"
                    : path.endsWith(".js") ? "text/javascript" : path.endsWith(".css") ? "text/css" : "application/octet-stream";
            Http.send(ex, 200, type, in.readAllBytes());
        }
    }

    @Override
    public void close() {
        housekeeping.shutdownNow();
        receiver.stop();
        ntrip.stop();
        if (server != null) server.stop(0);
    }
}
