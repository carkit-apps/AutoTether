package dev.autotether.car.vpn;

/**
 * IPv4 packets as read from and written to the tun device, with no Android in it: just enough of IPv4, TCP, UDP and
 * ICMP to parse what apps send and build the answers. Addresses are ints, big-endian as on the wire.
 */
public final class Packet {
    private Packet() { }

    public static final int TCP = 6, UDP = 17, ICMP = 1;
    public static final int FIN = 1, SYN = 2, RST = 4, PSH = 8, ACK = 16;

    /** A parsed IPv4 packet (TCP or UDP), pointing into its buffer. */
    public static final class Ip {
        public byte[] buf;
        public int length, headerLength, protocol, src, dst;
        // TCP / UDP
        public int srcPort, dstPort;
        // TCP
        public int seq, ack, flags, window, dataOffset, dataLength, mss;
        // UDP: the payload is at dataOffset, dataLength long

        public boolean has(int flag) { return (flags & flag) != 0; }
    }

    /** Parses an IPv4 TCP or UDP packet; null for anything else (IPv6, fragments, bad lengths). */
    public static Ip parse(byte[] b, int len) {
        if (len < 20 || (b[0] >> 4 & 15) != 4) return null;
        int ihl = (b[0] & 15) * 4;
        int total = u16(b, 2);
        if (ihl < 20 || total < ihl || total > len) return null;
        int frag = u16(b, 6);
        if ((frag & 0x3fff) != 0) return null;            // a fragment (more-fragments or an offset): not handled
        Ip p = new Ip();
        p.buf = b;
        p.length = total;
        p.headerLength = ihl;
        p.protocol = b[9] & 255;
        p.src = s32(b, 12);
        p.dst = s32(b, 16);
        int o = ihl;
        if (p.protocol == TCP) {
            if (total < o + 20) return null;
            int doff = (b[o + 12] >> 4 & 15) * 4;
            if (doff < 20 || total < o + doff) return null;
            p.srcPort = u16(b, o);
            p.dstPort = u16(b, o + 2);
            p.seq = s32(b, o + 4);
            p.ack = s32(b, o + 8);
            p.flags = b[o + 13] & 63;
            p.window = u16(b, o + 14);
            p.dataOffset = o + doff;
            p.dataLength = total - o - doff;
            for (int i = o + 20; i < o + doff; ) {          // options: only MSS is read
                int kind = b[i] & 255;
                if (kind == 0) break;
                if (kind == 1) { i++; continue; }
                if (i + 1 >= o + doff) break;
                int l = b[i + 1] & 255;
                if (l < 2 || i + l > o + doff) break;
                if (kind == 2 && l == 4) p.mss = u16(b, i + 2);
                i += l;
            }
            return p;
        }
        if (p.protocol == UDP) {
            if (total < o + 8) return null;
            p.srcPort = u16(b, o);
            p.dstPort = u16(b, o + 2);
            int ul = u16(b, o + 4);
            if (ul < 8 || o + ul > total) return null;
            p.dataOffset = o + 8;
            p.dataLength = ul - 8;
            return p;
        }
        return null;
    }

    private static int ipId;

    /** A TCP segment from src to dst, with an MSS option when mss > 0. */
    public static byte[] tcp(int src, int srcPort, int dst, int dstPort, int seq, int ack, int flags, int window, int mss,
                             byte[] data, int off, int len) {
        int opt = mss > 0 ? 4 : 0;
        int th = 20 + opt;
        byte[] b = new byte[20 + th + len];
        ipHeader(b, TCP, src, dst);
        int o = 20;
        put16(b, o, srcPort);
        put16(b, o + 2, dstPort);
        put32(b, o + 4, seq);
        put32(b, o + 8, ack);
        b[o + 12] = (byte) ((th / 4) << 4);
        b[o + 13] = (byte) flags;
        put16(b, o + 14, Math.max(0, Math.min(65535, window)));
        if (mss > 0) { b[o + 20] = 2; b[o + 21] = 4; put16(b, o + 22, mss); }
        if (len > 0) System.arraycopy(data, off, b, o + th, len);
        put16(b, o + 16, transportChecksum(b, TCP, src, dst, o, th + len));
        return b;
    }

    /** A UDP datagram from src to dst. */
    public static byte[] udp(int src, int srcPort, int dst, int dstPort, byte[] data, int off, int len) {
        byte[] b = new byte[28 + len];
        ipHeader(b, UDP, src, dst);
        put16(b, 20, srcPort);
        put16(b, 22, dstPort);
        put16(b, 24, 8 + len);
        System.arraycopy(data, off, b, 28, len);
        int c = transportChecksum(b, UDP, src, dst, 20, 8 + len);
        put16(b, 26, c == 0 ? 0xffff : c);
        return b;
    }

    /** ICMP "destination unreachable" (type 3, the given code) about the packet p, from the address it was sent to. */
    public static byte[] unreachable(Ip p, int code) {
        int quote = Math.min(p.length, p.headerLength + 8);
        byte[] b = new byte[20 + 8 + quote];
        ipHeader(b, ICMP, p.dst, p.src);
        b[20] = 3;
        b[21] = (byte) code;
        System.arraycopy(p.buf, 0, b, 28, quote);
        put16(b, 22, checksum(b, 20, 8 + quote, 0));
        return b;
    }

    private static void ipHeader(byte[] b, int protocol, int src, int dst) {
        b[0] = 0x45;
        put16(b, 2, b.length);
        synchronized (Packet.class) { put16(b, 4, ipId = (ipId + 1) & 0xffff); }
        b[6] = 0x40;                                       // don't fragment
        b[8] = 64;
        b[9] = (byte) protocol;
        put32(b, 12, src);
        put32(b, 16, dst);
        put16(b, 10, checksum(b, 0, 20, 0));
    }

    /** The TCP or UDP checksum, with the pseudo-header. */
    public static int transportChecksum(byte[] b, int protocol, int src, int dst, int off, int len) {
        long sum = ((src >>> 16) & 0xffff) + (src & 0xffff) + ((dst >>> 16) & 0xffff) + (dst & 0xffff) + protocol + len;
        return checksum(b, off, len, sum);
    }

    /** The Internet checksum of b[off, off+len), started at sum. Over a packet that carries a right one it gives 0. */
    public static int checksum(byte[] b, int off, int len, long sum) {
        int i = off, end = off + len;
        for (; i + 1 < end; i += 2) sum += ((b[i] & 255) << 8) | (b[i + 1] & 255);
        if (i < end) sum += (b[i] & 255) << 8;
        while ((sum >> 16) != 0) sum = (sum & 0xffff) + (sum >> 16);
        return (int) (~sum & 0xffff);
    }

    public static int u16(byte[] b, int o) { return ((b[o] & 255) << 8) | (b[o + 1] & 255); }
    public static int s32(byte[] b, int o) { return ((b[o] & 255) << 24) | ((b[o + 1] & 255) << 16) | ((b[o + 2] & 255) << 8) | (b[o + 3] & 255); }
    public static void put16(byte[] b, int o, int v) { b[o] = (byte) (v >> 8); b[o + 1] = (byte) v; }
    public static void put32(byte[] b, int o, int v) { b[o] = (byte) (v >> 24); b[o + 1] = (byte) (v >> 16); b[o + 2] = (byte) (v >> 8); b[o + 3] = (byte) v; }
}
