package dev.autotether.car;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;

import java.net.Inet4Address;
import java.util.HashSet;
import java.util.Set;

/**
 * Joins the phone's hotspot when the phone asks (CarSide.Join), and leaves it again. Service thread.
 *
 * The Wi-Fi is added to the car's saved ones (WifiManager.addNetwork, open to an app that targets API 28) and chosen
 * (enableNetwork). The one the phone opened just for the car is removed afterwards; the phone's ordinary hotspot stays
 * saved. The car's other saved Wi-Fis are never touched, so the car goes back to them by itself. While joined, a network
 * request keeps Android from dropping a Wi-Fi without internet of its own.
 *
 * Wi-Fi switched off is switched on (and off again afterwards). Android refuses that while the car's own hotspot is open.
 */
final class Joiner {
    enum State { NONE, JOINING, JOINED, FAILED }

    private static final long SWITCH_ON_MS = 12_000, JOIN_MS = 50_000, LOST_MS = 25_000, NUDGE_MS = 9_000;

    private final Context context;
    private final Handler handler;
    private final Prefs prefs;
    private final Runnable changed;
    private final WifiManager wm;
    private final ConnectivityManager cm;

    private State state = State.NONE;
    private CarSide.Join join;
    private String error;
    private int netId = -1;
    private Network network;
    private SoftAp.Info info;
    private boolean validated, switchedOn;
    private final Set<Network> before = new HashSet<>();
    private ConnectivityManager.NetworkCallback cb;
    private BroadcastReceiver supplicant;
    private final Runnable late = this::late, nudge = this::nudge;
    private long waitUntil;

    /** changed: called after every change of the state. */
    Joiner(Context context, Handler handler, Prefs prefs, Runnable changed) {
        this.context = context.getApplicationContext();
        this.handler = handler;
        this.prefs = prefs;
        this.changed = changed;
        wm = this.context.getSystemService(WifiManager.class);
        cm = this.context.getSystemService(ConnectivityManager.class);
    }

    State state() { return state; }
    String id() { return join == null ? "" : join.id; }
    String error() { return error; }
    /** Joined the hotspot the phone opened for this car: the phone is its gateway. */
    SoftAp.Info link() { return state == State.JOINED && join.own ? info : null; }
    Network network() { return state == State.JOINED ? network : null; }
    int port() { return join == null ? Contract.PROXY_PORT : join.port; }
    /** Joined the phone's ordinary hotspot, and Android has found internet on it. */
    boolean shared() { return state == State.JOINED && !join.own && validated; }

    void join(CarSide.Join j) {
        if (state == State.JOINED && join != null && join.own == j.own && join.ssid.equals(j.ssid) && join.pass.equals(j.pass)) {
            join = j;
            changed.run();
            return;
        }
        end(false);
        join = j;
        error = null;
        state = State.JOINING;
        AppLog.write("joining the phone's hotspot" + (j.own ? "" : " (its ordinary one)"));
        if (wm.isWifiEnabled()) { add(); return; }
        boolean asked = false;
        try { asked = wm.setWifiEnabled(true); } catch (RuntimeException ignored) { }
        if (!asked) { fail(SoftAp.realUp(context) ? "wifi-busy" : "wifi-off"); return; }
        AppLog.write("the car's Wi-Fi was off: switched on for this");
        switchedOn = true;
        waitUntil = System.currentTimeMillis() + SWITCH_ON_MS;
        changed.run();
        waitForWifi();
    }

    private final Runnable waiting = this::waitForWifi;

    private void waitForWifi() {
        if (state != State.JOINING) return;
        if (wm.isWifiEnabled()) { add(); return; }
        if (System.currentTimeMillis() > waitUntil) { fail(SoftAp.realUp(context) ? "wifi-busy" : "wifi-off"); return; }
        handler.postDelayed(waiting, 500);
    }

    private void add() {
        before.clear();
        for (Network n : cm.getAllNetworks()) before.add(n);
        WifiConfiguration w = new WifiConfiguration();
        w.SSID = "\"" + join.ssid + "\"";
        if ("open".equals(join.sec) || join.pass.isEmpty()) w.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
        else {
            if ("sae".equals(join.sec) && Build.VERSION.SDK_INT >= 30) sae(w); else w.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
            w.preSharedKey = "\"" + join.pass + "\"";
        }
        try { netId = wm.addNetwork(w); } catch (RuntimeException e) { netId = -1; AppLog.write("Android did not take the Wi-Fi: " + e); }
        if (netId < 0 && join.own) { fail("refused"); return; }
        if (netId < 0) AppLog.write("Android keeps its own entry for that Wi-Fi: it joins by itself");       // saved by hand before
        else if (join.own) prefs.setPhoneWifi(netId, join.ssid);
        watch();
        handler.postDelayed(late, JOIN_MS);
        nudge();
        changed.run();
    }

