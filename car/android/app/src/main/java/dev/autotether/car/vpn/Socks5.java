package dev.autotether.car.vpn;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import dev.autotether.car.Contract;

/**
 * The car's side of one SOCKS5 CONNECT to the phone (RFC 1928, user/password RFC 1929), as bytes in and bytes out,
 * with no sockets in it. Offers "no authentication" (works after the car's login) and user/password (the pairing
 * code: works always), and follows the phone's choice. A name is sent as a name (ATYP 3: the phone resolves it), an
 * address as IPv4 (ATYP 1).
 *
 *   start() -> bytes to send; then feed() every byte that arrives, sending what it returns, until done() or failed().
 */
public final class Socks5 {
    public static final int GREETING = 0, AUTH = 1, REQUEST = 2, DONE = 3, FAILED = 4;

    private final String name;
    private final int address, port;
    private final String code;
    private int step = GREETING;
    private int reply = -1;
    private String why = "";
    private final ByteArrayOutputStream in = new ByteArrayOutputStream();
    private byte[] rest = new byte[0];

    /** name: the host name, or null to use address. code: the pairing key, or null (then no-auth only). */
    public Socks5(String name, int address, int port, String code) {
        this.name = name;
        this.address = address;
        this.port = port;
        this.code = code;
    }

    public byte[] start() {
        return code != null ? new byte[] { 5, 2, 0, 2 } : new byte[] { 5, 1, 0 };
    }

    public boolean done() { return step == DONE; }
    public boolean failed() { return step == FAILED; }
    /** The SOCKS reply code when the phone answered the CONNECT (0 = success), else -1. */
    public int reply() { return reply; }
    public String why() { return why; }
    /** Bytes that came after the CONNECT's answer (already the destination's data). */
    public byte[] rest() { return rest; }

    /** Takes bytes from the phone; returns bytes to send (possibly none). */
    public byte[] feed(byte[] b, int off, int len) {
        if (step == DONE || step == FAILED) return new byte[0];
        in.write(b, off, len);
        byte[] a = in.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int used = 0;
        boolean progress = true;
        while (progress && step != DONE && step != FAILED) {
            progress = false;
            int have = a.length - used;
            if (step == GREETING && have >= 2) {
                if (a[used] != 5) return fail("not a SOCKS5 answer");
                int m = a[used + 1] & 255;
                used += 2;
                if (m == 0) { step = REQUEST; out.write(request(), 0, request().length); }
                else if (m == 2 && code != null) { step = AUTH; byte[] u = userPass(); out.write(u, 0, u.length); }
                else return fail("the phone refused the credentials (method " + m + ")");
                progress = true;
            } else if (step == AUTH && have >= 2) {
                int st = a[used + 1] & 255;
                used += 2;
                if (st != 0) return fail("the phone refused the pairing key");
                step = REQUEST;
                byte[] r = request();
                out.write(r, 0, r.length);
                progress = true;
            } else if (step == REQUEST && have >= 5) {
                if (a[used] != 5) return fail("not a SOCKS5 answer");
                int atyp = a[used + 3] & 255;
                int need = atyp == 1 ? 10 : atyp == 4 ? 22 : atyp == 3 ? 7 + (a[used + 4] & 255) : -1;
                if (need < 0) return fail("a SOCKS5 answer with address type " + atyp);
                if (have < need) break;
                reply = a[used + 1] & 255;
                used += need;
                if (reply != 0) return fail("the phone answered " + reply + " (" + meaning(reply) + ")");
                step = DONE;
                progress = true;
            }
        }
        in.reset();
        if (step == DONE) rest = java.util.Arrays.copyOfRange(a, used, a.length);
        else in.write(a, used, a.length - used);
        return out.toByteArray();
    }

    private byte[] fail(String w) {
        step = FAILED;
        why = w;
        return new byte[0];
    }

    private byte[] userPass() {
        byte[] u = Contract.USER.getBytes(StandardCharsets.US_ASCII), p = code.getBytes(StandardCharsets.US_ASCII);
        byte[] r = new byte[3 + u.length + p.length];
        r[0] = 1;
        r[1] = (byte) u.length;
        System.arraycopy(u, 0, r, 2, u.length);
        r[2 + u.length] = (byte) p.length;
        System.arraycopy(p, 0, r, 3 + u.length, p.length);
        return r;
    }


    private byte[] request() {
        if (name != null) {
            byte[] n = name.getBytes(StandardCharsets.US_ASCII);
            byte[] r = new byte[7 + n.length];
            r[0] = 5; r[1] = 1; r[2] = 0; r[3] = 3; r[4] = (byte) n.length;
            System.arraycopy(n, 0, r, 5, n.length);
            Packet.put16(r, 5 + n.length, port);
            return r;
        }
        byte[] r = new byte[10];
        r[0] = 5; r[1] = 1; r[2] = 0; r[3] = 1;
        Packet.put32(r, 4, address);
        Packet.put16(r, 8, port);
        return r;
    }

    public static String meaning(int reply) {
        switch (reply) {
            case 1: return "general failure";
            case 2: return "not allowed";
            case 3: return "the phone has no internet";
            case 4: return "name not found or host unreachable";
            case 5: return "refused";
            case 6: return "TTL expired";
            case 7: return "command not supported";
            case 8: return "address type not supported";
            default: return "unknown";
        }
    }
}
