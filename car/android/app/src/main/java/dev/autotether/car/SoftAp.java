package dev.autotether.car;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.Locale;

/**
 * Is the head unit's Wi-Fi a hotspot right now (wireless Android Auto starts one on most head units), and what is its
 * own address? Two sources, both open to an ordinary app:
 *   - Android's sticky broadcast android.net.wifi.WIFI_AP_STATE_CHANGED (extra "wifi_state": 13 enabled, 12
 *     enabling, 11 disabled, 10 disabling, 14 failed);
 *   - the network interfaces: one that is up, has an IPv4 address and has a soft-AP interface name (ap0, swlan0,
 *     softap0, wlan1 and up, wifi_ap...).
 * The broadcast decides when it is there; the interfaces give the address (and decide when there is no broadcast).
 * Tests only: Prefs.testHotspot pretends one.
 */
public final class SoftAp {
    private SoftAp() { }

    public static final String ACTION = "android.net.wifi.WIFI_AP_STATE_CHANGED";
    public static final int ENABLED = 13, ENABLING = 12;

    /** The hotspot as found: its own IPv4 address and prefix length. */
    public static final class Info {
        public final String address;
        public final int prefix;
        public final String iface;
        /** The phone, when the car is a client on the phone's own hotspot (PhoneWifi); null on the car's own hotspot. */
        public final String gateway;
        Info(String address, int prefix, String iface) { this(address, prefix, iface, null); }
        Info(String address, int prefix, String iface, String gateway) { this.address = address; this.prefix = prefix; this.iface = iface; this.gateway = gateway; }
        @Override public String toString() { return address + "/" + prefix + " on " + iface + (gateway == null ? "" : ", gateway " + gateway); }
    }

    public static int broadcastState(Context context) {
        try {
            Intent i = context.registerReceiver(null, new IntentFilter(ACTION));
            return i == null ? -1 : i.getIntExtra("wifi_state", -1);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** The hotspot's own address, or null when there is none (or it has no address yet). */
    public static Info info(Context context) {
        Info t = test(context);
        if (t != null) return t;
        Intent b = sticky(context);
        int s = b == null ? -1 : b.getIntExtra("wifi_state", -1);
        if (s >= 0 && s != ENABLED && s != ENABLING) return null;
        // Android 9 and later name the hotspot's interface in the broadcast (WifiManager.EXTRA_WIFI_AP_INTERFACE_NAME, hidden:
        // "wifi_ap_interface_name" on 9 and 10, "android.net.wifi.extra.WIFI_AP_INTERFACE_NAME" from 11, seen on the emulator).
        String named = b == null ? null : b.getStringExtra("android.net.wifi.extra.WIFI_AP_INTERFACE_NAME");
        if ((named == null || named.isEmpty()) && b != null) named = b.getStringExtra("wifi_ap_interface_name");
        if (named != null && !named.isEmpty()) {
            Info i = find(named);
            if (i != null) return i;
        }
        return find(null);
    }

    private static Intent sticky(Context context) {
        try { return context.registerReceiver(null, new IntentFilter(ACTION)); } catch (RuntimeException e) { return null; }
    }

    /** The real hotspot (never the test one) is on or coming on. */
    public static boolean realUp(Context context) {
        int s = broadcastState(context);
        if (s == ENABLED || s == ENABLING) return true;
        return s < 0 && find(null) != null;
    }

    /** The first IPv4 address of the interface named only, or (only == null) of any interface with a soft-AP name. */
    static Info find(String only) {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                if (only != null ? !only.equals(ni.getName()) : !apName(ni.getName())) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                    return new Info(a.getHostAddress(), ia.getNetworkPrefixLength(), ni.getName());
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** Interface names Android and the Wi-Fi drivers give a soft AP. wlan0 is the station; wlan1 and up may be the AP. */
    public static boolean apName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.US);
        return n.matches("ap\\d+") || n.matches("swlan\\d+") || n.matches("softap\\d*") || n.matches("wlan[1-9]\\d*") || n.matches("wifi_ap\\d*");
    }

    private static Info test(Context context) {
        String t = new Prefs(context).testHotspot();
        if (t == null || t.isEmpty()) return null;
        try {
            String[] p = t.split("/");
            Discovery.toInt(p[0]);
            return new Info(p[0], p.length > 1 ? Integer.parseInt(p[1]) : 24, "test");
        } catch (Exception e) {
            return null;
        }
    }
}
