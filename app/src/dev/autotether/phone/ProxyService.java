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
import android.net.RouteInfo;
import android.os.IBinder;

import java.io.FileDescriptor;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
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
 * on the car's Wi-Fi, or a cable session runs (Cable: it then stays until unplugged, and shares on whichever link Plan
 * makes). It listens on the phone's address on that Wi-Fi only, accepts only the car
 * (the Wi-Fi's gateway), and connects out through the phone's default network (mobile data), bound
 * explicitly. It stops sharing the moment that Wi-Fi is lost.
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

    /** Android Auto on the cable: the session that makes the link (null when none runs). */
    private Cable cable;
    private static final String ACTION_CABLE = "cable";

    static void start(Context c, Network n) {
        App app = App.app;
        try {
            c.startForegroundService(new Intent(c, ProxyService.class).putExtra("net", n));
        } catch (RuntimeException e) {          // ForegroundServiceStartNotAllowedException and the like
            app.log("could not start the proxy: " + e);
            app.prefs.lastProblem(stamp() + " could not start: " + e.getClass().getSimpleName());
        }
    }

    /** Starts a cable session (forced: "Try it now" on the screen, with or without the cable). */
    static void cable(Context c, boolean forced) {
        App app = App.app;
        ProxyService s = app.service;
        if (s != null && s.cable != null && !s.cable.ended()) { s.cable.start(forced); return; }
        try {
            c.startForegroundService(new Intent(c, ProxyService.class).setAction(ACTION_CABLE).putExtra("forced", forced));
        } catch (RuntimeException e) {
            app.log("could not start the cable session: " + e);
            app.prefs.lastProblem(stamp() + " could not start: " + e.getClass().getSimpleName());
        }
    }

    /** Ends the cable session; one started on the screen only when asked to (all). */
    static void endCable(String why, boolean all) {
        ProxyService s = App.app.service;
        if (s == null || s.cable == null || (!all && s.cable.plan.forced() && !App.app.watch.wasOnCable())) return;
        s.endCable(why);
    }

    private void endCable(String why) {
        Cable c = cable;
        c.end(why);
        // the last messages to the car go out before the connection ends and the service with it
        app.main.postDelayed(() -> {
            if (cable != c) return;
            cable = null;
            app.call.update();
            if (server == null) quit(null);
            app.watch.rescan();
        }, 1_000);
    }

    /** Ends a session on the car's Wi-Fi (wireless Android Auto), never a wired one. */
    static void unserve(Context c, String why) {
        ProxyService s = App.app.service;
        if (s != null) s.app.main.post(() -> { if (s.cable == null && App.app.service == s) s.quit(why); });
    }

    static boolean cableActive() {
        ProxyService s = App.app.service;
        return s != null && s.cable != null;
    }

    Cable cable() { return cable; }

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
        foreground(cable != null && cable.code() != null ? noteText(cable.code()) : server != null ? getString(R.string.serving, listenText())
                : getString(cable != null || ACTION_CABLE.equals(action) ? R.string.joining : R.string.starting));
        if (ACTION_CABLE.equals(action)) {
            if (cable == null || cable.ended()) cable = new Cable(app, this);
            cable.start(intent.getBooleanExtra("forced", false));
            return START_NOT_STICKY;
        }
        Network n = intent == null ? null : intent.getParcelableExtra("net", Network.class);
        if (cable != null) return START_NOT_STICKY;      // Plan alone decides where to share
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

    /** The notification of a cable session: the same words as both screens. */
    void note(String code) { foreground(noteText(code)); }

    private static String noteText(String code) {
        Words.W w = Words.of(code);
        return w.kind == Words.PROBLEM ? w.title + ". " + w.todo : w.title;
    }

    // ------------------------------------------------------------------ for Cable

    /** Shares on a Wi-Fi the phone is on (the car is its gateway); returns the phone's address there. */
    InetAddress serveOn(Network n) throws IOException {
        if (!n.equals(carNet) || server == null) {
            teardown(false);
            try { setup(n); } catch (IOException | RuntimeException e) { teardown(false); throw e; }
        }
        return local.get(0);
    }

    /** Shares on the phone's own hotspot (its address there); the car is any address on it. */
    void serveAt(InetAddress me, int prefix) throws IOException {
        teardown(false);
        try {
            serve(Collections.singletonList(me), Collections.singletonList(new Subnet(me, prefix)), Collections.emptySet(), null);
        } catch (IOException | RuntimeException e) { teardown(false); throw e; }
    }

    void endServe() { teardown(true); }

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
            @Override public void onLost(Network lost) { if (lost.equals(carNet)) lost("car Wi-Fi lost"); }
            @Override public void onLinkPropertiesChanged(Network c, LinkProperties nlp) {
                if (!c.equals(carNet) || server == null) return;
                List<InetAddress> now = new ArrayList<>();
                for (LinkAddress la : nlp.getLinkAddresses()) if (la.getAddress() instanceof Inet4Address) now.add(la.getAddress());
                if (!now.equals(local)) {
                    app.log("the phone's address on the car's Wi-Fi changed: restarting the proxy");
                    Network keep = carNet;
                    teardown(false);
                    try { setup(keep); } catch (IOException | RuntimeException e) { lost("restart failed: " + e.getMessage()); }
                }
            }
        };
        cm.registerNetworkCallback(CarWatch.wifiRequest(), carCb, app.main);
        serve(mine, v4, carAddrs, n);
    }

    private void lost(String why) {
        if (cable == null) { quit(why); return; }
        app.log("sharing stopped: " + why);
        teardown(true);
        cable.serveGone();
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
        if (cable != null && upstream != null) cable.online(true);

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
        if (cable == null) foreground(getString(R.string.serving, where));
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
        if (cable != null) cable.online(d != null);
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
        teardown(true);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onTimeout(int startId, int fgsType) { if (cable != null) cable.end("Android's time limit"); cable = null; quit("Android's time limit"); }

    @Override
    public void onDestroy() {
        if (cable != null) { cable.end("the service ends"); cable = null; }
        teardown(true);
        if (app.service == this) app.service = null;
        app.call.update();
        app.follow(false);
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
        pw.println("  cable session: " + (cable == null ? "none" : (cable.plan.forced() ? "from the screen, " : "") + "way " + cable.plan.way() + ", state " + cable.code()
                + ", Bluetooth to the car " + (app.call.up() ? "up" : "down")));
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
