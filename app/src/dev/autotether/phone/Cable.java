package dev.autotether.phone;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.net.wifi.WifiSsid;
import android.os.PowerManager;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * A cable session on Android: does what Plan decides (the phone's one-off hotspot, joining the car's hotspot, the
 * ordinary hotspot through PhoneHotspot, sharing through ProxyService) and tells it what came of it. Lives in the
 * foreground service, which Android asks for before an app may open a hotspot or join one. Main thread.
 */
final class Cable implements Plan.Host {
    /** A session started on the screen without the cable ends by itself after this long. */
    static final long FORCED_MS = 10 * 60_000;

    private final App app;
    private final ProxyService service;
    private final ConnectivityManager cm;
    final Plan plan;
    private final Map<String, Runnable> timers = new HashMap<>();
    private final Runnable forcedEnd = () -> ProxyService.endCable("10 minutes without the cable", true);
    /** Every Wi-Fi the phone is on, also one only Android Auto asked for. */
    private final Map<Network, NetworkCapabilities> wifis = new LinkedHashMap<>();
    private final Map<Network, LinkProperties> links = new HashMap<>();
    /** Hotspots of the phone itself, which newer Android versions list as networks: never one the phone is on. */
    private final Set<Network> hotspots = new HashSet<>();
    private ConnectivityManager.NetworkCallback wifiCb, joinCb;
    /** Data Saver switched on or off. */
    private BroadcastReceiver saverRx;
    private final Runnable wifiChanged;
    private String shown;
    private boolean ended;

