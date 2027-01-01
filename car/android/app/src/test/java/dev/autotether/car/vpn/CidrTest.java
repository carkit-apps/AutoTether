package dev.autotether.car.vpn;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import dev.autotether.car.Discovery;

/** The VPN's routes: everything but the head unit's own networks, private ones and the hotspot. */
public class CidrTest {
    static boolean routed(List<Cidr> routes, String ip) {
        int a = Discovery.toInt(ip);
        for (Cidr c : routes) if (c.contains(a)) return true;
        return false;
    }

    @Test public void parse_contains() {
        Cidr c = Cidr.parse("192.168.43.17/24");
        assertEquals("192.168.43.0/24", c.toString());
        assertTrue(c.contains(Discovery.toInt("192.168.43.254")));
        assertFalse(c.contains(Discovery.toInt("192.168.44.1")));
        assertTrue(Cidr.parse("10.0.0.0/8").contains(Cidr.parse("10.2.0.0/16")));
        assertFalse(Cidr.parse("10.2.0.0/16").contains(Cidr.parse("10.0.0.0/8")));
        assertTrue(Cidr.parse("10.2.0.0/16").overlaps(Cidr.parse("10.0.0.0/8")));
        assertEquals("0.0.0.0/0", Cidr.parse("1.2.3.4/0").toString());
    }

    @Test public void complement_ofNothing_isEverything() {
        assertEquals(Arrays.asList(Cidr.parse("0.0.0.0/0")), Cidr.complement(new ArrayList<>()));
    }

    @Test public void complement_ofOneHalf() {
        assertEquals(Arrays.asList(Cidr.parse("128.0.0.0/1")), Cidr.complement(Arrays.asList(Cidr.parse("0.0.0.0/1"))));
    }

    @Test public void complement_coversExactlyTheRest() {
        List<Cidr> ex = Arrays.asList(Cidr.parse("10.0.0.0/8"), Cidr.parse("192.168.43.0/24"), Cidr.parse("224.0.0.0/3"));
        List<Cidr> r = Cidr.complement(ex);
        long total = 0;
        for (Cidr c : r) {
            total += c.size();
            for (Cidr e : ex) assertFalse(c + " overlaps " + e, c.overlaps(e));
        }
        assertEquals((1L << 32) - (1L << 24) - 256 - (1L << 29), total);
        // and no two overlap
        for (int i = 0; i < r.size(); i++) for (int j = i + 1; j < r.size(); j++) assertFalse(r.get(i).overlaps(r.get(j)));
    }

    @Test public void routes_publicInternetIn_localOut() {
        List<Cidr> local = Arrays.asList(Cidr.parse("192.168.43.0/24"), Cidr.parse("198.18.44.0/24"));
        Cidr pool = Cidr.pool(local);
        assertEquals("198.19.0.0/16", pool.toString());
        List<Cidr> r = Cidr.routes(local, pool);
        assertTrue(routed(r, "1.1.1.1"));
        assertTrue(routed(r, "93.184.215.14"));
        assertTrue(routed(r, "198.19.0.2"));            // the DNS server in the pool
        assertTrue(routed(r, "198.19.200.9"));
        assertFalse("the hotspot", routed(r, "192.168.43.7"));
        assertFalse("another network of the head unit", routed(r, "198.18.44.2"));
        assertFalse(routed(r, "10.1.2.3"));
        assertFalse(routed(r, "172.20.0.1"));
        assertFalse(routed(r, "127.0.0.1"));
        assertFalse(routed(r, "169.254.1.1"));
        assertFalse(routed(r, "224.0.0.251"));
        assertFalse(routed(r, "255.255.255.255"));
        assertTrue("a few dozen routes at most", r.size() < 64);
    }

    @Test public void pool_avoidsTheHeadUnitsNetworks() {
        assertEquals("198.18.0.0/16", Cidr.pool(Arrays.asList(Cidr.parse("198.19.5.0/24"))).toString());
        assertEquals("100.79.0.0/16", Cidr.pool(Arrays.asList(Cidr.parse("198.18.0.0/15"))).toString());
        assertNull(Cidr.pool(Arrays.asList(Cidr.parse("0.0.0.0/0"))));
    }

    @Test public void routes_poolAlwaysRouted_evenInsideAnExcludedBlock() {
        Cidr pool = Cidr.parse("100.79.0.0/16");
        List<Cidr> r = Cidr.routes(Arrays.asList(Cidr.parse("100.64.0.0/10")), pool);
        assertTrue(routed(r, "100.79.0.5"));
        assertFalse(routed(r, "100.80.0.5"));
    }
}
