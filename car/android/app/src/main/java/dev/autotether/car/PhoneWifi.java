package dev.autotether.car;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;

import java.net.Inet4Address;

/**
 * Wired Android Auto with this car as a Wi-Fi client of the phone's hotspot.
 *
 * The phone's ordinary hotspot (wired way "Join the phone's hotspot", Ways.PHONE): this car joins it from its own Wi-Fi
 * settings and Android shares the phone's internet with it. This app only recognises it (shared): a Wi-Fi with
 * validated internet that Android marks metered. Android's own hotspot tells its clients so: its DHCP server
 * (Tethering's IpServer, "setMetered(true)") sends the vendor option "ANDROID_METERED", and Android on the car then
 * gives that Wi-Fi no NOT_METERED capability (iPhones' hotspots send the same option). Home Wi-Fi is not metered
 * unless the user marked it so. Nothing is joined, saved or changed for it: Android's own Wi-Fi joining stays in charge.
 *
 * The phone's private hotspot (Ways.PRIVATE, under "Advanced"): the phone app opens a local-only hotspot whose name and
 * WPA2 password come from the pairing code (Contract.phoneWifiSsid / phoneWifiPass). This app keeps that hotspot as a
 * saved Wi-Fi of the head unit, so Android joins it by itself whenever it is there; the car is then a Wi-Fi client and
 * the phone is that Wi-Fi's gateway (info).
 *
 * Adding a saved Wi-Fi from an app is the old WifiManager.addNetwork: refused to apps that target Android 10 or later,
 * still allowed to this one (it targets API 28), on Android 10 and 11 alike.
 */
public final class PhoneWifi {
    private PhoneWifi() { }

    /**
     * The phone's hotspot as an Android network while the car is on it (else null). Sockets to the phone are bound to
     * it: a Wi-Fi without internet is not the head unit's default network when it has mobile data of its own, and an
     * unbound socket would then go out over that instead.
     */
    private static volatile Network network;

    public static void forget() { network = null; }

    /** Binds a socket to the phone's hotspot when the car is on it; otherwise leaves it as it is. */
    public static void bind(java.net.Socket s) {
        Network n = network;
        if (n == null) return;
        try { n.bindSocket(s); } catch (java.io.IOException | RuntimeException e) { AppLog.write("could not bind a socket to the phone's hotspot: " + e.getMessage()); }
    }

    /** Adds, keeps, or removes the saved Wi-Fi as the settings say; returns what was done (for the log). */
    public static String ensure(Context context, Prefs prefs) {
        WifiManager wm = context.getApplicationContext().getSystemService(WifiManager.class);
        String code = prefs.code();
        String want = prefs.privateOn() && code != null ? Contract.phoneWifiSsid(code) : null;
        int id = prefs.phoneWifiId();
        if (want != null && want.equals(prefs.phoneWifiSsid()) && id >= 0) return "kept (" + want + ")";
        try {
            if (id >= 0) {
                boolean gone = wm.removeNetwork(id);
                prefs.setPhoneWifi(-1, null);
                if (want == null) return gone ? "removed" : "not removed (Android refused, or it was removed already)";
            }
            if (want == null) return "none";
            WifiConfiguration w = new WifiConfiguration();
            w.SSID = "\"" + want + "\"";
            w.preSharedKey = "\"" + Contract.phoneWifiPass(code) + "\"";
            w.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
            int nid = wm.addNetwork(w);
            if (nid < 0) return "refused by Android";
            wm.enableNetwork(nid, false);         // false: allowed to join, other saved Wi-Fis stay allowed too
            prefs.setPhoneWifi(nid, want);
            return "added (" + want + ", network " + nid + ")";
        } catch (RuntimeException e) {
            return "failed: " + e;
        }
    }

    /**
     * This car on the phone's ordinary hotspot, which shares the phone's internet: a Wi-Fi it is a client of with
     * validated internet that Android marks metered (see the class comment).
     */
    public static boolean shared(Context context) {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        try {
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        && !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) return true;
            }
        } catch (RuntimeException ignored) { }
        return false;
    }

    /** A Wi-Fi this car is a client of, as an Android network: where pairing also looks for the phone. */
    public static final class Lan {
        public final SoftAp.Info info;
        public final Network network;
        public Lan(SoftAp.Info info, Network network) { this.info = info; this.network = network; }
         public String toString() { return info.toString(); }
    }

    /**
     * Every Wi-Fi this car is a client of, internet or not (home Wi-Fi included): pairing looks for the phone there
     * too, so a phone on the same home Wi-Fi as the car is found. Only the pairing search uses these.
     */
    public static java.util.List<Lan> lans(Context context) {
        java.util.List<Lan> out = new java.util.ArrayList<>();
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        try {
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                LinkProperties lp = cm.getLinkProperties(n);
                if (lp == null) continue;
                for (LinkAddress la : lp.getLinkAddresses()) {
                    if (la.getAddress() instanceof Inet4Address && !la.getAddress().isLinkLocalAddress()) {
                        out.add(new Lan(new SoftAp.Info(la.getAddress().getHostAddress(), la.getPrefixLength(), lp.getInterfaceName()), n));
                        break;
                    }
                }
            }
        } catch (RuntimeException ignored) { }
        return out;
    }

    /**
     * The head unit as a Wi-Fi client on a network without validated internet, with a gateway: that gateway may be the
     * phone (the probe then asks only it). A Wi-Fi with internet (home, in the garage) is never taken.
     */
    public static SoftAp.Info info(Context context) {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        try {
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) continue;
                LinkProperties lp = cm.getLinkProperties(n);
                if (lp == null) continue;
                String gw = null;
                for (RouteInfo r : lp.getRoutes()) {
                    if (r.isDefaultRoute() && r.getGateway() instanceof Inet4Address && !r.getGateway().isAnyLocalAddress()) { gw = r.getGateway().getHostAddress(); break; }
                }
                if (gw == null) continue;
                for (LinkAddress la : lp.getLinkAddresses()) {
                    if (la.getAddress() instanceof Inet4Address) { network = n; return new SoftAp.Info(la.getAddress().getHostAddress(), la.getPrefixLength(), lp.getInterfaceName(), gw); }
                }
            }
        } catch (RuntimeException ignored) { }
        network = null;
        return null;
    }
}