    Cable(App app, ProxyService service) {
        this.app = app;
        this.service = service;
        cm = app.getSystemService(ConnectivityManager.class);
        plan = new Plan(this, app.prefs.choice());
        wifiChanged = plan::changed;
        wifiCb = new ConnectivityManager.NetworkCallback() {
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                if (CarWatch.ownHotspot(c)) { hotspots.add(n); links.remove(n); return; }
                NetworkCapabilities was = wifis.put(n, c);
                if (was == null || CarWatch.read(was).validated != CarWatch.read(c).validated) look();
            }
            @Override public void onLinkPropertiesChanged(Network n, LinkProperties lp) { if (hotspots.contains(n)) return; links.put(n, lp); look(); }
            @Override public void onLost(Network n) { if (hotspots.remove(n)) return; wifis.remove(n); links.remove(n); look(); }
        };
        cm.registerNetworkCallback(CarWatch.wifiRequest(), wifiCb, app.main);
        app.hotspot.session(true);
        saverRx = new BroadcastReceiver() { @Override public void onReceive(Context c, Intent i) { look(); } };
        app.registerReceiver(saverRx, new IntentFilter(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED), null, app.main, Context.RECEIVER_EXPORTED);
    }

    private void look() { app.main.removeCallbacks(wifiChanged); app.main.postDelayed(wifiChanged, 700); }

    void start(boolean forced) {
        app.main.removeCallbacks(forcedEnd);
        if (forced && !app.watch.accessory()) app.main.postDelayed(forcedEnd, FORCED_MS);
        plan.start(forced);
        app.call.update();
    }

    void end(String why) {
        if (ended) return;
        ended = true;
        plan.stop(why);
        app.hotspot.session(false);
        if (saverRx != null) { try { app.unregisterReceiver(saverRx); } catch (IllegalArgumentException ignored) { } saverRx = null; }
        if (wifiCb != null) { try { cm.unregisterNetworkCallback(wifiCb); } catch (IllegalArgumentException ignored) { } wifiCb = null; }
        app.main.removeCallbacks(wifiChanged);
        app.main.removeCallbacks(forcedEnd);
        app.main.removeCallbacks(offline);
        for (Runnable r : timers.values()) app.main.removeCallbacks(r);
        timers.clear();
    }

    /** What the phone's screen and the car's both say now (a Words code), or null. */
    String code() { return shown; }

    // ------------------------------------------------------------------ Plan.Host: small things

    @Override public void later(String t, long ms) {
        cancel(t);
        Runnable r = new Runnable() { @Override public void run() { if (timers.get(t) == this) { timers.remove(t); plan.timer(t); } } };
        timers.put(t, r);
        app.main.postDelayed(r, ms);
    }

    @Override public void cancel(String t) { Runnable r = timers.remove(t); if (r != null) app.main.removeCallbacks(r); }
    @Override public void log(String line) { app.log("cable: " + line); }
    @Override public void send(Msg m) { app.call.send(m); }

    @Override public void show(String code) {
        shown = code;
        if (code == null) return;
        if (Words.of(code).kind == Words.PROBLEM) app.prefs.lastProblem(ProxyService.stamp() + " " + Words.of(code).title);
        service.note(code);
    }

    private boolean granted(String p) { return app.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }

    @Override public boolean mayBluetooth() { return app.prefs.testChannel() != null || granted(Manifest.permission.BLUETOOTH_CONNECT); }
    @Override public boolean mayOpenOwn() { return granted(Manifest.permission.NEARBY_WIFI_DEVICES); }

    @Override public void choice(String c) {
        app.prefs.choice(c);
        HotspotTileService.check();
    }

    // ------------------------------------------------------------------ on the car's own Wi-Fi

    @Override public String[] serveOnCarWifi(String carIp) {
        for (Map.Entry<Network, NetworkCapabilities> e : wifis.entrySet()) {
            LinkProperties lp = links.get(e.getKey());
            if (lp == null || CarWatch.read(e.getValue()).validated || !gateway(lp, carIp)) continue;
            return serve(e.getKey());
        }
        return null;
    }

    private static boolean gateway(LinkProperties lp, String ip) {
        if (lp.getDhcpServerAddress() != null && ip.equals(lp.getDhcpServerAddress().getHostAddress())) return true;
        for (RouteInfo r : lp.getRoutes()) if (r.getGateway() != null && ip.equals(r.getGateway().getHostAddress())) return true;
        return false;
    }

    private String[] serve(Network n) {
        try {
            return new String[] {service.serveOn(n).getHostAddress(), String.valueOf(ProxyService.PORT)};
        } catch (IOException | RuntimeException e) {
            log("could not share on that Wi-Fi: " + e.getMessage());
            return null;
        }
    }

    @Override public void endServe() { service.endServe(); }

    /** From the service: the Wi-Fi it shared on is gone. */
    void serveGone() { plan.onServeGone(); }

    private final Runnable offline = () -> goneOffline();

    private void goneOffline() { plan.online(false); }

    /** The phone's own internet came or went (a change from Wi-Fi to mobile data takes a moment: not told). */
    void online(boolean on) {
        app.main.removeCallbacks(offline);
        if (on) plan.online(true); else app.main.postDelayed(offline, 5_000);
    }

    boolean ended() { return ended; }

    // ------------------------------------------------------------------ the phone's hotspot for the car (local-only)

    private WifiManager.LocalOnlyHotspotCallback ownCb;
    private WifiManager.LocalOnlyHotspotReservation ownRes;

    @Override public void openOwn() { openOwn(true); }

    /**
     * A local-only hotspot: no internet by itself (the proxy on it is the only way out), so neither Data Saver nor a
     * mobile contract without hotspot use concerns it. Android gives an ordinary app's hotspot a new name and password each time; only
     * the band can be asked for: 5 GHz first (faster, and away from Bluetooth), then whatever Android offers.
     */
    private void openOwn(boolean fast) {
        closeOwn();
        final Set<InetAddress> before = addresses();
        final WifiManager.LocalOnlyHotspotCallback cb = new WifiManager.LocalOnlyHotspotCallback() {
            @Override public void onStarted(WifiManager.LocalOnlyHotspotReservation r) {
                if (ownCb != this) { r.close(); return; }
                ownRes = r;
                find(before, 0);
            }
            @Override public void onStopped() {
                if (ownCb != this) return;
                closeOwn();
                plan.onOwnGone("phone-hotspot-failed");
            }
            @Override public void onFailed(int reason) {
                if (ownCb != this) return;
                ownCb = null;
                log("Android did not open the hotspot (" + (fast ? "5 GHz, " : "") + "reason " + reason + ")");
                if (reason == ERROR_TETHERING_DISALLOWED) plan.onOwnGone("phone-hotspot-forbidden");
                else if (reason == ERROR_INCOMPATIBLE_MODE && app.hotspot.up()) plan.onOwnGone("phone-hotspot-busy");
                else if (fast) app.main.post(() -> { if (Plan.OWN.equals(plan.way())) openOwn(false); });
                else plan.onOwnGone("phone-hotspot-failed");
            }
        };
        ownCb = cb;
        WifiManager wm = app.getSystemService(WifiManager.class);
        try {
            SoftApConfiguration c = fast ? fastConfig() : null;
            if (c != null) {
                try {
                    wm.startLocalOnlyHotspotWithConfiguration(c, app.getMainExecutor(), cb);
                    return;
                } catch (LinkageError | SecurityException e) {      // before Android 16 this call is not there for apps
                    log("Android does not let the band be chosen (" + e.getClass().getSimpleName() + ")");
                }
            }
            wm.startLocalOnlyHotspot(cb, app.main);
        } catch (RuntimeException e) {
            log("could not ask Android for a hotspot: " + e);
            ownCb = null;
            plan.onOwnGone(e instanceof SecurityException ? "phone-grant" : "phone-hotspot-failed");
        }
    }

    /** 5 GHz only. The builder is public from Android 16 QPR2 on; the app is built against Android 16, so it is called by name. */
    private static SoftApConfiguration fastConfig() {
        try {
            SoftApConfiguration.Builder b = new SoftApConfiguration.Builder();
            SoftApConfiguration.Builder.class.getMethod("setBand", int.class).invoke(b, SoftApConfiguration.BAND_5GHZ);
            return b.build();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    /** Waits for the hotspot's address (Android names no interface): one that was not there before and is no network's. By the
     *  address, not by the interface: where Wi-Fi cannot be both at once, the hotspot takes the place of the phone's own Wi-Fi (wlan0). */
    private void find(Set<InetAddress> before, int tries) {
        if (ownRes == null) return;
        InterfaceAddress at = null;
        Set<InetAddress> known = known();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) if (ia.getAddress() instanceof Inet4Address && ia.getAddress().isSiteLocalAddress() && !before.contains(ia.getAddress()) && !known.contains(ia.getAddress())) { at = ia; break; }
                if (at != null) break;
            }
        } catch (IOException | RuntimeException ignored) { }
        if (at == null) {
            if (tries >= 40) { closeOwn(); plan.onOwnGone("phone-hotspot-failed"); return; }
            app.main.postDelayed(() -> find(before, tries + 1), 250);
            return;
        }
        String ssid = null, pass = null, sec = "psk";
        try {
            SoftApConfiguration c = ownRes.getSoftApConfiguration();
            WifiSsid w = c.getWifiSsid();
            ssid = w == null ? null : w.toString().replaceAll("^\"|\"$", "");
            pass = c.getPassphrase();
            sec = c.getSecurityType() == SoftApConfiguration.SECURITY_TYPE_OPEN ? "open" : c.getSecurityType() == SoftApConfiguration.SECURITY_TYPE_WPA3_SAE ? "sae" : "psk";
        } catch (RuntimeException ignored) { }
        if (ssid == null) { closeOwn(); plan.onOwnGone("phone-hotspot-failed"); return; }
        try {
            service.serveAt(at.getAddress(), at.getNetworkPrefixLength());
        } catch (IOException | RuntimeException e) {
            log("could not share on the hotspot: " + e.getMessage());
            closeOwn();
            plan.onOwnGone("phone-hotspot-failed");
            return;
        }
        log("the phone's hotspot for the car is open (" + sec + ")");
        plan.onOwn(ssid, pass == null ? "" : pass, sec, at.getAddress().getHostAddress(), ProxyService.PORT);
    }

    @Override public void closeOwn() {
        WifiManager.LocalOnlyHotspotReservation r = ownRes;
        boolean had = ownCb != null;
        ownCb = null;
        ownRes = null;
        if (r != null) r.close();
        if (had) service.endServe();
    }

    /** Every IPv4 address the phone has now. */
    private static Set<InetAddress> addresses() {
        Set<InetAddress> s = new HashSet<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) if (ia.getAddress() instanceof Inet4Address) s.add(ia.getAddress());
            }
        } catch (IOException | RuntimeException ignored) { }
        return s;
    }

    /** Every address of every network of the phone (a hotspot is none of them). */
    private Set<InetAddress> known() {
        Set<InetAddress> s = new HashSet<>();
        for (Network n : cm.getAllNetworks()) if (!CarWatch.ownHotspot(cm.getNetworkCapabilities(n))) add(s, cm.getLinkProperties(n));
        for (LinkProperties lp : links.values()) add(s, lp);
        return s;
    }

    private static void add(Set<InetAddress> s, LinkProperties lp) {
        if (lp != null) for (LinkAddress la : lp.getLinkAddresses()) s.add(la.getAddress());
    }

    // ------------------------------------------------------------------ the phone's ordinary hotspot

    @Override public String[] savedHotspot() { return app.prefs.myHotspot(); }
    @Override public boolean hotspotUp() { return app.hotspot.up(); }
    @Override public boolean dataSaver() { return dataSaver(cm); }

    /** Data Saver on (also when AutoTether itself is exempt from it: the hotspot is blocked all the same). */
    static boolean dataSaver(ConnectivityManager cm) {
        return cm.getRestrictBackgroundStatus() != ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED;
    }

    @Override public boolean hotspotOn() {
        PowerManager pm = app.getSystemService(PowerManager.class);
        boolean tile = HotspotTileService.running != null && pm.isInteractive();
        return app.hotspot.on() && tile;
    }

    @Override public void hotspotOff() { app.hotspot.off(); }

    @Override public String hotspotAddress() {
        Set<InetAddress> known = known();
        for (InetAddress a : PairListener.addresses()) if (!known.contains(a)) return a.getHostAddress();
        return null;
    }

    /** From PhoneHotspot: it went on or off, by whoever. */
    void hotspot(boolean up) {
        if (!up) { plan.onHotspot(false); return; }
        app.main.postDelayed(() -> { if (!ended && app.hotspot.up()) plan.onHotspot(true); }, 1_500);     // (its address comes a moment later)
    }

    // ------------------------------------------------------------------ the car's hotspot

    @Override public String[] savedCarHotspot() { return app.prefs.carHotspot(); }

    /**
     * Joined as a network for this app only (WifiNetworkSpecifier): mobile data stays the phone's internet. Android asks
     * the user (Connect) and remembers the yes by the hotspot's name, so a hotspot with a new name asks each time.
     */
    @Override public void joinCar(String ssid, String pass, String sec) {
        leaveCar();
        WifiNetworkSpecifier.Builder b = new WifiNetworkSpecifier.Builder().setSsid(ssid);
        if ("sae".equals(sec)) b.setWpa3Passphrase(pass); else if (!"open".equals(sec)) b.setWpa2Passphrase(pass);
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            private boolean served;
            @Override public void onLinkPropertiesChanged(Network n, LinkProperties lp) {
                if (joinCb != this || served) return;
                boolean v4 = false;
                for (LinkAddress la : lp.getLinkAddresses()) v4 |= la.getAddress() instanceof Inet4Address;
                if (!v4) return;
                links.put(n, lp);
                String[] at = serve(n);
                if (at == null) return;
                served = true;
                log("joined the car's hotspot");
                plan.onJoinedCar(at[0], Integer.parseInt(at[1]));
            }
            @Override public void onLost(Network n) { gone(); }
            @Override public void onUnavailable() { gone(); }
            private void gone() {
                if (joinCb != this) return;
                leaveCar();
                plan.onCarHotspotGone("phone-not-joined");
            }
        };
        joinCb = cb;
        try {
            cm.requestNetwork(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(b.build()).build(), cb, app.main, (int) Plan.JOIN_CAR_MS);
        } catch (RuntimeException e) {
            log("could not ask Android to join the car's hotspot: " + e);
            joinCb = null;
            plan.onCarHotspotGone("phone-not-joined");
        }
    }

    @Override public void leaveCar() {
        ConnectivityManager.NetworkCallback c = joinCb;
        joinCb = null;
        if (c == null) return;
        try { cm.unregisterNetworkCallback(c); } catch (IllegalArgumentException ignored) { }
        service.endServe();
    }
}
