package com.jnav.monitor;

import com.jnav.core.nmea.Nmea;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** One receiver epoch: the GGA/RMC/GSA/GSV sentences that belong to the same second. */
public record Epoch(Nmea.Gga gga, Nmea.Rmc rmc, Nmea.Gsa gsa, List<Nmea.SatInfo> satsInView) {

    /**
     * Groups sentences into epochs. A receiver sends GGA first in each epoch, so a new GGA
     * closes the previous epoch; a complete GSV group also closes it, so the UI updates
     * without waiting a full second for the next GGA.
     */
    public static final class Assembler {
        private final Consumer<Epoch> sink;
        private Nmea.Gga gga;
        private Nmea.Rmc rmc;
        private Nmea.Gsa gsa;
        private final List<Nmea.SatInfo> sats = new ArrayList<>();

        public Assembler(Consumer<Epoch> sink) { this.sink = sink; }

        public void gga(Nmea.Gga g) { flush(); gga = g; }
        public void rmc(Nmea.Rmc r) { rmc = r; }
        public void gsa(Nmea.Gsa g) { gsa = g; }

        public void gsv(Nmea.Gsv g) {
            sats.addAll(g.sats());
            if (g.messageNumber() == g.totalMessages()) flush();
        }

        private void flush() {
            if (gga != null) sink.accept(new Epoch(gga, rmc, gsa, List.copyOf(sats)));
            gga = null; rmc = null; gsa = null;
            sats.clear();
        }
    }
}
