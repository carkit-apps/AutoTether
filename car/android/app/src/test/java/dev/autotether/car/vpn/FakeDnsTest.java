package dev.autotether.car.vpn;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import dev.autotether.car.Discovery;

/** DNS answered on the tun device with fake addresses. */
public class FakeDnsTest {
    static final Cidr POOL = Cidr.parse("198.19.0.0/16");

    static int rcode(byte[] r) { return Packet.u16(r, 2) & 15; }
    static int answers(byte[] r) { return Packet.u16(r, 6); }
    static int address(byte[] r) { return Packet.s32(r, r.length - 4); }

    @Test public void a_givesAPoolAddress_sameNameSameAddress_caseIgnored() {
        FakeDns d = new FakeDns(POOL);
        byte[] q = FakeDns.query(0x1234, "Example.COM", FakeDns.QTYPE_A);
        byte[] r = d.answer(q, 0, q.length);
        assertEquals(0x1234, Packet.u16(r, 0));
        assertTrue("a response", (Packet.u16(r, 2) & 0x8000) != 0);
        assertEquals(0, rcode(r));
        assertEquals(1, answers(r));
        int a = address(r);
        assertTrue(POOL.contains(a));
        assertTrue("not a reserved one", a >= POOL.base + FakeDns.RESERVED);
        assertEquals("example.com", d.nameFor(a));
        byte[] q2 = FakeDns.query(7, "example.com", FakeDns.QTYPE_A);
        assertEquals(a, address(d.answer(q2, 0, q2.length)));
        assertEquals(FakeDns.TTL_S, Packet.s32(r, r.length - 10));
        byte[] q3 = FakeDns.query(8, "other.example", FakeDns.QTYPE_A);
        assertNotEquals(a, address(d.answer(q3, 0, q3.length)));
    }

    @Test public void aaaa_andOthers_emptyAnswer() {
        FakeDns d = new FakeDns(POOL);
        byte[] q = FakeDns.query(1, "example.com", FakeDns.QTYPE_AAAA);
        byte[] r = d.answer(q, 0, q.length);
        assertEquals(0, rcode(r));
        assertEquals(0, answers(r));
        assertEquals(q.length, r.length);
        byte[] h = FakeDns.query(2, "example.com", 65);
        assertEquals(0, answers(d.answer(h, 0, h.length)));
    }

    @Test public void badName_nameError() {
        FakeDns d = new FakeDns(POOL);
        byte[] q = FakeDns.query(1, "exa mple.com", FakeDns.QTYPE_A);
        assertEquals(3, rcode(d.answer(q, 0, q.length)));
    }

    @Test public void notAQuery_dropped() {
        FakeDns d = new FakeDns(POOL);
        byte[] q = FakeDns.query(1, "example.com", FakeDns.QTYPE_A);
        byte[] r = d.answer(q, 0, q.length);
        assertNull("a response is not answered", d.answer(r, 0, r.length));
        assertNull("too short", d.answer(q, 0, 11));
        assertNull("cut in the name", d.answer(q, 0, 16));
    }

    @Test public void poolFull_leastRecentlyUsedGoesFirst() {
        FakeDns d = new FakeDns(POOL, 3);
        int a = d.addressFor("a.test"), b = d.addressFor("b.test"), c = d.addressFor("c.test");
        d.nameFor(a);                                  // a used: b is now the oldest
        int e = d.addressFor("e.test");
        assertEquals(b, e);
        assertNull(d.nameFor(Discovery.toInt("198.19.200.200")));
        assertEquals("e.test", d.nameFor(b));
        assertEquals("a.test", d.nameFor(a));
        assertEquals("c.test", d.nameFor(c));
    }

    @Test public void reservedAddresses() {
        FakeDns d = new FakeDns(POOL);
        assertEquals(Discovery.toInt("198.19.0.1"), d.tunAddress());
        assertEquals(Discovery.toInt("198.19.0.2"), d.dnsAddress());
        assertNull(d.nameFor(d.dnsAddress()));
    }
}
