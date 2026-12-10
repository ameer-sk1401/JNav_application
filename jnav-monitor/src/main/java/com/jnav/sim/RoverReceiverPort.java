package com.jnav.sim;

import com.jnav.core.rtcm.Rtcm;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * The rover receiver's TCP data port, like the port a real smart antenna exposes over
 * Wi-Fi or Ethernet. It streams NMEA out once per epoch and accepts RTCM corrections in
 * on the same connection, which is exactly how a data collector app drives a receiver.
 */
public final class RoverReceiverPort implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(RoverReceiverPort.class.getName());

    private final int port;
    private final Consumer<Rtcm.Msg1005> onBasePosition;
    private final List<OutputStream> clients = new CopyOnWriteArrayList<>();
    private ServerSocket server;
    private volatile long rtcmBytesIn;
    private volatile long rtcmCrcErrors;

    public RoverReceiverPort(int port, Consumer<Rtcm.Msg1005> onBasePosition) {
        this.port = port;
        this.onBasePosition = onBasePosition;
    }

    public void start() throws IOException {
        server = new ServerSocket(port);
        Thread.ofVirtual().name("rover-port").start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    s.setTcpNoDelay(true);
                    clients.add(s.getOutputStream());
                    LOG.info("Data collector connected to rover from " + s.getRemoteSocketAddress());
                    Thread.ofVirtual().start(() -> readCorrections(s));
                } catch (IOException e) {
                    if (!server.isClosed()) LOG.warning("accept failed: " + e.getMessage());
                }
            }
        });
        LOG.info("Rover receiver data port listening on " + port + " (NMEA out, RTCM in)");
    }

    private void readCorrections(Socket s) {
        Rtcm.Framer framer = new Rtcm.Framer();
        byte[] buf = new byte[2048];
        try (InputStream in = s.getInputStream()) {
            int n;
            while ((n = in.read(buf)) > 0) {
                rtcmBytesIn += n;
                for (byte[] payload : framer.feed(buf, n)) {
                    if (Rtcm.messageNumber(payload) == 1005) Rtcm.decode1005(payload).ifPresent(onBasePosition);
                }
                rtcmCrcErrors = framer.crcErrors();
            }
        } catch (IOException ignored) {
            // client went away
        } finally {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    public void broadcast(String nmea) {
        byte[] bytes = nmea.getBytes(StandardCharsets.US_ASCII);
        for (OutputStream out : clients) {
            try {
                out.write(bytes);
                out.flush();
            } catch (IOException e) {
                clients.remove(out);
            }
        }
    }

    public int clientCount() { return clients.size(); }
    public long rtcmBytesIn() { return rtcmBytesIn; }
    public long rtcmCrcErrors() { return rtcmCrcErrors; }

    @Override
    public void close() throws IOException {
        if (server != null) server.close();
    }
}
