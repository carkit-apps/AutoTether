package dev.autotether.car.vpn;

import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import dev.autotether.car.AppLog;
import dev.autotether.car.Discovery;
import dev.autotether.car.LinkService;
import dev.autotether.car.R;

/**
 * The "VPN" mode: a local VpnService whose tun device carries the head unit's apps' IPv4 traffic to TcpEngine, which
 * sends TCP through the phone's SOCKS5 and answers DNS with fake addresses. Started and stopped by LinkService (the
 * rules say when); needs only the user's "allow" in Android's VPN dialog, no ADB.
 *
 *  - Not in the VPN: this app itself (addDisallowedApplication, and protect() on each socket to the phone), the
 *    hotspot's subnet and every other network the head unit is on, private, loopback, link-local and multicast
 *    addresses (Cidr.routes). No IPv6 address or route: IPv6 is not carried.
 *  - Underlying network: see Underlying (never an empty list, never a network without working internet); chosen
 *    again whenever a network comes or goes.
 */
public final class CarVpnService extends VpnService {
    static final String ACTION_START = "start", ACTION_STOP = "stop";
    private static volatile CarVpnService instance;

    private ParcelFileDescriptor pfd;
    private TcpEngine engine;
    private FakeDns dns;
    private Thread engineThread, readerThread;
    private volatile boolean up;
    private String phoneIp = "";
    private int phonePort;
    private String phoneKey;
    private String routesText = "", underlyingText = "";
    private ConnectivityManager.NetworkCallback callback;

    public static void start(Context context, String ip, int port, String code, String hotspot) {
        Intent i = new Intent(context, CarVpnService.class).setAction(ACTION_START)
                .putExtra("ip", ip).putExtra("port", port).putExtra("code", code).putExtra("hotspot", hotspot);
        try { context.startService(i); } catch (RuntimeException e) { failed(context, "could not start the VPN service: " + e.getMessage()); }
    }

    public static void stop(Context context, String why) {
        CarVpnService s = instance;
        if (s == null) return;
        try { context.startService(new Intent(context, CarVpnService.class).setAction(ACTION_STOP).putExtra("why", why)); }
        catch (RuntimeException e) { s.teardown(); }
    }

    public static JSONObject statusJson() throws JSONException {
        JSONObject o = new JSONObject();
        CarVpnService s = instance;
        o.put("up", s != null && s.up);
        if (s == null || s.engine == null) return o;
        TcpEngine e = s.engine;
        o.put("phone", s.phoneIp + ":" + s.phonePort);
        o.put("routes", s.routesText);
        o.put("underlying", s.underlyingText);
        o.put("pool", s.dns.pool().toString());
        o.put("connections", e.active.get());
        o.put("connectionsTotal", e.total.get());
        o.put("failed", e.failed.get());
        o.put("lastFailure", e.lastFailure);
        o.put("bytesUp", e.bytesUp.get());
        o.put("bytesDown", e.bytesDown.get());
        o.put("dnsQueries", s.dns.queries);
        o.put("udpDropped", e.udpDropped.get());
        o.put("packetsDropped", e.packetsDropped.get());
        o.put("recent", new org.json.JSONArray(e.recent()));
        return o;
    }

    private static void failed(Context context, String why) {
        AppLog.write("VPN: " + why);
        Intent i = new Intent(context, LinkService.class).setAction(LinkService.ACTION_VPN_FAILED).putExtra(LinkService.EXTRA_WHY, why);
        try { context.startForegroundService(i); } catch (RuntimeException ignored) { }
    }

