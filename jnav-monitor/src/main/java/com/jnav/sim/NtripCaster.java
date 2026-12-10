package com.jnav.sim;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;

/**
 * A small NTRIP caster (NTRIP 1.0 style). The base station pushes RTCM frames into it and
 * every authenticated client subscribed to the mountpoint receives them.
 *
 *   GET /            -> SOURCETABLE 200 OK + the list of mountpoints
 *   GET /FTWRIGHT0   -> ICY 200 OK, then a continuous binary RTCM stream
 *   wrong password   -> HTTP/1.0 401 Unauthorized
 */
public final class NtripCaster implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(NtripCaster.class.getName());

    private final int port;
    private final String mountpoint;
    private final String expectedAuth;
    private final double lat, lon;
    private final List<OutputStream> subscribers = new CopyOnWriteArrayList<>();
    private ServerSocket server;
    private volatile long bytesSent;

    public NtripCaster(int port, String mountpoint, String user, String password, double lat, double lon) {
        this.port = port;
        this.mountpoint = mountpoint;
        this.expectedAuth = "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        this.lat = lat;
        this.lon = lon;
    }

    public void start() throws IOException {
        server = new ServerSocket(port);
        Thread.ofVirtual().name("ntrip-caster").start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    Thread.ofVirtual().start(() -> handle(s));
                } catch (IOException e) {
                    if (!server.isClosed()) LOG.warning("accept failed: " + e.getMessage());
                }
            }
        });
        LOG.info("NTRIP caster listening on port " + port + ", mountpoint /" + mountpoint);
    }

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(10_000);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            String requestLine = in.readLine();
            String auth = null;
            for (String h = in.readLine(); h != null && !h.isEmpty(); h = in.readLine()) {
                if (h.toLowerCase(Locale.ROOT).startsWith("authorization:")) auth = h.substring(14).trim();
            }
            socket.setSoTimeout(0);
            OutputStream out = socket.getOutputStream();
            String[] parts = requestLine == null ? new String[0] : requestLine.split(" ");
            if (parts.length < 2 || !parts[0].equals("GET")) {
                out.write("HTTP/1.0 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                socket.close();
                return;
            }
            String path = parts[1];
            if (path.equals("/") || path.isEmpty()) {
                out.write(sourceTable().getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                socket.close();
                return;
            }
            if (!path.equals("/" + mountpoint)) {
                out.write(sourceTable().getBytes(StandardCharsets.ISO_8859_1));   // unknown mountpoint: send table
                socket.close();
                return;
            }
            if (!expectedAuth.equals(auth)) {
                out.write(("HTTP/1.0 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"/" + mountpoint + "\"\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                socket.close();
                return;
            }
            out.write("ICY 200 OK\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            subscribers.add(out);
            LOG.info("NTRIP client subscribed from " + socket.getRemoteSocketAddress());
        } catch (IOException e) {
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    String sourceTable() {
        String str = String.format(Locale.ROOT,
                "STR;%s;Fort Wright KY;RTCM 3.2;1005(1);2;GPS;JNAVSIM;USA;%.2f;%.2f;0;0;JNav Field Simulator;none;B;N;500;simulated base\r\n",
                mountpoint, lat, lon);
        return "SOURCETABLE 200 OK\r\nServer: JNav Caster/1.0\r\nContent-Type: text/plain\r\nContent-Length: "
                + (str.length() + "ENDSOURCETABLE\r\n".length()) + "\r\n\r\n" + str + "ENDSOURCETABLE\r\n";
    }

    /** Push one RTCM frame to every subscriber; drop subscribers whose connection broke. */
    public void broadcast(byte[] frame) {
        for (OutputStream out : subscribers) {
            try {
                out.write(frame);
                out.flush();
                bytesSent += frame.length;
            } catch (IOException e) {
                subscribers.remove(out);
            }
        }
    }

    public int subscriberCount() { return subscribers.size(); }

    public long bytesSent() { return bytesSent; }

    @Override
    public void close() throws IOException {
        if (server != null) server.close();
        for (OutputStream o : subscribers) try { o.close(); } catch (IOException ignored) { }
    }
}
