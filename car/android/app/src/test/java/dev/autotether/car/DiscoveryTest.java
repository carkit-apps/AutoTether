package dev.autotether.car;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

/** Where the car looks for the phone. */
public class DiscoveryTest {
    @Test public void slash24_allHostsButOwn() {
        List<String> h = Discovery.hosts("192.168.43.1", 24);
        assertEquals(253, h.size());
        assertEquals("192.168.43.2", h.get(0));
        assertEquals("192.168.43.254", h.get(h.size() - 1));
        assertFalse(h.contains("192.168.43.1"));
        assertFalse(h.contains("192.168.43.0"));
        assertFalse(h.contains("192.168.43.255"));
    }

    @Test public void largerSubnet_cutToTheOwnSlash24() {
        List<String> h = Discovery.hosts("10.1.2.3", 16);
        assertEquals(253, h.size());
        assertTrue(h.contains("10.1.2.1"));
        assertFalse(h.contains("10.1.3.1"));
    }

    @Test public void smallSubnets() {
        assertEquals(1, Discovery.hosts("10.20.30.1", 30).size());
        assertEquals("10.20.30.2", Discovery.hosts("10.20.30.1", 30).get(0));
        assertEquals(13, Discovery.hosts("10.20.30.17", 28).size());
        assertTrue(Discovery.hosts("10.20.30.1", 32).isEmpty());
        assertTrue(Discovery.hosts("10.20.30.1", 31).isEmpty());
    }

    @Test public void subnet_andConversion() {
        assertEquals("192.168.43.0/24", Discovery.subnet("192.168.43.1", 24));
        assertEquals("10.0.0.0/8", Discovery.subnet("10.200.3.4", 8));
        assertEquals("255.255.255.255", Discovery.toString(Discovery.toInt("255.255.255.255")));
        assertEquals(0xC0A82B01, Discovery.toInt("192.168.43.1"));
    }

    @Test(expected = IllegalArgumentException.class) public void notAnAddress() {
        Discovery.toInt("1.2.3");
    }
}