    @Override public void onCreate() {
        super.onCreate();
        AppLog.init(this);
        instance = this;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_START.equals(action)) {
            String ip = intent.getStringExtra("ip"), code = intent.getStringExtra("code"), hotspot = intent.getStringExtra("hotspot");
            int port = intent.getIntExtra("port", 0);
            if (up && engine != null && engine.running()) {
                if (!ip.equals(phoneIp) || port != phonePort || !java.util.Objects.equals(code, phoneKey)) {        // (two phones can have the same address, one after the other)
                    engine.setPhone(new InetSocketAddress(ip, port), code);
                    phoneIp = ip;
                    phonePort = port;
                    phoneKey = code;
                    AppLog.write("VPN: now through the phone at " + ip + ":" + port);
                }
            } else {
                establish(ip, port, code, hotspot);
            }
        } else if (ACTION_STOP.equals(action)) {
            teardown();
            stopSelf();
        } else if (!up) {
            stopSelf();         // restarted by Android with no command: LinkService starts it when it should run
        }
        return START_NOT_STICKY;
    }

    @Override public void onRevoke() {
        AppLog.write("VPN: switched off by Android (the user, or another VPN app took over)");
        teardown();
        failed(this, "switched off by Android (the user, or another VPN app took over)");
        stopSelf();
    }

    @Override public void onDestroy() {
        teardown();
        instance = null;
        super.onDestroy();
    }

    private void establish(String ip, int port, String code, String hotspot) {
        teardown();
        try {
            List<Cidr> local = localNetworks();
            if (hotspot != null && !hotspot.isEmpty() && !local.contains(Cidr.parse(hotspot))) local.add(Cidr.parse(hotspot));
            Cidr pool = Cidr.pool(local);
            if (pool == null) { failed(this, "every fake-address block collides with a network of this car"); return; }
            dns = new FakeDns(pool);
            List<Cidr> routes = Cidr.routes(local, pool);
            Builder b = new Builder()
                    .setSession(getString(R.string.app_name))
                    .setMtu(TcpEngine.MTU)
                    .addAddress(Discovery.toString(dns.tunAddress()), 32)
                    .addDnsServer(Discovery.toString(dns.dnsAddress()))
                    .setBlocking(false);
            for (Cidr r : routes) b.addRoute(r.address(), r.prefix);
            try { b.addDisallowedApplication(getPackageName()); } catch (Exception e) { AppLog.write("VPN: could not leave this app out (" + e + "); protect() keeps its sockets out"); }
            b.setUnderlyingNetworks(chooseUnderlying(ip));
            pfd = b.establish();
            if (pfd == null) { failed(this, "not allowed (Android's VPN dialog has not been answered with OK)"); return; }
            routesText = routes.size() + " routes, not: " + local + " and private networks";
            final FileDescriptor fd = pfd.getFileDescriptor();
            final FileOutputStream out = new FileOutputStream(fd);
            engine = new TcpEngine(packet -> { synchronized (out) { out.write(packet); } }, dns, new InetSocketAddress(ip, port), code,
                    socket -> { boolean ok = protect(socket); dev.autotether.car.PhoneWifi.bind(socket); return ok; }, AppLog::write);
            phoneIp = ip;
            phonePort = port;
            phoneKey = code;
            up = true;
            final TcpEngine e = engine;
            engineThread = new Thread(e, "autotether-vpn");
            engineThread.start();
            readerThread = new Thread(() -> readLoop(fd, e), "autotether-tun");
            readerThread.start();
            watchNetworks();
            AppLog.write("VPN up through the phone at " + ip + ":" + port + " (fake addresses " + pool + ", " + routes.size() + " routes, underlying: " + underlyingText + ")");
        } catch (Exception e) {
            teardown();
            failed(this, "could not start (" + e + ")");
        }
    }

    /** Reads the tun device (non-blocking, polled once a second so that a stop is seen) into the engine. */
    private void readLoop(FileDescriptor fd, TcpEngine e) {
        byte[] buf = new byte[32 * 1024];
        StructPollfd p = new StructPollfd();
        p.fd = fd;
        p.events = (short) OsConstants.POLLIN;
        while (up && e.running()) {
            try {
                p.revents = 0;
                if (Os.poll(new StructPollfd[] { p }, 1000) <= 0) continue;
                if ((p.revents & (OsConstants.POLLERR | OsConstants.POLLHUP | OsConstants.POLLNVAL)) != 0) break;
                int n = Os.read(fd, buf, 0, buf.length);
                if (n > 0) e.receive(buf, n);
            } catch (ErrnoException x) {
                if (x.errno == OsConstants.EAGAIN || x.errno == OsConstants.EINTR) continue;
                if (up) AppLog.write("VPN: reading the tun device failed: " + x.getMessage());
                break;
            } catch (Exception x) {
                break;
            }
        }
    }

    private synchronized void teardown() {
        boolean was = up;
        up = false;
        if (callback != null) {
            try { getSystemService(ConnectivityManager.class).unregisterNetworkCallback(callback); } catch (RuntimeException ignored) { }
            callback = null;
        }
        if (engine != null) engine.stop();
        if (readerThread != null) { try { readerThread.join(2000); } catch (InterruptedException ignored) { } }
        if (engineThread != null) { try { engineThread.join(2000); } catch (InterruptedException ignored) { } }
        if (pfd != null) { try { pfd.close(); } catch (IOException ignored) { } }
        pfd = null;
        engine = null;
        readerThread = engineThread = null;
        if (was) AppLog.write("VPN down");
    }

    // ------------------------------------------------------------------ the head unit's networks

    /** The IPv4 subnets of every interface that is up, except loopback and tun devices (VPNs). */
    static List<Cidr> localNetworks() {
        List<Cidr> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.getName().startsWith("tun")) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (!(a instanceof Inet4Address) || a.isLinkLocalAddress()) continue;
                    Cidr c = new Cidr(Discovery.toInt(a.getHostAddress()), ia.getNetworkPrefixLength());
                    if (!out.contains(c)) out.add(c);
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** The networks for setUnderlyingNetworks (Underlying's rule): one network, or null. Never an empty list. */
    private Network[] chooseUnderlying(String phoneIp) {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        List<Underlying.Net> nets = new ArrayList<>();
        try {
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                NetworkInfo ni = cm.getNetworkInfo(n);
                LinkProperties lp = cm.getLinkProperties(n);
                if (nc == null) continue;
                List<Cidr> subnets = new ArrayList<>();
                if (lp != null) for (LinkAddress la : lp.getLinkAddresses()) {
                    if (la.getAddress() instanceof Inet4Address) subnets.add(new Cidr(Discovery.toInt(la.getAddress().getHostAddress()), la.getPrefixLength()));
                }
                nets.add(new Underlying.Net(n, ni != null && ni.isConnected(), nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                        nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET), nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                        nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN), subnets));
            }
        } catch (RuntimeException ignored) { }
        String[] why = new String[1];
        Underlying.Net n = Underlying.choose(nets, Discovery.toInt(phoneIp), why);
        underlyingText = why[0] + (n == null ? "" : " (" + n.handle + ")");
        return n == null ? null : new Network[] { (Network) n.handle };
    }

    /** Chooses the underlying network again whenever one (not a VPN) comes, goes or changes. */
    private void watchNetworks() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        callback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) { again(); }
            @Override public void onLost(Network network) { again(); }
            @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) { again(); }
            private void again() {
                if (!up) return;
                String was = underlyingText;
                Network[] u = chooseUnderlying(phoneIp);
                if (!underlyingText.equals(was)) setUnderlyingNetworks(u);
                if (!underlyingText.equals(was)) AppLog.write("VPN: underlying network now " + underlyingText);
            }
        };
        try {
            cm.registerNetworkCallback(new NetworkRequest.Builder().build(), callback);
        } catch (RuntimeException e) {
            callback = null;
        }
    }
}
