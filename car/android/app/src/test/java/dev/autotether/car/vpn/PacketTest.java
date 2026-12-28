package dev.autotether.car.vpn;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import dev.autotether.car.Discovery;

/** IPv4, TCP, UDP and ICMP as built and parsed. */
public class PacketTest {
    static final int A = Discovery.toInt("198.19.0.1"), B = Discovery.toInt("93.184.215.14");

    @Test public void tcp_roundTrip_withRightChecksums() {
        byte[] data = "hello".getBytes(StandardCharsets.US_ASCII);
        byte[] b = Packet.tcp(A, 40000, B, 443, 1000, 2000, Packet.ACK | Packet.PSH, 30000, 0, data, 0, data.length);
        assertEquals(0, Packet.checksum(b, 0, 20, 0));
        assertEquals(0, Packet.transportChecksum(b, Packet.TCP, A, B, 20, b.length - 20));
        Packet.Ip p = Packet.parse(b, b.length);
        assertNotNull(p);
        assertEquals(Packet.TCP, p.protocol);
        assertEquals(A, p.src);
        assertEquals(B, p.dst);
        assertEquals(40000, p.srcPort);
        assertEquals(443, p.dstPort);
        assertEquals(1000, p.seq);
        assertEquals(2000, p.ack);
        assertTrue(p.has(Packet.ACK) && p.has(Packet.PSH));
        assertEquals(30000, p.window);
        assertEquals("hello", new String(b, p.dataOffset, p.dataLength, StandardCharsets.US_ASCII));
    }

    @Test public void tcp_mssOption() {
        byte[] b = Packet.tcp(A, 1, B, 2, -5, 0, Packet.SYN, 65535, 1460, null, 0, 0);
        Packet.Ip p = Packet.parse(b, b.length);
        assertEquals(1460, p.mss);
        assertEquals(-5, p.seq);
        assertEquals(0, p.dataLength);
        assertEquals(0, Packet.transportChecksum(b, Packet.TCP, A, B, 20, b.length - 20));
    }

    @Test public void tcp_oddLength_checksum() {
        byte[] d = { 1, 2, 3 };
        byte[] b = Packet.tcp(A, 1, B, 2, 0, 0, Packet.ACK, 1, 0, d, 0, 3);
        assertEquals(0, Packet.transportChecksum(b, Packet.TCP, A, B, 20, b.length - 20));
    }

    @Test public void udp_roundTrip() {
        byte[] d = { 9, 8, 7, 6 };
        byte[] b = Packet.udp(A, 53, B, 5353, d, 0, 4);
        Packet.Ip p = Packet.parse(b, b.length);
        assertEquals(Packet.UDP, p.protocol);
        assertEquals(53, p.srcPort);
        assertEquals(4, p.dataLength);
        assertEquals(0, Packet.transportChecksum(b, Packet.UDP, A, B, 20, b.length - 20));
    }

    @Test public void notParsed_ipv6_fragments_cut() {
        byte[] v6 = new byte[40];
        v6[0] = 0x60;
        assertNull(Packet.parse(v6, 40));
        byte[] b = Packet.udp(A, 1, B, 2, new byte[4], 0, 4);
        assertNull(Packet.parse(b, b.length - 1));
        b[6] = 0x20;                                     // more fragments
        assertNull(Packet.parse(b, b.length));
        assertNull(Packet.parse(new byte[10], 10));
    }

    @Test public void unreachable_quotesTheHeader() {
        byte[] b = Packet.udp(A, 50000, B, 443, new byte[100], 0, 100);
        Packet.Ip p = Packet.parse(b, b.length);
        byte[] u = Packet.unreachable(p, 3);
        assertEquals(1, u[9]);                            // ICMP
        assertEquals(B, Packet.s32(u, 12));
        assertEquals(A, Packet.s32(u, 16));
        assertEquals(3, u[20]);
        assertEquals(3, u[21]);
        assertEquals(20 + 8 + 28, u.length);
        assertEquals(0, Packet.checksum(u, 20, u.length - 20, 0));
        assertEquals(0, Packet.checksum(u, 0, 20, 0));
    }
}
