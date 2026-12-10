package com.jnav.monitor;

import com.jnav.core.geo.Geo;
import com.jnav.core.geo.Geo.Lla;
import com.jnav.core.nmea.Nmea;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Watches every epoch and the correction stream for the problems that ruin field work:
 * lost RTK, too few satellites, poor geometry, stale corrections, a base set up over the wrong
 * point, and signs of spoofing (impossible jumps, unnaturally uniform signal strength).
 * Each rule raises an alert once when it starts and clears it once when it ends.
 */
public final class IntegrityMonitor {

    public enum Severity { INFO, WARNING, CRITICAL }

    public record Alert(long id, String rule, Severity severity, String message, Instant raisedAt, Instant clearedAt) {
        public boolean active() { return clearedAt == null; }
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("rule", rule);
            m.put("severity", severity);
            m.put("message", message);
            m.put("raisedAt", raisedAt.toString());
            m.put("clearedAt", clearedAt == null ? null : clearedAt.toString());
            m.put("active", active());
            return m;
        }
    }

    // thresholds (documented in the README)
    static final int MIN_SATS = 6;
    static final double MAX_PDOP = 4.0;
    static final double MAX_CORRECTION_AGE = 10.0;      // seconds, from GGA
    static final double MAX_RTCM_SILENCE = 5.0;         // seconds since last byte from caster
    static final double MAX_SPEED = 15.0;               // m/s: a surveyor on foot / site vehicle
    static final double MIN_SNR_SPREAD = 1.0;           // dB-Hz standard deviation
    static final double BASE_MOVE_LIMIT = 0.5;          // metres
    static final Duration JUMP_HOLD = Duration.ofSeconds(30);

    private final AtomicLong ids = new AtomicLong();
    private final Map<String, Alert> active = new LinkedHashMap<>();
    private final List<Alert> history = new ArrayList<>();
    private final List<Alert> newEvents = new ArrayList<>();

    private Lla lastPosition;
    private Instant lastPositionTime;
    private Instant lastJumpAt;
    private Lla sessionBase;
    private long lastChecksumErrors;
    private Instant checksumErrorAt;

    // ------------------------------------------------------------------ inputs

    /** Evaluate one receiver epoch. */
    public synchronized void onEpoch(Epoch e, Instant now) {
        Nmea.Gga g = e.gga();
        int q = g.quality();

        // solution type
        switch (q) {
            case 4 -> clear("SOLUTION", now);
            case 5 -> raise("SOLUTION", Severity.INFO, "RTK FLOAT: decimetre accuracy, not ready to stake out yet", now);
            case 2 -> raise("SOLUTION", Severity.WARNING, "DGPS only: sub-metre accuracy, RTK lost", now);
            case 1 -> raise("SOLUTION", Severity.WARNING, "STANDALONE: metre-level accuracy, no corrections applied", now);
            default -> raise("SOLUTION", Severity.CRITICAL, "NO FIX: the receiver has no position", now);
        }

        // satellites and geometry
        if (q > 0 && g.satsUsed() < MIN_SATS)
            raise("LOW_SATS", Severity.WARNING, "Only " + g.satsUsed() + " satellites used (need " + MIN_SATS + "+ for reliable RTK)", now);
        else clear("LOW_SATS", now);

        double pdop = e.gsa() != null ? e.gsa().pdop() : 0;
        if (q > 0 && pdop > MAX_PDOP) raise("HIGH_PDOP", Severity.WARNING, "Poor satellite geometry: PDOP " + pdop, now);
        else clear("HIGH_PDOP", now);

        // correction age reported by the receiver
        if (g.correctionAgeSec() != null && g.correctionAgeSec() > MAX_CORRECTION_AGE)
            raise("CORRECTION_AGE", Severity.WARNING, "Corrections are " + Math.round(g.correctionAgeSec()) + " s old", now);
        else clear("CORRECTION_AGE", now);

        // impossible jump between consecutive epochs
        Lla pos = new Lla(g.lat(), g.lon(), g.ellipsoidHeight());
        if (q > 0 && lastPosition != null) {
            double dt = Math.max(0.2, Duration.between(lastPositionTime, now).toMillis() / 1000.0);
            double speed = Geo.horizontalDistance(lastPosition, pos) / dt;
            if (speed > MAX_SPEED) {
                lastJumpAt = now;
                raise("POSITION_JUMP", Severity.CRITICAL, String.format(
                        "Position jumped %.0f m in %.0f s (%.0f m/s): possible spoofing or bad solution", speed * dt, dt, speed), now);
            }
        }
        if (lastJumpAt != null && Duration.between(lastJumpAt, now).compareTo(JUMP_HOLD) > 0) clear("POSITION_JUMP", now);
        if (q > 0) { lastPosition = pos; lastPositionTime = now; }

        // spoofing indicator: real signals vary with elevation; spoofed ones often look identical
        List<Integer> snrs = e.satsInView().stream().map(Nmea.SatInfo::snr).filter(s -> s > 0).toList();
        if (snrs.size() >= 6) {
            double mean = snrs.stream().mapToInt(Integer::intValue).average().orElse(0);
            double sd = Math.sqrt(snrs.stream().mapToDouble(s -> (s - mean) * (s - mean)).average().orElse(0));
            if (sd < MIN_SNR_SPREAD)
                raise("UNIFORM_SNR", Severity.CRITICAL, String.format(
                        "All %d satellites show the same signal strength (%.0f dB-Hz, spread %.1f): possible spoofing", snrs.size(), mean, sd), now);
            else clear("UNIFORM_SNR", now);
        }
    }

    /** New base coordinates from RTCM 1005. The first one seen becomes the session reference. */
    public synchronized void onBase(Lla base, Instant now) {
        if (sessionBase == null) { sessionBase = base; return; }
        double moved = Geo.distance3d(sessionBase, base);
        if (moved > BASE_MOVE_LIMIT)
            raise("BASE_MOVED", Severity.CRITICAL, String.format(
                    "Base coordinates changed by %.2f m during the session: every RTK point shifts by the same amount", moved), now);
        else if (moved < 0.05) clear("BASE_MOVED", now);
    }

    /** Link-level checks, run once per second even when no epochs arrive. */
    public synchronized void onHousekeeping(boolean receiverConnected, String ntripStatus, Instant lastRtcm,
                                            long checksumErrors, Instant now) {
        if (!receiverConnected) raise("RECEIVER_OFFLINE", Severity.CRITICAL, "No connection to the receiver data port", now);
        else clear("RECEIVER_OFFLINE", now);

        if (!"STREAMING".equals(ntripStatus))
            raise("NTRIP", Severity.WARNING, "Correction service not streaming (" + ntripStatus + ")", now);
        else if (lastRtcm != null && Duration.between(lastRtcm, now).toMillis() / 1000.0 > MAX_RTCM_SILENCE)
            raise("NTRIP", Severity.WARNING, "No corrections from the caster for "
                    + Duration.between(lastRtcm, now).toSeconds() + " s (base radio or internet link down?)", now);
        else clear("NTRIP", now);

        if (checksumErrors > lastChecksumErrors) checksumErrorAt = now;
        lastChecksumErrors = checksumErrors;
        if (checksumErrorAt != null && Duration.between(checksumErrorAt, now).toSeconds() < 10)
            raise("NMEA_CHECKSUM", Severity.WARNING, "Corrupted NMEA sentences on the receiver link", now);
        else clear("NMEA_CHECKSUM", now);
    }

    public synchronized Lla sessionBase() { return sessionBase; }

    // ------------------------------------------------------------------ alert bookkeeping

    private void raise(String rule, Severity sev, String message, Instant now) {
        Alert current = active.get(rule);
        if (current != null && current.severity() == sev && sameKind(current.message(), message)) return;
        if (current != null) close(current, now);
        Alert a = new Alert(ids.incrementAndGet(), rule, sev, message, now, null);
        active.put(rule, a);
        history.add(a);
        newEvents.add(a);
    }

    /** Messages with changing numbers (e.g. "12 s old" vs "13 s old") count as the same alert. */
    private static boolean sameKind(String a, String b) {
        return a.replaceAll("[0-9.]+", "#").equals(b.replaceAll("[0-9.]+", "#"));
    }

    private void clear(String rule, Instant now) {
        Alert a = active.remove(rule);
        if (a != null) close(a, now);
    }

    private void close(Alert a, Instant now) {
        Alert closed = new Alert(a.id(), a.rule(), a.severity(), a.message(), a.raisedAt(), now);
        history.set(history.indexOf(a), closed);
        newEvents.add(closed);
    }

    public synchronized List<Alert> activeAlerts() { return List.copyOf(active.values()); }

    public synchronized List<Alert> history() {
        List<Alert> copy = new ArrayList<>(history);
        return copy.subList(Math.max(0, copy.size() - 200), copy.size());
    }

    /** Alerts raised or cleared since the last call (pushed to the dashboard). */
    public synchronized List<Alert> drainEvents() {
        List<Alert> out = List.copyOf(newEvents);
        newEvents.clear();
        return out;
    }
}
