package dev.autotether.car.vpn;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * DNS on the tun device, answered locally, with no Android in it. Each name asked for (type A) gets an address from
 * a private pool, kept as long as it is used (least recently used first out when the pool is full); a connection to
 * that address is then sent to the phone as a CONNECT with the name, and the phone resolves it. AAAA and every other
 * type get an empty answer (no IPv6 through the VPN), so apps use IPv4. The answer's time to live is short, so an
 * app asks again rather than keep an address for a long time.
 *
 * The pool's first addresses are taken: .0 (the network), .1 (the tun's own), .2 (the DNS server); the rest are the
 * names'. Thread-safe.
 */
public final class FakeDns {
    public static final int TTL_S = 60;
    public static final int QTYPE_A = 1, QTYPE_AAAA = 28;
    public static final int RESERVED = 3;

    private final Cidr pool;
    private final int capacity;
    private final LinkedHashMap<String, Integer> byName = new LinkedHashMap<>(256, 0.75f, true);
    private final Map<Integer, String> byAddress = new HashMap<>();
    private int next;
    public long queries;

    public FakeDns(Cidr pool) { this(pool, (int) Math.min(Integer.MAX_VALUE, pool.size() - RESERVED - 1)); }

    /** capacity: at most this many names at a time (tests use small ones). */
    public FakeDns(Cidr pool, int capacity) {
        this.pool = pool;
        this.capacity = Math.max(1, capacity);
    }

    public int tunAddress() { return pool.base + 1; }
    public int dnsAddress() { return pool.base + 2; }
    public Cidr pool() { return pool; }

    /** The fake address for a name (lower case, no trailing dot), given out or taken from the least recently used. */
    public synchronized int addressFor(String name) {
        Integer a = byName.get(name);
        if (a != null) return a;
        int address;
        if (byName.size() < capacity) {
            address = pool.base + RESERVED + next++;
        } else {
            Map.Entry<String, Integer> eldest = byName.entrySet().iterator().next();
            byName.remove(eldest.getKey());
            address = eldest.getValue();
            byAddress.remove(address);
        }
        byName.put(name, address);
        byAddress.put(address, name);
        return address;
    }

    /** The name a fake address stands for (and marks it used), or null when it is not one given out. */
    public synchronized String nameFor(int address) {
        String n = byAddress.get(address);
        if (n != null) byName.get(n);                         // touch: most recently used
        return n;
    }

    public boolean inPool(int address) { return pool.contains(address); }

    /**
     * The answer to one DNS query (the UDP payload), or null when it is not a query this can answer (then it is
     * dropped). Names with characters outside letters, digits, "-", "_" and "." are answered "name error".
     */
    public byte[] answer(byte[] b, int off, int len) {
        if (len < 12) return null;
        int flags = Packet.u16(b, off + 2);
        if ((flags & 0x8000) != 0) return null;              // a response, not a query
        int opcode = (flags >> 11) & 15;
        int qd = Packet.u16(b, off + 4);
        if (qd != 1) return error(b, off, len, opcode == 0 ? 1 : 4, 12);
        if (opcode != 0) return error(b, off, len, 4, 12);   // not implemented
        int i = off + 12, end = off + len;
        StringBuilder name = new StringBuilder();
        boolean bad = false;
        while (true) {
            if (i >= end) return null;
            int l = b[i] & 255;
            if (l == 0) { i++; break; }
            if (l > 63 || i + 1 + l > end) return null;      // compression in a question, or cut short
            if (name.length() > 0) name.append('.');
            for (int k = 0; k < l; k++) {
                char c = (char) (b[i + 1 + k] & 255);
                if (!(Character.isLetterOrDigit(c) && c < 128) && c != '-' && c != '_') bad = true;
                name.append(c);
            }
            i += 1 + l;
        }
        if (i + 4 > end) return null;
        int qtype = Packet.u16(b, i), qclass = Packet.u16(b, i + 2);
        int qend = i + 4;
        synchronized (this) { queries++; }
        String n = name.toString().toLowerCase(Locale.US);
        if (bad || n.isEmpty() || n.length() > 253) return reply(b, off, qend - off, 3, 0);
        if (qclass != 1 || qtype != QTYPE_A) return reply(b, off, qend - off, 0, 0);
        return reply(b, off, qend - off, 0, addressFor(n));
    }

    /** Header + question as asked, then one A record (when address != 0). rcode 0 / 3. */
    private static byte[] reply(byte[] q, int off, int qlen, int rcode, int address) {
        int extra = address != 0 ? 16 : 0;
        byte[] r = new byte[qlen + extra];
        System.arraycopy(q, off, r, 0, qlen);
        int rd = Packet.u16(q, off + 2) & 0x0100;
        Packet.put16(r, 2, 0x8000 | rd | 0x0080 | rcode);     // QR, RD as asked, RA
        Packet.put16(r, 4, 1);
        Packet.put16(r, 6, address != 0 ? 1 : 0);
        Packet.put16(r, 8, 0);
        Packet.put16(r, 10, 0);
        if (address != 0) {
            int o = qlen;
            Packet.put16(r, o, 0xc00c);                        // the name: a pointer to the question's
            Packet.put16(r, o + 2, QTYPE_A);
            Packet.put16(r, o + 4, 1);
            Packet.put32(r, o + 6, TTL_S);
            Packet.put16(r, o + 10, 4);
            Packet.put32(r, o + 12, address);
        }
        return r;
    }

    /** Only the header back, with an error code. */
    private static byte[] error(byte[] q, int off, int len, int rcode, int hl) {
        byte[] r = new byte[hl];
        System.arraycopy(q, off, r, 0, Math.min(hl, len));
        Packet.put16(r, 2, 0x8000 | (Packet.u16(q, off + 2) & 0x7900) | 0x0080 | rcode);
        for (int k = 4; k < 12; k += 2) Packet.put16(r, k, 0);
        return r;
    }

    /** A query for tests: id, name, type. */
    public static byte[] query(int id, String name, int qtype) {
        byte[] n = name.getBytes(StandardCharsets.US_ASCII);
        byte[] q = new byte[12 + n.length + 2 + 4];
        Packet.put16(q, 0, id);
        Packet.put16(q, 2, 0x0100);
        Packet.put16(q, 4, 1);
        int o = 12;
        for (String label : name.split("\\.")) {
            q[o++] = (byte) label.length();
            for (char c : label.toCharArray()) q[o++] = (byte) c;
        }
        q[o++] = 0;
        Packet.put16(q, o, qtype);
        Packet.put16(q, o + 2, 1);
        return java.util.Arrays.copyOf(q, o + 4);
    }
}
