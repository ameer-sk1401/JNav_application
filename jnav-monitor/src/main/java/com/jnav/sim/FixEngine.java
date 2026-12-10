package com.jnav.sim;

import java.time.Duration;
import java.time.Instant;
import java.util.Random;

/**
 * Decides which solution type the simulated rover reports, using the same conditions that
 * decide it on a real receiver: enough satellites, good geometry, fresh corrections, and an
 * initialization period before the RTK ambiguities are fixed.
 */
public final class FixEngine {

    public record Fix(int quality, double sigmaHorizontal, double sigmaVertical) {}

    private final int rtkInitSeconds;
    private final Random random;
    private Instant rtkCandidateSince;    // when conditions for RTK first became good
    private Instant multipathFloatUntil;  // multipath forces float for a while

    public FixEngine(int rtkInitSeconds, Random random) {
        this.rtkInitSeconds = rtkInitSeconds;
        this.random = random;
    }

    /**
     * @param satsUsed        satellites in the solution
     * @param pdop            position dilution of precision
     * @param correctionAge   seconds since the last RTCM correction, or null if never received
     */
    public Fix decide(Instant now, int satsUsed, double pdop, Double correctionAge, Scenario scenario) {
        if (satsUsed < 4) {
            rtkCandidateSince = null;
            return new Fix(0, 0, 0);
        }
        if (scenario == Scenario.SPOOFING) {
            // a spoofer cannot reproduce carrier-phase consistency with the base: RTK collapses
            rtkCandidateSince = null;
            return new Fix(1, 1.2, 2.0);
        }
        boolean freshCorrections = correctionAge != null && correctionAge <= 5;
        boolean usableCorrections = correctionAge != null && correctionAge <= 15;

        if (freshCorrections && satsUsed >= 6 && pdop <= 3.5) {
            if (rtkCandidateSince == null) rtkCandidateSince = now;
            if (scenario == Scenario.MULTIPATH && random.nextDouble() < 0.12)
                multipathFloatUntil = now.plusSeconds(4 + random.nextInt(6));
            boolean multipathHit = multipathFloatUntil != null && now.isBefore(multipathFloatUntil);
            boolean initialized = Duration.between(rtkCandidateSince, now).toSeconds() >= rtkInitSeconds;
            if (initialized && !multipathHit) {
                return scenario == Scenario.MULTIPATH ? new Fix(4, 0.04, 0.07) : new Fix(4, 0.012, 0.02);
            }
            return new Fix(5, scenario == Scenario.MULTIPATH ? 0.6 : 0.25, 0.4);
        }
        rtkCandidateSince = null;
        if (usableCorrections) return new Fix(5, 0.35, 0.6);
        if (correctionAge != null && correctionAge <= 60) return new Fix(2, 0.6, 1.0);   // old corrections: code DGPS
        return new Fix(1, Math.max(1.0, 0.6 * pdop), Math.max(1.6, 1.0 * pdop));
    }
}
