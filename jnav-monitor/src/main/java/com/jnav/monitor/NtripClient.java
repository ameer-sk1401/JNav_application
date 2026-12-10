package com.jnav.monitor;

import com.jnav.core.rtcm.Rtcm;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * NTRIP 1.0 client: logs in to a caster mountpoint, receives the RTCM correction stream,
 * hands every byte to a forwarder (the receiver link) and decodes message 1005 to learn
 * where the base antenna is. Reconnects automatically.
 */
public final class NtripClient {

    private static final Logger LOG = Logger.getLogger(NtripClient.class.getName());

    private final String host;
    private final int port;
    private final String mountpoint;
    private final String authHeader;
    private final BiConsumer<byte[], Integer> forward;
    private final Consumer<Rtcm.Msg1005> onBase;
    private volatile boolean running = true;
    private volatile Socket socket;
    private volatile String status = "STARTING";
    private volatile long bytes;
    private volatile long messages;
    private volatile Instant lastDataAt;
    private volatile long crcErrors;

    public NtripClient(String host, int port, String mountpoint, String user, String password,
                       BiConsumer<byte[], Integer> forward, Consumer<Rtcm.Msg1005> onBase) {
        this.host = host;
        this.port = port;
        this.mountpoint = mountpoint;
        this.authHeader = "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        this.forward = forward;
        this.onBase = onBase;
    }

    public void start() {
        Thread.ofVirtual().name("ntrip-client").start(this::loop);
    }

    private void loop() {
        long backoff = 1000;
        while (running) {
            try (Socket s = new Socket()) {
                socket = s;
                status = "CONNECTING";
                s.connect(new InetSocketAddress(host, port), 3000);
                s.setSoTimeout(30_000);      // a caster that goes silent for 30 s is treated as dead
                OutputStream out = s.getOutputStream();
                out.write(("GET /" + mountpoint + " HTTP/1.0\r\n"
                        + "User-Agent: NTRIP JNavMonitor/1.0\r\n"
                        + "Authorization: " + authHeader + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.flush();

                InputStream in = s.getInputStream();
                String response = readLine(in);
                if (response == null || !(response.startsWith("ICY 200") || response.startsWith("HTTP/1.1 200"))) {
                    status = response != null && response.contains("401") ? "UNAUTHORIZED" : "REJECTED: " + response;
                    LOG.warning("NTRIP caster refused: " + response);
                } else {
                    for (String h = readLine(in); h != null && !h.isEmpty(); h = readLine(in)) { /* skip headers */ }
                    status = "STREAMING";
                    backoff = 1000;
                    LOG.info("NTRIP streaming from " + host + ":" + port + "/" + mountpoint);
                    Rtcm.Framer framer = new Rtcm.Framer();
                    byte[] buf = new byte[4096];
                    int n;
                    while (running && (n = in.read(buf)) > 0) {
                        bytes += n;
                        lastDataAt = Instant.now();
                        forward.accept(buf, n);
                        for (byte[] payload : framer.feed(buf, n)) {
                            messages++;
                            if (Rtcm.messageNumber(payload) == 1005) Rtcm.decode1005(payload).ifPresent(onBase);
                        }
                        crcErrors = framer.crcErrors();
                    }
                    status = "DISCONNECTED";
                }
            } catch (IOException e) {
                status = "DISCONNECTED";
                LOG.fine("NTRIP: " + e.getMessage());
            }
            if (!running) break;
            try { Thread.sleep(backoff); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            backoff = Math.min(backoff * 2, 10_000);
        }
    }

    /** Reads a CRLF-terminated header line byte by byte (the body that follows is binary). */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 4096) break;
        }
        if (c == -1 && b.size() == 0) return null;
        return b.toString(StandardCharsets.ISO_8859_1);
    }

    public void stop() {
        running = false;
        try { if (socket != null) socket.close(); } catch (IOException ignored) { }
    }

    public String status() { return status; }
    public String endpoint() { return host + ":" + port + "/" + mountpoint; }
    public long bytes() { return bytes; }
    public long messages() { return messages; }
    public long crcErrors() { return crcErrors; }
    public Instant lastDataAt() { return lastDataAt; }
}
