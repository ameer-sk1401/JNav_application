package com.jnav.core.rtcm;

import com.jnav.core.geo.Geo.Ecef;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Minimal RTCM 3 support: transport framing with CRC-24Q, and message 1005
 * (Stationary RTK Reference Station ARP), which tells the rover where the base antenna is.
 *
 * Frame: 0xD3 | 6 reserved bits + 10-bit payload length | payload | CRC-24Q (3 bytes)
 * CRC-24Q covers the preamble, the length bytes and the payload.
 */
public final class Rtcm {

    public static final int PREAMBLE = 0xD3;

    private Rtcm() {}

    /** Message 1005 content. Coordinates in metres (encoded at 0.1 mm resolution). */
    public record Msg1005(int stationId, Ecef arp, boolean gps, boolean glonass, boolean galileo) {}

    // ---------- CRC-24Q ----------

    public static int crc24q(byte[] data, int off, int len) {
        int crc = 0;
        for (int i = off; i < off + len; i++) {
            crc ^= (data[i] & 0xFF) << 16;
            for (int b = 0; b < 8; b++) {
                crc <<= 1;
                if ((crc & 0x1000000) != 0) crc ^= 0x1864CFB;
            }
        }
        return crc & 0xFFFFFF;
    }

    // ---------- framing ----------

    public static byte[] frame(byte[] payload) {
        if (payload.length > 1023) throw new IllegalArgumentException("payload too long");
        byte[] out = new byte[payload.length + 6];
        out[0] = (byte) PREAMBLE;
        out[1] = (byte) ((payload.length >> 8) & 0x03);
        out[2] = (byte) (payload.length & 0xFF);
        System.arraycopy(payload, 0, out, 3, payload.length);
        int crc = crc24q(out, 0, payload.length + 3);
        out[payload.length + 3] = (byte) (crc >> 16);
        out[payload.length + 4] = (byte) (crc >> 8);
        out[payload.length + 5] = (byte) crc;
        return out;
    }

    /** Message number = first 12 bits of the payload. */
    public static int messageNumber(byte[] payload) {
        return new BitReader(payload).u(12);
    }

    // ---------- message 1005 ----------

    public static byte[] encode1005(Msg1005 m) {
        BitWriter w = new BitWriter();
        w.u(1005, 12);                                   // DF002 message number
        w.u(m.stationId(), 12);                          // DF003 reference station ID
        w.u(0, 6);                                       // DF021 ITRF realization year
        w.u(m.gps() ? 1 : 0, 1);                         // DF022 GPS indicator
        w.u(m.glonass() ? 1 : 0, 1);                     // DF023 GLONASS indicator
        w.u(m.galileo() ? 1 : 0, 1);                     // DF024 Galileo indicator
        w.u(0, 1);                                       // DF141 reference-station indicator (0 = physical)
        w.s(Math.round(m.arp().x() * 10_000), 38);       // DF025 ARP ECEF-X, 0.0001 m
        w.u(0, 1);                                       // DF142 single receiver oscillator
        w.u(0, 1);                                       // DF001 reserved
        w.s(Math.round(m.arp().y() * 10_000), 38);       // DF026 ARP ECEF-Y
        w.u(0, 2);                                       // DF364 quarter cycle indicator
        w.s(Math.round(m.arp().z() * 10_000), 38);       // DF027 ARP ECEF-Z
        return w.toBytes();                              // 152 bits = 19 bytes
    }

    public static Optional<Msg1005> decode1005(byte[] payload) {
        if (payload.length < 19) return Optional.empty();
        BitReader r = new BitReader(payload);
        if (r.u(12) != 1005) return Optional.empty();
        int station = r.u(12);
        r.u(6);
        boolean gps = r.u(1) == 1, glo = r.u(1) == 1, gal = r.u(1) == 1;
        r.u(1);
        double x = r.s(38) / 10_000.0;
        r.u(2);
        double y = r.s(38) / 10_000.0;
        r.u(2);
        double z = r.s(38) / 10_000.0;
        return Optional.of(new Msg1005(station, new Ecef(x, y, z), gps, glo, gal));
    }

    // ---------- stream de-framing ----------

    /**
     * Incremental parser for a byte stream that may contain RTCM frames mixed with noise.
     * Feed it whatever arrives from a socket; it returns every complete payload whose CRC checks.
     */
    public static final class Framer {
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        private long crcErrors;

        public long crcErrors() { return crcErrors; }

        public List<byte[]> feed(byte[] data, int len) {
            buf.write(data, 0, len);
            byte[] b = buf.toByteArray();
            List<byte[]> payloads = new ArrayList<>();
            int i = 0;
            while (i < b.length) {
                if ((b[i] & 0xFF) != PREAMBLE) { i++; continue; }
                if (i + 3 > b.length) break;
                if ((b[i + 1] & 0xFC) != 0) { i++; continue; }              // reserved bits must be 0: not a real frame
                int length = ((b[i + 1] & 0x03) << 8) | (b[i + 2] & 0xFF);
                if (i + length + 6 > b.length) break;                    // wait for more bytes
                int crc = ((b[i + length + 3] & 0xFF) << 16) | ((b[i + length + 4] & 0xFF) << 8) | (b[i + length + 5] & 0xFF);
                if (crc24q(b, i, length + 3) == crc) {
                    byte[] p = new byte[length];
                    System.arraycopy(b, i + 3, p, 0, length);
                    payloads.add(p);
                    i += length + 6;
                } else {
                    crcErrors++;
                    i++;                                                 // resync on next 0xD3
                }
            }
            buf.reset();
            buf.write(b, i, b.length - i);
            return payloads;
        }
    }

    // ---------- bit helpers (MSB first, as RTCM requires) ----------

    static final class BitWriter {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private long acc;
        private int bits;

        void u(long value, int n) {
            for (int i = n - 1; i >= 0; i--) {
                acc = (acc << 1) | ((value >> i) & 1);
                if (++bits == 8) { out.write((int) acc); acc = 0; bits = 0; }
            }
        }

        void s(long value, int n) { u(value & ((1L << n) - 1), n); }      // two's complement

        byte[] toBytes() {
            if (bits > 0) { out.write((int) (acc << (8 - bits))); acc = 0; bits = 0; }
            return out.toByteArray();
        }
    }

    static final class BitReader {
        private final byte[] data;
        private int pos;

        BitReader(byte[] data) { this.data = data; }

        int u(int n) { return (int) ul(n); }

        long ul(int n) {
            long v = 0;
            for (int i = 0; i < n; i++, pos++) v = (v << 1) | ((data[pos >> 3] >> (7 - (pos & 7))) & 1);
            return v;
        }

        long s(int n) {
            long v = ul(n);
            return (v & (1L << (n - 1))) != 0 ? v - (1L << n) : v;
        }
    }
}
