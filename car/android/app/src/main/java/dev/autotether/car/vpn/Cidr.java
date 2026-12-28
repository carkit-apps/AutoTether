package dev.autotether.car.vpn;

import java.util.ArrayList;
import java.util.List;

import dev.autotether.car.Discovery;

/** An IPv4 block (address and prefix length), and the VPN's route arithmetic, with no Android in it. */
public final class Cidr {
    public final int base, prefix;

    public Cidr(int address, int prefix) {
        if (prefix < 0 || prefix > 32) throw new IllegalArgumentException("prefix " + prefix);
        this.prefix = prefix;
        this.base = address & mask(prefix);
    }

    public static Cidr parse(String text) {
        String[] p = text.trim().split("/");
        return new Cidr(Discovery.toInt(p[0]), p.length > 1 ? Integer.parseInt(p[1]) : 32);
    }

    static int mask(int prefix) { return prefix == 0 ? 0 : -1 << (32 - prefix); }

    public boolean contains(int address) { return (address & mask(prefix)) == base; }

    public boolean contains(Cidr o) { return o.prefix >= prefix && contains(o.base); }

    public boolean overlaps(Cidr o) { return contains(o) || o.contains(this); }

    public long size() { return 1L << (32 - prefix); }

    public String address() { return Discovery.toString(base); }

    @Override public String toString() { return address() + "/" + prefix; }
    @Override public boolean equals(Object o) { return o instanceof Cidr && ((Cidr) o).base == base && ((Cidr) o).prefix == prefix; }
    @Override public int hashCode() { return base * 31 + prefix; }

    /** Addresses that never go into the VPN: "this network", private networks, loopback, link-local, multicast and up. */
    public static final String[] NEVER = { "0.0.0.0/8", "10.0.0.0/8", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12", "192.168.0.0/16", "224.0.0.0/3" };

    /**
     * The smallest list of blocks that covers all of IPv4 except the excluded blocks. Each block of the answer either
     * lies wholly outside every excluded block, or the split goes on (at most 32 levels).
     */
    public static List<Cidr> complement(List<Cidr> excluded) {
        List<Cidr> out = new ArrayList<>();
        split(new Cidr(0, 0), excluded, out);
        return out;
    }

    private static void split(Cidr c, List<Cidr> excluded, List<Cidr> out) {
        boolean touched = false;
        for (Cidr e : excluded) {
            if (e.contains(c)) return;
            if (c.contains(e)) touched = true;
        }
        if (!touched) { out.add(c); return; }
        int half = c.prefix + 1;
        split(new Cidr(c.base, half), excluded, out);
        split(new Cidr(c.base | (1 << (31 - c.prefix)), half), excluded, out);
    }

    /** Candidate blocks for the fake addresses (the first that overlaps no network of the head unit is taken). */
    public static final String[] POOLS = { "198.19.0.0/16", "198.18.0.0/16", "100.79.0.0/16", "100.115.0.0/16" };

    /** The fake-address block to use given the head unit's own networks, or null when every candidate collides. */
    public static Cidr pool(List<Cidr> local) {
        for (String p : POOLS) {
            Cidr c = parse(p);
            boolean clash = false;
            for (Cidr l : local) if (l.overlaps(c)) { clash = true; break; }
            if (!clash) return c;
        }
        return null;
    }

    /**
     * The VPN's routes: everything except NEVER, the hotspot's subnet and the head unit's other networks, plus the
     * fake-address pool (always routed, also if a rule above would leave it out).
     */
    public static List<Cidr> routes(List<Cidr> local, Cidr pool) {
        List<Cidr> ex = new ArrayList<>();
        for (String n : NEVER) ex.add(parse(n));
        ex.addAll(local);
        List<Cidr> r = complement(ex);
        boolean covered = false;
        for (Cidr c : r) if (c.contains(pool)) covered = true;
        if (!covered) r.add(pool);
        return r;
    }
}
