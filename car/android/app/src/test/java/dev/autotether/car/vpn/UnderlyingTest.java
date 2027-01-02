package dev.autotether.car.vpn;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import dev.autotether.car.Discovery;

/** The VPN's underlying network: never an empty list, never a network without working internet. */
public class UnderlyingTest {
    static final int PHONE = Discovery.toInt("192.168.43.7");

    static Underlying.Net net(String name, boolean connected, boolean validated, boolean cellular, String... subnets) {
        Cidr[] c = new Cidr[subnets.length];
        for (int i = 0; i < c.length; i++) c[i] = Cidr.parse(subnets[i]);
        return new Underlying.Net(name, connected, validated, true, cellular, false, Arrays.asList(c));
    }

    @Test public void noNetworks_none() {
        String[] why = new String[1];
        assertNull(Underlying.choose(Collections.emptyList(), PHONE, why));
        assertTrue(why[0].startsWith("none"));
    }

    @Test public void modemWithoutInternet_neverNamed() {
        List<Underlying.Net> n = Arrays.asList(net("modem", true, false, true, "10.64.1.2/30"), net("eth0", true, false, false, "172.16.2.2/24"));
        assertNull(Underlying.choose(n, PHONE, null));
    }

    @Test public void theNetworkThePhoneIsOn_first() {
        Underlying.Net wifi = net("wifi", true, false, false, "192.168.43.20/24");
        List<Underlying.Net> n = Arrays.asList(net("lte", true, true, true, "10.1.1.1/30"), wifi);
        String[] why = new String[1];
        assertSame(wifi, Underlying.choose(n, PHONE, why));
        assertEquals("the network the phone is on", why[0]);
    }

    @Test public void validated_wifiOrEthernetBeforeMobile() {
        Underlying.Net lte = net("lte", true, true, true, "10.1.1.1/30");
        Underlying.Net eth = net("eth", true, true, false, "172.16.0.2/24");
        assertSame(eth, Underlying.choose(Arrays.asList(lte, eth), PHONE, null));
        assertSame(lte, Underlying.choose(Arrays.asList(lte, net("eth", true, false, false, "172.16.0.2/24")), PHONE, null));
    }

    @Test public void notConnected_orVpn_skipped() {
        Underlying.Net down = net("wifi", false, true, false, "192.168.43.20/24");
        Underlying.Net vpn = new Underlying.Net("vpn", true, true, true, false, true, Arrays.asList(Cidr.parse("198.19.0.1/32")));
        assertNull(Underlying.choose(Arrays.asList(down, vpn), PHONE, null));
    }
}
