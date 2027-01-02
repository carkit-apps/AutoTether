package dev.autotether.car;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Handler;

import java.net.Inet4Address;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * This car's hotspot for the phone, when the phone asks for it. Two kinds:
 *  - a local-only hotspot (WifiManager.startLocalOnlyHotspot), open to every app that has the location permission, with
 *    location switched on. Android gives it a new name and password each time; they go to the phone;
 *  - the car's ordinary hotspot, when the phone has its name and password and this app may "modify system settings"
 *    (Tether). Its name stays the same, so Android on the phone asks only once.
 * Android opens neither while the car keeps a hotspot of its own open. Service thread.
 */
final class CarHotspot {
    interface Result {
        /** ssid null: the ordinary hotspot. */
        void open(String ssid, String pass, String sec);
        /** "grant", "busy", or a text. */
        void failed(String why);
        /** Closed by Android. */
        void closed();
    }

    private final Context context;
    private final Handler handler;
    private WifiManager.LocalOnlyHotspotCallback cb;
    private WifiManager.LocalOnlyHotspotReservation res;
    private SoftAp.Info info;
    private boolean ordinary;

    CarHotspot(Context context, Handler handler) { this.context = context.getApplicationContext(); this.handler = handler; }

    /** "Allow all the time": the service was started in the background, and then "Only while using the app" is not enough. */
    static boolean locationAllowed(Context c) {
        return c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                && (android.os.Build.VERSION.SDK_INT < 29 || c.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED);
    }

    static boolean locationOn(Context c) {
        LocationManager lm = c.getSystemService(LocationManager.class);
        try { return lm != null && lm.isLocationEnabled(); } catch (RuntimeException e) { return false; }
    }

    static boolean allowed(Context c) { return Tether.allowed(c) || (locationAllowed(c) && locationOn(c)); }

    boolean isOpen() { return res != null || ordinary; }

    /** The local-only hotspot's own address, once it has one (Android's hotspot broadcast does not tell of it). */
    SoftAp.Info info() { return info; }

    void open(boolean known, Result result) {
        close();
        if (SoftAp.realUp(context)) { result.failed("busy"); return; }
        if (known && Tether.allowed(context)) {
            Tether.start(context, handler, (ok, what) -> {
                AppLog.write("this car's hotspot: " + what);
                if (ok) { ordinary = true; result.open(null, null, null); } else local(result);
            });
            return;
        }
        local(result);
    }

    private void local(Result result) {
        if (!locationAllowed(context) || !locationOn(context)) { result.failed("grant"); return; }
        final Set<String> before = names();
        final Set<java.net.InetAddress> known = networks();
        cb = new WifiManager.LocalOnlyHotspotCallback() {
            @Override public void onStarted(WifiManager.LocalOnlyHotspotReservation r) {
                if (cb != this) { r.close(); return; }
                res = r;
                find(before, known, 0, result);
            }
            @Override public void onStopped() {
                if (cb != this) return;
                AppLog.write("this car's hotspot was closed by Android");
                close();
                result.closed();
            }
            @Override public void onFailed(int reason) {
                if (cb != this) return;
                cb = null;
                AppLog.write("Android did not open this car's hotspot (reason " + reason + ")");
                result.failed(reason == ERROR_INCOMPATIBLE_MODE ? "busy" : "reason " + reason);
            }
        };
        try {
            context.getSystemService(WifiManager.class).startLocalOnlyHotspot(cb, handler);
        } catch (RuntimeException e) {
            cb = null;
            AppLog.write("Android did not let this app open a hotspot: " + e);
            result.failed(e instanceof SecurityException ? "grant" : String.valueOf(e.getMessage()));
        }
    }

    /** Waits for the hotspot's address: an interface with one that had none before. */
    private void find(Set<String> before, Set<java.net.InetAddress> known, int tries, Result result) {
        if (res == null) return;
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint() || before.contains(ni.getName())) continue;
                for (InterfaceAddress a : ni.getInterfaceAddresses()) {
                    if (a.getAddress() instanceof Inet4Address && !known.contains(a.getAddress())) { info = new SoftAp.Info(a.getAddress().getHostAddress(), a.getNetworkPrefixLength(), ni.getName()); break; }
                }
                if (info != null) break;
            }
        } catch (Exception ignored) { }
        if (info == null) {
            if (tries >= 40) { close(); result.failed("no address"); return; }
            handler.postDelayed(() -> find(before, known, tries + 1, result), 250);
            return;
        }
        WifiConfiguration w = res.getWifiConfiguration();
        if (w == null || w.SSID == null) { close(); result.failed("no name"); return; }
        AppLog.write("this car's hotspot is open");
        boolean open = w.preSharedKey == null;
        result.open(plain(w.SSID), open ? "" : plain(w.preSharedKey), open ? "open" : "psk");
    }

    /** The interfaces with an address now, but for Wi-Fi's own: on a car with one Wi-Fi radio the hotspot takes its place. */
    private static Set<String> names() {
        Set<String> s = new HashSet<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (ni.getName().startsWith("wlan0")) continue;
                for (InterfaceAddress a : ni.getInterfaceAddresses()) if (a.getAddress() instanceof Inet4Address) { s.add(ni.getName()); break; }
            }
        } catch (Exception ignored) { }
        return s;
    }

    /** The addresses this car has as a client: never the hotspot's. */
    private Set<java.net.InetAddress> networks() {
        Set<java.net.InetAddress> s = new HashSet<>();
        android.net.ConnectivityManager cm = context.getSystemService(android.net.ConnectivityManager.class);
        for (android.net.Network n : cm.getAllNetworks()) {
            android.net.LinkProperties lp = cm.getLinkProperties(n);
            if (lp != null) for (android.net.LinkAddress a : lp.getLinkAddresses()) s.add(a.getAddress());
        }
        return s;
    }

    private static String plain(String s) { return s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"") ? s.substring(1, s.length() - 1) : s; }

    void close() {
        WifiManager.LocalOnlyHotspotReservation r = res;
        cb = null;
        res = null;
        info = null;
        if (r != null) { r.close(); AppLog.write("this car's hotspot closed"); }
        if (ordinary) { ordinary = false; AppLog.write("this car's hotspot: " + Tether.stop(context)); }
    }
}
