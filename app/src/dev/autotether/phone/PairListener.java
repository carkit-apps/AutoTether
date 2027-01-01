package dev.autotether.phone;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * While the pairing window is open and AutoTether's screen is in front: a small server on port 29080 of each of the
 * phone's Wi-Fi addresses (and its hotspot's or USB tethering's) that answers only hello and pair
 * (ProxyServer.Config.pairingOnly: no login, no proxy).
 * AutoTether on the car then finds the phone on any Wi-Fi both are on: the car's own (wireless Android Auto), the
 * phone's hotspot, or the same home Wi-Fi. Without it the phone answered only once the proxy ran, that is only on the
 * car's Wi-Fi, and only when the phone took that Wi-Fi for the car's.
 *
 * Pairing stays safe on a shared Wi-Fi: SPAKE2 (Pake) gives a device that does not know the six digits one online
 * guess per try, three tries per window, five minutes per window; the digits never cross the network.
 *
 * An address the proxy itself serves is left to the proxy (it answers pairing too). Main thread.
 */
final class PairListener {
    static final long TICK_MS = 2_000, GRACE_MS = 3_000;

    private final App app;
    private final Map<String, ProxyServer> servers = new LinkedHashMap<>();
    private final java.util.Set<String> failed = new java.util.HashSet<>();
    private boolean ticking;
    private final Runnable tick = this::tick;

    PairListener(App app) { this.app = app; }

    /**
     * The window is open (or a run of it waits for the car's confirmation) and AutoTether's screen is in front. Only
     * then: in the background Android may freeze the process at any time, and nothing of AutoTether runs idle. (With
     * the screen closed the proxy, on the car's Wi-Fi, still answers pairing.)
     */
    private boolean wanted() { return app.uiVisible > 0 && (app.auth.pairing() || "running".equals(app.auth.pairLast())); }

    /** Call when the window opens or closes; it then follows the window and the networks every TICK_MS. */
    void update() {
        if (wanted()) { if (!ticking) { ticking = true; app.main.post(tick); } }
        else if (ticking) { app.main.removeCallbacks(tick); app.main.postDelayed(tick, GRACE_MS); }   // the last answer goes out first
    }

    private void tick() {
        app.main.removeCallbacks(tick);
        if (!wanted()) {
            if (!servers.isEmpty()) app.log("pairing: the phone stopped answering the car's search");
            stopAll();
            ticking = false;
            failed.clear();
            app.idleCheck();
            return;
        }
        List<InetAddress> want = addresses();
        ProxyService s = ProxyService.current();
        if (s != null) for (InetSocketAddress b : s.bound()) want.remove(b.getAddress());
        List<String> keys = new ArrayList<>();
        for (InetAddress a : want) keys.add(a.getHostAddress());
        for (String k : new ArrayList<>(servers.keySet())) if (!keys.contains(k)) servers.remove(k).stop();
        for (InetAddress a : want) {
            String k = a.getHostAddress();
            if (servers.containsKey(k)) continue;
            ProxyServer p = server(a);
            try {
                p.start();
                servers.put(k, p);
                app.log("pairing: the car can find the phone at " + k + ":" + ProxyService.PORT);
            } catch (Exception e) {
                if (failed.add(k)) app.log("pairing: could not answer on " + k + " (" + e.getMessage() + ")");
            }
        }
        app.main.postDelayed(tick, TICK_MS);
    }

    /** Stops answering on these addresses (the proxy is about to take them; the next tick leaves them to it). */
    void release(List<InetAddress> addrs) {
        for (InetAddress a : addrs) {
            ProxyServer p = servers.remove(a.getHostAddress());
            if (p != null) p.stop();
        }
    }

    /** Where the car can find the phone now ("" when nowhere): for the pairing screen. */
    String where() {
        List<String> all = new ArrayList<>(servers.keySet());
        ProxyService s = ProxyService.current();
        if (s != null) for (InetSocketAddress b : s.bound()) all.add(b.getAddress().getHostAddress());
        return android.text.TextUtils.join(", ", all);
    }

    private void stopAll() {
        for (ProxyServer p : servers.values()) p.stop();
        servers.clear();
    }

    private ProxyServer server(InetAddress a) {
        ProxyServer.Config cfg = new ProxyServer.Config();
        cfg.listen.add(new InetSocketAddress(a, ProxyService.PORT));
        cfg.pairingOnly = true;
        cfg.maxConnections = 16;
        cfg.handshakeTimeoutMs = 5_000;
        return new ProxyServer(cfg, app.auth, new ProxyServer.Upstream() {
            @Override public boolean available() { return false; }
            @Override public InetAddress[] resolve(String host) throws java.io.IOException { throw new java.io.IOException("pairing only"); }
            @Override public void prepare(java.nio.channels.SocketChannel ch) throws java.io.IOException { throw new java.io.IOException("pairing only"); }
        }, new ProxyServer.Events() {
            @Override public void info(String m) { app.log(m); }
            @Override public void host(String h) { }
        });
    }

    /**
     * The phone's IPv4 addresses on Wi-Fi (as a client: home, the car's), its own hotspot, and USB tethering; never
     * mobile data (rmnet, ccmni), a VPN (tun) or loopback.
     */
    static List<InetAddress> addresses() {
        List<InetAddress> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || !localName(ni.getName())) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress() && !out.contains(a)) out.add(a);
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** Wi-Fi (wlan, swlan, ap, p2p) and USB tethering (rndis, ncm). Not eth: the emulator's mobile data is eth0. */
    static boolean localName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.US);
        return n.matches("(wlan|swlan|ap|softap|wifi_ap|rndis|ncm)\\d*") || n.startsWith("p2p");
    }
}
