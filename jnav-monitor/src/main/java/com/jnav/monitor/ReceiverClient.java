package com.jnav.monitor;

import com.jnav.core.nmea.Nmea;
import com.jnav.core.nmea.NmeaParser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.logging.Logger;

/**
 * TCP client for the receiver's data port (what a data collector does): reads the NMEA
 * stream line by line, validates and parses it, and writes RTCM corrections back to the
 * receiver. Reconnects with exponential backoff when the link drops.
 */
public final class ReceiverClient {

    private static final Logger LOG = Logger.getLogger(ReceiverClient.class.getName());

    private final String host;
    private final int port;
    private final Epoch.Assembler assembler;
    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile boolean running = true;
    private volatile boolean connected;
    private volatile long sentences, checksumErrors, rtcmBytesForwarded;

    public ReceiverClient(String host, int port, Epoch.Assembler assembler) {
        this.host = host;
        this.port = port;
        this.assembler = assembler;
    }

    public void start() {
        Thread.ofVirtual().name("receiver-client").start(this::loop);
    }

    private void loop() {
        long backoff = 1000;
        while (running) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, port), 3000);
                s.setTcpNoDelay(true);
                socket = s;
                out = s.getOutputStream();
                connected = true;
                backoff = 1000;
                LOG.info("Connected to receiver " + host + ":" + port);
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                for (String line = in.readLine(); line != null && running; line = in.readLine()) handleLine(line);
            } catch (IOException e) {
                if (running) LOG.fine("Receiver link: " + e.getMessage());
            } finally {
                connected = false;
                out = null;
            }
            if (!running) break;
            sleep(backoff);
            backoff = Math.min(backoff * 2, 10_000);
        }
    }

    void handleLine(String raw) {
        String line = raw.strip();
        if (!line.startsWith("$")) return;
        sentences++;
        if (!Nmea.checksumOk(line)) { checksumErrors++; return; }
        switch (NmeaParser.typeOf(line)) {
            case "GGA" -> NmeaParser.gga(line).ifPresent(assembler::gga);
            case "RMC" -> NmeaParser.rmc(line).ifPresent(assembler::rmc);
            case "GSA" -> NmeaParser.gsa(line).ifPresent(assembler::gsa);
            case "GSV" -> NmeaParser.gsv(line).ifPresent(assembler::gsv);
            default -> { }
        }
    }

    /** Forward RTCM bytes to the receiver (corrections from the NTRIP client). */
    public synchronized void write(byte[] data, int len) {
        OutputStream o = out;
        if (o == null) return;
        try {
            o.write(data, 0, len);
            o.flush();
            rtcmBytesForwarded += len;
        } catch (IOException e) {
            LOG.fine("Forward to receiver failed: " + e.getMessage());
        }
    }

    public void stop() {
        running = false;
        try { if (socket != null) socket.close(); } catch (IOException ignored) { }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    public boolean connected() { return connected; }
    public String endpoint() { return host + ":" + port; }
    public long sentences() { return sentences; }
    public long checksumErrors() { return checksumErrors; }
    public long rtcmBytesForwarded() { return rtcmBytesForwarded; }
}
