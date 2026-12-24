package dev.autotether.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.MacAddress;
import android.net.RouteInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiNetworkSpecifier;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiSsid;
import android.os.IBinder;

import java.io.FileDescriptor;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The proxy, as a foreground service of the "connected device" type, alive only while the phone is
 * on the car's Wi-Fi. It listens on the phone's address on that Wi-Fi only, accepts only the car
 * (the Wi-Fi's gateway), and connects out through the phone's default network (mobile data), bound
 * explicitly. It stops the moment that Wi-Fi is lost.
 */
public final class ProxyService extends Service {
    /** The proxy port, and the car's announce port (README, "Car-side contract"). */
    static final int PORT = 29080, ANNOUNCE_PORT = 29081;
    private static final String CHANNEL = "proxy";
    private static final int NOTE_ID = 1;

    private App app;
    private ConnectivityManager cm;
    private Network carNet;
    private volatile Network upstream;
    private ProxyServer server;
    private ProxyServer.Config cfg;
    private ConnectivityManager.NetworkCallback carCb, defaultCb, cellCb;
    private volatile Network cellular;
    private List<InetAddress> local = Collections.emptyList();
    private Set<InetAddress> car = Collections.emptySet();
    private long startedAt;
    private Thread announcer;

    /** Wired Android Auto: the request that joins the head unit's hotspot (null when not joining). */
    private ConnectivityManager.NetworkCallback joinCb;
    private boolean joinScreen, joinFound;
    private static final String ACTION_JOIN = "join", ACTION_UNJOIN = "unjoin";

    static void start(Context c, Network n) {
        App app = App.app;
        try {
            c.startForegroundService(new Intent(c, ProxyService.class).putExtra("net", n));
        } catch (RuntimeException e) {          // ForegroundServiceStartNotAllowedException and the like
            app.log("could not start the proxy: " + e);
            app.prefs.lastProblem(stamp() + " could not start: " + e.getClass().getSimpleName());
        }
    }

    /**
     * Wired Android Auto: joins the head unit's hotspot as a local-only network (WifiNetworkSpecifier), then serves on
     * it. Android accepts such a request only from an app in the foreground or a foreground service, so it is made
     * here; the companion device association allows starting this service from the background.
     */
    static void join(Context c, long timeoutMs) {
        App app = App.app;
        try {
            c.startForegroundService(new Intent(c, ProxyService.class).setAction(ACTION_JOIN).putExtra("timeout", timeoutMs)
                    .putExtra("screen", timeoutMs >= Wired.JOIN_TIMEOUT_SCREEN_MS));
        } catch (RuntimeException e) {
            app.log("could not start joining the car's hotspot: " + e);
            app.prefs.lastProblem(stamp() + " could not join: " + e.getClass().getSimpleName());
        }
    }

    static void unjoin(Context c, String why) {
        ProxyService s = App.app.service;
        if (s != null) s.app.main.post(() -> { if (s.wiredLink()) s.quit(why); });
    }

    /** Ends a session on the car's Wi-Fi (wireless Android Auto), never a wired one. */
    static void unserve(Context c, String why) {
        ProxyService s = App.app.service;
        if (s != null) s.app.main.post(() -> { if (!s.wiredLink() && App.app.service == s) s.quit(why); });
    }

    static boolean joinActive() {
        ProxyService s = App.app.service;
        return s != null && s.wiredLink();
    }

    static boolean joinFromScreen() {
        ProxyService s = App.app.service;
        return s != null && s.joinScreen;
    }

    static boolean serving(Network n) {
        ProxyService s = App.app.service;
        return s != null && n.equals(s.carNet);
    }

    static ProxyService current() { return App.app.service; }

    @Override
    public void onCreate() {
        super.onCreate();
        app = (App) getApplication();
        cm = getSystemService(ConnectivityManager.class);
        app.service = this;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        foreground(server != null ? getString(R.string.serving, listenText()) : getString(wiredLink() || ACTION_JOIN.equals(action) ? R.string.joining : R.string.starting));
        if (ACTION_JOIN.equals(action)) {
            if (!wiredLink() && server == null) startJoin(intent.getLongExtra("timeout", Wired.JOIN_TIMEOUT_MS), intent.getBooleanExtra("screen", false));
            else if (!wiredLink()) app.log("already sharing over the car's Wi-Fi: the hotspot is not joined");
            return START_NOT_STICKY;
        }
        Network n = intent == null ? null : intent.getParcelableExtra("net", Network.class);
        if (wiredLink()) return START_NOT_STICKY;      // joining the hotspot: that network alone is served
        if (n == null) {
            if (server == null) quit("nothing to serve");
            return START_NOT_STICKY;
        }
        if (n.equals(carNet) && server != null) return START_NOT_STICKY;
        teardown(false);
        try {
            setup(n);
        } catch (IOException | RuntimeException e) {
            app.log("proxy not started: " + e.getMessage());
            app.prefs.lastProblem(stamp() + " proxy not started: " + e.getMessage());
            quit(null);
        }
        return START_NOT_STICKY;     // if Android ever kills it, the car's next connection starts it again
    }

    private void foreground(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, getString(R.string.channel), NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification note = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.i_share)
                .setContentTitle(getString(R.string.sharing))
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .build();
        startForeground(NOTE_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
    }

    private void setup(Network n) throws IOException {
        LinkProperties lp = cm.getLinkProperties(n);
        if (lp == null) throw new IOException("the car's Wi-Fi is already gone");
        List<InetAddress> mine = new ArrayList<>();
        List<Subnet> v4 = new ArrayList<>();
        for (LinkAddress la : lp.getLinkAddresses()) {
            if (la.getAddress() instanceof Inet4Address) { mine.add(la.getAddress()); v4.add(new Subnet(la.getAddress(), la.getPrefixLength())); }
        }
        if (mine.isEmpty()) throw new IOException("no IPv4 address on the car's Wi-Fi");
        Set<InetAddress> carAddrs = new HashSet<>();
        for (RouteInfo r : lp.getRoutes()) {
            if (r.isDefaultRoute() && r.getGateway() instanceof Inet4Address && !r.getGateway().isAnyLocalAddress()) carAddrs.add(r.getGateway());
        }
        if (lp.getDhcpServerAddress() instanceof Inet4Address) carAddrs.add(lp.getDhcpServerAddress());

        carNet = n;
        carCb = new ConnectivityManager.NetworkCallback() {
            @Override public void onLost(Network lost) { if (lost.equals(carNet)) quit("car Wi-Fi lost"); }
            @Override public void onLinkPropertiesChanged(Network c, LinkProperties nlp) {
                if (!c.equals(carNet) || server == null) return;
                List<InetAddress> now = new ArrayList<>();
                for (LinkAddress la : nlp.getLinkAddresses()) if (la.getAddress() instanceof Inet4Address) now.add(la.getAddress());
                if (!now.equals(local)) {
                    app.log("the phone's address on the car's Wi-Fi changed: restarting the proxy");
                    Network keep = carNet;
                    teardown(false);
                    try { setup(keep); } catch (IOException | RuntimeException e) { quit("restart failed: " + e.getMessage()); }
                }
            }
        };
        cm.registerNetworkCallback(CarWatch.wifiRequest(), carCb, app.main);
        serve(mine, v4, carAddrs, n);
    }

    /**
     * Runs the proxy on the given addresses of the car's link: n is that Wi-Fi as an Android network, or null for the
     * phone's own hotspot (not a network of the phone's; the car is then any address on its subnet).
     */
    private void serve(List<InetAddress> mine, List<Subnet> v4, Set<InetAddress> carAddrs, Network n) throws IOException {
        local = mine;
        car = carAddrs;
        app.auth.reset();
        Set<InetAddress> own = ownAddresses();

        cfg = new ProxyServer.Config();
        for (InetAddress a : mine) cfg.listen.add(new InetSocketAddress(a, PORT));
        final Set<InetAddress> carFinal = carAddrs;
        cfg.clients = from -> carFinal.isEmpty() ? inSubnet(from, v4) : carFinal.contains(from);
        cfg.destinations = to -> !own.contains(to) && !inSubnet(to, v4);   // never back into the phone or onto the car's Wi-Fi
        cfg.debugHosts = app.prefs.debug();

        // where connections go out: the default network (mobile data), never the car's Wi-Fi
        defaultCb = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network d) {
                if (d.equals(carNet)) {
                    app.log("the default network is the car's Wi-Fi: not used");
                    setUpstream(cellular);
                    needCellular(true);
                } else {
                    setUpstream(d);
                    needCellular(false);
                }
            }
            @Override public void onLost(Network d) {
                if (d.equals(upstream)) setUpstream(cellular);
                needCellular(true);
            }
            @Override public void onBlockedStatusChanged(Network d, boolean blocked) {
                if (blocked) app.log("Android blocks this app's network access on " + d);
            }
        };
        cm.registerDefaultNetworkCallback(defaultCb, app.main);
        Network d = cm.getActiveNetwork();
        if (upstream == null && d != null && !d.equals(n)) upstream = d;

        server = new ProxyServer(cfg, app.auth, new ProxyServer.Upstream() {
            @Override public boolean available() { return upstream() != null; }
            @Override public InetAddress[] resolve(String host) throws IOException {
                Network u = upstream();
                if (u == null) throw new IOException("no internet");
                return u.getAllByName(host);
            }
            @Override public void prepare(SocketChannel ch) throws IOException {
                Network u = upstream();
                if (u == null) throw new IOException("no internet");
                u.bindSocket(ch.socket());
            }
        }, new ProxyServer.Events() {
            @Override public void info(String m) { app.log(m); }
            @Override public void host(String h) { app.host(h); }
        });
        app.pairs.release(mine);       // pairing on these addresses: the proxy answers it from now on
        server.start();
        startedAt = System.currentTimeMillis();
        String where = mine.get(0).getHostAddress() + ":" + PORT;
        app.log("proxy on " + where + ", car " + (carAddrs.isEmpty() ? "any address on that Wi-Fi" : addrList(carAddrs))
                + ", out through " + describe(upstream));
        foreground(getString(R.string.serving, where));
        if (n != null) announce(n, mine.get(0), carAddrs);     // on its own hotspot the car looks at its gateway, the phone
    }

    /**
     * The network to go out on. Normally kept by the default-network callback; should that have said
     * nothing yet, Android is asked again (a request from the car is what asks, so this costs nothing idle).
     */
    private Network upstream() {
        Network u = upstream;
        if (u != null) return u;
        Network d = cm.getActiveNetwork();
        Network car = carNet;
        if (d == null || d.equals(car)) return null;
        NetworkCapabilities c = cm.getNetworkCapabilities(d);
        if (c == null || !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return null;
        upstream = d;
        app.log("out through " + describe(d) + " (asked again)");
        return d;
    }

    /**
     * Normally the default network is mobile data and this is never used. Should the default be the
     * car's Wi-Fi or nothing, mobile data is asked for explicitly while the proxy runs.
     */
    private void needCellular(boolean need) {
        if (need && cellCb == null) {
            app.log("no usable default network: asking for mobile data");
            cellCb = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) { cellular = n; if (upstream == null) setUpstream(n); }
                @Override public void onLost(Network n) {
                    if (n.equals(cellular)) cellular = null;
                    if (n.equals(upstream)) setUpstream(null);
                }
            };
            cm.requestNetwork(new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(), cellCb, app.main);
        } else if (!need && cellCb != null) {
            try { cm.unregisterNetworkCallback(cellCb); } catch (IllegalArgumentException ignored) {}
            cellCb = null;
            cellular = null;
        }
    }

    private void setUpstream(Network d) {
        if (d == null ? upstream == null : d.equals(upstream)) return;
        upstream = d;
        app.log("out through " + describe(d));
    }

    private String describe(Network d) {
        if (d == null) return "nothing (no internet)";
        NetworkCapabilities c = cm.getNetworkCapabilities(d);
        String kind = c == null ? "?" : c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "mobile data"
                : c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi" : c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ? "VPN" : "other";
        return kind + " (network " + d + ")";
    }

    /** Tells the car where the proxy is: a few signed datagrams to its announce port, then nothing. */
    private void announce(Network n, InetAddress me, Set<InetAddress> to) {
        if (to.isEmpty() || !app.auth.paired()) return;
        final long[] delays = {0, 2_000, 5_000, 15_000};
        announcer = new Thread(() -> {
            try (DatagramSocket ds = new DatagramSocket(null)) {
                n.bindSocket(ds);
                ds.bind(new InetSocketAddress(me, 0));
                long prev = 0;
                for (long d : delays) {
                    Thread.sleep(d - prev);
                    prev = d;
                    String text = app.auth.announce(me.getHostAddress(), PORT, System.currentTimeMillis());
                    if (text == null) return;
                    byte[] b = text.getBytes(StandardCharsets.US_ASCII);
                    for (InetAddress a : to) ds.send(new DatagramPacket(b, b.length, a, ANNOUNCE_PORT));
                }
            } catch (InterruptedException ignored) {
            } catch (IOException e) {
                app.log("announce: " + e.getMessage());
            }
        }, "autotether-announce");
        announcer.setDaemon(true);
        announcer.start();
    }

    void setDebug(boolean on) { if (cfg != null) cfg.debugHosts = on; }

    private void teardown(boolean saveStats) {
        if (announcer != null) { announcer.interrupt(); announcer = null; }
        if (carCb != null) { try { cm.unregisterNetworkCallback(carCb); } catch (IllegalArgumentException ignored) {} carCb = null; }
        if (defaultCb != null) { try { cm.unregisterNetworkCallback(defaultCb); } catch (IllegalArgumentException ignored) {} defaultCb = null; }
        needCellular(false);
        if (server != null) {
            server.stop();
            if (saveStats) {
                app.prefs.lastSession(new SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(new Date(startedAt)) + " to "
                        + new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date()) + ": " + summary(server));
            }
            server = null;
        }
        app.auth.reset();
        carNet = null;
        upstream = null;
    }

    static String summary(ProxyServer s) {
        return "up " + MainActivity.bytes(s.bytesUp.get()) + ", down " + MainActivity.bytes(s.bytesDown.get()) + ", "
                + s.connectionsTotal.get() + " connections, " + s.refused.get() + " refused";
    }

    private void quit(String why) {
        if (why != null) app.log("proxy stopped: " + why);
        releaseJoin();
        teardown(true);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    // ------------------------------------------------------------------ wired Android Auto: the phone's own hotspot

    /** The phone's own local-only hotspot: asked for (ownCb), then open (ownRes); null when neither. */
    private WifiManager.LocalOnlyHotspotCallback ownCb;
    private WifiManager.LocalOnlyHotspotReservation ownRes;
    private String ownName;
    private boolean ownNoRetry;
    private final Runnable ownGiveUp = () -> { if (ownCb != null && server == null) quit("the phone's hotspot did not come up"); };

    /**
     * Opens a local-only hotspot with the name and password both apps work out from the pairing key. Android lets an
     * app in the foreground or with a foreground service do this; it shares no internet itself (the proxy is the only
     * way out), and it closes when the reservation is closed or the app's process ends.
     */
    private void startOwn(long timeoutMs, boolean screen) {
        String code = app.prefs.code();
        String ssid = Wired.ownSsid(code), pass = Wired.ownPass(code);
        if (ssid == null) { quit("not paired with the car app yet: the hotspot's name and password come from the pairing"); return; }
        SoftApConfiguration conf;
        try {
            conf = ownConfig(ssid, pass);
        } catch (ReflectiveOperationException | RuntimeException e) {
            app.prefs.lastProblem(stamp() + " this Android cannot name its own hotspot");
            quit("this Android cannot name a local-only hotspot (Android 16 QPR2 or later is needed): " + e);
            return;
        }
        joinScreen = screen;
        joinFound = false;
        ownName = ssid;
        final Set<String> before = ipv4Interfaces();
        ownCb = new WifiManager.LocalOnlyHotspotCallback() {
            @Override public void onStarted(WifiManager.LocalOnlyHotspotReservation r) {
                if (ownCb != this) { r.close(); return; }
                ownRes = r;
                // Android may keep a name of its own (seen on the Android 16 QPR2 emulator: "AndroidShare_1234"); the car
                // knows only the name from the code, so such a hotspot is of no use and is closed again.
                String got = null;
                try {
                    SoftApConfiguration c = r.getSoftApConfiguration();
                    WifiSsid w = c == null ? null : c.getWifiSsid();
                    got = w == null ? null : w.toString().replaceAll("^\"|\"$", "");
                } catch (RuntimeException ignored) { }
                if (got != null && !got.equals(ssid)) {
                    ownName = got;
                    ownNoRetry = true;      // the same would happen again: no retries while plugged in
                    app.prefs.lastProblem(stamp() + " Android named the phone's hotspot " + got + ", not " + ssid);
                    quit("Android opened the hotspot under a name of its own (" + got + ", not " + ssid + "): the car cannot know it");
                    return;
                }
                app.log("the phone's hotspot is open (" + ssid + ")");
                findOwn(before, 0);
            }
            @Override public void onStopped() {
                if (ownCb == this) quit("the phone's hotspot was closed (by Android or the user)");
            }
            @Override public void onFailed(int reason) {
                if (ownCb != this) return;
                String why = reason == ERROR_INCOMPATIBLE_MODE ? "another hotspot or Wi-Fi mode is in the way"
                        : reason == ERROR_TETHERING_DISALLOWED ? "hotspots are not allowed on this phone"
                        : reason == ERROR_NO_CHANNEL ? "no free Wi-Fi channel" : "error " + reason;
                app.prefs.lastProblem(stamp() + " the phone's hotspot did not open: " + why);
                quit("Android did not open the phone's hotspot: " + why);
            }
        };
        app.log("opening the phone's own hotspot for the car (" + ssid + ")");
        try {
            getSystemService(WifiManager.class).startLocalOnlyHotspotWithConfiguration(conf, getMainExecutor(), ownCb);
            app.main.postDelayed(ownGiveUp, Math.max(timeoutMs, 30_000));
        } catch (RuntimeException e) {          // SecurityException without "Nearby devices", NoSuchMethodError before Android 16
            ownCb = null;
            app.prefs.lastProblem(stamp() + " the phone's hotspot: " + e.getClass().getSimpleName());
            quit("could not ask Android for the phone's hotspot: " + e);
        } catch (LinkageError e) {
            ownCb = null;
            quit("this Android has no local-only hotspot with a name (Android 16 or later is needed)");
        }
    }

    /**
     * SoftApConfiguration with a name and a WPA2 password. Its builder's setters became public API in Android 16 QPR2
     * (API 36.1); this app is built against API 36, so they are called by name (on older builds they are hidden API
     * and Android refuses them, which is reported as such).
     */
    private static SoftApConfiguration ownConfig(String ssid, String pass) throws ReflectiveOperationException {
        SoftApConfiguration.Builder b = new SoftApConfiguration.Builder();
        SoftApConfiguration.Builder.class.getMethod("setWifiSsid", WifiSsid.class)
                .invoke(b, WifiSsid.fromBytes(ssid.getBytes(StandardCharsets.UTF_8)));
        SoftApConfiguration.Builder.class.getMethod("setPassphrase", String.class, int.class)
                .invoke(b, pass, SoftApConfiguration.SECURITY_TYPE_WPA2_PSK);
        return b.build();
    }

    /**
     * Finds the hotspot's interface (Android does not name it to apps): the one with an IPv4 address that was not
     * there before and belongs to none of the phone's networks. Looks every half second for up to 15 s.
     */
    private void findOwn(Set<String> before, int tries) {
        if (ownRes == null) return;
        InterfaceAddress found = null;
        String name = null;
        Set<InetAddress> known = networkAddresses();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || before.contains(ni.getName())) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia.getAddress() instanceof Inet4Address && !known.contains(ia.getAddress())) { found = ia; name = ni.getName(); break; }
                }
                if (found != null) break;
            }
        } catch (IOException | RuntimeException ignored) {
        }
        if (found == null) {
            if (tries >= 30) { quit("the phone's hotspot has no address"); return; }
            app.main.postDelayed(() -> findOwn(before, tries + 1), 500);
            return;
        }
        app.main.removeCallbacks(ownGiveUp);
        joinFound = true;
        app.log("the phone's hotspot is " + name + " " + found.getAddress().getHostAddress() + "/" + found.getNetworkPrefixLength());
        List<InetAddress> mine = Collections.singletonList(found.getAddress());
        List<Subnet> v4 = Collections.singletonList(new Subnet(found.getAddress(), found.getNetworkPrefixLength()));
        try {
            serve(mine, v4, Collections.emptySet(), null);
        } catch (IOException | RuntimeException e) {
            app.prefs.lastProblem(stamp() + " proxy not started: " + e.getMessage());
            quit("proxy not started on the phone's hotspot: " + e.getMessage());
        }
    }

    /** Names of the interfaces that have an IPv4 address now. */
    private static Set<String> ipv4Interfaces() {
        Set<String> s = new HashSet<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) if (ia.getAddress() instanceof Inet4Address) { s.add(ni.getName()); break; }
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return s;
    }

    /** Every address of every network Android tells this app about (the hotspot is none of them). */
    private Set<InetAddress> networkAddresses() {
        Set<InetAddress> s = new HashSet<>();
        for (Network n : cm.getAllNetworks()) {
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp != null) for (LinkAddress la : lp.getLinkAddresses()) s.add(la.getAddress());
        }
        return s;
    }

    private void releaseOwn() {
        app.main.removeCallbacks(ownGiveUp);
        WifiManager.LocalOnlyHotspotReservation r = ownRes;
        boolean had = ownCb != null;
        ownCb = null;
        ownRes = null;
        if (r != null) { r.close(); app.log("the phone's hotspot closed"); }
        if (had) {
            joinScreen = false;
            ProxyServer s = server;
            // "found" for the watcher: the car came (it then waits no longer than for a first try)
            app.watch.joinEnded(ownNoRetry || (s != null && s.connectionsTotal.get() > 0));
            ownNoRetry = false;
        }
    }

    // ------------------------------------------------------------------ wired Android Auto: joining the head unit's hotspot

    private void startJoin(long timeoutMs, boolean screen) {
        if (Wired.MODE_OWN.equals(app.prefs.wiredMode())) { startOwn(timeoutMs, screen); return; }
        Prefs p = app.prefs;
        String ssid = p.hotspotSsid(), pass = p.hotspotPass(), bssid = p.hotspotBssid();
        if (ssid == null) { quit("the car's hotspot name is not set"); return; }
        WifiNetworkSpecifier.Builder b = new WifiNetworkSpecifier.Builder().setSsid(ssid);
        boolean open = pass == null || pass.isEmpty();
        if (!open) b.setWpa2Passphrase(pass);
        // Android remembers the user's yes for a secured network by its name; for an open one only by its exact access
        // point. So the access point is named for an open hotspot only (and forgotten if it is not found that way).
        final boolean byBssid = open && bssid != null;
        if (byBssid) b.setBssid(MacAddress.fromString(bssid));
        NetworkRequest req = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)   // a local-only network: mobile data stays the default
                .setNetworkSpecifier(b.build())
                .build();
        joinScreen = screen;
        joinFound = false;
        joinCb = new ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
            @Override public void onAvailable(Network n) {
                if (joinCb != this) return;
                joinFound = true;
                if (!app.prefs.joinedOnce()) app.prefs.joinedOnce(true);
                if (n.equals(carNet) && server != null) return;
                app.log("joined the car's hotspot (network " + n + ")");
                teardown(false);
                try {
                    setup(n);
                } catch (IOException | RuntimeException e) {
                    app.prefs.lastProblem(stamp() + " proxy not started: " + e.getMessage());
                    quit("proxy not started on the car's hotspot: " + e.getMessage());
                }
            }
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities caps) {
                if (joinCb != this || !(caps.getTransportInfo() instanceof WifiInfo)) return;
                String seen = Wired.bssid(((WifiInfo) caps.getTransportInfo()).getBSSID());
                if (seen != null && !seen.equals(app.prefs.hotspotBssid())) {
                    app.prefs.hotspotBssid(seen);
                    app.log("the car's hotspot: access point learnt");
                }
            }
            @Override public void onLost(Network n) {
                if (joinCb == this) quit("the car's hotspot was lost");
            }
            @Override public void onUnavailable() {
                if (joinCb != this) return;
                if (byBssid) app.prefs.hotspotBssid(null);     // next time by name only
                app.prefs.lastProblem(stamp() + " the car's hotspot was not found");
                quit("the car's hotspot was not joined within " + timeoutMs / 1000 + " s (not in range, or not confirmed)");
            }
        };
        app.log("joining the car's hotspot" + (byBssid ? " (by its access point)" : "") + ", up to " + timeoutMs / 1000 + " s");
        try {
            cm.requestNetwork(req, joinCb, app.main, (int) timeoutMs);
        } catch (RuntimeException e) {
            joinCb = null;
            app.prefs.lastProblem(stamp() + " could not join: " + e.getMessage());
            quit("could not ask Android to join the car's hotspot: " + e);
        }
    }

    /** Lets the hotspot go (Android leaves it), and tells the watcher how it went. */
    private void releaseJoin() {
        releaseOwn();
        ConnectivityManager.NetworkCallback c = joinCb;
        if (c == null) return;
        joinCb = null;
        joinScreen = false;
        try { cm.unregisterNetworkCallback(c); } catch (IllegalArgumentException ignored) {}
        app.watch.joinEnded(joinFound);
    }

    boolean joining() { return wiredLink(); }

    /** Wired Android Auto in hand: joining the car's hotspot, or the phone's own hotspot asked for or open. */
    private boolean wiredLink() { return joinCb != null || ownCb != null; }

    @Override
    public void onTimeout(int startId, int fgsType) { quit("Android's time limit"); }

    @Override
    public void onDestroy() {
        releaseJoin();
        teardown(true);
        if (app.service == this) app.service = null;
        app.idleCheck();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // ------------------------------------------------------------------ for the screen and dumpsys

    ProxyServer server() { return server; }
    long startedAt() { return startedAt; }
    /** The proxy's addresses (empty while it does not run). */
    List<InetSocketAddress> bound() { ProxyServer s = server; return s == null ? new ArrayList<>() : s.boundAddresses(); }

    String listenText() { return local.isEmpty() ? "-" : local.get(0).getHostAddress() + ":" + PORT; }
    String carText() { return car.isEmpty() ? "any address on that Wi-Fi" : addrList(car); }
    String upstreamText() { return describe(upstream); }

    @Override
    protected void dump(FileDescriptor fd, PrintWriter pw, String[] args) {
        ProxyServer s = server;
        pw.println("AutoTether proxy service");
        pw.println("  listening: " + (s == null ? "no" : s.boundAddresses()));
        pw.println("  car network: " + carNet + ", car address: " + carText());
        pw.println("  car hotspot (wired Android Auto): " + (joinCb == null ? "not joining" : joinFound ? "joined" : "joining")
                + (joinCb != null && joinScreen ? " (from the screen)" : ""));
        pw.println("  phone's own hotspot (wired Android Auto): " + (ownCb == null ? "closed" : ownRes == null ? "asked for" : "open (" + ownName + ")")
                + (ownCb != null && joinScreen ? " (from the screen)" : ""));
        pw.println("  out through: " + describe(upstream));
        if (s != null) pw.println("  session: " + summary(s) + ", open now " + s.active.get());
        pw.println("  debug host names: " + app.prefs.debug());
    }

    private static String addrList(Set<InetAddress> s) {
        StringBuilder sb = new StringBuilder();
        for (InetAddress a : s) { if (sb.length() > 0) sb.append(", "); sb.append(a.getHostAddress()); }
        return sb.toString();
    }

    /** An IPv4 address and its prefix length (LinkAddress has no public constructor). */
    private static final class Subnet {
        final InetAddress address; final int prefix;
        Subnet(InetAddress address, int prefix) { this.address = address; this.prefix = prefix; }
    }

    private static boolean inSubnet(InetAddress a, List<Subnet> nets) {
        if (!(a instanceof Inet4Address)) return false;
        byte[] x = a.getAddress();
        for (Subnet la : nets) {
            byte[] y = la.address.getAddress();
            int bits = la.prefix, i = 0;
            boolean same = true;
            for (; bits >= 8; bits -= 8, i++) if (x[i] != y[i]) { same = false; break; }
            if (same && bits > 0) {
                int mask = (0xff << (8 - bits)) & 0xff;
                if ((x[i] & mask) != (y[i] & mask)) same = false;
            }
            if (same) return true;
        }
        return false;
    }

    private static Set<InetAddress> ownAddresses() {
        Set<InetAddress> s = new HashSet<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                s.addAll(Collections.list(ni.getInetAddresses()));
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return s;
    }

    static String stamp() { return new SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(new Date()); }
}