    /** WPA3 only: WifiConfiguration.setSecurityParams(SECURITY_TYPE_SAE), Android 11 and later. */
    private static void sae(WifiConfiguration w) {
        try { WifiConfiguration.class.getMethod("setSecurityParams", int.class).invoke(w, 3); }
        catch (ReflectiveOperationException | RuntimeException e) { w.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK); }
    }

    /** Chooses it (again): the hotspot may only just have come up, or Android have picked another Wi-Fi meanwhile. */
    private void nudge() {
        if (state != State.JOINING) return;
        try { if (netId >= 0) wm.enableNetwork(netId, true); else wm.reconnect(); } catch (RuntimeException ignored) { }
        handler.postDelayed(nudge, NUDGE_MS);
    }

    private void watch() {
        cb = new ConnectivityManager.NetworkCallback() {
            @Override public void onLinkPropertiesChanged(Network n, LinkProperties lp) { if (cb == this) seen(n, lp); }
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                if (cb != this || !n.equals(network)) return;
                boolean v = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                if (v != validated) { validated = v; changed.run(); }
            }
            @Override public void onLost(Network n) {
                before.remove(n);
                if (cb != this || !n.equals(network)) return;
                AppLog.write("the phone's hotspot was lost: joining again");
                network = null;
                info = null;
                validated = false;
                state = State.JOINING;
                handler.removeCallbacks(late);
                handler.postDelayed(late, LOST_MS);
                nudge();
                changed.run();
            }
        };
        NetworkRequest r = new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build();
        try { cm.requestNetwork(r, cb, handler); }
        catch (RuntimeException e) { AppLog.write("Android keeps no Wi-Fi for this app: " + e); cm.registerNetworkCallback(r, cb, handler); }
        supplicant = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (isInitialStickyBroadcast() || state != State.JOINING || join.own || i.getIntExtra(WifiManager.EXTRA_SUPPLICANT_ERROR, -1) != WifiManager.ERROR_AUTHENTICATING) return;
                fail("password");
            }
        };
        context.registerReceiver(supplicant, new IntentFilter(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION), null, handler);
        // (a hotspot the car is on already)
        for (Network n : cm.getAllNetworks()) { LinkProperties lp = cm.getLinkProperties(n); if (lp != null && wifi(n)) seen(n, lp); }
    }

    private boolean wifi(Network n) {
        NetworkCapabilities c = cm.getNetworkCapabilities(n);
        return c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
    }

    /** Is this Wi-Fi the phone's? By the phone's address on it; without one, any Wi-Fi that came up after asking. */
    private void seen(Network n, LinkProperties lp) {
        if (state != State.JOINING) return;
        String gw = null, mine = null;
        int prefix = 24;
        for (RouteInfo r : lp.getRoutes()) if (r.isDefaultRoute() && r.getGateway() instanceof Inet4Address && !r.getGateway().isAnyLocalAddress()) gw = r.getGateway().getHostAddress();
        for (LinkAddress a : lp.getLinkAddresses()) if (a.getAddress() instanceof Inet4Address) { mine = a.getAddress().getHostAddress(); prefix = a.getPrefixLength(); }
        if (gw == null && mine != null && join.gateway != null && !before.contains(n) && near(join.gateway, mine, prefix)) gw = join.gateway;      // a hotspot without internet need not name a way out
        if (mine == null || gw == null || (join.gateway != null ? !join.gateway.equals(gw) : before.contains(n))) return;
        network = n;
        info = new SoftAp.Info(mine, prefix, lp.getInterfaceName(), gw);
        NetworkCapabilities c = cm.getNetworkCapabilities(n);
        validated = c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        state = State.JOINED;
        handler.removeCallbacks(late);
        handler.removeCallbacks(nudge);
        AppLog.write("on the phone's hotspot");
        changed.run();
    }

    private static boolean near(String a, String b, int prefix) {
        try {
            int x = java.nio.ByteBuffer.wrap(java.net.InetAddress.getByName(a).getAddress()).getInt(), y = java.nio.ByteBuffer.wrap(java.net.InetAddress.getByName(b).getAddress()).getInt();
            return prefix > 0 && (x ^ y) >>> (32 - prefix) == 0;
        } catch (java.io.IOException | RuntimeException e) { return false; }
    }

    private void late() { if (state == State.JOINING) fail("not-found"); }

    private void fail(String why) {
        AppLog.write("the phone's hotspot was not joined: " + why);
        end(true);
        state = State.FAILED;
        error = why;
        changed.run();
    }

    void leave() {
        if (state == State.NONE) return;
        AppLog.write("leaving the phone's hotspot");
        end(true);
        state = State.NONE;
        join = null;
        error = null;
        changed.run();
    }

    /** Undoes what joining did; restore: also Wi-Fi off again if it was. */
    private void end(boolean restore) {
        for (Runnable r : new Runnable[] {late, nudge, waiting}) handler.removeCallbacks(r);
        ConnectivityManager.NetworkCallback c = cb;
        cb = null;
        if (c != null) { try { cm.unregisterNetworkCallback(c); } catch (RuntimeException ignored) { } }
        if (supplicant != null) { try { context.unregisterReceiver(supplicant); } catch (RuntimeException ignored) { } supplicant = null; }
        network = null;
        info = null;
        validated = false;
        if (join != null && join.own) forgetOneOff();
        netId = -1;
        if (restore && switchedOn) {
            switchedOn = false;
            try { wm.setWifiEnabled(false); } catch (RuntimeException ignored) { }
        }
    }

    /** Removes the phone's one-off hotspot from the saved Wi-Fis (also one left by a crash, or by a version before 0.6.0). */
    void forgetOneOff() {
        int id = prefs.phoneWifiId();
        if (id < 0) return;
        try { wm.removeNetwork(id); wm.reconnect(); } catch (RuntimeException ignored) { }
        prefs.setPhoneWifi(-1, null);
    }
}
