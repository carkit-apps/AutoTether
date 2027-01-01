package dev.autotether.car.vpn;

import java.util.List;

/**
 * Which of the head unit's networks the VPN names as its "underlying" network (VpnService.setUnderlyingNetworks),
 * with no Android in it. Apps that ask Android whether they are online (getActiveNetworkInfo, used by many players
 * and stores) are told about the VPN's underlying network, not the VPN itself:
 *
 *  - an empty list makes that answer "no network" (apps stay offline although the VPN works), so it is never used;
 *  - a network without working internet (a head unit's own modem or Ethernet that is always up but has no data
 *    plan) makes apps see "disconnected", so such a network is never named;
 *  - "none" (null) lets Android follow its default network, and with no default network apps see the VPN itself,
 *    which Android counts as connected.
 *
 * So, in this order: a network the phone is reached on (when the head unit is a Wi-Fi client of the phone rather
 * than the hotspot); else a network Android has validated as having internet (Wi-Fi or Ethernet before mobile);
 * else none (null).
 */
public final class Underlying {
    private Underlying() { }

    /** What the app knows of one network. */
    public static final class Net {
        public final Object handle;          // android.net.Network on the device
        public final boolean connected, validated, internet, cellular, vpn;
        public final List<Cidr> subnets;
        public Net(Object handle, boolean connected, boolean validated, boolean internet, boolean cellular, boolean vpn, List<Cidr> subnets) {
            this.handle = handle;
            this.connected = connected;
            this.validated = validated;
            this.internet = internet;
            this.cellular = cellular;
            this.vpn = vpn;
            this.subnets = subnets;
        }
    }

    /** The network to name, or null for "none" (Android follows its default). why[0] says which rule chose. */
    public static Net choose(List<Net> nets, int phone, String[] why) {
        for (Net n : nets) {
            if (n.vpn || !n.connected) continue;
            for (Cidr c : n.subnets) if (c.contains(phone)) { say(why, "the network the phone is on"); return n; }
        }
        Net best = null;
        for (Net n : nets) {
            if (n.vpn || !n.connected || !n.validated || !n.internet) continue;
            if (best == null || (best.cellular && !n.cellular)) best = n;
        }
        if (best != null) { say(why, best.cellular ? "a mobile network with working internet" : "a network with working internet"); return best; }
        say(why, "none (no other network has working internet)");
        return null;
    }

    private static void say(String[] why, String s) { if (why != null && why.length > 0) why[0] = s; }
}
