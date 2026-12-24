package dev.autotether.car;

import java.util.ArrayList;
import java.util.List;

/**
 * Where to look for the phone on the head unit's hotspot, with no Android in it: every host address of the hotspot's
 * own subnet except the head unit's own, at most a /24 around it (a larger subnet is cut to the /24 the head unit is
 * in: hotspots hand out addresses near their own). A /24 at 32 connections at a time and 300 ms each takes about 3 s.
 */
public final class Discovery {
    private Discovery() { }

    public static final int CONNECT_MS = 300, READ_MS = 3_000, PARALLEL = 32;
    /** Pairing's second look (nothing found at once), and the pairing run itself: a phone in Wi-Fi power saving. */
    public static final int SLOW_CONNECT_MS = 2_000;

    /** The addresses to try, as dotted strings, in order. Empty for a /31 or /32. */
    public static List<String> hosts(String own, int prefix) {
        List<String> out = new ArrayList<>();
        int base = toInt(own);
        int p = Math.max(24, Math.min(32, prefix));
        if (p >= 31) return out;
        int mask = -1 << (32 - p);
        int net = base & mask, count = (1 << (32 - p)) - 2;
        for (int i = 1; i <= count; i++) {
            int a = net + i;
            if (a != base) out.add(toString(a));
        }
        return out;
    }

    /** The network address and prefix ("192.168.43.0/24") of an address and prefix. */
    public static String subnet(String own, int prefix) {
        int p = Math.max(0, Math.min(32, prefix));
        int mask = p == 0 ? 0 : -1 << (32 - p);
        return toString(toInt(own) & mask) + "/" + p;
    }

    public static int toInt(String ip) {
        String[] p = ip.trim().split("\\.");
        if (p.length != 4) throw new IllegalArgumentException("not an IPv4 address: " + ip);
        int v = 0;
        for (String s : p) {
            int b = Integer.parseInt(s);
            if (b < 0 || b > 255) throw new IllegalArgumentException("not an IPv4 address: " + ip);
            v = (v << 8) | b;
        }
        return v;
    }

    public static String toString(int a) {
        return ((a >>> 24) & 255) + "." + ((a >>> 16) & 255) + "." + ((a >>> 8) & 255) + "." + (a & 255);
    }
}
